#!/usr/bin/env python3
"""Static checks on a rendered Compose config (JSON on stdin). Never prints env values.

usage: docker compose ... config --format json | check_compose.py <repo-root> [--base|--validate]
  --base      the shipped docker-compose.yml: every published port must be loopback-only
  --validate  base + validation override: nothing may be published at all
"""
import json, re, sys, pathlib

root = pathlib.Path(sys.argv[1]); mode = sys.argv[2] if len(sys.argv) > 2 else "--base"
cfg = json.load(sys.stdin); svcs = cfg["services"]; problems = []
apps = [s for s in svcs if s.endswith("-service")]
if len(apps) != 9: problems.append(f"expected 9 app services, found {len(apps)}")

PLACEHOLDER = re.compile(r"\$\{([A-Z0-9_]+)(:[^}]*)?\}")
for name in apps:
    env = svcs[name].get("environment", {})
    yml = (root / name / "src/main/resources/application.yml").read_text()
    # 1. every ${VAR} without a default must be provided; URL/KAFKA/REDIS/MYSQL vars must be provided even with a localhost default
    for var, default in PLACEHOLDER.findall(yml):
        needs = default == ""
        net = default.startswith(":http://localhost") or default.startswith(":localhost") or var in ("MYSQL_HOST", "REDIS_HOST")
        if (needs or net) and var not in env and not (var == "INTERNAL_AUTH_SIGNING_KEY"):
            problems.append(f"{name}: {var} has no compose value (default would be unusable in a container)")
    # 2. internal-auth: signing key iff the service has outbound internal clients; callers need keys
    m = re.search(r"callers:\n((?:\s+[a-z-]+: \$\{[A-Z_]+:\}\n?)+)", yml)
    if m:
        for caller_var in re.findall(r"\$\{([A-Z_]+):\}", m.group(1)):
            if not env.get(caller_var): problems.append(f"{name}: caller key {caller_var} missing/empty")
    if "INTERNAL_AUTH_SIGNING_KEY" in yml and "signing-key" in yml and "url:" in yml and not env.get("INTERNAL_AUTH_SIGNING_KEY"):
        problems.append(f"{name}: has outbound service URLs but no INTERNAL_AUTH_SIGNING_KEY")
    # 3. no env value may point at localhost, URLs must use service DNS names + container ports
    for k, v in env.items():
        v = str(v)
        if "localhost" in v or "127.0.0.1" in v: problems.append(f"{name}: {k} points at localhost")
        if k.endswith("_SERVICE_URL"):
            mm = re.fullmatch(r"http://([a-z-]+):(\d+)", v)
            if not mm or mm.group(1) not in svcs: problems.append(f"{name}: {k} is not a known service DNS name")
            else:
                tgt_port = str(svcs[mm.group(1)]["environment"].get("SERVER_PORT"))
                if tgt_port != mm.group(2): problems.append(f"{name}: {k} port {mm.group(2)} != target SERVER_PORT {tgt_port}")
        if k == "KAFKA_BOOTSTRAP_SERVERS" and v != "kafka:9092": problems.append(f"{name}: unexpected Kafka bootstrap")
    if "KAFKA_BOOTSTRAP_SERVERS" in yml and "KAFKA_BOOTSTRAP_SERVERS" not in env: pass  # reported above
    if env.get("MYSQL_HOST") != "mysql": problems.append(f"{name}: MYSQL_HOST != mysql")
    if "REDIS_HOST" in yml and env.get("REDIS_HOST") != "redis": problems.append(f"{name}: REDIS_HOST != redis")
    # empty strings override application defaults
    for k, v in env.items():
        if str(v) == "": problems.append(f"{name}: {k} is an empty string (would override the app default)")

# readiness wiring: healthchecks, long-form depends_on, no app->app dependencies
INFRA = {"mysql", "redis", "kafka", "kafka-init"}
for name in ("mysql", "redis", "kafka"):
    if "healthcheck" not in svcs[name]: problems.append(f"{name}: no healthcheck")
for name in apps:
    s_ = svcs[name]; dep = s_.get("depends_on", {}) or {}
    hc = s_.get("healthcheck")
    port = str(s_["environment"].get("SERVER_PORT"))
    if not hc or f"localhost:{port}/actuator/health/readiness" not in " ".join(hc.get("test", [])):
        problems.append(f"{name}: healthcheck must probe localhost:{port}/actuator/health/readiness")
    for d, cond in dep.items():
        if d not in INFRA: problems.append(f"{name}: depends on application service {d}")
        want = "service_completed_successfully" if d == "kafka-init" else "service_healthy"
        if cond.get("condition") != want: problems.append(f"{name}: {d} condition {cond.get('condition')} != {want}")
    if "mysql" not in dep: problems.append(f"{name}: does not wait for mysql")
    if "KAFKA_BOOTSTRAP_SERVERS" in s_["environment"] and "kafka-init" not in dep: problems.append(f"{name}: uses Kafka but does not wait for kafka-init")
    if "REDIS_HOST" in s_["environment"] and "redis" not in dep: problems.append(f"{name}: uses Redis but does not wait for redis")
