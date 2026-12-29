#!/usr/bin/env python3
"""
CI runners only: the whole demonstration without AWS, with the deployment code the instance runs (deploy/stack.py).

  prepare the host as a tunnel deployment does (host_stage.py, stand-in AWS CLI) -> deploy the baseline release ->
  HTTPS through nginx on loopback with the private CA -> checkout, demo data with an image
  (SIMULATED S3), recovery scenarios F1-F8 -> upgrade -> check identity and data -> roll back -> check them again -> remove everything

  rehearse.py --registry localhost:5000 --baseline M2.json --upgrade M3.json --out DIR

After each release change the live host checks run against the real containers. A failed check does not stop the other
scenarios; it fails the rehearsal at the end. Credentials are synthetic and discarded with the runner. The registry
must already hold both releases (load_images.py). Needs sudo.
"""
import argparse, datetime, hashlib, http.client, json, os, pathlib, re, secrets, shutil, subprocess, sys, tempfile
import threading
import time, types, urllib.parse
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "deploy"))
sys.path.insert(0, str(HERE.parent / "validation"))
import deadline, demo, host, stack as stacks  # noqa: E402
import e2e_checkout as e2e, e2e_recovery as recovery  # noqa: E402
from common import DeployError, write_private  # noqa: E402

BUCKET = "synthetic-rehearsal-bucket"
IP = "127.0.0.1"

