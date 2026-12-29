#!/usr/bin/env python3
"""
On the instance, as root, sent there by scripts/deploy/deploy.py over Systems Manager.

  host.py deploy --manifest FILE    start or replace the application with that release
  host.py rollback                  go back to the release that ran before the current one
  host.py status                    what runs, the health marker and the time since launch

The first successful, verified deployment of a launch writes the health marker (see deadline.py). A failed
replacement puts the previous release back. Volumes are never removed and migrations are never reversed.
The last line of output is `REPORT {json}`; it holds no secret, account ID or address.
"""
import argparse, contextlib, datetime, fcntl, json, os, pathlib, shutil, signal, subprocess, sys, tempfile, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import deadline, render_env, stack as stacks, tls
from common import access_mode, DeployError, aws, private_memory_directory, write_private
from parameters import REGION

ROOT = pathlib.Path(__file__).resolve().parents[2]
STATE = pathlib.Path("/var/lib/marketplace")
RUN = pathlib.Path("/run/marketplace")
CONFIG = pathlib.Path("/etc/marketplace")
FILES = ("docker-compose.yml", "docker-compose.prod.yml", "docker-compose.aws.yml", "docker-compose.proxy.yml")
BUCKET = "jade-and-plushies-gang-marketplace"
LOOPBACK = "127.0.0.1"  # where a tunnel run listens, and the address its certificate names
IMAGE_ROLE = "marketplace-catalog-images"
# All measured from the launch. Manual teardown starts at minute 95 and nothing here is meant to be running then.
FIRST_BY = datetime.timedelta(minutes=40)       # leaves time to report before the 45 minute power-off
REPLACE_STARTS_BEFORE = datetime.timedelta(minutes=70)
REPLACE_ENDS_BY = datetime.timedelta(minutes=85)
RESTORE_ENDS_BY = datetime.timedelta(minutes=93)  # including the restore's own diagnostics
REPLACE_WITHIN = datetime.timedelta(minutes=15)
RESTORE_SECONDS = 420
DIAGNOSTIC_SECONDS = 60  # after a failed deployment or restore, and for the measurements after a success
REPOSITORY_URL = "https://github.com/jadekhanh/distributed-marketplace-platform.git"
UNITS = ("marketplace-aws-credentials.service", "marketplace-aws-credentials.timer")


class OutOfTime(BaseException):
    """Not an Exception: no retry loop, diagnostic or cleanup handler on the way out may take it for a failure it
    can deal with."""


@contextlib.contextmanager
def within(seconds, what):
    """A wall-clock bound on everything inside, whatever it is waiting for: subprocess.run kills its child when the
    alarm interrupts it. Ends as a DeployError. Not nestable; main thread only."""
    def expired(number, frame):
        raise OutOfTime()

    previous = signal.signal(signal.SIGALRM, expired)
    try:
        signal.setitimer(signal.ITIMER_REAL, max(seconds, 0.001))
        yield
    except OutOfTime:
        raise DeployError("out of time while %s" % what) from None
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, previous)


