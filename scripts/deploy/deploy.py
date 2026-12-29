#!/usr/bin/env python3
"""
Owner side: deploy, roll back or inspect the application on the running instance, over Systems Manager.

  deploy.py deploy   --profile P --account-id N --run-id R --manifest FILE --apply
  deploy.py rollback --profile P --account-id N --run-id R --apply
  deploy.py status   --profile P --account-id N --run-id R --apply

The instance fetches this checkout's commit from the public repository and runs scripts/deploy/host.py from it, so the
commit must be pushed and the working tree clean. The command carries the manifest (digests only) and no secret.
Each report is saved, without account ID or address, under --evidence. Without --apply nothing is called.
"""
import argparse, base64, datetime, json, os, pathlib, re, signal, subprocess, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import certificate, host, infra
from cloud import Cloud, run_record, verify_account
from common import DeployError, write_private, access_mode
from parameters import REGION

ROOT = infra.ROOT
REPOSITORY_URL = "https://github.com/jadekhanh/distributed-marketplace-platform.git"
BRANCH = "origin/deployment/aws-marketplace"
RELEASE_2 = "00b3c273bc0245e7306808d2a4c315fe7c30731b"
# Minutes after the launch. This program holds the run's lock, which teardown.py needs at minute 95: nothing starts
# after START_BEFORE, and the host command is killed and no longer waited for after COMMAND_ENDS.
START_BEFORE = datetime.timedelta(minutes=70)
COMMAND_ENDS = datetime.timedelta(minutes=93, seconds=30)


def git(*args):
    done = subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, text=True, timeout=30)
    if done.returncode != 0:
        raise DeployError("git %s failed" % " ".join(args[:2]))
    return done.stdout.strip()


def reviewed_source(git=git):
    """The commit the instance will run: what is here, committed and pushed."""
    if git("status", "--porcelain"):
        raise DeployError("the working tree has uncommitted changes: the instance could not run what you see")
    head = git("rev-parse", "HEAD")
    try:
        git("merge-base", "--is-ancestor", head, BRANCH)
    except DeployError:
        raise DeployError("HEAD is not on %s: push it (and check CI) first" % BRANCH) from None
    return head


def check_manifest(path, git=git):
    manifest = host.validated(path)
    tag, commit = manifest["releaseTag"], manifest["commit"]
    if tag == "aws-release/2" and commit != RELEASE_2:
        raise DeployError("this is not the published Release 2")
    if git("rev-parse", tag + "^{commit}") != commit:
        raise DeployError("the tag %s does not point at the manifest's commit" % tag)
    return manifest


def check_schema(from_commit, to_commit, git=git):
    """Releases are only swapped while their database migrations are identical; nothing reverses Flyway."""
    if from_commit and from_commit != to_commit:
        changed = git("diff", "--name-only", from_commit, to_commit, "--", "*/db/migration/*")
        if changed:
            raise DeployError("the two releases have different migrations; replacing them is not automated:\n" + changed)


def host_command(source, action, manifest, access="tunnel"):
    """Contains only the commit and the manifest."""
    lines = [
        "set -eu", 'export PATH="$PATH:/snap/bin"',
        "for n in $(seq 60); do test -f /var/lib/marketplace/bootstrap-complete && break; sleep 10; done",
        "test -f /var/lib/marketplace/bootstrap-complete",
        "app=/opt/marketplace/app", 'mkdir -p "$app"', 'cd "$app"', "test -d .git || git init -q .",
        "for n in 1 2 3; do git cat-file -e '%s^{commit}' 2>/dev/null && break; "
        "timeout 60 git fetch -q --depth 1 %s %s && break; test $n != 3; sleep 5; done" % (source, REPOSITORY_URL, source),
        "git checkout -q -f %s" % source, 'test "$(git rev-parse HEAD)" = %s' % source,
        'ln -sfn "$app/scripts" /opt/marketplace/scripts',
    ]
    run = 'exec python3 "$app/scripts/deploy/host.py" ' + action
    if action != "status":
        run += " --access " + access_mode(access)
    if manifest is not None:
        encoded = base64.b64encode(json.dumps(manifest, separators=(",", ":")).encode()).decode()
        lines.append("echo %s | base64 -d > /var/lib/marketplace/requested-release.json" % encoded)
        run += " --manifest /var/lib/marketplace/requested-release.json"
    return "\n".join(lines + [run])


def sanitize(text):
    text = re.sub(r"(?<![0-9a-f])\d{12}(?![0-9a-f])", "ACCOUNT", text)
    return re.sub(r"\b(?!127\.0\.0\.1\b)(?:\d{1,3}\.){3}\d{1,3}\b", "ADDRESS", text)


