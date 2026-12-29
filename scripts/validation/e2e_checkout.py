#!/usr/bin/env python3
"""
End-to-end marketplace smoke test through the REAL public GraphQL APIs.

Everything runs in an isolated, uniquely named Compose project created by validate-network.sh
(synthetic secrets, no published ports, fresh MySQL/Kafka/Redis). Nothing outside that project is
touched and the real .env is never read. API calls are made with curl INSIDE the target service's own
container (credentials go through stdin, never argv); database and Kafka evidence is read from the
project's own MySQL/Kafka containers. Tokens, passwords and raw responses are never printed.

  e2e_checkout.py [--mode staged|all] [--keep] [--timeout SECONDS]

  staged  (default) small Docker VM: services are started in groups (setup -> checkout -> notifications
          -> seller dashboard -> review). Data, broker and Redis persist across stages.
  all     enough memory (>= ~6 GiB for containers): start all nine services once and run every step.

Exit code 0 only if every MANDATORY step passed. Steps are reported as PASS, FAIL or SKIPPED
(not executed because an earlier mandatory step failed). Resources are removed in a finally block.
"""
import argparse, json, os, re, secrets, signal, subprocess, sys, time, uuid
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diagnostics

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
HARNESS = os.path.join(REPO, "scripts", "validation", "validate-network.sh")
PORTS = {"order": 8080, "inventory": 8081, "payment": 8082, "auth": 8083, "catalog": 8084,
         "cart": 8085, "seller": 8086, "notification": 8087, "review": 8088}
INFRA = ["mysql", "redis", "kafka", "kafka-init"]

# ---------------------------------------------------------------------------------------------
class StepFail(Exception):
    pass

class Ctx:
    pass

C = Ctx()
C.results, C.evidence, C.mem, C.failed_mandatory = [], {}, [], False
C.running = set()
C.durations, C.observations = {}, []
# set by scripts/rehearsal: use an already running stack, and reach the public APIs through its HTTPS proxy
C.attached, C.proxy = False, None
C.evidence_saved, C.started = False, time.time()


def say(msg):
    print(msg, flush=True)


def sh(args, env=None, input=None, timeout=120, check=True):
    p = subprocess.run(args, input=input, capture_output=True, text=True, timeout=timeout, env=env)
    if check and p.returncode != 0:
        raise StepFail("command failed (%s): %s" % (os.path.basename(args[0]), (p.stderr or p.stdout)[-300:].replace("\n", " ")))
    return p


def harness(*args, timeout=300, check=True):
    if C.attached:  # someone else starts and removes the stack
        return None
    env = dict(os.environ, VALIDATION_DIR=C.vdir)
    return sh([HARNESS, *args], env=env, timeout=timeout, check=check)


def apply_image_overrides(env_file):
    """E2E_IMAGE_OVERRIDES=VAL_IMG_CART=repo:tag,... selects the images under test."""
    extra = [l.strip() for l in os.environ.get("E2E_IMAGE_OVERRIDES", "").split(",") if l.strip()]
    if extra:
        with open(env_file, "a") as f:
            f.write("\n".join(extra) + "\n")
    return extra


def cname(svc):
    return "%s-%s-1" % (C.project, svc if svc in INFRA else svc + "-service")


def wait_until(fn, timeout, interval=2.0, what="condition"):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        try:
            last = fn()
            if last:
                return last
        except StepFail:
            pass
        time.sleep(interval)
    raise StepFail("timed out after %ds waiting for %s" % (timeout, what))


# ---------------------------------------------------------------------------------------------
def mem_snapshot(label):
    p = sh(["docker", "stats", "--no-stream", "--format", "{{.Name}}|{{.MemUsage}}"], timeout=60, check=False)
    total, rows = 0.0, {}
    for line in p.stdout.splitlines():
        name, _, use = line.partition("|")
        if not name.startswith(C.project):
            continue
        m = re.match(r"([\d.]+)(KiB|MiB|GiB)", use)
        if m:
            v = float(m.group(1)) * {"KiB": 1 / 1024, "MiB": 1, "GiB": 1024}[m.group(2)]
            rows[name[len(C.project) + 1:]] = round(v)
            total += v
    C.mem.append((label, round(total), rows))
    say("  [memory] %-34s containers total %5d MiB (%d containers)" % (label, total, len(rows)))
    return total


def vm_total_mib():
    p = sh(["docker", "info", "--format", "{{.MemTotal}}"], check=False)
    return int(p.stdout.strip() or 0) // 1048576


def ensure(up=(), down=(), label=""):
    for s in down:
        if s in C.running:
            diagnostics.keep_logs(cname(s), os.path.join(C.vdir, "synthetic.env"), os.path.join(C.vdir, "removed"))
            harness("compose", "rm", "-fsv", s + "-service", check=False)
            C.running.discard(s)
    new = [s for s in up if s not in C.running]
    if new:
        for s in new:  # one JVM at a time: start-up uses ~3 cores for ~10 s, so sequential starts avoid CPU/memory spikes
            # headroom guard: never start another JVM if less than ~700 MiB of the Docker VM remains
            used = mem_snapshot("before starting " + s)
            if vm_total_mib() and vm_total_mib() - used < 700:
                raise StepFail("not enough Docker VM memory to start %s (%d of %d MiB used); use --mode staged or a larger VM"
                               % (s, used, vm_total_mib()))
            harness("up-nodeps", s + "-service", timeout=240)
            try:
                wait_until(lambda s=s: sh(["docker", "inspect", "-f", "{{.State.Health.Status}}", cname(s)], check=False).stdout.strip() == "healthy",
                           300, 2, s + " healthy")
            except StepFail:
                tail = sh(["docker", "logs", "--tail", "15", cname(s)], check=False)
                say("  last log lines of %s (sanitised):" % s)
                for l in (tail.stdout + tail.stderr).splitlines()[-8:]:
                    say("    " + diagnostics.redact(l)[:200])
                raise
            C.running.add(s)
        time.sleep(5)
    mem_snapshot(label or "stage ready")


