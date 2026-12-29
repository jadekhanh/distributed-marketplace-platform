#!/usr/bin/env python3
"""
CI runners only: the whole demonstration without AWS, with the deployment code the instance runs (deploy/stack.py).

  deploy the baseline release -> HTTPS through nginx with a temporary CA -> checkout, demo data with an image
  (SIMULATED S3), recovery scenarios F1-F8 -> upgrade -> check identity and data -> roll back -> check them again -> remove everything

  rehearse.py --registry localhost:5000 --baseline M2.json --upgrade M3.json --out DIR

Credentials are random and discarded with the runner. The registry must already hold both releases (load_images.py).
"""
import argparse, datetime, http.client, json, os, pathlib, secrets, subprocess, sys, tempfile, time, types, urllib.parse

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "deploy"))
sys.path.insert(0, str(HERE.parent / "validation"))
import deadline, demo, host, render_env, stack as stacks, tls  # noqa: E402
import e2e_checkout as e2e, e2e_recovery as recovery  # noqa: E402
from common import DeployError, write_private  # noqa: E402
from parameters import parameters  # noqa: E402

BUCKET = "synthetic-rehearsal-bucket"
IP = "127.0.0.1"
CREDENTIALS = pathlib.Path("/run/marketplace/aws/credentials")  # where docker-compose.aws.yml mounts from


class Rehearsal:
    def __init__(self, a, work):
        self.a, self.work = a, work
        self.report = {"started": datetime.datetime.now(datetime.timezone.utc).isoformat(), "s3": "SIMULATED",
                       "phases": []}
        tls.private_ca(IP, work / "tls", None)
        os.chmod(work / "tls", 0o755)  # synthetic key; the proxy's user is not the runner's
        for f in (work / "tls").iterdir():
            os.chmod(f, 0o644)
        (work / "acme").mkdir()
        self.cafile = str(work / "tls" / "ca.pem")
        self.secrets = work / "secrets.env"
        values = {name: secrets.token_hex(24) for name in parameters().values()}
        write_private(str(self.secrets), render_env.render(values), 0o600)
        write_private(str(CREDENTIALS),
                      "[default]\naws_access_key_id = synthetic\naws_secret_access_key = synthetic\n", 0o444)
        self.images = work / "images.env"
        env = {k: os.environ[k] for k in ("PATH", "HOME") if k in os.environ}
        env.update(MARKETPLACE_TLS_DIR=str(work / "tls"), MARKETPLACE_ACME_DIR=str(work / "acme"), PROXY_BIND=IP)
        files = [ROOT / f for f in host.FILES] + [HERE / "compose.rehearsal.yml"]
        self.stack = stacks.Stack(ROOT, files, [self.secrets, self.images], env=env)
        self.ask = lambda path, body, headers=None: stacks.call(IP, path, body, headers, cafile=self.cafile)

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
        report = self.stack.deploy(manifest, variables, self.ask)
        report["phase"] = name
        report["memory"] = self.stack.run(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}}"],
                                          check=False).splitlines()
        self.report["phases"].append(report)
        if name != "baseline" and not report.get("data", {}).get("unchanged"):
            raise DeployError("%s: existing data changed or was not compared: %s" % (name, report.get("data")))
        return report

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
        bad = [r for r in e2e.C.results if r[1] != "PASS"]
        if bad or not e2e.C.results:
            raise DeployError("%s: %d step(s) did not pass" % (what, len(bad)))
        self.report[what] = ["%s %s" % (r[1], r[0]) for r in e2e.C.results]
        e2e.C.results = []

    def checkout(self):
        C = e2e.C
        C.attached, C.proxy = True, lambda path, body, headers: self.ask(path, body, headers)
        C.project, C.running, C.started = stacks.PROJECT, set(e2e.PORTS), time.time()
        C.rid, C.vdir = secrets.token_hex(3), str(self.work / "e2e")
        os.makedirs(C.vdir, mode=0o700)
        write_private(os.path.join(C.vdir, "synthetic.env"), self.secrets.read_text(), 0o600)
        e2e.run(types.SimpleNamespace(mode="all"), time.time() + 900)
        self.passed("checkout")
        e = e2e.C
        self.kept = {k: getattr(e, k) for k in ("buyer_mail", "pw", "order", "key", "place", "addr")}

    def image_url(self, url):
        """Fetch a presigned URL from the SIMULATED S3, which is published on this machine."""
        parts = urllib.parse.urlsplit(url)
        connection = http.client.HTTPConnection(IP, 19090, timeout=20)
        try:
            connection.request("GET", "%s?%s" % (parts.path, parts.query), headers={"Host": parts.netloc})
            answer = connection.getresponse()
            if answer.status != 200:
                raise DeployError("the simulated S3 answered %d" % answer.status)
            return answer.read()
        finally:
            connection.close()

    def create_demo_data(self):
        """The same program the owner runs against the instance (deploy/demo.py)."""
        self.demo = demo.Demo(self.ask, fetch=self.image_url)
        self.state = self.demo.create()

    def recover(self):
        recovery.scenarios()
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
        self.demo.order(self.state)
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

    def run(self):
        baseline, upgrade = host.validated(self.a.baseline), host.validated(self.a.upgrade)
        self.mark(self.switch("baseline", baseline))
        self.checkout()
        self.create_demo_data()
        self.recover()
        self.settle()
        self.switch("upgrade", upgrade)
        self.require_auth_limit()
        self.existing_data("after the upgrade")
        self.settle()
        self.switch("rollback", baseline)
        self.existing_data("after the rollback")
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
        rehearsal = None
        try:
            os.chmod(tmp, 0o755)
            rehearsal = Rehearsal(a, pathlib.Path(tmp))
            rehearsal.run()
        except (DeployError, e2e.StepFail, OSError, KeyError, TypeError, subprocess.SubprocessError) as e:
            if rehearsal:
                rehearsal.report["result"] = "FAIL: %s: %s" % (type(e).__name__, e)
                print(rehearsal.stack.diagnostics(), flush=True)
            sys.exit("FAILED: %s: %s" % (type(e).__name__, e))
        finally:
            if rehearsal:
                (out / "rehearsal.json").write_text(json.dumps(rehearsal.report, indent=1) + "\n")
                try:  # this project's containers, network and volumes; the runner is discarded anyway
                    rehearsal.stack.compose("down", "-v", "--remove-orphans", timeout=300)
                except DeployError as e:
                    print("cleanup: %s" % e)
    print("OK: rehearsal passed")


if __name__ == "__main__":
    main()