def parse_report(output):
    for line in reversed((output or "").splitlines()):
        if line.startswith("REPORT "):
            try:
                return json.loads(line[len("REPORT "):])
            except ValueError:
                break  # cut off by Systems Manager's output limit
    return None


def keep_evidence(directory, run_id, action, output, now=None):
    """Off the instance at once: it can be gone two minutes later."""
    stamp = (now or datetime.datetime.now(datetime.timezone.utc)).strftime("%Y%m%dT%H%M%SZ")
    folder = pathlib.Path(directory).expanduser() / run_id
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = folder / ("%s-%s.txt" % (stamp, action))
    write_private(str(path), sanitize(output or "") + "\n", 0o600)
    return path


def command_seconds(action, record, now):
    """How long the host command may run, or DeployError when it must not be sent."""
    if action == "status":
        return 120
    launched = (record.get("deadlines") or {}).get("launched")
    if not launched:
        raise DeployError("the run record has no launch time, so the teardown window cannot be respected")
    launched = datetime.datetime.fromisoformat(launched)
    if now >= launched + START_BEFORE:
        raise DeployError("minute %d has passed: deploy and rollback are over for this launch; tear down at 95"
                          % (START_BEFORE.total_seconds() // 60))
    return int(min(2400, (launched + COMMAND_ENDS - now).total_seconds()))


def execute(cloud, a, record, save, source, manifest, sleep=time.sleep, check=check_schema, now=None):
    limit = command_seconds(a.action, record, now or datetime.datetime.now(datetime.timezone.utc))
    instance, group_id = certificate.live_instance(cloud, a.run_id, record)
    access = access_mode(record.get("access"))
    group, cidr = certificate.group_and_owner(cloud, a.run_id, group_id, access)
    problems = infra.ingress_problems(group["IpPermissions"], cidr)
    if problems and a.action != "status":  # looking is always allowed
        raise DeployError("unexpected rules (%s). If port 80 is open: certificate.py --close" % "; ".join(problems))
    history = record.setdefault("releases", [])  # commits that reached ready, oldest first
    if a.action == "deploy" and history:
        check(history[-1], manifest["commit"])
    if a.action == "rollback":
        if len(history) < 2:
            raise DeployError("no earlier release was deployed in this run")
        check(history[-1], history[-2])
    command = host_command(source, a.action, manifest, access)
    output, failure = "", None
    try:
        output = certificate.run_on_host(cloud, instance["InstanceId"], command, sleep,
                                         attempts=520, limit=limit, wait=limit + 15)
    except DeployError as e:
        failure, output = e, getattr(e, "output", "")
    path = keep_evidence(a.evidence, a.run_id, a.action, output)
    report = parse_report(output)
    if failure is None and report is None and a.action != "status":
        failure = DeployError("the command ended without a readable report: run deploy.py status")
    if failure is None and a.action != "status":
        if a.action == "rollback":
            history.pop()
        elif not history or history[-1] != report["commit"]:
            history.append(report["commit"])
        save()
    print(sanitize(output), end="")
    print("saved: %s" % path)
    if failure:
        raise failure
    lost = ((report or {}).get("data") or {}).get("lost")
    if lost and a.action != "status":
        raise DeployError("the release is running, but the data check found less than before: %s" % ", ".join(lost))
    return report


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("deploy", "rollback", "status"))
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--region", default=REGION)
    p.add_argument("--run-id")
    p.add_argument("--manifest")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    p.add_argument("--evidence", default="~/Desktop/marketplace-evidence/live")
    a = p.parse_args(argv)
    if not a.apply:
        print("would run host.py %s on the run's instance through Systems Manager. Nothing was called." % a.action)
        return
    try:
        if not a.run_id or not infra.RUN_ID.match(a.run_id):
            raise DeployError("--run-id is required")
        source = reviewed_source()
        manifest = None
        if a.action == "deploy":
            if not a.manifest:
                raise DeployError("--manifest is required")
            manifest = check_manifest(a.manifest)

        def interrupted(number, frame):
            raise KeyboardInterrupt
        for number in (signal.SIGTERM, signal.SIGHUP):
            signal.signal(number, interrupted)
        cloud = Cloud(a.profile)
        verify_account(cloud, a.account_id or "", a.region)
        with run_record(a.state_dir, a.run_id) as (record, save):
            try:
                execute(cloud, a, record, save, source, manifest)
            except KeyboardInterrupt:
                sys.exit("interrupted here; the command keeps running on the instance. See: deploy.py status")
    except DeployError as e:
        sys.exit("FAILED: %s" % sanitize(str(e)))


if __name__ == "__main__":
    main()
