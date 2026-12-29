#!/usr/bin/env python3
"""The rendered AWS model: only catalog-service sees credentials, and no container can sidestep the IMDS block."""
import json, pathlib, re, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/validation"))
from check_prod_compose import synthetic_env
sys.path.insert(0, str(ROOT / "scripts/deploy"))
from parameters import parameters

MOUNT = "/run/marketplace/aws"
FILES = ("docker-compose.yml", "docker-compose.prod.yml", "docker-compose.aws.yml", "docker-compose.proxy.yml")
EDGE = {"%s-service" % s for s in "auth catalog cart order seller review notification".split()}


def problems_in(cfg):
    problems = []
    for name, s in cfg["services"].items():
        if s.get("network_mode") == "host" or s.get("privileged") or s.get("cap_add"):
            problems.append("%s: host network, privileged or added capability" % name)
        sources = [v.get("source", "") for v in s.get("volumes", [])]
        if any("docker.sock" in x for x in sources):
            problems.append("%s: mounts the Docker socket" % name)
        credentials = [v for v in s.get("volumes", []) if v.get("source", "").startswith("/run/marketplace")]
        environment = s.get("environment") or {}
        static = [k for k in environment if k in ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN")]
        if static:
            problems.append("%s: credentials in the environment" % name)
        if name != "catalog-service":
            if credentials or "AWS_SHARED_CREDENTIALS_FILE" in environment:
                problems.append("%s: has the catalog credentials" % name)
        elif [(v["source"], v.get("read_only")) for v in credentials] != [(MOUNT, True)]:
            problems.append("catalog-service: needs exactly the read-only credential directory")
    return problems


def proxy_problems(cfg):
    """Only the proxy is published; it is unprivileged, holds nothing secret and reaches only the public services."""
    services = cfg["services"]
    problems = ["%s: publishes a port" % name for name, s in services.items() if name != "proxy" and s.get("ports")]
    proxy = services.get("proxy")
    if not proxy:
        return problems + ["no proxy"]
    published = sorted((str(p.get("published")), p.get("target")) for p in proxy.get("ports", []))
    if published != [("443", 8443), ("80", 8080)]:
        problems.append("proxy: must publish exactly 443 and 80, not %s" % published)
    if any(p.get("host_ip") != "127.0.0.1" for p in proxy.get("ports", [])):
        problems.append("proxy: must listen on loopback unless a deployment asks otherwise")
    if not re.search(r"@sha256:[0-9a-f]{64}$", proxy.get("image", "")):
        problems.append("proxy: image not pinned by digest")
    if (proxy.get("user"), proxy.get("read_only"), proxy.get("cap_drop")) != ("101:101", True, ["ALL"]) or \
            "no-new-privileges:true" not in (proxy.get("security_opt") or []):
        problems.append("proxy: must be non-root, read-only, without capabilities or new privileges")
    if not all(v.get("read_only") for v in proxy.get("volumes", [])):
        problems.append("proxy: has a writable mount")
    if proxy.get("restart") != "unless-stopped" or not proxy.get("mem_limit") or \
            not ((proxy.get("logging") or {}).get("options") or {}).get("max-size"):
        problems.append("proxy: restart policy, memory limit or log bound missing")
    if set(proxy.get("networks") or {}) != {"edge"}:
        problems.append("proxy: must be on the edge network only")
    on_edge = {name for name, s in services.items() if "edge" in (s.get("networks") or {})}
    if on_edge != EDGE | {"proxy"}:
        problems.append("edge network has: %s" % ", ".join(sorted(on_edge)))
    return problems


def secrets_by_service(cfg, env):
    """Which secret variables' values each service's rendered definition contains, wherever they appear."""
    return {name: {variable for variable in parameters() if env[variable] in json.dumps(service)}
            for name, service in cfg["services"].items()}


def distribution_problems(held):
    """MySQL creates the accounts; a service gets its own two database passwords; nobody else's, never root."""
    database = {v for v in parameters() if v.startswith("MYSQL_")}
    problems = []
    for name, got in held.items():
        if name == "mysql":
            allowed = database
        elif name.endswith("-service"):
            short = name[:-len("-service")].upper()
            allowed = ({"MYSQL_%s_APP_PASSWORD" % short, "MYSQL_%s_MIGRATION_PASSWORD" % short}
                       | (set(parameters()) - database))
        else:
            allowed = set()
        if got - allowed:
            problems.append("%s: holds secrets it must not: %s" % (name, ", ".join(sorted(got - allowed))))
        if got == set(parameters()):
            problems.append("%s: holds every secret" % name)
    return problems


def main():
    values = synthetic_env()
    with tempfile.NamedTemporaryFile("w", suffix=".env") as env:
        env.write("".join("%s=%s\n" % kv for kv in values.items()))
        env.flush()
        command = ["docker", "compose", "-p", "awscheck", "--project-directory", str(ROOT), "--env-file", env.name]
        for f in FILES:
            command += ["-f", str(ROOT / f)]
        done = subprocess.run(command + ["config", "--format", "json"], capture_output=True, text=True,
                              env={"PATH": __import__("os").environ["PATH"]})
    if done.returncode != 0:
        sys.exit("compose config failed")
    cfg = json.loads(done.stdout)
    held = secrets_by_service(cfg, values)
    problems = problems_in(cfg) + distribution_problems(held) + proxy_problems(cfg)
    # an env_file would hand a container every variable in it, unseen by the check above
    problems += ["%s: uses env_file" % f for f in FILES if "env_file:" in (ROOT / f).read_text()]
    if "--show" in sys.argv:
        for name, got in sorted(held.items()):
            print("%-22s %2d %s" % (name, len(got), " ".join(sorted(v for v in got if not v.startswith("MYSQL_")))))
    if problems:
        sys.exit("\n".join(problems))
    print("OK: only the proxy is published (443, 80, loopback by default); only catalog-service mounts the credential directory; no host network, privilege or Docker socket; "
          "no service holds another's database password or every secret")


if __name__ == "__main__":
    main()
