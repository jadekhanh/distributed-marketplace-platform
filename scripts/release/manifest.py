#!/usr/bin/env python3
"""
The release manifest: nine image digests for one commit. It holds no account ID, ARN or host name, so it can be
kept publicly; the registry is filled in only when it is rendered for a deployment.

usage: manifest.py validate <file>
       manifest.py check <file>          matches RELEASE_TAG, RELEASE_SHA, CI_RUN and EXPECTED_IMAGES
       manifest.py same <file> <file>   identical release content (time and release run may differ)
       manifest.py render <file>         Compose image variables; needs AWS_ACCOUNT_ID in the environment
"""
import datetime, json, os, re, sys

from common import (DIGEST, PLATFORM, REGION, REPOSITORY, SERVICES, SHA, TAG, ReleaseError, ecr_repository,
                    env_name, image_tag, infra_images)

KEYS = {"schemaVersion", "repository", "releaseTag", "commit", "platform", "region", "createdAt", "ciRun",
        "releaseRun", "services", "infrastructureImages"}


def run_reference(run_id, attempt):
    return {"id": int(run_id), "attempt": int(attempt),
            "url": "https://github.com/%s/actions/runs/%d" % (REPOSITORY, int(run_id))}


def create(tag, sha, digests, ci_run, release_run, now=None):
    now = now or datetime.datetime.now(datetime.timezone.utc)
    manifest = {
        "schemaVersion": 1, "repository": REPOSITORY, "releaseTag": tag, "commit": sha, "platform": PLATFORM,
        "region": REGION, "createdAt": now.strftime("%Y-%m-%dT%H:%M:%SZ"), "ciRun": run_reference(*ci_run),
        "releaseRun": run_reference(*release_run),
        "services": [{"name": s, "repository": ecr_repository(s), "tag": image_tag(sha), "digest": digests.get(s)}
                     for s in SERVICES],
        "infrastructureImages": {name: image["reference"] for name, image in infra_images().items()},
    }
    validate(manifest)
    return manifest


def validate(m):
    if not isinstance(m, dict) or set(m) != KEYS:
        raise ReleaseError("manifest keys are not the expected set")
    problems = []
    if m["schemaVersion"] != 1 or m["repository"] != REPOSITORY or m["platform"] != PLATFORM or m["region"] != REGION:
        problems.append("wrong schema version, repository, platform or region")
    if not TAG.match(str(m["releaseTag"])) or not SHA.match(str(m["commit"])):
        problems.append("invalid release tag or commit")
    if not re.match(r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$", str(m["createdAt"])):
        problems.append("invalid creation time")
    for key in ("ciRun", "releaseRun"):
        r = m[key]
        if not isinstance(r, dict) or set(r) != {"id", "attempt", "url"} or r != run_reference(r["id"], r["attempt"]):
            problems.append("invalid %s" % key)
    services = m["services"]
    names = [s.get("name") for s in services]
    if sorted(names, key=str) != sorted(SERVICES):
        problems.append("services must be exactly the nine, each once")
    for s in services:
        if (set(s) != {"name", "repository", "tag", "digest"} or s["repository"] != ecr_repository(str(s["name"]))
                or s["tag"] != image_tag(str(m["commit"])) or not DIGEST.match(str(s["digest"]))):
            problems.append("invalid entry for %s" % s.get("name"))
    if len({s.get("digest") for s in services}) != len(services):
        problems.append("two services share a digest")
    infra = m["infrastructureImages"]
    if not isinstance(infra, dict) or set(infra) != set(infra_images()) or not all(
            re.match(r"^[a-z/]+@sha256:[0-9a-f]{64}$", str(v)) for v in infra.values()):
        problems.append("infrastructure images must be the three, by digest")
    if problems:
        raise ReleaseError("invalid manifest:\n - " + "\n - ".join(problems))


def check_matches(m, env):
    """The manifest describes the release this run verified and built, not merely a well-formed one."""
    validate(m)
    built = {name: image["digest"] for name, image in json.loads(env["EXPECTED_IMAGES"]).items()}
    wrong = [what for what, ok in (
        ("release tag", m["releaseTag"] == env["RELEASE_TAG"]),
        ("commit", m["commit"] == env["RELEASE_SHA"]),
        ("CI run", m["ciRun"]["id"] == int(env["CI_RUN"])),
        ("image digests", {s["name"]: s["digest"] for s in m["services"]} == built)) if not ok]
    if wrong:
        raise ReleaseError("the manifest is not this release's: " + ", ".join(wrong))


def same_release(a, b):
    validate(a)
    validate(b)
    return all(a[k] == b[k] for k in KEYS - {"createdAt", "releaseRun"})


def render(m, account):
    validate(m)
    if not re.match(r"^\d{12}$", account or ""):
        raise ReleaseError("AWS_ACCOUNT_ID must be the 12-digit account number")
    registry = "%s.dkr.ecr.%s.amazonaws.com" % (account, REGION)
    lines = ["%s=%s/%s@%s" % (env_name(s["name"]), registry, s["repository"], s["digest"]) for s in m["services"]]
    return lines + ["%s=%s" % kv for kv in sorted(m["infrastructureImages"].items())]


def load(path):
    with open(path) as f:
        return json.load(f)


def main():
    try:
        command, paths = sys.argv[1], sys.argv[2:]
        if command == "validate" and len(paths) == 1:
            validate(load(paths[0]))
            print("OK: complete release manifest")
        elif command == "check" and len(paths) == 1:
            check_matches(load(paths[0]), os.environ)
            print("OK: the manifest matches this release")
        elif command == "same" and len(paths) == 2:
            if not same_release(load(paths[0]), load(paths[1])):
                raise ReleaseError("the manifests describe different releases")
            print("OK: same release")
        elif command == "render" and len(paths) == 1:
            print("\n".join(render(load(paths[0]), os.environ.get("AWS_ACCOUNT_ID"))))
        else:
            sys.exit(__doc__)
    except (ReleaseError, ValueError, KeyError, TypeError, AttributeError) as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
