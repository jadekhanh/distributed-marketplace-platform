"""
Starting, checking and replacing the application stack on one Docker host. No AWS here: scripts/deploy/host.py adds it
on the instance and scripts/rehearsal/rehearse.py runs the same code on a GitHub runner.
"""
import datetime, hashlib, http.client, json, os, pathlib, re, socket, ssl, subprocess, sys, time

import deadline
from common import DeployError, write_private
from parameters import DB_SERVICES

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "validation"))
from diagnostics import redact  # noqa: E402

PROJECT = "marketplace"
SERVICES = tuple("%s-service" % s for s in DB_SERVICES)
INFRA = ("mysql", "redis", "kafka")
# each group is healthy before the next starts; kafka-init runs to completion between infrastructure and applications
GROUPS = (INFRA, ("kafka-init",),
          ("auth-service", "inventory-service", "payment-service", "notification-service"),
          ("seller-service", "catalog-service"),
          ("cart-service", "review-service", "order-service"),
          ("proxy",))
LONG_RUNNING = tuple(s for group in GROUPS for s in group if s != "kafka-init")
PUBLIC = ("auth", "catalog", "cart", "order", "seller", "review", "notification")
FIRST_RELEASE_WITHOUT_REVISION = "aws-release/2"
# the outbox relay rewrites status, attempts, claim and publication times of its own accord; these columns it never does
OUTBOX_CONTENT = "event_id, dedup_key, topic, message_key, event_type, payload, created_at"
UTC = datetime.timezone.utc


def check_release(manifest, infrastructure):
    """Rules beyond the manifest's own validation: what may be deployed by this checkout."""
    if manifest["releaseTag"] == "aws-release/1":
        raise DeployError("Release 1 has unpatched packages and is never deployed to AWS")
    if manifest["infrastructureImages"] != infrastructure:
        raise DeployError("the release was made for other MySQL, Redis or Kafka images than this checkout pins")


def image_variables(manifest, registry):
    """Every application image by digest, never by tag."""
    variables = {s["name"].replace("-", "_").upper() + "_IMAGE": "%s/%s@%s" % (registry, s["repository"], s["digest"])
                 for s in manifest["services"]}
    variables.update(manifest["infrastructureImages"])
    return variables


def call(ip, path, body=None, headers=None, cafile=None, port=443, method="POST", timeout=20, connect="127.0.0.1"):
    """One request to the proxy (on this machine unless `connect` says otherwise), verified as a client outside would verify it: the certificate must
    be for `ip` and come from a public authority or the private CA in `cafile`."""
    context = ssl.create_default_context()
    if cafile:
        context.load_verify_locations(cafile)

    class Local(http.client.HTTPSConnection):
        def connect(self):
            raw = socket.create_connection((connect, port), timeout=self.timeout)
            self.sock = context.wrap_socket(raw, server_hostname=ip)

    connection = Local(ip, port, timeout=timeout)
    try:
        connection.request(method, path, body=body, headers=dict({"Content-Type": "application/json"}, **(headers or {})))
        answer = connection.getresponse()
        return answer.status, answer.read()
    finally:
        connection.close()


def functional_check(ask, release, commit):
    """A minimal proof through the proxy: every public route answers GraphQL, the catalog reads its database, internal
    paths are absent, and the revision is the release's. Not a checkout."""
    def graphql(service, query):
        status, data = ask("/%s/graphql" % service, json.dumps({"query": query}))
        try:
            document = json.loads(data)
        except ValueError:
            document = None
        if status != 200 or not isinstance(document, dict):
            raise DeployError("%s: HTTP %s through the proxy" % (service, status))
        return document

    for service in PUBLIC:
        if (graphql(service, "{__typename}").get("data") or {}).get("__typename") != "Query":
            raise DeployError("%s: did not answer a GraphQL query" % service)
    if not isinstance((graphql("catalog", "{categories{id}}").get("data") or {}).get("categories"), list):
        raise DeployError("catalog: could not read its categories")
    for path in ("/inventory/graphql", "/payment/graphql", "/catalog/actuator/health"):
        status = ask(path, "{}")[0]
        if status != 404:
            raise DeployError("%s answered %s instead of 404" % (path, status))
    answer = graphql("catalog", "{platformRelease}")
    revision = (answer.get("data") or {}).get("platformRelease")
    if revision is None and release == FIRST_RELEASE_WITHOUT_REVISION and answer.get("errors"):
        return "absent (%s has no platformRelease)" % release
    if revision != commit:
        raise DeployError("platformRelease is not the release's commit")
    return revision