if svcs["kafka-init"]["depends_on"]["kafka"]["condition"] != "service_healthy": problems.append("kafka-init must wait for a healthy broker")
if svcs["kafka"]["environment"].get("KAFKA_AUTO_CREATE_TOPICS_ENABLE") != "false": problems.append("kafka: topic auto-creation must be disabled")

# database identities: dedicated least-privilege accounts, no root, no shared or reused passwords (values never printed)
root_pw = svcs["mysql"]["environment"].get("MYSQL_ROOT_PASSWORD")
all_pw = []
for name in apps:
    env = svcs[name]["environment"]; short = name[:-len("-service")]
    if env.get("MYSQL_USER") != f"mp_{short}_app": problems.append(f"{name}: MYSQL_USER is not mp_{short}_app")
    if env.get("MYSQL_MIGRATION_USER") != f"mp_{short}_migrate": problems.append(f"{name}: MYSQL_MIGRATION_USER is not mp_{short}_migrate")
    if env.get("MYSQL_DATABASE") != f"marketplace_{short}": problems.append(f"{name}: MYSQL_DATABASE is not marketplace_{short}")
    for k in ("MYSQL_PASSWORD", "MYSQL_MIGRATION_PASSWORD"):
        v = env.get(k)
        if not v: problems.append(f"{name}: {k} missing")
        else: all_pw.append(v)
        if v and v == root_pw: problems.append(f"{name}: {k} equals the root password")
    if any(k in env for k in ("MYSQL_ROOT_PASSWORD", "MYSQL_ROOT_USER")): problems.append(f"{name}: root credential variable present")
    if root_pw and any(str(v) == root_pw for v in env.values()): problems.append(f"{name}: an environment value equals the root password")
    own = {f"MYSQL_{short.upper()}_APP_PASSWORD", f"MYSQL_{short.upper()}_MIGRATION_PASSWORD"}
    foreign = [k for k in env if re.fullmatch(r"MYSQL_[A-Z]+_(APP|MIGRATION)_PASSWORD", k)]
    if foreign: problems.append(f"{name}: carries per-account password variables {foreign} (should only get MYSQL_PASSWORD / MYSQL_MIGRATION_PASSWORD)")
if len(all_pw) != len(set(all_pw)): problems.append("database passwords are not all distinct")
mysql_pw_vars = [k for k in svcs["mysql"]["environment"] if re.fullmatch(r"MYSQL_[A-Z]+_(APP|MIGRATION)_PASSWORD", k)]
if len(mysql_pw_vars) != 18: problems.append(f"mysql service receives {len(mysql_pw_vars)} account passwords, expected 18")
if "MYSQL_DATABASE" in svcs["mysql"]["environment"] or "MYSQL_USER" in svcs["mysql"]["environment"]: problems.append("mysql: image-created database/user variables must not be used")
if not any("init-accounts.sh" in str(v.get("source")) for v in svcs["mysql"].get("volumes", [])): problems.append("mysql: init-accounts.sh not mounted")

# ports / names
for name, s in svcs.items():
    if "container_name" in s: problems.append(f"{name}: hardcoded container_name")
    for p in s.get("ports", []) or []:
        if mode == "--validate": problems.append(f"{name}: publishes a port in validation mode")
        elif p.get("host_ip") != "127.0.0.1": problems.append(f"{name}: port {p.get('published')} not bound to 127.0.0.1")
    if "network_mode" in s and s["network_mode"] == "host": problems.append(f"{name}: host networking")
pub = [p.get("published") for s in svcs.values() for p in (s.get("ports") or [])]
if len(pub) != len(set(pub)): problems.append("duplicate published host ports")

# Kafka listener sanity
kenv = svcs["kafka"]["environment"]
adv = kenv["KAFKA_ADVERTISED_LISTENERS"]
if "INTERNAL://kafka:9092" not in adv: problems.append("kafka: INTERNAL listener not advertised as kafka:9092")
if re.search(r"INTERNAL://localhost|CONTROLLER", adv): problems.append("kafka: internal/controller advertised wrongly")
if kenv.get("KAFKA_INTER_BROKER_LISTENER_NAME") != "INTERNAL": problems.append("kafka: inter-broker listener not INTERNAL")
if "kafka:9093" not in kenv["KAFKA_CONTROLLER_QUORUM_VOTERS"]: problems.append("kafka: quorum voter not kafka:9093")
if any("9093" in str(p.get("target")) for p in svcs["kafka"].get("ports", []) or []): problems.append("kafka: controller port published")

print(f"services={len(svcs)} apps={len(apps)} published_ports={len(pub)} mode={mode}")
if problems:
    print("PROBLEMS:"); [print(" -", x) for x in problems]; sys.exit(1)
print("OK: no problems")