# ---------------------------------------------------------------------------------------------
def esc(s):
    return s.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")


def post(svc, body, token):
    """(HTTP status as text, response body, transport exit status)"""
    if C.proxy:
        status, data = C.proxy("/%s/graphql" % svc, body, {"Authorization": "Bearer %s" % token} if token else {})
        return str(status), data.decode("utf-8", "replace"), 0
    cfg = ['url = "http://localhost:%d/graphql"' % PORTS[svc], 'request = "POST"',
           'header = "Content-Type: application/json"']
    if token:
        cfg.append('header = "Authorization: Bearer %s"' % token)
    cfg.append('data-binary = "%s"' % esc(body))
    p = sh(["docker", "exec", "-i", cname(svc), "curl", "-s", "-m", "120", "-w", "\n%{http_code}", "-K", "-"],
           input="\n".join(cfg) + "\n", timeout=150, check=False)
    raw, _, code = p.stdout.rpartition("\n")
    return code, raw, p.returncode


def gql(svc, query, variables=None, token=None, expect_errors=False):
    """POST a GraphQL document from inside the service's container; credentials only via stdin."""
    body = json.dumps({"query": query, "variables": variables or {}})
    started = time.time()
    code, raw, exit_status = post(svc, body, token)
    try:
        doc = json.loads(raw)
    except ValueError:
        if code.strip() in ("", "000"):  # no response: where is each JVM stuck? (goes to the saved logs)
            for s in sorted(C.running):
                sh(["docker", "kill", "-s", "QUIT", cname(s)], check=False)
        raise StepFail("%s: HTTP %s, non-JSON response (curl exit %s after %.1fs)"
                       % (svc, code, exit_status, time.time() - started))
    errs = doc.get("errors")
    if errs and not expect_errors:
        raise StepFail("%s: HTTP %s GraphQL errors: %s" % (svc, code, "; ".join(
            "%s" % (e.get("extensions", {}).get("classification") or e.get("message", "?"))[:80] for e in errs)))
    if not expect_errors and code != "200":
        raise StepFail("%s: HTTP %s" % (svc, code))
    return code, doc


def sql(db, query):
    cmd = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B -e "$Q" %s' % db
    p = sh(["docker", "exec", "-e", "Q=" + query, cname("mysql"), "sh", "-c", cmd], check=False, timeout=60)
    if p.returncode != 0:
        raise StepFail("sql failed on %s" % db)
    return [l.split("\t") for l in p.stdout.splitlines() if l.strip()]


def kafka_cli(script, *args):
    return sh(["docker", "exec", "-e", "KAFKA_HEAP_OPTS=-Xmx64m -Xms16m", cname("kafka"), "/opt/kafka/bin/" + script,
               "--bootstrap-server", "kafka:9092", *args], timeout=90, check=False)


def read_topic(topic, wait_ms=15000, properties=()):
    """Every record on the topic now, read partition by partition up to its end offset: no consumer group is joined,
    no offset is committed and nothing waits out an idle period. Reading fewer records than the log holds is a
    failure, so an empty answer means an empty topic. `wait_ms` only bounds a stalled read. One line per record."""
    started = time.time()
    p = kafka_cli("kafka-get-offsets.sh", "--topic", topic, "--time", "latest")
    ends = {int(m.group(1)): int(m.group(2))
            for m in re.finditer(r"^%s:(\d+):(\d+)\s*$" % re.escape(topic), p.stdout, re.M)}
    check(p.returncode == 0 and ends, "could not read the end offsets of " + topic)
    listed = time.time()
    out = []
    for partition, end in sorted(ends.items()):
        if not end:
            continue
        p = kafka_cli("kafka-console-consumer.sh", "--topic", topic, "--partition", str(partition), "--offset",
                      "earliest", "--max-messages", str(end), "--timeout-ms", str(wait_ms),
                      "--property", "print.key=true", "--property", "print.partition=true",
                      "--property", "print.offset=true", "--property", "print.timestamp=true",
                      "--property", "key.separator=|",
                      *[a for extra in properties for a in ("--property", extra)])
        lines = [l for l in p.stdout.splitlines() if l.startswith("CreateTime:")]
        check(len(lines) == end, "%s partition %d: read %d of %d records" % (topic, partition, len(lines), end))
        out.extend(lines)
    now = time.time()
    C.observations.append({"topic": topic, "records": len(out), "offsetsSeconds": round(listed - started, 2),
                           "readSeconds": round(now - listed, 2)})
    say("      [observer %s] %s: %d records; end offsets %.1fs, read %.1fs"
        % (time.strftime("%H:%M:%S", time.gmtime(now)), topic, len(out), listed - started, now - listed))
    return out


def json_object(text):
    try:
        value = json.loads(text)
    except ValueError:
        return {}
    return value if isinstance(value, dict) else {}


def observe(topic, wait_ms=15000):
    """(where and key, payload) of every record; an unreadable payload still counts as a record."""
    out = []
    for line in read_topic(topic, wait_ms):
        m = re.search(r"(\{.*\})\s*$", line)
        out.append((line[:m.start()].strip() if m else line, json_object(m.group(1)) if m else {}))
    return out


def parse_record(line):
    """One console line with time, partition, offset, headers, key and value. The value is the last field, so a
    separator inside it stays part of it."""
    created, partition, offset, headers, key, raw = line.split("|", 5)
    return {"created": int(created.split(":", 1)[1]), "partition": int(partition.split(":", 1)[1]),
            "offset": int(offset.split(":", 1)[1]), "key": key, "raw": raw, "value": json_object(raw),
            "headers": dict(h.split(":", 1) for h in headers.split(",") if ":" in h)}


def records(topic, wait_ms=15000):
    """Every record with its headers. Not for the dead-letter topic, whose headers span several lines."""
    return [parse_record(l) for l in read_topic(topic, wait_ms, ("print.headers=true",))]