class Stack:
    def __init__(self, directory, files, env_files, env=None, say=print, sleep=time.sleep, clock=time.monotonic):
        self.directory, self.files, self.env_files = str(directory), files, env_files
        self.env, self.say, self.sleep, self.clock = env, say, sleep, clock
        self.deadline = None  # by self.clock; every wait stops there

    # -------------------------------------------------------------- commands
    def run(self, command, timeout=120, check=True, input=None):
        if self.deadline is not None:
            timeout = min(timeout, max(1, self.deadline - self.clock()))
        try:
            done = subprocess.run(command, capture_output=True, text=True, timeout=timeout, env=self.env, input=input)
        except subprocess.TimeoutExpired:
            raise DeployError("%s timed out" % " ".join(command[:2])) from None
        if check and done.returncode != 0:
            lines = redact((done.stderr or done.stdout).strip()).splitlines()
            raise DeployError("%s failed: %s" % (" ".join(command[:2]), " | ".join(lines[-3:])[-400:]))
        return done.stdout

    def compose(self, *args, **kwargs):
        command = ["docker", "compose", "-p", PROJECT, "--project-directory", self.directory]
        for f in self.env_files:
            command += ["--env-file", str(f)]
        for f in self.files:
            command += ["-f", str(f)]
        return self.run(command + list(args), **kwargs)

    def remaining(self, limit):
        if self.deadline is None:
            return limit
        left = self.deadline - self.clock()
        if left <= 0:
            raise DeployError("out of time for this operation")
        return min(limit, left)

    def pull(self, attempts=3):
        """Everything is on the host before anything running is touched."""
        for attempt in range(attempts):
            try:
                self.compose("pull", "--quiet", timeout=self.remaining(600))
                return
            except DeployError:
                if attempt == attempts - 1:
                    raise
                self.sleep(10)

    # -------------------------------------------------------------- state
    def containers(self):
        """service -> {status, health, restarts, oom, exit, image}"""
        ids = self.compose("ps", "-a", "-q").split()
        if not ids:
            return {}
        found = {}
        for c in json.loads(self.run(["docker", "inspect", *ids])):
            state = c["State"]
            found[c["Config"]["Labels"]["com.docker.compose.service"]] = {
                "status": state["Status"], "health": (state.get("Health") or {}).get("Status", "none"),
                "restarts": c.get("RestartCount", 0), "oom": state.get("OOMKilled", False),
                "exit": state.get("ExitCode", 0), "image": c["Config"]["Image"]}
        return found

    def wait(self, services, timeout=300):
        """Healthy by the container's own health check (kafka-init: finished successfully), not merely running."""
        end = self.clock() + self.remaining(timeout)
        first = {}
        while True:
            found = self.containers()
            waiting = []
            for s in services:
                c = found.get(s)
                if s == "kafka-init":
                    if c and c["status"] == "exited" and c["exit"] != 0:
                        raise DeployError("kafka-init failed with exit %s" % c["exit"])
                    ready = bool(c) and c["status"] == "exited"
                else:
                    if c:
                        if c["oom"]:
                            raise DeployError("%s: out of memory" % s)
                        if c["restarts"] - first.setdefault(s, c["restarts"]) >= 2:
                            raise DeployError("%s: keeps restarting" % s)
                    ready = bool(c) and c["status"] == "running" and c["health"] == "healthy"
                if not ready:
                    waiting.append(s)
            if not waiting:
                return found
            if self.clock() >= end:
                raise DeployError("not healthy in time: " + ", ".join(waiting))
            self.sleep(3)

    def start(self, timings):
        for group in GROUPS:
            began = self.clock()
            self.compose("up", "-d", "--no-deps", "--no-build", *group, timeout=self.remaining(300))
            self.wait(group)
            timings[",".join(group)] = round(self.clock() - began)
            self.say("ready: %s (%d s)" % (", ".join(group), timings[",".join(group)]))

    def require_stable(self, seconds=30):
        before = self.wait(LONG_RUNNING, 60)
        self.sleep(seconds)
        after = self.containers()
        bad = [s for s in LONG_RUNNING if after.get(s, {}).get("health") != "healthy"
               or after[s]["restarts"] != before[s]["restarts"]]
        if bad:
            raise DeployError("not stable: " + ", ".join(bad))

    def require_images(self, variables):
        """What runs is what the manifest names, by digest."""
        found = self.containers()
        wrong = [s for s in SERVICES + INFRA
                 if found.get(s, {}).get("image") != variables[s.replace("-", "_").upper() + "_IMAGE"]]
        if wrong:
            raise DeployError("not running the release's image: " + ", ".join(wrong))
        return {s: found[s]["image"].rsplit("@", 1)[1] for s in SERVICES}

    # -------------------------------------------------------------- data
    def snapshot(self):
        """A fingerprint of everything that must survive a release change: each table of the nine schemas (Flyway
        histories included) and the committed Kafka offsets. Outbox tables are read without the relay's bookkeeping
        columns, so publishing an event is not a difference but losing or altering one is. No row content is
        returned."""
        mysql = lambda query: self.compose(
            "exec", "-T", "mysql", "sh", "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B', input=query, timeout=90).splitlines()
        tables = mysql("SELECT CONCAT(table_schema,'.',table_name) FROM information_schema.tables "
                       "WHERE table_schema LIKE 'marketplace\\_%' AND table_type='BASE TABLE' ORDER BY 1;")
        if not tables:
            raise DeployError("no tables to fingerprint")
        counts = mysql("".join("SELECT '%s', COUNT(*) FROM %s;" % (t, t) for t in tables))
        outbox = [t for t in tables if t.endswith(".outbox_events")]
        plain = [t for t in tables if t not in outbox]
        checksums = dict(line.split("\t") for line in mysql("CHECKSUM TABLE %s;" % ", ".join(plain)))
        if outbox:
            checksums.update(line.split("\t") for line in mysql("".join(
                "SELECT '%s', COALESCE(SUM(CRC32(CONCAT_WS('|', %s))), 0) FROM %s;" % (t, OUTBOX_CONTENT, t)
                for t in outbox)))
        result = {"tables": {}, "offsets": {}}
        for line in counts:
            table, rows = line.split("\t")
            result["tables"][table] = [int(rows), checksums[table]]
        groups = self.compose("exec", "-T", "-e", "KAFKA_HEAP_OPTS=-Xms16m -Xmx64m", "kafka",
                              "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:9092",
                              "--describe", "--all-groups", timeout=90)
        for line in groups.splitlines():
            f = line.split()
            if len(f) > 3 and f[2].isdigit() and f[3].isdigit():
                result["offsets"]["%s %s %s" % tuple(f[:3])] = int(f[3])
        return result

    # -------------------------------------------------------------- the whole operation
    def deploy(self, manifest, variables, ask):
        """Pull, start in order, then prove it. Returns the report; raises DeployError at the first failure, whatever
        kind it was, so that the caller restores. `variables` are already in the env files. `ask(path, body)` talks
        to the proxy."""
        try:
            return self._deploy(manifest, variables, ask)
        except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError, AttributeError) as e:
            raise DeployError("%s while deploying" % type(e).__name__) from e

    def _deploy(self, manifest, variables, ask):
        report = {"release": manifest["releaseTag"], "commit": manifest["commit"], "timings": {}}
        began = self.clock()
        self.pull()
        report["timings"]["pull"] = round(self.clock() - began)
        running = self.containers()
        # a fingerprint only means something if the data was being served before this operation
        before = self.snapshot() if all(running.get(s, {}).get("health") == "healthy" for s in INFRA) \
            and "order-service" in running else None
        self.start(report["timings"])
        report["images"] = self.require_images(variables)
        report["platformRelease"] = functional_check(ask, manifest["releaseTag"], manifest["commit"])
        if before is not None:
            report["data"] = compare(before, self.snapshot())
        elif running:  # something was deployed here before, but its data could not be read first
            report["data"] = {"compared": False}
        self.require_stable()
        report["timings"]["total"] = round(self.clock() - began)
        return report

    def diagnostics(self, lines=25):
        """Container states and the newest log lines of whatever is not healthy, redacted. Never raises."""
        out = []
        self.deadline = self.clock() + 60  # its own time: the failure may be that the operation's ran out
        try:
            for service, c in sorted(self.containers().items()):
                out.append("%s: %s health=%s restarts=%s oom=%s exit=%s" % (
                    service, c["status"], c["health"], c["restarts"], c["oom"], c["exit"]))
                if service != "kafka-init" and c["health"] != "healthy":
                    logs = self.compose("logs", "--no-color", "--tail", str(lines), service, check=False)
                    out += ["    " + redact(line)[:240] for line in logs.splitlines()[-lines:]]
        except Exception as e:  # diagnostics must never hide the original failure
            out.append("diagnostics incomplete: %s" % type(e).__name__)
        return "\n".join(out)