def budget(marked, start, now):
    """Seconds this operation may take, or DeployError when it must not begin."""
    if marked and now >= start + REPLACE_STARTS_BEFORE:
        raise DeployError("too late in the window to replace the release: none starts after minute %d"
                          % (REPLACE_STARTS_BEFORE.total_seconds() // 60))
    left = (min(start + REPLACE_ENDS_BY, now + REPLACE_WITHIN) if marked else start + FIRST_BY) - now
    if left.total_seconds() < 120:
        raise DeployError("too late in the window to %s" % ("replace the release" if marked else "deploy"))
    return left.total_seconds()


def validated(path):
    """The manifest's own rules (a separate program: the release scripts have their own `common`), then ours."""
    done = subprocess.run([sys.executable, str(ROOT / "scripts/release/manifest.py"), "validate", str(path)],
                          capture_output=True, text=True, timeout=30)
    if done.returncode != 0:
        raise DeployError("invalid release manifest: " + done.stderr.strip()[-400:])
    manifest = json.loads(pathlib.Path(path).read_text())
    infrastructure = json.loads((ROOT / "scripts/release/infra-images.json").read_text())
    stacks.check_release(manifest, {name: image["reference"] for name, image in infrastructure.items()})
    return manifest


def require_same_migrations(manifest, state, root=ROOT, url=REPOSITORY_URL):
    """Checked here as well as by deploy.py, whose record of earlier releases can be lost or incomplete. A release is
    put over another only if their database migrations are identical; anything that cannot be compared is refused."""
    def git(*args):
        return subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True, timeout=90).returncode

    new = manifest["commit"]
    for old in {r["commit"] for r in (state.get("current"), state.get("previous")) if r} - {new}:
        for commit in (old, new):
            if git("cat-file", "-e", commit + "^{commit}") and git("fetch", "-q", "--depth", "1", url, commit):
                raise DeployError("could not fetch a release's commit to compare migrations")
        status = git("diff", "--quiet", old, new, "--", "*/db/migration/*")
        if status:
            raise DeployError("the two releases have different migrations; replacing them is not automated"
                              if status == 1 else "could not compare the releases' migrations")


def load_state():
    path = STATE / "deployment.json"
    return json.loads(path.read_text()) if path.exists() else {}


def save_state(state):
    write_private(str(STATE / "deployment.json"), json.dumps(state, indent=1) + "\n", 0o600)


def prepare(run, ip=None):
    """Credentials, secrets and the certificate the stack needs before it can start. Safe to repeat."""
    account = aws("sts", "get-caller-identity", "--region", REGION)["Account"]
    CONFIG.mkdir(mode=0o755, parents=True, exist_ok=True)
    write_private(str(CONFIG / "deploy.env"), "ROLE_ARN=arn:aws:iam::%s:role/%s\n" % (account, IMAGE_ROLE), 0o600)
    # /run is empty after a reboot, and Docker restarts catalog-service, which mounts this directory
    write_private("/etc/tmpfiles.d/marketplace.conf",
                  "d /run/marketplace 0755 root root -\nd /run/marketplace/aws 0750 root 10001 -\n", 0o644)
    run("systemd-tmpfiles", "--create", "/etc/tmpfiles.d/marketplace.conf")
    for unit in UNITS:
        shutil.copyfile(ROOT / "deploy/aws/systemd" / unit, "/etc/systemd/system/" + unit)
    run("systemctl", "daemon-reload")
    run("systemctl", "start", UNITS[0])  # fails here, not in catalog-service, if the role cannot be assumed
    run("systemctl", "enable", "--now", UNITS[1])
    secrets = str(RUN / "env" / "secrets.env")
    private_memory_directory(secrets)
    answer = aws("ssm", "get-parameters-by-path", "--region", REGION, "--path", render_env.PREFIX, "--recursive",
                 "--with-decryption")
    write_private(secrets, render_env.render({p["Name"]: p["Value"] for p in answer["Parameters"]}), 0o600)
    tls.ACME.mkdir(parents=True, exist_ok=True)
    os.chmod(tls.ACME, 0o755)
    write_private(str(CONFIG / "access"), ("tunnel" if ip == LOOPBACK else "public") + "\n", 0o644)
    ip = tls.address(ip or public_ip())
    if not (tls.TLS / "fullchain.pem").exists():  # never replace a certificate already issued
        tls.private_ca(ip)
    return account, ip, secrets


def public_ip():
    import urllib.request
    token = urllib.request.urlopen(urllib.request.Request(
        deadline.METADATA + "/api/token", method="PUT", headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}),
        timeout=5).read().decode()
    return urllib.request.urlopen(urllib.request.Request(
        deadline.METADATA + "/meta-data/public-ipv4", headers={"X-aws-ec2-metadata-token": token}),
        timeout=5).read().decode()


def command(*args):
    done = subprocess.run(args, capture_output=True, text=True, timeout=120)
    if done.returncode != 0:
        raise DeployError("%s failed" % " ".join(args[:3]))
    return done.stdout


def registry_login(account, directory):
    """A short-lived ECR password, through stdin, into a Docker configuration on tmpfs that is deleted afterwards."""
    registry = "%s.dkr.ecr.%s.amazonaws.com" % (account, REGION)
    got = subprocess.run(["aws", "ecr", "get-login-password", "--region", REGION],
                         capture_output=True, text=True, timeout=60)
    if got.returncode != 0:
        raise DeployError("could not get the registry password")
    done = subprocess.run(["docker", "--config", directory, "login", "--username", "AWS", "--password-stdin",
                           registry], input=got.stdout, capture_output=True, text=True, timeout=60)
    if done.returncode != 0:
        raise DeployError("registry login failed")
    return registry


def compose_environment(login):
    return {"PATH": os.environ["PATH"], "HOME": "/root", "DOCKER_CONFIG": login}


def diagnose(stack):
    try:
        with within(DIAGNOSTIC_SECONDS, "collecting diagnostics"):
            return stack.diagnostics()
    except DeployError as e:
        return "diagnostics incomplete: %s" % e