def parse_group_offsets(text):
    """{(group, topic, partition): (committed offset or None, log end offset)} from kafka-consumer-groups."""
    out = {}
    for f in (l.split() for l in text.splitlines()):
        if len(f) >= 6 and f[2].isdigit() and (f[4].isdigit() or f[4] == "-"):
            out[(f[0], f[1], int(f[2]))] = (int(f[3]) if f[3].isdigit() else None,
                                            int(f[4]) if f[4].isdigit() else 0)
    return out


def group_offsets():
    p = kafka_cli("kafka-consumer-groups.sh", "--describe", "--all-groups")
    out = parse_group_offsets(p.stdout)
    check(p.returncode == 0 and out, "could not read the consumer group offsets")
    return out


def unpublished():
    """Outbox rows the relay has not published yet, over the three services that have an outbox."""
    return sum(int(sql(db, "SELECT COUNT(*) FROM outbox_events WHERE status<>'PUBLISHED'")[0][0])
               for db in ("marketplace_order", "marketplace_inventory", "marketplace_payment"))


# ---------------------------------------------------------------------------------------------
def step(name, fn, mandatory=True, needs=()):
    blocked = [n for n in needs if dict((r[0], r[1]) for r in C.results).get(n) != "PASS"]
    if blocked or (C.failed_mandatory and mandatory and not needs and False):
        C.results.append((name, "SKIPPED", "not executed: prerequisite step(s) did not pass: " + ", ".join(blocked), mandatory))
        say("  SKIPPED  %s" % name)
        return
    t0 = time.time()
    try:
        detail = fn() or ""
        C.durations[name] = round(time.time() - t0, 1)
        C.results.append((name, "PASS", detail, mandatory))
        say("  PASS     %-58s %s (%.1fs)" % (name, detail, time.time() - t0))
        if time.time() - t0 > 30:
            say("      [slow step] %s" % diagnostics.host_line())
    except StepFail as e:
        C.results.append((name, "FAIL", str(e), mandatory))
        say("  FAIL     %-58s %s" % (name, e))
        diagnose()
        if mandatory:
            C.failed_mandatory = True
    except Exception as e:  # unexpected harness error counts as a failure of that step
        C.results.append((name, "FAIL", "%s: %s" % (type(e).__name__, e), mandatory))
        say("  FAIL     %-58s %s: %s" % (name, type(e).__name__, e))
        if mandatory:
            C.failed_mandatory = True


def host_and_cluster_state():
    """Why was it slow? Host load and swap, container usage and health, consumer lag, order state."""
    say("      [host] load=%.1f/%.1f/%.1f %s" % (*os.getloadavg(),
        sh(["sysctl", "-n", "vm.swapusage"], check=False).stdout.strip()))
    for line in sh(["docker", "stats", "--no-stream", "--format", "{{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}}"],
                   timeout=60, check=False).stdout.splitlines():
        if line.startswith(C.project):
            say("      [stats] %s" % line[len(C.project) + 1:])
    for s in ["mysql", "redis", "kafka"]:
        say("      [infra] %s %s" % (s, sh(["docker", "inspect", "-f",
            "{{.State.Status}} exit={{.State.ExitCode}} oomKilled={{.State.OOMKilled}} restarts={{.RestartCount}}",
            cname(s)], check=False).stdout.strip() or "container not found"))
    for s in sorted(C.running):
        state = sh(["docker", "inspect", "-f", "{{.State.Status}} {{.State.Health.Status}} restarts={{.RestartCount}}",
                    cname(s)], check=False).stdout.strip()
        say("      [readiness] %s %s" % (s, state))
    lag = sh(["docker", "exec", cname("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server",
              "localhost:9092", "--describe", "--all-groups"], timeout=90, check=False).stdout
    for line in lag.splitlines():
        f = line.split()
        if len(f) > 5 and f[5].isdigit() and int(f[5]) > 0:
            say("      [lag] group=%s topic=%s partition=%s lag=%s" % (f[0], f[1], f[2], f[5]))
    try:
        for r in sql("marketplace_order", "SELECT id,status,created_at,UTC_TIMESTAMP() FROM orders ORDER BY id"):
            say("      [order] id=%s status=%s created=%s now=%s" % tuple(r))
    except StepFail:
        pass


def save_evidence():
    """Write the sanitized bundle once per run, while the containers still exist."""
    if C.evidence_saved or not getattr(C, "project", None):
        return
    C.evidence_saved = True
    try:
        where = diagnostics.collect(C.project, os.path.join(C.vdir, "synthetic.env"), C.started,
                                    keep_dir=os.path.join(C.vdir, "removed"))
        say("      [evidence] diagnostic bundle: %s" % where)
    except Exception as ex:  # diagnostics must never hide the original failure
        say("      [diagnostics incomplete: %s]" % type(ex).__name__)


def diagnose():
    """On a failed step save the bundle, then show the newest error lines of every running service."""
    save_evidence()
    try:
        host_and_cluster_state()
    except Exception as ex:  # diagnostics must never hide the original failure
        say("      [diagnostics incomplete: %s]" % type(ex).__name__)
    # event flow so far (identifiers and times only): where did the saga stop?
    for db in ("marketplace_order", "marketplace_inventory", "marketplace_payment"):
        try:
            for r in sql(db, "SELECT dedup_key,status,attempts,TIME(created_at),TIME(published_at) FROM outbox_events ORDER BY id"):
                say("      [%s outbox] %s %s attempts=%s created=%s published=%s" % (db[12:], *r))
            for r in sql(db, "SELECT consumer_group,event_key,TIME(processed_at) FROM processed_kafka_events ORDER BY id"):
                say("      [%s consumed] %s %s at %s" % (db[12:], *r))
        except StepFail:
            pass
    for s in sorted(C.running):
        for l in [l for l in sh(["docker", "logs", cname(s)], check=False).stdout.splitlines() if " WARN " in l and "Outbox" in l][-5:]:
            say("      [%s] %s" % (s, l[:230]))
    for s in sorted(C.running):
        p = sh(["docker", "logs", "--tail", "400", cname(s)], check=False)
        lines = [l for l in (p.stdout + p.stderr).splitlines() if " INFO " not in l and re.search(r"\bERROR\b|Exception|Caused by", l)]
        for l in lines[-5:]:
            l = diagnostics.redact(re.sub(r"^\S+\s+", "", l))
            say("      [%s] %s" % (s, l[:230]))


def check(cond, msg):
    if not cond:
        raise StepFail(msg)


# =============================================================================================
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["staged", "all"], default="staged")
    ap.add_argument("--keep", action="store_true", help="leave the isolated project running (still owned; remove with validate-network.sh down)")
    ap.add_argument("--timeout", type=int, default=1500, help="overall deadline in seconds")
    args = ap.parse_args()
    # SIGTERM/SIGINT must still run the cleanup in the finally block below
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))
    deadline = time.time() + args.timeout

    C.rid = secrets.token_hex(3)
    C.vdir = os.path.join(os.environ.get("TMPDIR", "/tmp"), "e2e-" + C.rid)
    start = time.time()
    disk0 = os.statvfs("/")
    try:
        os.makedirs(C.vdir, mode=0o700, exist_ok=True)
        harness("config")  # also creates the synthetic env file and the unique project name
        C.project = open(os.path.join(C.vdir, "project")).read().strip()
        assert C.project.startswith("task09-"), "unexpected project name"
        envf = os.path.join(C.vdir, "synthetic.env")
        apply_image_overrides(envf)
        say("project %s (mode=%s, run id %s)" % (C.project, args.mode, C.rid))
        run(args, deadline)
    except (StepFail, KeyboardInterrupt) as e:
        C.results.append(("harness setup", "FAIL", str(e), True))
        C.failed_mandatory = True
        say("FAIL setup: %s" % e)
    finally:
        if any(r[3] and r[1] == "FAIL" for r in C.results):  # also failures outside a step
            save_evidence()
        if args.keep:
            say("--keep: project %s left running; remove it with VALIDATION_DIR=%s %s down" % (getattr(C, "project", "?"), C.vdir, HARNESS))
        else:
            try:
                harness("down", timeout=300, check=False)
            finally:
                sh(["rm", "-rf", C.vdir], check=False)
            left = sh(["docker", "ps", "-a", "-q", "--filter", "label=com.docker.compose.project=" + getattr(C, "project", "none")], check=False).stdout.split()
            say("cleanup: %d owned containers left" % len(left))
    disk1 = os.statvfs("/")
    report(time.time() - start, (disk0.f_bavail * disk0.f_frsize) / 2**30, (disk1.f_bavail * disk1.f_frsize) / 2**30)
    bad = [r for r in C.results if r[3] and r[1] != "PASS"]
    sys.exit(1 if bad or not C.results else 0)