def compare(before, after):
    """What differs between two fingerprints; new offsets groups are not a difference. `changed*` is any difference,
    which live traffic can explain. `lost` is what traffic does not explain by itself: a table or a committed offset
    gone, fewer rows (a cart emptied by a checkout does that too) or an offset moved back."""
    changed = sorted(t for t in set(before["tables"]) | set(after["tables"])
                     if before["tables"].get(t) != after["tables"].get(t))
    moved = sorted(k for k, v in before["offsets"].items() if after["offsets"].get(k) != v)
    lost = sorted(t for t, v in before["tables"].items()
                  if t not in after["tables"] or after["tables"][t][0] < v[0])
    lost += sorted(k for k, v in before["offsets"].items() if after["offsets"].get(k, -1) < v)
    return {"unchanged": not changed and not moved, "tables": len(after["tables"]),
            "offsets": len(after["offsets"]), "changedTables": changed, "changedOffsets": moved, "lost": lost}


# ------------------------------------------------------------------ the launch's health marker
def launched(state):
    return deadline.parse(json.loads((state / "deadline.json").read_text())["launched"])


def clear_marker(state):
    (state / "healthy").unlink(missing_ok=True)


def write_marker(state, report, now=None):
    """The one place the marker is made: after a complete, verified first deployment, inside the first 45 minutes."""
    now = now or datetime.datetime.now(UTC)
    start = launched(state)
    if now >= start + deadline.HEALTHY_BY:
        raise DeployError("too late: the 45 minute health deadline has passed")
    write_private(str(state / "healthy"), json.dumps(
        {"launched": start.isoformat(), "release": report["release"], "commit": report["commit"],
         "at": now.isoformat()}) + "\n", 0o644)
