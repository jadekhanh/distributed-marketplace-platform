#!/usr/bin/env python3
"""
On the running instance, as root, sent there by live_checks.py over Run Command. Checks what only the host can see.

  host_checks.py             identity, images, metadata block, credentials, users, ports, networks, health,
                             certificate and logs
  host_checks.py --rotate    also renew the image credentials and confirm the application is not restarted

The GitHub rehearsal runs all of them but `identity` and `metadata`, which need EC2 (scripts/rehearsal/host_stage.py).

One line per check, `PASS name` or `FAIL name: why`. No credential, token, secret or environment value is printed.
"""
import argparse, hashlib, json, os, pathlib, ssl, stat, subprocess, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import host, render_env, stack as stacks, tls
from common import DeployError
from parameters import REGION

IMDS = "http://169.254.169.254/latest/api/token"
TOKEN_REQUEST = ["curl", "-s", "-m", "3", "-o", "/dev/null", "-X", "PUT",
                 "-H", "X-aws-ec2-metadata-token-ttl-seconds: 60", IMDS]
NOT_REACHED = (7, 28)  # curl: could not connect, timed out. Anything else, success included, is not "blocked".
CREDENTIALS = "/run/marketplace/aws/credentials"
MOUNT = "/run/marketplace/aws"
CREDENTIAL_VARIABLES = ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "AWS_SHARED_CREDENTIALS_FILE",
                        "AWS_CONTAINER_CREDENTIALS_FULL_URI", "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI",
                        "AWS_WEB_IDENTITY_TOKEN_FILE")
EXPECTED = stacks.LONG_RUNNING
SECRETS = "/run/marketplace/env/secrets.env"
APP_UID, PROXY_UID = 10001, 101
APP_PORTS = (80, 443, 3306, 6379, 8080, 8081, 8082, 8083, 8084, 8085, 8086, 8087, 8088, 9092, 9093)


def run(*command, env=None):
    """(exit status, standard output). Never raises for a failing command."""
    try:
        done = subprocess.run(command, capture_output=True, text=True, timeout=60,
                              env=None if env is None else dict(os.environ, **env))
    except (subprocess.TimeoutExpired, OSError):
        return 124, ""
    return done.returncode, done.stdout


def need(*command, env=None):
    status, out = run(*command, env=env)
    if status != 0:
        raise DeployError("%s failed" % " ".join(command[:2]))
    return out


def containers():
    """service -> inspect answer, for every container on the host."""
    ids = need("docker", "ps", "-q", "--filter", "label=com.docker.compose.project=" + stacks.PROJECT).split()
    found = json.loads(need("docker", "inspect", *ids)) if ids else []
    return {c["Config"]["Labels"].get("com.docker.compose.service", c["Name"].lstrip("/")): c for c in found}


def caller(env=None):
    arn = json.loads(need("aws", "sts", "get-caller-identity", "--region", REGION, "--output", "json", env=env))["Arn"]
    return arn.split(":", 5)[5]  # without the account


def identity(found, state):
    if run(*TOKEN_REQUEST)[0] != 0:
        raise DeployError("the host itself cannot reach instance metadata")
    if not caller().startswith("assumed-role/marketplace-instance/i-"):
        raise DeployError("the host is not running as marketplace-instance")
    if not caller({"AWS_SHARED_CREDENTIALS_FILE": CREDENTIALS, "AWS_EC2_METADATA_DISABLED": "true"}).startswith(
            "assumed-role/marketplace-catalog-images/"):
        raise DeployError("the credential file is not for marketplace-catalog-images")


def images(found, state, registry=None):
    """`registry` is where application images must have come from; on the instance, ECR."""
    release = state["current"]
    missing = [s for s in EXPECTED if s not in found]
    if missing:
        raise DeployError("not running: " + ", ".join(missing))
    wanted = {s["name"]: s["digest"] for s in release["services"]}
    wanted.update({name: ref.rsplit("@", 1)[1] for name, ref in
                   (("mysql", release["infrastructureImages"]["MYSQL_IMAGE"]),
                    ("redis", release["infrastructureImages"]["REDIS_IMAGE"]),
                    ("kafka", release["infrastructureImages"]["KAFKA_IMAGE"]))})
    proxy = (host.ROOT / "docker-compose.proxy.yml").read_text().split("image: ", 1)[1].split()[0]
    wanted["proxy"] = proxy.rsplit("@", 1)[1]
    for name, digest in sorted(wanted.items()):
        reference = found[name]["Config"]["Image"]
        pulled = need("docker", "image", "inspect", "--format", "{{json .RepoDigests}}", found[name]["Image"])
        if not reference.endswith("@" + digest) or not any(d.endswith("@" + digest) for d in json.loads(pulled)):
            raise DeployError("%s is not the pinned image" % name)
        from_expected = reference.startswith(registry + "/") if registry else \
            ".dkr.ecr.%s.amazonaws.com/" % REGION in reference
        if name.endswith("-service") and not from_expected:
            raise DeployError("%s was not pulled from %s" % (name, registry or "ECR"))