def report(secs, d0, d1):
    say("\n==== summary (%.0fs; host disk free %.1f -> %.1f GiB) ====" % (secs, d0, d1))
    for name, st, detail, mand in C.results:
        say("%-8s %s%s" % (st, name, "" if mand else "  (optional)"))
    n = {k: sum(1 for r in C.results if r[1] == k) for k in ("PASS", "FAIL", "SKIPPED")}
    say("passed=%d failed=%d skipped(unexecuted)=%d" % (n["PASS"], n["FAIL"], n["SKIPPED"]))
    if C.mem:
        peak = max(C.mem, key=lambda m: m[1])
        say("peak container memory observed at a stage boundary: %d MiB (%s)" % (peak[1], peak[0]))
    say("RESULT: %s" % ("FAIL" if any(r[3] and r[1] != "PASS" for r in C.results) else "PASS"))


# =============================================================================================
def run(args, deadline):
    rid = C.rid
    tag = "e2e-" + rid
    pw = "Aa1!" + secrets.token_hex(8)
    seller_mail, buyer_mail, buyer2_mail = ["%s-%s@e2e.example.test" % (r, rid) for r in ("seller", "buyer", "buyer2")]
    store, prod, cat = "Plushies Factory " + rid, "Bunny Plushie " + rid, "Plushies " + rid
    C.buyer_mail, C.pw = buyer_mail, pw
    E = C.evidence
    staged = args.mode == "staged"

    def bail():
        if time.time() > deadline:
            raise StepFail("overall deadline exceeded")

    say("-- infrastructure")
    harness("up", *INFRA, timeout=300)
    wait_until(lambda: sh(["docker", "inspect", "-f", "{{.State.Status}} {{.State.ExitCode}}", cname("kafka-init")], check=False).stdout.strip() == "exited 0",
               120, 2, "kafka-init completion")
    mem_snapshot("infrastructure up")
    schemas = [r[0] for r in sql("information_schema", "SELECT schema_name FROM schemata WHERE schema_name LIKE 'marketplace\\_%'")]
    accounts = int(sql("mysql", "SELECT COUNT(*) FROM user WHERE user LIKE 'mp\\_%'")[0][0])
    say("  schemas=%d accounts=%d" % (len(schemas), accounts))

    def reg(email, first):
        _, d = gql("auth", "mutation($r:RegisterRequest){register(request:$r){token userId roles}}",
                   {"r": {"email": email, "password": pw, "firstName": first, "lastName": "E2E"}})
        return d["data"]["register"]

    def login(email):
        _, d = gql("auth", "mutation($r:LoginRequest){login(request:$r){token userId roles}}", {"r": {"email": email, "password": pw}})
        return d["data"]["login"]

    # ---------------------------------------------------------------- stage 1: seller + catalog
    say("-- stage 1: seller onboarding and catalog setup")
    ensure(up=["auth", "seller", "catalog", "inventory"] if staged else list(PORTS), label="stage 1 ready")

    def s_seller_register():
        r = reg(seller_mail, "Sally")
        C.seller_uid, C.seller_tok = r["userId"], r["token"]
        check("SELLER" not in r["roles"], "new account must not start as SELLER")
        return "roles=%s" % ",".join(r["roles"])
    step("1 register seller account", s_seller_register)

    def s_seller_profile():
        _, d = gql("seller", "mutation($r:CreateSellerProfileRequest!){createSellerProfile(request:$r){id userId storeName}}",
                   {"r": {"storeName": store, "description": "Synthetic seller for the E2E smoke test"}}, C.seller_tok)
        p = d["data"]["createSellerProfile"]
        check(str(p["userId"]) == str(C.seller_uid) and p["storeName"] == store, "profile owner/name mismatch")
        C.seller_profile = p["id"]
        r = login(seller_mail)  # roles live in the JWT: a fresh token is required after onboarding
        check("SELLER" in r["roles"], "SELLER role not granted by auth-service after profile creation")
        C.seller_tok = r["token"]
        return "profile=%s role SELLER granted" % p["id"]
    step("2 create seller profile (grants SELLER role) + re-login", s_seller_profile, needs=["1 register seller account"])

    def s_category():
        _, d = gql("catalog", "mutation($r:CreateCategoryRequest!){createCategory(request:$r){id name}}",
                   {"r": {"name": cat, "description": "Synthetic category"}}, C.seller_tok)
        C.category = d["data"]["createCategory"]["id"]
        return "category=%s" % C.category
    step("3 create category", s_category, needs=["2 create seller profile (grants SELLER role) + re-login"])

    def s_product():
        _, d = gql("catalog", "mutation($r:CreateProductRequest!){createProduct(request:$r){id sellerId price quantity name}}",
                   {"r": {"name": prod, "description": "Synthetic plush toy", "price": 25.0, "quantity": 10, "categoryId": C.category, "url": ["https://images.example.test/%s/bunny.png" % rid]}},
                   C.seller_tok)
        p = d["data"]["createProduct"]
        check(str(p["sellerId"]) == str(C.seller_profile), "product not owned by the seller profile")
        check(abs(p["price"] - 25.0) < 1e-9 and p["quantity"] == 10, "price/quantity mismatch")
        C.product = p["id"]
        return "product=%s" % p["id"]
    step("4 create product (25.00 x 10)", s_product, needs=["3 create category"])

    def s_inventory_init():
        rows = wait_until(lambda: sql("marketplace_inventory", "SELECT available_quantity,reserved_quantity FROM inventory WHERE product_id=%s" % C.product),
                          30, 2, "inventory row")
        check(rows[0][:2] == ["10", "0"], "inventory initialised as available/reserved=%s" % "/".join(rows[0]))
        return "available=10 reserved=0 (created by catalog -> inventory internal call)"
    step("5 inventory initialised through catalog-service", s_inventory_init, needs=["4 create product (25.00 x 10)"])

    # ---------------------------------------------------------------- stage 2: checkout
    say("-- stage 2: buyer checkout")
    bail()
    # seller-service stays up: catalog-service resolves the seller profile on every product read (verified
    # failure when it was stopped), and cart/order read products through catalog-service.
    ensure(up=["cart", "order", "payment"], label="stage 2 ready")

    def s_buyer():
        r = reg(buyer_mail, "Bella")
        C.buyer_uid, C.buyer_tok = r["userId"], r["token"]
        r2 = reg(buyer2_mail, "Brian")
        C.buyer2_uid, C.buyer2_tok = r2["userId"], r2["token"]
        return "two independent buyers registered"
    step("6 register buyer accounts", s_buyer, needs=["5 inventory initialised through catalog-service"])

    def s_browse():
        _, d = gql("catalog", "query($id:ID!){product(id:$id){id name price quantity category{id name}}}", {"id": C.product}, C.buyer_tok)
        p = d["data"]["product"]
        check(p["name"] == prod and abs(p["price"] - 25.0) < 1e-9, "product details mismatch")
        _, d = gql("catalog", "{products{id}}", None, C.buyer_tok)
        check(any(str(x["id"]) == str(C.product) for x in d["data"]["products"]), "product not listed")
        return "retrieved and listed"
    step("7 browse and retrieve product", s_browse, needs=["6 register buyer accounts"])

    def s_cart_add():
        _, d = gql("cart", "mutation($r:AddToCartRequest!){addToCart(request:$r){id userId updatedAt items{id productId quantity}}}",
                   {"r": {"productId": C.product, "quantity": 2}}, C.buyer_tok)
        c = d["data"]["addToCart"]
        check(len(c["items"]) == 1 and c["items"][0]["quantity"] == 2 and str(c["items"][0]["productId"]) == str(C.product), "cart contents wrong")
        check(str(c["userId"]) == str(C.buyer_uid), "cart owner mismatch")
        C.cart_item_id, C.cart_id = c["items"][0]["id"], c["id"]
        return "2 units added"
    step("8 add two units to the cart", s_cart_add, needs=["7 browse and retrieve product"])

    def s_cart_cache():
        q = "{getCart{id userId updatedAt items{id productId quantity}}}"
        _, a = gql("cart", q, None, C.buyer_tok)          # database read, fills the cache
        key = "cart:user:%s" % C.buyer_uid
        raw = sh(["docker", "exec", cname("redis"), "redis-cli", "GET", key], check=False).stdout.strip()
        check(raw, "no Redis cache entry after the first read")
        snap = json.loads(raw)
        check(snap.get("version") == 2 and str(snap["items"][0]["id"]) == str(C.cart_item_id) and snap.get("updatedAt"),
              "cache entry lacks version/item id/updatedAt")
        _, b = gql("cart", q, None, C.buyer_tok)          # served from Redis
        check(a["data"] == b["data"], "cache read differs from database read")
        check(str(b["data"]["getCart"]["items"][0]["id"]) == str(C.cart_item_id), "item id changed")
        db = sql("marketplace_cart", "SELECT i.id,i.product_id,i.quantity,DATE_FORMAT(c.updated_at,'%%Y-%%m-%%dT%%H:%%i:%%s') FROM carts c JOIN cart_items i ON i.cart_id=c.id WHERE c.user_id=%s" % C.buyer_uid)
        check(len(db) == 1 and db[0][0] == str(C.cart_item_id) and db[0][2] == "2", "database cart row differs")
        check(b["data"]["getCart"]["updatedAt"].startswith(db[0][3]), "cached updatedAt differs from the persisted timestamp")
        ttl = sh(["docker", "exec", cname("redis"), "redis-cli", "TTL", key], check=False).stdout.strip()
        return "DB read == Redis read (ids, quantity, persisted timestamp); key TTL=%ss" % ttl
    step("9 cart read twice (database, then Redis) and compare", s_cart_cache, needs=["8 add two units to the cart"])

    def s_cart_total():
        _, d = gql("cart", "{getCartTotal}", None, C.buyer_tok)
        check(abs(d["data"]["getCartTotal"] - 50.0) < 1e-9, "cart total %s != 50.0" % d["data"]["getCartTotal"])
        return "total 50.00"
    step("10 cart pricing", s_cart_total, needs=["8 add two units to the cart"])

    def s_cart_remove_readd():
        _, d = gql("cart", "mutation($id:ID!){removeFromCart(id:$id){items{id}}}", {"id": C.product}, C.buyer_tok)
        check(d["data"]["removeFromCart"]["items"] == [], "item still in the returned cart")
        _, d = gql("cart", "{getCart{items{id}}}", None, C.buyer_tok)
        check(d["data"]["getCart"]["items"] == [], "removed item served from cache")
        _, d = gql("cart", "mutation($r:AddToCartRequest!){addToCart(request:$r){items{id quantity}}}", {"r": {"productId": C.product, "quantity": 2}}, C.buyer_tok)
        c = d["data"]["addToCart"]["items"]
        check(len(c) == 1 and c[0]["quantity"] == 2, "re-added cart wrong")
        _, d = gql("cart", "{getCartTotal}", None, C.buyer_tok)
        check(abs(d["data"]["getCartTotal"] - 50.0) < 1e-9, "total after re-add")
        return "removeFromCart(id) works (was unbindable before the fix); cache invalidated; re-added 2 units, total 50.00"
    step("10b remove the item and add it back (removeFromCart mutation)", s_cart_remove_readd, needs=["10 cart pricing"])

    def s_place():
        addr = {"recipientName": "Bella E2E", "street": "1 Synthetic Way", "city": "Testville", "state": "TS",
                "postalCode": "00000", "country": "Testland", "phone": "000-000-0000", "saveAddress": False}
        place = ("mutation($r:PlaceOrderRequest!,$k:String!){placeOrder(request:$r,idempotencyKey:$k)"
                 "{id status totalAmount items{quantity unitPrice}}}")
        C.place, C.addr, C.key = place, addr, str(uuid.uuid4())
        with ThreadPoolExecutor(2) as pool:  # a double-clicked checkout button
            answers = list(pool.map(lambda _: gql("order", place, {"r": addr, "k": C.key}, C.buyer_tok)[1], range(2)))
        o = answers[0]["data"]["placeOrder"]
        check(answers[1]["data"]["placeOrder"]["id"] == o["id"], "two simultaneous requests created two orders")
        check(abs(o["totalAmount"] - 50.0) < 1e-9 and len(o["items"]) == 1 and o["items"][0]["quantity"] == 2, "order contents wrong")
        C.order, C.t_placed = o["id"], time.time()
        C.status_seen = [o["status"]]
        return "order=%s initial status=%s; two simultaneous requests with one key returned it" % (o["id"], o["status"])
    step("11 place the order", s_place, needs=["10b remove the item and add it back (removeFromCart mutation)", "9 cart read twice (database, then Redis) and compare"])

    def s_confirmed():
        def poll():
            _, d = gql("order", "query($id:ID!){findById(id:$id){status}}", {"id": C.order}, C.buyer_tok)
            st = d["data"]["findById"]["status"]
            if st != C.status_seen[-1]:
                C.status_seen.append(st)
            if st in ("CANCELLED",):
                raise SystemExit_("order cancelled")
            return st == "CONFIRMED"
        class SystemExit_(Exception):
            pass
        try:
            wait_until(poll, 90, 1.0, "order CONFIRMED")
        except SystemExit_:
            raise StepFail("order was CANCELLED; statuses seen: %s" % "->".join(C.status_seen))
        return "statuses observed: %s in %.1fs" % ("->".join(C.status_seen), time.time() - C.t_placed)
    step("12-14 reservation, simulated payment, order reaches CONFIRMED", s_confirmed, needs=["11 place the order"])

    def s_history():
        _, d = gql("order", "{findAllOrders{id status totalAmount}}", None, C.buyer_tok)
        mine = [o for o in d["data"]["findAllOrders"]]
        check(len(mine) == 1 and str(mine[0]["id"]) == str(C.order) and mine[0]["status"] == "CONFIRMED", "order history wrong (%d orders)" % len(mine))
        return "exactly one CONFIRMED order for the buyer"
    step("15 buyer order history", s_history, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED"])

    def s_cart_cleared():
        # cart-service removes the ordered quantities when it consumes order-placed (after the order committed)
        wait_until(lambda: gql("cart", "{getCart{items{id}}}", None, C.buyer_tok)[1]["data"]["getCart"]["items"] == [],
                   60, 1.0, "cart to be cleared")
        _, d = gql("cart", "{getCart{items{id}}}", None, C.buyer_tok)
        check(d["data"]["getCart"]["items"] == [], "cart still has items")
        _, d = gql("cart", "{getCart{items{id}}}", None, C.buyer_tok)  # second read = cache hit
        check(d["data"]["getCart"]["items"] == [], "stale items served from cache after clearance")
        n = sql("marketplace_cart", "SELECT COUNT(*) FROM cart_items i JOIN carts c ON c.id=i.cart_id WHERE c.user_id=%s" % C.buyer_uid)[0][0]
        check(n == "0", "cart_items rows remain")
        return "empty on DB read, Redis read and in MySQL"
    step("17 cart cleared after checkout", s_cart_cleared, needs=["11 place the order"])

    def s_retry():
        _, d = gql("order", C.place, {"r": C.addr, "k": C.key}, C.buyer_tok)  # the cart is empty by now
        check(str(d["data"]["placeOrder"]["id"]) == str(C.order), "retry returned another order")
        _, d = gql("order", C.place, {"r": dict(C.addr, street="2 Other Way"), "k": C.key}, C.buyer_tok,
                   expect_errors=True)
        check(d.get("errors"), "the key was accepted for a different request")
        n = sql("marketplace_order", "SELECT COUNT(*) FROM orders")[0][0]
        check(n == "1", "orders=%s after retries" % n)
        return "same order after the cart was cleared; different request with the key rejected; 1 order"
    step("17b checkout retry and key reuse", s_retry, needs=["17 cart cleared after checkout"])

    def s_negative_ownership():
        code, d = gql("order", "query($id:ID!){findById(id:$id){id}}", {"id": C.order}, C.buyer2_tok, expect_errors=True)
        check(d.get("errors") and not (d.get("data") or {}).get("findById"), "another buyer could read the order")
        return "second buyer denied (%s: %s)" % (d["errors"][0].get("extensions", {}).get("classification", "error"), d["errors"][0].get("message", "")[:70])
    step("N1 negative: another buyer cannot read this order", s_negative_ownership, needs=["11 place the order"])

    # ---------------------------------------------------------------- independent evidence
    def s_db():
        o = sql("marketplace_order", "SELECT id,buyer_id,status,total_amount FROM orders")
        check(len(o) == 1, "orders table has %d rows, expected exactly one" % len(o))
        check(o[0][0] == str(C.order) and o[0][1] == str(C.buyer_uid) and o[0][2] == "CONFIRMED" and o[0][3] == "50.00", "order row mismatch %s" % o[0][:3])
        items = sql("marketplace_order", "SELECT product_id,quantity,unit_price,product_name,seller_profile_id FROM order_items WHERE order_id=%s" % C.order)
        check(len(items) == 1 and items[0][0] == str(C.product) and items[0][1] == "2" and items[0][2] == "25.00" and items[0][4] == str(C.seller_profile), "order item mismatch")
        inv = sql("marketplace_inventory", "SELECT available_quantity,reserved_quantity FROM inventory WHERE product_id=%s" % C.product)[0]
        res = sql("marketplace_inventory", "SELECT order_id,product_id,quantity,status FROM order_reservations")
        check(len(res) == 1 and res[0][0] == str(C.order) and res[0][2] == "2", "reservation rows: %s" % res)
        check(inv[0] == "8", "final available inventory %s != 8" % inv[0])
        pay = sql("marketplace_payment", "SELECT order_id,total_amount,status,(transaction_id IS NOT NULL) FROM payments")
        check(len(pay) == 1 and pay[0][0] == str(C.order) and pay[0][1] == "50.00" and pay[0][2] == "COMPLETED" and pay[0][3] == "1", "payment rows: %s" % pay)
        E["db"] = "order CONFIRMED 50.00; item qty 2 @25.00; inventory available=%s reserved=%s; reservation status=%s qty=2; payment %s %s x%d" % (
            inv[0], inv[1], res[0][3], pay[0][2], pay[0][1], len(pay))
        return E["db"]
    step("E1 independent MySQL evidence (order, reservation, inventory, payment)", s_db, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED"])

    def s_idem():
        out = []
        for db in ("marketplace_inventory", "marketplace_payment", "marketplace_order"):
            rows = sql(db, "SELECT consumer_group,event_key,COUNT(*) FROM processed_kafka_events GROUP BY consumer_group,event_key")
            check(rows, "no idempotency rows in " + db)
            check(all(r[2] == "1" for r in rows), "duplicate idempotency rows in " + db)
            out.append("%s=%d" % (db.replace("marketplace_", ""), len(rows)))
        return "unique (group,event) markers: " + " ".join(out)
    step("E2 consumer idempotency records", s_idem, needs=["E1 independent MySQL evidence (order, reservation, inventory, payment)"])

    def s_kafka():
        want = {"order-placed": 1, "inventory-reserved": 1, "payment-processed": 1, "order-confirmed": 1}
        got, timeline = {}, []
        # once every outbox row is published, everything the checkout produced is in the log
        wait_until(lambda: unpublished() == 0, 45, 1, "the outboxes to be published")
        for t in want:
            recs = [(m, v) for m, v in observe(t) if str(v.get("orderId")) == str(C.order)]
            got[t] = len(recs)
            for m, v in recs:
                ts = re.search(r"CreateTime:(\d+)", m)
                timeline.append((int(ts.group(1)) if ts else 0, t, re.search(r"Partition:(\d+)\s+Offset:(\d+)", m)))
        bad = {t: n for t, n in got.items() if n != want[t]}
        check(not bad, "event counts for this order differ from expected: %s (all=%s)" % (bad, got))
        timeline.sort()
        base = timeline[0][0]
        E["timeline"] = " -> ".join("%s(+%dms)" % (t, ts - base) for ts, t, _ in timeline)
        dlq = [v for _, v in observe("marketplace-dlq")]
        check(len(dlq) == 0, "%d records in marketplace-dlq during the happy path" % len(dlq))
        return "one record per topic for the order: " + E["timeline"] + "; DLQ empty"
    step("E3 Kafka event timeline (read-only observer) and DLQ", s_kafka, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED"])

    # ---------------------------------------------------------------- stage 3: notifications
    say("-- stage 3: notifications")
    bail()
    if staged:
        ensure(up=["notification"], down=["cart", "payment", "inventory"], label="stage 3 ready (cart, payment, inventory stopped)")
    else:
        ensure(up=["notification"], label="stage 3 ready")

    def s_notifications():
        def got():
            _, d = gql("notification", "{findAllNotifications{type message read}}", None, C.buyer_tok)
            ns = [n for n in d["data"]["findAllNotifications"] if "#%s" % C.order in n["message"]]
            return ns if {n["type"] for n in ns} >= {"ORDER_PLACED", "PAYMENT_PROCESSED", "ORDER_CONFIRMED"} else None
        ns = wait_until(got, 60, 2, "buyer notifications")
        types = sorted(n["type"] for n in ns)
        check(types == ["ORDER_CONFIRMED", "ORDER_PLACED", "PAYMENT_PROCESSED"], "notification set %s" % types)
        _, d = gql("notification", "{findAllNotifications{type}}", None, C.buyer2_tok)
        check(d["data"]["findAllNotifications"] == [], "other buyer received notifications")
        cnt = sql("marketplace_notification", "SELECT COUNT(*) FROM notifications WHERE user_id=%s" % C.buyer_uid)[0][0]
        check(cnt == "3", "notification rows for buyer=%s" % cnt)
        return "buyer got ORDER_PLACED, PAYMENT_PROCESSED, ORDER_CONFIRMED once each (consumed after the fact from retained Kafka offsets); other buyer none"
    step("18 buyer notifications", s_notifications, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED"])

    # ---------------------------------------------------------------- stage 4: seller dashboard
    say("-- stage 4: seller dashboard")
    bail()
    if staged:
        ensure(up=["seller", "inventory"], down=["notification"], label="stage 4 ready")
    else:
        ensure(up=["seller"], label="stage 4 ready")

    def s_dashboard():
        _, d = gql("seller", "{sellerDashboard{totalOrders totalRevenue pendingFulfillmentCount orders{id status items{productId quantity unitPrice}} products{id name price quantity}}}",
                   None, C.seller_tok)
        s = d["data"]["sellerDashboard"]
        check(s["totalOrders"] == 1 and abs(s["totalRevenue"] - 50.0) < 1e-9 and s["pendingFulfillmentCount"] == 1, "dashboard numbers %s/%s/%s" % (s["totalOrders"], s["totalRevenue"], s["pendingFulfillmentCount"]))
        check(str(s["orders"][0]["id"]) == str(C.order) and s["orders"][0]["status"] == "CONFIRMED", "dashboard order wrong")
        pr = [p for p in s["products"] if str(p["id"]) == str(C.product)]
        check(len(pr) == 1, "product missing from dashboard")
        check(pr[0]["quantity"] == 8, "dashboard shows stock %s, inventory has 8" % pr[0]["quantity"])
        _, d = gql("catalog", "query($id:ID!){product(id:$id){quantity}}", {"id": C.product}, C.buyer_tok)
        check(d["data"]["product"]["quantity"] == 8, "catalog shows stock %s" % d["data"]["product"]["quantity"])
        return "orders=1 revenue=50.0 pending=1; dashboard and catalog quantity=8 (read from inventory)"
    step("19 seller dashboard", s_dashboard, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED", "2 create seller profile (grants SELLER role) + re-login"])

    def s_negative_dashboard():
        code, d = gql("seller", "{sellerDashboard{totalOrders}}", None, C.buyer_tok, expect_errors=True)
        check(d.get("errors") and not (d.get("data") or {}).get("sellerDashboard"), "a buyer could read a seller dashboard")
        return "buyer denied (%s: %s)" % (d["errors"][0].get("extensions", {}).get("classification", "error"), d["errors"][0].get("message", "")[:70])
    step("N2 negative: buyer cannot open the seller dashboard", s_negative_dashboard, mandatory=False, needs=["6 register buyer accounts"])

    # ---------------------------------------------------------------- stage 5: review
    say("-- stage 5: review (secondary)")
    bail()
    if staged:
        ensure(up=["review", "notification"], down=["order", "inventory"], label="stage 5 ready (order, inventory stopped)")
    else:
        ensure(up=["review", "notification"], label="stage 5 ready")

    def s_review():
        _, d = gql("review", "mutation($r:CreateReviewRequest!){createReview(request:$r){id productId rating userId}}",
                   {"r": {"productId": C.product, "rating": 5, "comment": "Synthetic review"}}, C.buyer_tok)
        r = d["data"]["createReview"]
        check(str(r["userId"]) == str(C.buyer_uid) and str(r["productId"]) == str(C.product), "review owner/product mismatch")
        C.review = r["id"]
        recs = wait_until(lambda: [v for _, v in observe("review-added", 4000) if str(v.get("reviewId")) == str(r["id"])], 30, 3, "review-added event")
        check(len(recs) == 1, "review-added records for the review: %d" % len(recs))

        def seller_note():
            _, dd = gql("notification", "{findAllNotifications{type message}}", None, C.seller_tok)
            return [n for n in dd["data"]["findAllNotifications"] if n["type"] == "REVIEW_ADDED"]
        notes = wait_until(seller_note, 60, 3, "seller REVIEW_ADDED notification")
        check(len(notes) == 1, "seller REVIEW_ADDED notifications: %d" % len(notes))
        return "review %s -> review-added x1 -> seller notified once" % r["id"]
    step("R1 review, review-added event and seller notification", s_review, mandatory=False, needs=["12-14 reservation, simulated payment, order reaches CONFIRMED"])

    def s_review_negative():
        code, d = gql("review", "mutation($r:UpdateReviewRequest!){updateReview(request:$r){id}}",
                      {"r": {"reviewId": C.review, "rating": 1}}, C.buyer2_tok, expect_errors=True)
        check(d.get("errors"), "another user could modify the review")
        n = sql("marketplace_review", "SELECT rating FROM reviews WHERE id=%s" % C.review)[0][0]
        check(n == "5", "review was modified")
        return "other buyer denied; rating unchanged"
    step("N3 negative: another buyer cannot edit the review", s_review_negative, mandatory=False, needs=["R1 review, review-added event and seller notification"])

    def s_dlq():  # E3 looks early: consumers were still working then
        check(not observe("marketplace-dlq"), "records in marketplace-dlq after every consumer had its turn")
        return "DLQ still empty after notifications and review"
    step("E4 DLQ at the end of the checkout", s_dlq, needs=["E3 Kafka event timeline (read-only observer) and DLQ"])


if __name__ == "__main__":
    main()