def operate(action, manifest, say=print, access=None):
    """One deployment or rollback. Returns (report, succeeded). Unless `access` is "public" the proxy listens on
    loopback only."""
    tunnel = access_mode(access) == "tunnel"
    start = stacks.launched(STATE)
    marked = deadline.healthy(STATE, start)
    state = load_state()
    previous = state.get("current") if state.get("status") == "ready" else state.get("previous")
    if action == "rollback":
        if not (marked and state.get("previous")):
            raise DeployError("there is no earlier release of this launch to go back to")
        manifest = state["previous"]
    utc = lambda: datetime.datetime.now(datetime.timezone.utc)
    now = utc()
    end = now + datetime.timedelta(seconds=budget(marked, start, now))
    left = lambda moment: (moment - utc()).total_seconds()
    login = None
    try:
        with within(left(end), "preparing the host"):  # nothing running has been touched yet
            require_same_migrations(manifest, state)
            if not marked:
                stacks.clear_marker(STATE)
            account, ip, secrets = prepare(command, LOOPBACK) if tunnel else prepare(command)
            login = tempfile.mkdtemp(dir=str(RUN / "env"))
            registry = registry_login(account, login)
        images = str(STATE / "images.env")

        def apply(release, seconds):
            variables = stacks.image_variables(release, registry)
            variables.update(AWS_REGION=REGION, AWS_S3_BUCKET=BUCKET)
            write_private(images, "".join("%s=%s\n" % kv for kv in sorted(variables.items())), 0o600)
            environment = dict(compose_environment(login), PROXY_BIND=LOOPBACK if tunnel else "0.0.0.0")
            stack = stacks.Stack(ROOT, [ROOT / f for f in FILES], [secrets, images], env=environment, say=say)
            stack.deadline = time.monotonic() + seconds
            cafile = str(tls.TLS / "ca.pem")
            ask = lambda path, body: stacks.call(ip, path, body, cafile=cafile)
            try:
                with within(seconds, "deploying " + release["releaseTag"]):
                    return stack.deploy(release, variables, ask), stack
            except DeployError as e:
                e.diagnostics = diagnose(stack)
                raise

        previous_ready = previous if marked and previous and previous != manifest else None
        save_state({"status": "deploying", "current": manifest, "previous": previous or state.get("previous")})
        try:
            report, stack = apply(manifest, left(end))
            if not marked:
                stacks.write_marker(STATE, report)
        except DeployError as e:
            diagnostics = getattr(e, "diagnostics", "")
            write_private(str(STATE / ("diagnostics-%d.txt" % time.time())), "%s\n%s\n" % (e, diagnostics), 0o600)
            say(diagnostics[-9000:])
            report = {"release": manifest["releaseTag"], "commit": manifest["commit"], "failed": str(e)}
            save_state({"status": "failed", "current": manifest, "previous": previous_ready or state.get("previous")})
            if previous_ready:
                seconds = min(RESTORE_SECONDS,
                              left(start + RESTORE_ENDS_BY) - DIAGNOSTIC_SECONDS)
                try:
                    if seconds < 120:
                        raise DeployError("no time left to restore before minute %d"
                                          % (RESTORE_ENDS_BY.total_seconds() // 60))
                    say("putting %s back" % previous_ready["releaseTag"])
                    report["restored"], _ = apply(previous_ready, seconds)
                except DeployError as again:
                    say(getattr(again, "diagnostics", "")[-6000:])
                    report["restoreFailed"] = str(again)
                else:
                    save_state({"status": "ready", "current": previous_ready, "previous": state.get("previous")})
            if not marked:
                report["termination"] = "no health marker: the instance powers off 45 minutes after launch"
            return report, False
        save_state({"status": "ready", "current": manifest,
                    "previous": previous if previous != manifest else state.get("previous")})
        report["marker"] = "written" if not marked else "already present"
        report["minutesSinceLaunch"] = round((utc() - start).total_seconds() / 60, 1)
        stack.deadline = None
        try:  # measurements only: their failure must not turn a success into a failure
            with within(DIAGNOSTIC_SECONDS, "measuring"):
                report["memory"] = stack.run(["docker", "stats", "--no-stream", "--format",
                                              "{{.Name}} {{.MemUsage}}"], check=False).splitlines()
                report["disk"] = stack.run(["df", "-h", "/"], check=False).splitlines()[-1:]
        except DeployError:
            pass
        return report, True
    finally:
        if login:
            shutil.rmtree(login, ignore_errors=True)

def status():
    start = stacks.launched(STATE)
    state = load_state()
    listed = subprocess.run(["docker", "ps", "-a", "--format", "{{.Names}} {{.Status}}"],
                            capture_output=True, text=True, timeout=60).stdout.splitlines()
    return {"minutesSinceLaunch": round((datetime.datetime.now(datetime.timezone.utc) - start).total_seconds() / 60, 1),
            "marker": deadline.healthy(STATE, start), "status": state.get("status"),
            "current": (state.get("current") or {}).get("releaseTag"),
            "previous": (state.get("previous") or {}).get("releaseTag"), "containers": listed}


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("deploy", "rollback", "status"))
    p.add_argument("--manifest")
    p.add_argument("--access", choices=("tunnel", "public"), default="tunnel")
    a = p.parse_args(argv)
    try:
        if a.action == "status":
            report, succeeded = status(), True
        else:
            RUN.mkdir(parents=True, exist_ok=True)
            with open(RUN / "deploy.lock", "w") as lock:
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    raise DeployError("another deployment is running on the instance") from None
                manifest = validated(a.manifest) if a.action == "deploy" else None
                report, succeeded = operate(a.action, manifest, say=lambda text: print(text, flush=True),
                                            access=a.access)
    except (DeployError, OSError, KeyError, ValueError) as e:
        sys.exit("FAILED: %s" % (e if isinstance(e, DeployError) else type(e).__name__))
    print("REPORT " + json.dumps(report, sort_keys=True, separators=(",", ":")))
    sys.exit(0 if succeeded else "FAILED: see the report")


if __name__ == "__main__":
    main()