def metadata_block(found, state):
    need("iptables", "-C", "DOCKER-USER", "-d", "169.254.169.254/32", "-j", "DROP")
    for name, c in sorted(found.items()):
        if c["HostConfig"].get("NetworkMode") == "host":
            raise DeployError("%s uses the host network" % name)
        enter = ["nsenter", "-t", str(c["State"]["Pid"]), "-n"]
        need(*enter, "true")  # otherwise a failure to enter would pass for a block
        status = run(*enter, *TOKEN_REQUEST)[0]
        if status not in NOT_REACHED:
            raise DeployError("%s: metadata answered or the probe broke (curl %d)" % (name, status))


def isolation(found, state):
    if "catalog-service" not in found:
        raise DeployError("catalog-service is not running")
    for name, c in sorted(found.items()):
        mounts = [m for m in c.get("Mounts") or [] if m.get("Source", "").startswith("/run/marketplace")]
        variables = {e.split("=", 1)[0] for e in c["Config"].get("Env") or []}
        risky = [m for m in c.get("Mounts") or []
                 if m.get("Source", "").endswith("docker.sock") or m.get("Source", "") in ("/", "/root", "/run")]
        if c["HostConfig"].get("Privileged") or c["HostConfig"].get("PidMode") == "host" or risky:
            raise DeployError("%s could read the host's files" % name)
        if name == "catalog-service":
            if [(m["Source"], m.get("RW")) for m in mounts] != [(MOUNT, False)]:
                raise DeployError("catalog-service: needs exactly the read-only credential directory")
        elif mounts or variables.intersection(CREDENTIAL_VARIABLES):
            raise DeployError("%s has AWS credentials" % name)


def modes():
    file, directory = os.stat(CREDENTIALS), os.stat(MOUNT)
    if (stat.S_IMODE(file.st_mode), file.st_uid) != (0o400, 10001):
        raise DeployError("the credential file is not mode 400 for the container user")
    if (stat.S_IMODE(directory.st_mode), directory.st_uid, directory.st_gid) != (0o750, 0, 10001):
        raise DeployError("the credential directory is not root:10001 mode 750")


def rotation(found, state):
    def look():
        c = containers()["catalog-service"]
        return (hashlib.sha256(pathlib.Path(CREDENTIALS).read_bytes()).digest(),
                (c["Id"], c["State"]["StartedAt"], c.get("RestartCount")))

    before = look()
    need("systemctl", "start", host.UNITS[0])
    after = look()
    if after[0] == before[0]:
        raise DeployError("the credential file did not change")
    if after[1] != before[1]:
        raise DeployError("catalog-service was restarted")
    need("systemctl", "is-active", host.UNITS[1])
    modes()


def access():
    """The mode host.py wrote on this deployment."""
    return (host.CONFIG / "access").read_text().strip()


def confinement(found, state):
    """No application or proxy process is root; the other containers' main process is not either."""
    for name, c in sorted(found.items()):
        rows = [r.split() for r in need("docker", "top", c["Id"], "-eo", "pid,uid").splitlines()[1:] if r.strip()]
        users = {int(pid): int(uid) for pid, uid in rows}
        if not users:
            raise DeployError("%s: no process listed" % name)
        if name.endswith("-service") or name == "proxy":
            wanted = PROXY_UID if name == "proxy" else APP_UID
            if set(users.values()) != {wanted}:
                raise DeployError("%s runs as uid %s, not %d" % (name, sorted(set(users.values())), wanted))
        elif users.get(c["State"]["Pid"], 0) == 0:
            raise DeployError("%s: its main process is root" % name)


def listeners():
    """(application ports something listens on, the address:port pairs among them that are not loopback)."""
    listening = set()
    for line in need("ss", "-Hltn").splitlines():
        address, port = line.split()[3].rsplit(":", 1)
        if int(port) in APP_PORTS:
            listening.add((address.split("%")[0].strip("[]"), int(port)))
    return {p for _, p in listening}, sorted(
        "%s:%d" % pair for pair in listening if not (pair[0].startswith("127.") or pair[0] == "::1"))


def exposure(found, state):
    """Only the proxy publishes, and in tunnel mode only on loopback; no application port listens anywhere else."""
    private = access() != "public"
    for name, c in sorted(found.items()):
        bindings = c["HostConfig"].get("PortBindings") or {}
        if name != "proxy":
            if bindings:
                raise DeployError("%s publishes a port" % name)
            continue
        published = sorted((port, b.get("HostPort")) for port, many in bindings.items() for b in many)
        if published != [("8080/tcp", "80"), ("8443/tcp", "443")]:
            raise DeployError("proxy publishes %s" % published)
        if private and any(b.get("HostIp") != "127.0.0.1" for many in bindings.values() for b in many):
            raise DeployError("proxy is published beyond loopback")
    found_listening, beyond = listeners()
    if 443 not in found_listening:
        raise DeployError("nothing listens on 443")
    if private and beyond:
        raise DeployError("listening beyond loopback: " + ", ".join(beyond))