def as_root(*args):
    """host_stage.py, with the stand-in `aws` first on the path."""
    done = subprocess.run(["sudo", "env", "GITHUB_ACTIONS=true",
                           "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                           "python3", str(HERE / "host_stage.py"), *args], timeout=300)
    if done.returncode != 0:
        raise DeployError("host_stage.py %s failed" % args[0])


def mebibytes(text):
    number, unit = re.match(r"([\d.]+)([KMG]i?B|B)", text).groups()
    return float(number) * {"B": 1 / 1048576, "KiB": 1 / 1024, "MiB": 1, "GiB": 1024}.get(unit, 0)


class Sampler(threading.Thread):
    """Memory and CPU of this project's containers every few seconds; the highest values seen in each phase. A peak
    between two samples is missed."""
    def __init__(self, seconds=5):
        super().__init__(daemon=True)
        self.seconds, self.phase, self.peaks, self.stopped = seconds, "baseline", {}, threading.Event()
        self.sums = {}  # phase -> [samples, MiB, CPU percent]

    def add(self, lines):
        rows = [l.split("|") for l in lines.splitlines() if l.startswith(stacks.PROJECT + "-")]
        if not rows:
            return
        memory = {name: mebibytes(used.split("/")[0].strip()) for name, _, used in rows}
        peak = self.peaks.setdefault(self.phase, {"totalMiB": 0, "totalCpuPercent": 0, "containerMiB": {}})
        peak["totalMiB"] = max(peak["totalMiB"], round(sum(memory.values())))
        peak["totalCpuPercent"] = max(peak["totalCpuPercent"],
                                      round(sum(float(cpu.rstrip("%") or 0) for _, cpu, _ in rows)))
        total = self.sums.setdefault(self.phase, [0, 0, 0])
        total[0] += 1
        total[1] += sum(memory.values())
        total[2] += sum(float(cpu.rstrip("%") or 0) for _, cpu, _ in rows)
        for name, value in memory.items():
            peak["containerMiB"][name] = max(peak["containerMiB"].get(name, 0), round(value))

    def averages(self):
        return {phase: {"samples": n, "totalMiB": round(mib / n), "totalCpuPercent": round(cpu / n)}
                for phase, (n, mib, cpu) in self.sums.items()}

    def run(self):
        while not self.stopped.wait(self.seconds):
            try:
                self.add(subprocess.run(["docker", "stats", "--no-stream", "--format",
                                         "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}"],
                                        capture_output=True, text=True, timeout=60).stdout)
            except (OSError, ValueError, AttributeError, subprocess.SubprocessError):
                pass  # measurements never end a rehearsal


class Rehearsal:
    def __init__(self, a, work):
        self.a, self.work = a, work
        self.sampler = Sampler()
        self.report = {"started": datetime.datetime.now(datetime.timezone.utc).isoformat(), "s3": "SIMULATED",
                       "phases": []}
        # the certificate, secrets and credential file are made by the code the instance runs, with its permissions
        (work / "tls").mkdir()
        as_root("prepare", "--out", str(work / "tls"), "--uid", str(os.getuid()))
        self.cafile = str(work / "tls" / "ca.pem")
        self.secrets = work / "secrets.env"
        os.replace(work / "tls" / "secrets.env", self.secrets)
        self.images = work / "images.env"
        env = {k: os.environ[k] for k in ("PATH", "HOME") if k in os.environ}
        # no PROXY_BIND and no certificate directory: Compose's own defaults are what is being rehearsed
        files = [ROOT / f for f in host.FILES] + [HERE / "compose.rehearsal.yml"]
        self.stack = stacks.Stack(ROOT, files, [self.secrets, self.images], env=env)
        self.ask = lambda path, body, headers=None: stacks.call(IP, path, body, headers, cafile=self.cafile)

    # -------------------------------------------------------------- the host's own checks
    def host_checks(self, label, manifest, rotate=False):
        record, out = self.work / "current.json", self.work / "checks.json"
        record.write_text(json.dumps(manifest))
        print("== host checks %s" % label, flush=True)
        as_root("verify", "--manifest", str(record), "--registry", self.a.registry, "--out", str(out),
                *(["--rotate"] if rotate else []))
        result = json.loads(out.read_text())
        self.report.setdefault("hostChecks", {})[label] = result["checks"]
        return result["tokenDigest"]

    def signed_with(self):
        """The digest of the session token in the product image's presigned URL, as the application signs it now."""
        product = self.demo.gql("catalog", "query($id:ID!){product(id:$id){images{url}}}",
                                {"id": self.state["product"]})["product"]
        url = next(i["url"] for i in product["images"] if "X-Amz-Signature" in i["url"])
        token = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query).get("X-Amz-Security-Token", [""])[0]
        return hashlib.sha256(token.encode()).hexdigest()

    def rotate(self, label, manifest):
        """New synthetic credentials under a running application: it must sign with them without a restart."""
        before = self.signed_with()
        current = self.host_checks(label + ", with renewal", manifest, rotate=True)
        time.sleep(2)  # the SDK notices a replaced file by its modification time
        after = self.signed_with()
        self.demo.image(self.state)
        self.report.setdefault("credentialRenewal", {})[label] = "PASS" if before != current == after else (
            "FAIL: the application did not sign with the renewed credentials")

    def require_host_checks(self):
        failed = ["%s: %s: %s" % (label, name, result) for label, results in self.report["hostChecks"].items()
                  for name, result in results.items() if result != "PASS"]
        failed += ["%s: %s" % item for item in self.report["credentialRenewal"].items() if item[1] != "PASS"]
        if failed:
            raise DeployError("host checks failed: " + "; ".join(failed))

    def require_nothing_secret_in_the_evidence(self):
        text = json.dumps(self.report)
        if any(line.split("=", 1)[1] in text for line in self.secrets.read_text().splitlines() if "=" in line):
            raise DeployError("a secret is in the evidence")

    # -------------------------------------------------------------- releases
    def settle(self):
        """Wait until no consumer is still writing, so that a difference after the switch is the switch's doing."""
        previous = self.stack.snapshot()
        for _ in range(12):
            time.sleep(5)
            current = self.stack.snapshot()
            if current == previous:
                return
            previous = current
        raise DeployError("the data did not come to rest")

    def switch(self, name, manifest):
        variables = stacks.image_variables(manifest, self.a.registry)
        variables.update(AWS_REGION="us-east-2", AWS_S3_BUCKET=BUCKET)
        write_private(str(self.images), "".join("%s=%s\n" % kv for kv in sorted(variables.items())), 0o600)
        self.stack.compose("up", "-d", "s3double", timeout=300)
        print("== %s: %s" % (name, manifest["releaseTag"]), flush=True)
        self.sampler.phase = name
        report = self.stack.deploy(manifest, variables, self.ask)
        report["phase"] = name
        report["memory"] = self.stack.run(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}}"],
                                          check=False).splitlines()
        self.measure(report)
        self.report["phases"].append(report)
        if name != "baseline" and not report.get("data", {}).get("unchanged"):
            raise DeployError("%s: existing data changed or was not compared: %s" % (name, report.get("data")))
        return report

    def measure(self, report):
        report["diskUsedGiB"] = round(shutil.disk_usage("/").used / 2 ** 30, 2)
        found = self.stack.containers()
        report["restarts"] = sum(c["restarts"] for c in found.values())
        report["oomKilled"] = sorted(s for s, c in found.items() if c["oom"])
        if report["restarts"] or report["oomKilled"]:
            raise DeployError("containers restarted or were out of memory: %s" % report)

    def mark(self, report):
        """The marker the host would write, accepted by the guard it would be read by."""
        state = self.work / "state"
        state.mkdir()
        now = datetime.datetime.now(datetime.timezone.utc)
        (state / "deadline.json").write_text(json.dumps({"launched": now.isoformat()}))
        stacks.write_marker(state, report, now)
        if not deadline.healthy(state, stacks.launched(state)):
            raise DeployError("the health marker is not accepted")

    # -------------------------------------------------------------- business
    def passed(self, what):
        results, e2e.C.results = e2e.C.results, []
        counts = {s: sum(r[1] == s for r in results) for s in ("PASS", "FAIL", "SKIPPED")}
        self.report[what] = {"counts": counts, "steps": ["%s %s: %s" % (r[1], r[0], str(r[2])[:300]) for r in results]}
        self.report[what]["seconds"], e2e.C.durations = e2e.C.durations, {}
        print("%s: %s" % (what, counts), flush=True)
        if not results or counts["PASS"] != len(results):
            raise DeployError("%s: %s" % (what, counts))

    def checkout(self):
        C = e2e.C
        C.attached, C.proxy = True, lambda path, body, headers: self.ask(path, body, headers)
        C.project, C.running, C.started = stacks.PROJECT, set(e2e.PORTS), time.time()
        C.rid, C.vdir = secrets.token_hex(3), str(self.work / "e2e")
        os.makedirs(C.vdir, mode=0o700)
        write_private(os.path.join(C.vdir, "synthetic.env"), self.secrets.read_text(), 0o600)
        e2e.run(types.SimpleNamespace(mode="all"), time.time() + 900)
        self.refusals()
        self.passed("checkout")
        e = e2e.C
        self.kept = {k: getattr(e, k) for k in ("buyer_mail", "pw", "order", "key", "place", "addr")}

    def refusals(self):
        """What must be refused: callers without a token, and a buyer acting as a seller."""
        def refused(service, query, variables=None, token=None):
            code, d = e2e.gql(service, query, variables, token, expect_errors=True)
            data = d.get("data") or {}
            # that message exactly: a misspelt field or an internal failure is an error too, but refuses nothing
            e2e.check([x.get("message") for x in d.get("errors") or []] == ["Access Denied"],
                      "%s was not refused (HTTP %s)" % (query, code))
            e2e.check(not any(data.values()), "%s returned data" % query)

        def anonymous():
            refused("order", "{findAllOrders{id}}")
            refused("cart", "{getCart{id}}")
            refused("seller", "{sellerDashboard{totalOrders}}")
            refused("notification", "{findAllNotifications{message}}")
            return "orders, cart, dashboard and notifications refused without a token"

        def buyer():
            refused("catalog", "mutation($r:CreateCategoryRequest!){createCategory(request:$r){id}}",
                    {"r": {"name": "not allowed " + e2e.C.rid, "description": "synthetic"}}, e2e.C.buyer_tok)
            return "a buyer cannot create a category"

        e2e.step("N4 negative: anonymous requests are refused", anonymous)
        e2e.step("N5 negative: a buyer cannot write to the catalog", buyer)

    def image_url(self, url):
        """Fetch a presigned URL from the SIMULATED S3, which is published on this machine."""
        parts = urllib.parse.urlsplit(url)
        connection = http.client.HTTPConnection(IP, 19090, timeout=20)
        try:
            connection.request("GET", "%s?%s" % (parts.path, parts.query), headers={"Host": parts.netloc})
            answer = connection.getresponse()
            if answer.status != 200:
                raise DeployError("the simulated S3 answered %d" % answer.status)
            if answer.headers.get("Content-Type") != "image/png":
                raise DeployError("the simulated S3 returned another content type than the upload's")
            return answer.read()
        finally:
            connection.close()

    def create_demo_data(self):
        """The same program the owner runs against the instance (deploy/demo.py)."""
        self.demo = demo.Demo(self.ask, fetch=self.image_url)
        self.state = self.demo.create()
        self.report["image"] = dict(self.demo.timings, contentType="image/png", bytes=len(demo.PNG), s3="SIMULATED")

    def recover(self):
        e2e.C.rid = secrets.token_hex(3)  # its accounts are named after the run id, and the checkout's exist
        try:
            recovery.scenarios()
        finally:
            self.report["duplicateDelivery"] = getattr(e2e.C, "duplicate", {})
        self.passed("recovery")

    def existing_data(self, label):
        """Everything made earlier is still there and behaves; then one more order on this release."""
        k = self.kept
        _, d = e2e.gql("auth", "mutation($r:LoginRequest){login(request:$r){token}}",
                       {"r": {"email": k["buyer_mail"], "password": k["pw"]}})
        _, d = e2e.gql("order", k["place"], {"r": k["addr"], "k": k["key"]}, d["data"]["login"]["token"])
        if str(d["data"]["placeOrder"]["id"]) != str(k["order"]):
            raise DeployError("%s: the first checkout's idempotency key no longer returns its order" % label)
        self.demo.verify(self.state)
        began = time.monotonic()
        self.demo.order(self.state)
        self.report.setdefault("orderSeconds", {})[label] = round(time.monotonic() - began, 1)
        self.report.setdefault("existingData", []).append(
            "%s: %d orders, idempotency keys, logins, notifications, dashboard, image (SIMULATED S3)"
            % (label, len(self.state["orders"])))

    def require_auth_limit(self):
        query = 'mutation{a:login(request:{email:"x@example.test",password:"y"}){userId} ' \
                'b:login(request:{email:"x@example.test",password:"y"}){userId}}'
        _, document = e2e.gql("auth", query, expect_errors=True)
        if not any("complexity" in e.get("message", "") for e in document.get("errors") or []):
            raise DeployError("two logins in one request were not refused")
        self.report["authOperationLimit"] = "PASS on the upgrade release"

    def automatic_restore(self, baseline, upgrade):
        """A real upgrade that is made to fail after it was verified, handled by the host's own code (host.operate):
        it must put the baseline back. The machine's parts (secrets, registry login) are replaced."""
        state, run = self.work / "state", self.work / "run"
        (run / "env").mkdir(parents=True)
        now = datetime.datetime.now(datetime.timezone.utc)
        (state / "deadline.json").write_text(json.dumps({"launched": now.isoformat()}))  # a launch that just began
        stacks.write_marker(state, self.report["phases"][0], now)
        write_private(str(state / "deployment.json"),
                      json.dumps({"status": "ready", "current": baseline, "previous": upgrade}), 0o600)
        real = stacks.Stack.deploy

        def failing(stack, manifest, variables, ask):
            report = real(stack, manifest, variables, ask)
            if manifest["releaseTag"] == upgrade["releaseTag"]:
                raise DeployError("injected: fail after the upgrade was verified")
            return report

        files = host.FILES + ("scripts/rehearsal/compose.rehearsal.yml",)
        self.sampler.phase = "automatic restore"
        began = time.monotonic()
        with mock.patch.multiple(host, STATE=state, RUN=run, FILES=files, BUCKET=BUCKET,
                                 prepare=lambda command, ip=None: ("unused", IP, str(self.secrets)),
                                 registry_login=lambda account, directory: self.a.registry,
                                 compose_environment=lambda login: self.stack.env), \
                mock.patch.object(host.tls, "TLS", self.work / "tls"), \
                mock.patch.object(stacks.Stack, "deploy", failing):
            report, succeeded = host.operate("deploy", upgrade, say=lambda text: print(text, flush=True))
            after = host.load_state()
        outcome = {"seconds": round(time.monotonic() - began), "failed": report.get("failed"),
                   "restoreFailed": report.get("restoreFailed"), "restored": report.get("restored"),
                   "state": [after.get("status"), (after.get("current") or {}).get("releaseTag")]}
        self.report["automaticRestore"] = outcome
        data = (outcome["restored"] or {}).get("data") or {}
        if succeeded or "injected" not in str(outcome["failed"]) or not data.get("tables") or data.get("lost") \
                or outcome["state"] != ["ready", baseline["releaseTag"]] \
                or not deadline.healthy(state, stacks.launched(state)):
            raise DeployError("the automatic restore did not happen as required: %s" % outcome)
        self.stack.require_images(stacks.image_variables(baseline, self.a.registry))
        self.existing_data("after the automatic restore")

    def observer_summary(self):
        seen = e2e.C.observations
        return {"observations": len(seen), "records": sum(o["records"] for o in seen),
                "seconds": round(sum(o["offsetsSeconds"] + o["readSeconds"] for o in seen), 1), "detail": seen}

    def run(self):
        baseline, upgrade = host.validated(self.a.baseline), host.validated(self.a.upgrade)
        self.sampler.start()
        self.mark(self.switch("baseline", baseline))
        self.checkout()
        self.create_demo_data()
        self.rotate("baseline", baseline)
        self.recover()
        self.host_checks("after the recovery scenarios", baseline)
        self.settle()
        self.switch("upgrade", upgrade)
        self.require_auth_limit()
        self.existing_data("after the upgrade")
        self.rotate("upgrade", upgrade)
        self.settle()
        self.switch("rollback", baseline)
        self.existing_data("after the rollback")
        self.host_checks("after the rollback", baseline)
        self.settle()
        self.automatic_restore(baseline, upgrade)
        self.host_checks("after the automatic restore", baseline)
        self.require_host_checks()
        self.require_nothing_secret_in_the_evidence()
        self.report["result"] = "PASS"


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    for name in ("--registry", "--baseline", "--upgrade", "--out"):
        p.add_argument(name, required=True)
    a = p.parse_args()
    if os.environ.get("GITHUB_ACTIONS") != "true":
        sys.exit("refusing to run outside a CI runner: it creates containers and volumes and writes under /run")
    out = pathlib.Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        rehearsal, began = None, time.monotonic()
        try:
            os.chmod(tmp, 0o755)
            rehearsal = Rehearsal(a, pathlib.Path(tmp))
            rehearsal.run()
        except Exception as e:  # whatever failed, its diagnostics are kept
            if rehearsal:
                rehearsal.report["result"] = "FAIL: %s: %s" % (type(e).__name__, e)
                text = rehearsal.stack.diagnostics()
                print(text, flush=True)
                (out / "diagnostics.txt").write_text(text + "\n")
            sys.exit("FAILED: %s: %s" % (type(e).__name__, e))
        finally:
            if rehearsal:
                rehearsal.sampler.stopped.set()
                rehearsal.report["peaks"] = rehearsal.sampler.peaks
                rehearsal.report["averages"] = rehearsal.sampler.averages()
                rehearsal.report["kafkaObserver"] = rehearsal.observer_summary()
                rehearsal.report["totalSeconds"] = round(time.monotonic() - began)
                (out / "rehearsal.json").write_text(json.dumps(rehearsal.report, indent=1) + "\n")
                try:  # this project's containers, network and volumes; the runner is discarded anyway
                    rehearsal.stack.compose("down", "-v", "--remove-orphans", timeout=300)
                except DeployError as e:
                    print("cleanup: %s" % e)
    print("OK: rehearsal passed")


if __name__ == "__main__":
    main()
