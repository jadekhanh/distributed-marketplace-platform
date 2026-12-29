#!/usr/bin/env python3
"""
CI runners only, as root: the instance's side of a deployment, with a stand-in AWS CLI (fake_aws.py).

  host_stage.py prepare --out DIR --uid U     host.prepare() as a tunnel deployment runs it: the real systemd units,
                                              credential renewal, secrets on tmpfs and private CA; then copies the
                                              synthetic secrets and the public CA certificate to DIR for Compose
  host_stage.py verify --manifest M --registry R [--rotate] --out FILE
                                              the live checks (deploy/host_checks.py) against the running containers
  host_stage.py selftest                      the parts of both that need no containers (the CI job)

NOT covered here, because they need EC2: the instance and catalog roles, IAM, the metadata service (never contacted
from a runner), ECR, Systems Manager and the real S3.
"""
import argparse, contextlib, hashlib, http.server, json, os, pathlib, shutil, ssl, subprocess, sys, tempfile, threading
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "deploy"))
import host, host_checks, tls  # noqa: E402
from common import DeployError, write_private  # noqa: E402
from parameters import parameters  # noqa: E402

FAKE = pathlib.Path("/usr/local/sbin/aws")  # first on root's PATH and in the renewal unit's
NEEDS_EC2 = ("instance-identity-and-roles", "metadata-blocked-from-every-container")
STAND_INS = ("s3double",)  # part of the rehearsal's project, never of a deployment


def install():
    FAKE.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(HERE / "fake_aws.py", FAKE)
    os.chmod(FAKE, 0o755)
    link = pathlib.Path("/opt/marketplace/scripts")
    link.parent.mkdir(parents=True, exist_ok=True)
    if not link.exists():
        link.symlink_to(HERE.parent)
    if shutil.which("aws") != str(FAKE):
        raise DeployError("the stand-in is not the aws that would run")


def prepare():
    install()
    host.STATE.mkdir(parents=True, exist_ok=True)
    host.prepare(host.command, host.LOOPBACK)


def hand_over(directory, uid):
    """What the unprivileged rehearsal needs: the synthetic secrets for Compose and the public CA certificate."""
    for name, source in (("secrets.env", host_checks.SECRETS), ("ca.pem", str(tls.TLS / "ca.pem"))):
        write_private(str(pathlib.Path(directory) / name), pathlib.Path(source).read_text(), 0o600, uid, uid)


def token_digest():
    """Of the session token now in the credential file, to compare with what the application signs with."""
    for line in pathlib.Path(host_checks.CREDENTIALS).read_text().splitlines():
        if line.startswith("aws_session_token = "):
            return hashlib.sha256(line.split(" = ", 1)[1].encode()).hexdigest()
    raise DeployError("no session token in the credential file")


def verify(manifest, registry, rotate):
    """{check: "PASS" or the reason}, for every check that does not need EC2."""
    state = {"current": manifest}
    results = {}
    real = host_checks.containers
    application = lambda: {name: c for name, c in real().items() if name not in STAND_INS}
    with mock.patch.object(host_checks, "containers", application):
        for name, check in host_checks.checks(rotate):
            if name in NEEDS_EC2:
                continue
            try:
                if name == "images-and-digests":
                    host_checks.images(application(), state, registry)
                else:
                    check(application(), state)
                results[name] = "PASS"
            except (DeployError, OSError, KeyError, ValueError, IndexError) as e:
                results[name] = str(e) if isinstance(e, DeployError) else type(e).__name__
            print("%s %s%s" % ("PASS" if results[name] == "PASS" else "FAIL", name,
                               "" if results[name] == "PASS" else ": " + results[name]), flush=True)
    return results


@contextlib.contextmanager
def serving(address, port):
    """A TLS server with the prepared certificate, where the proxy would be."""
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(tls.TLS / "fullchain.pem", tls.TLS / "privkey.pem")

    class Quiet(http.server.ThreadingHTTPServer):
        def handle_error(self, request, client_address):
            pass  # a client that refuses the certificate is what some of the checks do

    server = Quiet((address, port), http.server.BaseHTTPRequestHandler)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield
    finally:
        server.shutdown()
        server.server_close()


def selftest():
    with tempfile.TemporaryDirectory() as tmp:
        prepare()
        hand_over(tmp, 0)
        host_checks.modes()
        if host_checks.access() != "tunnel":
            raise DeployError("the host did not record tunnel access")
        if len(pathlib.Path(tmp, "secrets.env").read_text().splitlines()) != len(parameters()):
            raise DeployError("not every secret was rendered")
        with serving(host.LOOPBACK, 443):
            host_checks.certificate({}, {})  # files, ownership, the name, and what a client refuses
            listening, beyond = host_checks.listeners()
            if 443 not in listening or beyond:
                raise DeployError("listeners: %s, beyond loopback: %s" % (sorted(listening), beyond))
        with serving("0.0.0.0", 443):
            if host_checks.listeners()[1] != ["0.0.0.0:443"]:
                raise DeployError("a listener beyond loopback was not seen")
        before = token_digest()
        host_checks.need("systemctl", "start", host.UNITS[0])
        if token_digest() == before:
            raise DeployError("renewal did not replace the credential file")
        host_checks.modes()
        host_checks.need("systemctl", "is-active", host.UNITS[1])
        subprocess.run(["systemctl", "disable", "--now", host.UNITS[1]], check=True, capture_output=True)
    print("OK: host preparation, certificate files and credential renewal")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("prepare", "verify", "selftest"))
    p.add_argument("--out")
    p.add_argument("--uid", type=int)
    p.add_argument("--manifest")
    p.add_argument("--registry")
    p.add_argument("--rotate", action="store_true")
    a = p.parse_args()
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.geteuid() != 0:
        sys.exit("refusing to run outside a CI runner as root: it replaces `aws` and writes under /etc and /run")
    try:
        if a.action == "prepare":
            prepare()
            hand_over(a.out, a.uid)
            print("host prepared for tunnel access, with a stand-in AWS CLI")
        elif a.action == "verify":
            manifest = json.loads(pathlib.Path(a.manifest).read_text())
            results = verify(manifest, a.registry, a.rotate)
            write_private(a.out, json.dumps({"checks": results, "tokenDigest": token_digest()}), 0o644)
        else:
            selftest()
    except (DeployError, OSError, KeyError, ValueError) as e:
        sys.exit("FAILED: %s" % (e if isinstance(e, DeployError) else type(e).__name__))


if __name__ == "__main__":
    main()