def networks(found, state):
    edge = {name for name, c in found.items()
            if any(n.endswith("_edge") for n in c["NetworkSettings"]["Networks"])}
    wanted = {s + "-service" for s in stacks.PUBLIC} | {"proxy"}
    if edge != wanted:
        raise DeployError("on the proxy's network: " + ", ".join(sorted(edge)))
    if len(found["proxy"]["NetworkSettings"]["Networks"]) != 1:
        raise DeployError("the proxy is on more than its own network")


def health(found, state):
    for name in EXPECTED:
        c = found.get(name)
        if not c:
            raise DeployError(name + " is not running")
        current = c["State"]
        if (current.get("Health") or {}).get("Status") != "healthy" or c.get("RestartCount") or \
                current.get("OOMKilled"):
            raise DeployError("%s: health %s, restarts %s, out of memory %s" % (
                name, (current.get("Health") or {}).get("Status"), c.get("RestartCount"), current.get("OOMKilled")))


def certificate(found, state):
    """The files the proxy serves, and in tunnel mode what a client at https://127.0.0.1 will and will not accept."""
    if access() == "public":
        return
    directory = os.stat(tls.TLS)
    key = os.stat(tls.TLS / "privkey.pem")
    if (stat.S_IMODE(directory.st_mode), directory.st_uid, directory.st_gid) != (0o750, 0, tls.PROXY_GID):
        raise DeployError("the certificate directory is not root:101 mode 750")
    if (stat.S_IMODE(key.st_mode), key.st_uid, key.st_gid) != (0o640, 0, tls.PROXY_GID):
        raise DeployError("the server key is not root:101 mode 640")
    if sorted(p.name for p in tls.TLS.iterdir()) != ["ca.pem", "fullchain.pem", "privkey.pem"]:
        raise DeployError("unexpected files beside the certificate (the CA's key must not exist)")
    if tls.LETSENCRYPT.exists() or "certbot" in need("docker", "image", "ls", "--format", "{{.Repository}}"):
        raise DeployError("Certbot has been used on a tunnel host")
    names = need("openssl", "x509", "-in", str(tls.TLS / "fullchain.pem"), "-noout", "-ext", "subjectAltName")
    if [n.strip() for n in names.splitlines()[1:]] != ["IP Address:127.0.0.1"]:
        raise DeployError("the certificate's names are not exactly 127.0.0.1")
    tls.verify("127.0.0.1", str(tls.TLS / "ca.pem"), attempts=1)
    for what, address, cafile in (("without the private CA", "127.0.0.1", None),
                                  ("for another name", "localhost", str(tls.TLS / "ca.pem"))):
        try:
            tls.verify(address, cafile, attempts=1)
        except DeployError:
            continue
        raise DeployError("the certificate was accepted " + what)


def logs(found, state):
    """No secret, credential, token or signed URL in any container's log. Names only are reported."""
    hidden = [line.split("=", 1)[1] for line in pathlib.Path(SECRETS).read_text().splitlines() if "=" in line]
    hidden += [line.split("=", 1)[1].strip() for line in pathlib.Path(CREDENTIALS).read_text().splitlines()
               if line.startswith(("aws_secret_access_key", "aws_session_token"))]
    markers = ("X-Amz-Signature=", "X-Amz-Security-Token=", "Bearer eyJ", "-----BEGIN ")
    if len(hidden) < len(render_env.parameters()):
        raise DeployError("could not read the secrets to look for")
    for name, c in sorted(found.items()):
        text = need("sh", "-c", 'docker logs "$0" 2>&1', c["Id"])
        if any(value in text for value in hidden) or any(marker in text for marker in markers):
            raise DeployError("%s: its log holds a secret, a token or a signed URL" % name)


def checks(rotate):
    named = [("instance-identity-and-roles", identity), ("images-and-digests", images),
             ("metadata-blocked-from-every-container", metadata_block), ("credentials-only-in-catalog", isolation),
             ("credential-file-permissions", lambda found, state: modes()), ("non-root-processes", confinement),
             ("published-ports-and-listeners", exposure), ("network-membership", networks),
             ("health-and-restarts", health), ("certificate-and-verification", certificate), ("logs-hold-no-secret", logs)]
    return named + ([("rotation-without-restart", rotation)] if rotate else [])


def main(argv=None, say=print):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--rotate", action="store_true")
    a = p.parse_args(argv)
    failed = 0
    found, state = None, None
    for name, check in checks(a.rotate):
        try:
            if found is None:
                found, state = containers(), host.load_state()
            check(found, state)
            say("PASS " + name)
        except (DeployError, OSError, KeyError, ValueError, IndexError) as e:
            failed += 1
            say("FAIL %s: %s" % (name, e if isinstance(e, DeployError) else type(e).__name__))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
