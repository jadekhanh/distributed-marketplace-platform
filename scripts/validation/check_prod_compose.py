#!/usr/bin/env python3
"""Renders the production Compose model with synthetic values and checks it. Starts nothing, never reads .env.

usage: check_prod_compose.py
"""
import json, os, pathlib, re, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
APPS = "order inventory payment auth catalog cart seller notification review".split()
DIGEST = "@sha256:" + "0" * 64


def synthetic_env():
    env = {"MYSQL_ROOT_PASSWORD": "synthetic-root-password-000000", "JWT_SECRET": "synthetic-jwt-" + "j" * 40,
           "AWS_REGION": "us-east-1", "AWS_S3_BUCKET": "synthetic-bucket",
           "MYSQL_IMAGE": "mysql" + DIGEST, "REDIS_IMAGE": "redis" + DIGEST, "KAFKA_IMAGE": "apache/kafka" + DIGEST}
    for i, name in enumerate(APPS):
        up = name.upper()
        env["MYSQL_%s_APP_PASSWORD" % up] = "synthetic-app-password-%06d" % i
        env["MYSQL_%s_MIGRATION_PASSWORD" % up] = "synthetic-mig-password-%06d" % i
        env["%s_SERVICE_IMAGE" % up] = "registry.invalid/%s-service%s" % (name, DIGEST)
    for name in ("ORDER", "CART", "CATALOG", "SELLER", "REVIEW"):
        env["INTERNAL_AUTH_KEY_%s_SERVICE" % name] = "synthetic-key-%s-%s" % (name.lower(), "k" * 32)
    return env


def render(env):
    with tempfile.NamedTemporaryFile("w", suffix=".env") as f:
        f.write("".join("%s=%s\n" % kv for kv in env.items()))
        f.flush()
        clean = {k: os.environ[k] for k in ("PATH", "HOME", "DOCKER_CONFIG") if k in os.environ}
        return subprocess.run(
            ["docker", "compose", "-p", "prodcheck", "--project-directory", str(ROOT), "--env-file", f.name,
             "-f", str(ROOT / "docker-compose.yml"), "-f", str(ROOT / "docker-compose.prod.yml"),
             "config", "--format", "json"], env=clean, capture_output=True, text=True)


def problems_in(cfg):
    out = []
    services = cfg["services"]
    if len(services) != 13:
        out.append("expected 13 services, found %d" % len(services))
    for name, s in services.items():
        if s.get("ports"):
            out.append("%s: publishes a port" % name)
        if "build" in s:
            out.append("%s: has a build step" % name)
        if not re.search(r"@sha256:[0-9a-f]{64}$", s.get("image", "")):
            out.append("%s: image not pinned by digest" % name)
        if s.get("logging", {}).get("options", {}).get("max-size") is None:
            out.append("%s: unbounded logs" % name)
        if not s.get("mem_limit"):
            out.append("%s: no memory limit" % name)
        if s.get("profiles") or s.get("network_mode") or s.get("privileged"):
            out.append("%s: profile, host network or privileged mode" % name)
        if name != "kafka-init":
            if "healthcheck" not in s:
                out.append("%s: no healthcheck" % name)
            if s.get("restart") != "unless-stopped":
                out.append("%s: restart policy %s" % (name, s.get("restart")))
        for v in s.get("volumes", []):
            if v.get("type") == "bind" and not (v.get("read_only") and "/scripts/" in v.get("source", "")):
                out.append("%s: bind mount other than a read-only init script: %s" % (name, v.get("target")))
    for name, target, volume in (("mysql", "/var/lib/mysql", "mysql_data"),
                                 ("kafka", "/var/lib/kafka/data", "kafka_data")):
        mounts = {v.get("target"): v.get("source") for v in services[name].get("volumes", [])}
        if mounts.get(target) != volume:
            out.append("%s: %s is not on the named volume %s" % (name, target, volume))
    kafka = services["kafka"]["environment"]
    if kafka.get("KAFKA_LOG_DIRS") != "/var/lib/kafka/data":
        out.append("kafka: log dirs are not on the volume")
    if "localhost" in kafka.get("KAFKA_ADVERTISED_LISTENERS", "") or "HOST" in kafka.get("KAFKA_LISTENERS", ""):
        out.append("kafka: host listener still configured")
    return out


def main():
    env = synthetic_env()
    result = render(env)
    if result.returncode:
        names = sorted(set(re.findall(r"[A-Z][A-Z0-9_]{3,}", result.stderr)))
        sys.exit("compose config failed; variables named in the error: %s" % ", ".join(names))
    found = problems_in(json.loads(result.stdout))
    # every required variable: without it the render must stop, not fall back to a default or a local build
    for name in sorted(env):
        if render({k: v for k, v in env.items() if k != name}).returncode == 0:
            found.append("renders without " + name)
    # the digest rule must reject a tag
    tagged = render(dict(env, ORDER_SERVICE_IMAGE="registry.invalid/order-service:latest"))
    if not any("not pinned by digest" in p for p in problems_in(json.loads(tagged.stdout))):
        found.append("a tag reference was not rejected")
    if found:
        sys.exit("PROBLEMS:\n - " + "\n - ".join(found))
    print("OK: 13 services, no published ports, no builds, all images by digest, bounded logs, persistent volumes")


if __name__ == "__main__":
    main()
