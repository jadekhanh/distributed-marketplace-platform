#!/usr/bin/env python3
"""
Decides whether a tag push may be released. Read-only GitHub API calls.

usage: release_gate.py verify      the tag, the commit and its CI run (writes sha, tag, ci_run, ci_attempt)
       release_gate.py check-tag   the tag still points at $RELEASE_SHA

Environment: GITHUB_TOKEN, GITHUB_REPOSITORY, GITHUB_REF, GITHUB_SHA, GITHUB_EVENT_NAME (set by GitHub).
"""
import json, os, sys, urllib.error, urllib.request

from common import BRANCH, REPOSITORY, SHA, TAG, ReleaseError, output, summary

CI_PATH = ".github/workflows/ci.yml"
# job name -> steps that must have run and succeeded in it: these produce the evidence
REQUIRED_JOBS = {
    "Static checks": ("Tests of the check scripts", "Compose, production model"),
    "Secret scan": ("gitleaks over the whole history",),
    "Build, test and packaged JARs (arm64)": (
        "mvn clean verify", "Test report summary", "Executable JAR contents",
        "Executable JARs start against real MySQL, Redis and Kafka"),
    "Kafka persistence (production version, arm64)": ("Recreate the broker and check what survived",),
    "CI passed": ("Require every job to have succeeded and produced its evidence",),
}


def github(path):
    request = urllib.request.Request(
        "%s/repos/%s/%s" % (os.environ.get("GITHUB_API_URL", "https://api.github.com"), REPOSITORY, path),
        headers={"Accept": "application/vnd.github+json", "Authorization": "Bearer " + os.environ["GITHUB_TOKEN"]})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.URLError as e:
        raise ReleaseError("GitHub API request failed for %s: %s" % (path.split("?")[0], e))


def release_tag(ref, repository, event):
    if repository != REPOSITORY:
        raise ReleaseError("wrong repository")
    if event != "push":
        raise ReleaseError("only a tag push can release, not '%s'" % event)
    prefix = "refs/tags/"
    tag = ref[len(prefix):] if ref.startswith(prefix) else ""
    if not TAG.match(tag):
        raise ReleaseError("not a release tag (aws-release/<number>): %s" % ref)
    return tag


def tag_commit(api, tag):
    """The commit a tag points at now, following annotated tags."""
    ref = api("git/ref/tags/" + tag)
    if ref.get("ref") != "refs/tags/" + tag:
        raise ReleaseError("the tag %s does not exist" % tag)
    target = ref["object"]
    for _ in range(5):
        if target["type"] != "tag":
            break
        target = api("git/tags/" + target["sha"])["object"]
    if target["type"] != "commit":
        raise ReleaseError("the tag does not resolve to a commit")
    return target["sha"]


def pushed_commit(api, tag, pushed):
    """The commit of the pushed tag. `pushed` is GITHUB_SHA: the commit, or an annotated tag's own object."""
    target = api("git/ref/tags/" + tag)["object"]
    commit = tag_commit(api, tag)
    if pushed not in (commit, target["sha"]) or not SHA.match(commit):
        raise ReleaseError("the tag %s now points at %s, not at what was pushed (%s)" % (tag, commit, pushed))
    return commit


def check_tag(api, tag, sha):
    if not SHA.match(sha):
        raise ReleaseError("not a full commit SHA")
    now = tag_commit(api, tag)
    if now != sha:
        raise ReleaseError("the tag %s now points at %s, not at the verified %s" % (tag, now, sha))


def ci_evidence(api, sha):
    """The newest push run of CI for exactly this commit on the deployment branch, fully successful."""
    found = api("actions/workflows/ci.yml/runs?event=push&head_sha=%s&per_page=100" % sha)["workflow_runs"]
    runs = [r for r in found
            if r.get("head_sha") == sha and r.get("head_branch") == BRANCH and r.get("event") == "push"
            and r.get("path") == CI_PATH and (r.get("head_repository") or {}).get("full_name") == REPOSITORY]
    if not runs:
        raise ReleaseError("no push run of %s for %s on %s" % (CI_PATH, sha, BRANCH))
    run = max(runs, key=lambda r: r["id"])
    if run.get("status") != "completed" or run.get("conclusion") != "success":
        raise ReleaseError("CI run %s is %s/%s" % (run["id"], run.get("status"), run.get("conclusion")))
    jobs = api("actions/runs/%s/attempts/%s/jobs?per_page=100" % (run["id"], run["run_attempt"]))["jobs"]
    problems = []
    for name, steps in REQUIRED_JOBS.items():
        matching = [j for j in jobs if j.get("name") == name]
        if len(matching) != 1:
            problems.append("job '%s': found %d" % (name, len(matching)))
            continue
        job = matching[0]
        if job.get("conclusion") != "success" or job.get("head_sha") != sha:
            problems.append("job '%s': %s" % (name, job.get("conclusion")))
        done = {s.get("name"): s.get("conclusion") for s in job.get("steps") or []}
        problems += ["step '%s' of '%s': %s" % (s, name, done.get(s, "missing"))
                     for s in steps if done.get(s) != "success"]
    if problems:
        raise ReleaseError("CI run %s is not complete evidence:\n - %s" % (run["id"], "\n - ".join(problems)))
    return run


def verify(api, env):
    tag = release_tag(env["GITHUB_REF"], env["GITHUB_REPOSITORY"], env["GITHUB_EVENT_NAME"])
    sha = pushed_commit(api, tag, env["GITHUB_SHA"])
    # on the deployment branch: the branch head is the commit itself or a descendant of it
    status = api("compare/%s...%s?per_page=1" % (sha, BRANCH)).get("status")
    if status not in ("identical", "ahead"):
        raise ReleaseError("%s is not on %s (compare: %s)" % (sha, BRANCH, status))
    run = ci_evidence(api, sha)
    return {"tag": tag, "sha": sha, "ci_run": run["id"], "ci_attempt": run["run_attempt"]}


def main():
    try:
        if sys.argv[1:] == ["verify"]:
            result = verify(github, os.environ)
            for key, value in result.items():
                output(key, value)
            summary("Releasing `%(tag)s` = `%(sha)s`, CI run %(ci_run)s (attempt %(ci_attempt)s)" % result)
            print("OK: %(tag)s is %(sha)s, verified by CI run %(ci_run)s" % result)
        elif sys.argv[1:] == ["check-tag"]:
            tag = release_tag(os.environ["GITHUB_REF"], os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_EVENT_NAME"])
            check_tag(github, tag, os.environ["RELEASE_SHA"])
            print("OK: the tag has not moved")
        else:
            sys.exit(__doc__)
    except ReleaseError as e:
        sys.exit("REFUSED: %s" % e)


if __name__ == "__main__":
    main()
