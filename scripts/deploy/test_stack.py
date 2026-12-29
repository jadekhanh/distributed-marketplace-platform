"""Deployment, rollback, health marker and rehearsal helpers. Docker, AWS and the proxy are stand-ins; no network."""
import argparse, base64, contextlib, copy, datetime, io, json, pathlib, struct, subprocess, sys, tempfile, threading
import unittest, zlib
import urllib.request
from unittest import mock

import deadline, demo, deploy, host, stack as stacks
from common import DeployError
from test_certificate import live_run
from test_infra import LAUNCH, RUN, minutes, quiet

ROOT = stacks.pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts" / "rehearsal"))
import image_scan, rehearse, s3_double  # noqa: E402
import e2e_checkout as e2e  # noqa: E402  (rehearse puts scripts/validation on the path)

R2 = json.loads((ROOT / "deploy/aws/releases/aws-release-2.json").read_text())
R3 = copy.deepcopy(R2)
R3.update(releaseTag="aws-release/3", commit="3" * 40)
for i, service in enumerate(R3["services"]):
    service.update(tag="sha-" + "3" * 40, digest="sha256:" + ("%x" % i) * 64)
REGISTRY = "registry.invalid"


class FakeDocker:
    """Containers as `docker inspect` would describe them, changed by `compose up`."""
    def __init__(self, variables):
        self.variables, self.commands, self.containers = variables, [], {}
        self.broken, self.data = set(), {"marketplace_order.orders": (1, "7")}
        self.offsets = {"g order-placed 0": 4}

    def __call__(self, command, timeout=120, check=True, input=None):
        self.commands.append(command)
        if command[:2] == ["docker", "inspect"]:
            return json.dumps([self.containers[i] for i in command[2:]])
        if command[:2] == ["docker", "stats"] or command[0] == "df":
            return "x 1MiB\n"
        args = command[command.index("-p") + 2:]
        while args[0].startswith("--") or args[0] == "-f":
            args = args[2:]
        if args[0] == "ps":
            return "\n".join(self.containers)
        if args[0] == "up":
            for s in args[3:]:
                image = self.variables.get(s.replace("-", "_").upper() + "_IMAGE", "infra")
                state = {"Status": "exited" if s == "kafka-init" else "running", "ExitCode": 0,
                         "Health": {"Status": "unhealthy" if s in self.broken else "healthy"}}
                self.containers[s] = {"Config": {"Labels": {"com.docker.compose.service": s}, "Image": image},
                                      "State": state, "RestartCount": 0}
            return ""
        if args[0] == "exec" and "mysql" in args:
            if "information_schema" in input:
                return "\n".join(sorted(self.data))
            if input.startswith("CHECKSUM"):
                return "".join("%s\t%s\n" % (t, v[1]) for t, v in self.data.items() if t in input)
            if "CRC32" in input:  # for outbox tables the fake's second value stands for the content, not the status
                return "".join("%s\t%s\n" % (t, v[1]) for t, v in self.data.items() if t.endswith(".outbox_events"))
            return "".join("%s\t%d\n" % (t, v[0]) for t, v in self.data.items())
        if args[0] == "exec":
            return "GROUP TOPIC PARTITION CURRENT-OFFSET\n" + "".join(
                "%s %d 9 0\n" % (k, v) for k, v in self.offsets.items()) + "g idle 0 - - -\n"
        if args[0] == "logs":
            return "boot\npassword=hunter2secret\n"
        return ""


class Clock:
    def __init__(self):
        self.now = 0

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


def proxy(commit, release="aws-release/3", statuses=None):
    def ask(path, body, headers=None):
        query = json.loads(body).get("query") if body != "{}" else None
        if path in ("/inventory/graphql", "/payment/graphql", "/catalog/actuator/health"):
            return (statuses or {}).get(path, 404), b""
        data = {"{__typename}": {"__typename": "Query"}, "{categories{id}}": {"categories": []},
                "{platformRelease}": {"platformRelease": commit}}[query]
        if query == "{platformRelease}" and release == "aws-release/2":
            return 200, json.dumps({"errors": [{"message": "Field 'platformRelease' is undefined"}]}).encode()
        return (statuses or {}).get(path, 200), json.dumps({"data": data}).encode()
    return ask


def made(release):
    variables = stacks.image_variables(release, REGISTRY)
    docker, clock = FakeDocker(variables), Clock()
    stack = stacks.Stack(ROOT, ["a.yml"], ["e"], say=quiet, sleep=clock.sleep, clock=clock)
    stack.run = docker
    return stack, docker, variables


class Deploying(unittest.TestCase):
    def test_services_start_in_dependency_order_and_images_are_digests(self):
        stack, docker, variables = made(R3)
        report = stack.deploy(R3, variables, proxy(R3["commit"]))
        ups = [c[c.index("--no-build") + 1:] for c in docker.commands if "up" in c]
        self.assertEqual([list(g) for g in stacks.GROUPS], ups)
        self.assertEqual(sorted(stacks.SERVICES), sorted(report["images"]))
        self.assertTrue(all(v.startswith(REGISTRY + "/marketplace/") and "@sha256:" in v
                            for k, v in variables.items() if k.endswith("_SERVICE_IMAGE")))
        self.assertLess(docker.commands.index(next(c for c in docker.commands if "pull" in c)),
                        docker.commands.index(next(c for c in docker.commands if "up" in c)))
        self.assertNotIn("data", report)  # nothing ran before, so there is nothing to compare
        self.assertFalse([c for c in docker.commands if "down" in c or "-v" in c])

    def test_a_replacement_compares_the_data_and_names_what_changed(self):
        stack, docker, variables = made(R2)
        stack.deploy(R2, variables, proxy(R2["commit"], "aws-release/2"))
        docker.variables = stacks.image_variables(R3, REGISTRY)
        self.assertTrue(stack.deploy(R3, docker.variables, proxy(R3["commit"]))["data"]["unchanged"])
        real = stack.start

        def lose(timings):
            real(timings)
            docker.data["marketplace_order.orders"] = (0, "0")
            docker.offsets["g order-placed 0"] = 0
        stack.start = lose
        data = stack.deploy(R3, docker.variables, proxy(R3["commit"]))["data"]
        self.assertEqual((False, ["marketplace_order.orders"], ["g order-placed 0"]),
                         (data["unchanged"], data["changedTables"], data["changedOffsets"]))
        self.assertEqual(["marketplace_order.orders", "g order-placed 0"], data["lost"])

    def test_traffic_is_a_change_and_only_missing_data_is_a_loss(self):
        before = {"tables": {"a": [2, "1"], "b": [1, "1"]}, "offsets": {"g t 0": 4, "g t 1": 4}}
        grown = {"tables": {"a": [3, "2"], "b": [1, "1"]}, "offsets": {"g t 0": 9, "g t 1": 4, "n t 0": 1}}
        result = stacks.compare(before, grown)
        self.assertEqual((False, ["a"], []), (result["unchanged"], result["changedTables"], result["lost"]))
        gone = {"tables": {"a": [2, "1"]}, "offsets": {"g t 0": 3}}
        self.assertEqual(["b", "g t 0", "g t 1"], stacks.compare(before, gone)["lost"])

    def test_outbox_tables_are_compared_without_the_relay_s_bookkeeping(self):
        stack, docker, _ = made(R3)
        docker.data["marketplace_order.outbox_events"] = (1, "55")
        self.assertEqual([1, "55"], stack.snapshot()["tables"]["marketplace_order.outbox_events"])
        queries = [c for c in docker.commands if "mysql" in c]
        self.assertEqual(4, len(queries))  # tables, counts, checksums, outbox content
        for column in ("status", "attempts", "published_at", "claimed", "next_attempt_at"):
            self.assertNotIn(column, stacks.OUTBOX_CONTENT)
        for column in ("event_id", "payload", "topic"):
            self.assertIn(column, stacks.OUTBOX_CONTENT)

    def test_a_refused_connection_or_unreadable_answer_is_a_deployment_failure(self):
        for error in (ConnectionRefusedError(), stacks.ssl.SSLError("x"), stacks.http.client.BadStatusLine("x")):
            stack, _, variables = made(R3)
            with self.subTest(type(error).__name__), self.assertRaisesRegex(DeployError, "while deploying"):
                stack.deploy(R3, variables, mock.Mock(side_effect=error))

    def test_a_replacement_whose_data_could_not_be_read_first_says_so(self):
        stack, docker, variables = made(R3)
        stack.deploy(R3, variables, proxy(R3["commit"]))
        docker.containers["mysql"]["State"]["Health"] = {"Status": "unhealthy"}
        self.assertEqual({"compared": False}, stack.deploy(R3, variables, proxy(R3["commit"]))["data"])

    def test_each_way_of_not_being_ready_fails(self):
        cases = {
            "not healthy in time": lambda s, d, v: d.broken.add("cart-service"),
            "not running the release's image": lambda s, d, v: setattr(d, "variables", dict(v, ORDER_SERVICE_IMAGE="x@sha256:0")),
            "kafka-init failed": lambda s, d, v: setattr(s, "start", lambda t: s.wait(("kafka-init",))) or
            d.containers.update({"kafka-init": {"Config": {"Labels": {"com.docker.compose.service": "kafka-init"},
                                 "Image": "i"}, "State": {"Status": "exited", "ExitCode": 1}}}),
        }
        for message, spoil in cases.items():
            with self.subTest(message):
                stack, docker, variables = made(R3)
                spoil(stack, docker, variables)
                with self.assertRaisesRegex(DeployError, message):
                    stack.deploy(R3, variables, proxy(R3["commit"]))

    def test_running_is_not_enough_and_restarts_and_oom_fail_at_once(self):
        for change, message in (({"RestartCount": 3}, "restarting"), ({"oom": True}, "memory")):
            stack, docker, variables = made(R3)
            stack.start({})
            c = docker.containers["auth-service"]
            seen = []

            def later(command, **kwargs):
                if command[:2] == ["docker", "inspect"]:
                    seen.append(1)
                    if len(seen) > 1:
                        c["State"]["OOMKilled"] = change.get("oom", False)
                        c["RestartCount"] = change.get("RestartCount", 0)
                return docker(command, **kwargs)
            stack.run = later
            c["State"]["Health"] = {"Status": "starting"}
            with self.assertRaisesRegex(DeployError, message):
                stack.wait(("auth-service",))

    def test_the_functional_check_needs_every_route_the_revision_and_closed_internal_paths(self):
        commit = R3["commit"]
        self.assertEqual(commit, stacks.functional_check(proxy(commit), "aws-release/3", commit))
        self.assertIn("absent", stacks.functional_check(proxy(commit, "aws-release/2"), "aws-release/2", commit))
        for name, ask in {
            "wrong revision": proxy("4" * 40),
            "revision absent on a release that has it": proxy(commit, "aws-release/2"),
            "a route down": proxy(commit, statuses={"/order/graphql": 502}),
            "inventory exposed": proxy(commit, statuses={"/inventory/graphql": 200}),
        }.items():
            with self.subTest(name), self.assertRaises(DeployError):
                stacks.functional_check(ask, "aws-release/3", commit)

    def test_diagnostics_are_redacted_and_never_raise(self):
        stack, docker, _ = made(R3)
        docker.broken.add("cart-service")
        with self.assertRaises(DeployError):
            stack.start({})
        text = stack.diagnostics()
        self.assertIn("cart-service: running health=unhealthy", text)
        self.assertNotIn("hunter2secret", text)
        stack.run = mock.Mock(side_effect=OSError)
        self.assertIn("incomplete", stack.diagnostics())

    def test_releases_that_must_not_be_deployed(self):
        infrastructure = R2["infrastructureImages"]
        stacks.check_release(R2, infrastructure)
        for bad in (dict(R2, releaseTag="aws-release/1"), dict(R2, infrastructureImages={})):
            with self.assertRaises(DeployError):
                stacks.check_release(bad, infrastructure)


class Marker(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = pathlib.Path(tmp.name)
        (self.state / "deadline.json").write_text(json.dumps({"launched": LAUNCH.isoformat()}))

    def test_it_is_written_only_inside_45_minutes_and_counts_only_for_this_launch(self):
        report = {"release": "aws-release/2", "commit": "c"}
        with self.assertRaisesRegex(DeployError, "too late"):
            stacks.write_marker(self.state, report, LAUNCH + minutes(45))
        self.assertFalse((self.state / "healthy").exists())
        stacks.write_marker(self.state, report, LAUNCH + minutes(20))
        self.assertTrue(deadline.healthy(self.state, LAUNCH))
        self.assertFalse(deadline.healthy(self.state, LAUNCH + minutes(1)))
        self.assertIn("110", deadline.reason_to_stop(LAUNCH + minutes(110), LAUNCH, True))

    def test_the_time_budget(self):
        self.assertEqual(40 * 60, host.budget(False, LAUNCH, LAUNCH))
        self.assertEqual(15 * 60, host.budget(True, LAUNCH, LAUNCH + minutes(30)))
        self.assertEqual(15 * 60, host.budget(True, LAUNCH, LAUNCH + minutes(69.9)))  # ends by minute 85
        for marked, minute in ((False, 39), (False, 50), (True, 70), (True, 89), (True, 100)):
            with self.assertRaises(DeployError):
                host.budget(marked, LAUNCH, LAUNCH + minutes(minute))


class OnTheHost(unittest.TestCase):
    """host.operate with the machine replaced; Stack.deploy is the thing that fails or not."""
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = pathlib.Path(tmp.name)
        (self.state / "env").mkdir()
        now = datetime.datetime.now(datetime.timezone.utc)
        (self.state / "deadline.json").write_text(json.dumps({"launched": (now - minutes(5)).isoformat()}))
        self.deployed, self.fail, self.schema = [], set(), mock.Mock()

        def fake(stack, manifest, variables, ask):
            self.deployed.append(manifest["releaseTag"])
            if manifest["releaseTag"] in self.fail:
                raise DeployError("not healthy in time: cart-service")
            return {"release": manifest["releaseTag"], "commit": manifest["commit"]}

        for p in (mock.patch.multiple(host, STATE=self.state, RUN=self.state,
                                      prepare=lambda run, ip=None: ("0" * 12, "127.0.0.1", "s"),
                                      registry_login=lambda a, d: REGISTRY),
                  mock.patch.object(host, "require_same_migrations", lambda m, s: self.schema(m, s)),
                  mock.patch.object(stacks.Stack, "deploy", fake),
                  mock.patch.object(stacks.Stack, "diagnostics", lambda s: "states"),
                  mock.patch.object(stacks.Stack, "run", lambda s, *a, **k: "")):
            p.start()
            self.addCleanup(p.stop)

    def operate(self, action, manifest=None):
        return host.operate(action, manifest, say=quiet)

    def marked(self):
        return deadline.healthy(self.state, stacks.launched(self.state))

    def test_deploy_upgrade_and_rollback(self):
        report, ok = self.operate("deploy", R2)
        self.assertEqual((True, "written", True), (ok, report["marker"], self.marked()))
        with self.assertRaisesRegex(DeployError, "no earlier release"):
            self.operate("rollback")
        report, ok = self.operate("deploy", R3)
        self.assertEqual((True, "already present"), (ok, report["marker"]))
        report, ok = self.operate("rollback")
        self.assertEqual((True, "aws-release/2", ["aws-release/2", "aws-release/3", "aws-release/2"]),
                         (ok, report["release"], self.deployed))
        self.assertEqual("aws-release/3", host.load_state()["previous"]["releaseTag"])

    def test_a_failed_first_deployment_leaves_no_marker_even_over_a_stale_one(self):
        (self.state / "healthy").write_text('{"launched": "2020-01-01T00:00:00+00:00"}')
        self.fail = {"aws-release/2"}
        report, ok = self.operate("deploy", R2)
        self.assertEqual((False, False), (ok, (self.state / "healthy").exists()))
        self.assertEqual(["aws-release/2"], self.deployed)
        self.assertEqual(1, len(list(self.state.glob("diagnostics-*.txt"))))
        self.assertEqual("failed", host.load_state()["status"])

    def test_a_failed_upgrade_puts_the_previous_release_back(self):
        self.operate("deploy", R2)
        self.fail = {"aws-release/3"}
        report, ok = self.operate("deploy", R3)
        self.assertEqual((False, "aws-release/2"), (ok, report["restored"]["release"]))
        state = host.load_state()
        self.assertEqual(("ready", "aws-release/2"), (state["status"], state["current"]["releaseTag"]))
        self.assertTrue(self.marked())
        self.fail = {"aws-release/3", "aws-release/2"}
        report, ok = self.operate("deploy", R3)
        self.assertIn("restoreFailed", report)
        self.assertEqual("failed", host.load_state()["status"])
        self.fail = set()
        self.assertTrue(self.operate("deploy", R2)[1])  # and it can be repaired by running it again

    def launched(self, minutes_ago):
        """The same launch and its marker, as if this much time had passed."""
        start = (datetime.datetime.now(datetime.timezone.utc) - minutes(minutes_ago)).isoformat()
        for name in ("deadline.json", "healthy"):
            data = json.loads((self.state / name).read_text())
            data["launched"] = start
            (self.state / name).write_text(json.dumps(data))

    def stalling(self, tags, seconds=30):
        """Stack.deploy that waits far beyond any budget for these releases."""
        inner = stacks.Stack.deploy

        def fake(stack, manifest, *args):
            if manifest["releaseTag"] in tags:
                self.deployed.append(manifest["releaseTag"])
                stacks.time.sleep(seconds)
            return inner(stack, manifest, *args)
        return mock.patch.object(stacks.Stack, "deploy", fake)

    def test_no_replacement_or_rollback_starts_after_minute_70(self):
        self.operate("deploy", R2)
        self.operate("deploy", R3)
        self.launched(70)
        before = host.load_state()
        for action, manifest in (("deploy", R2), ("rollback", None)):
            with self.subTest(action), self.assertRaisesRegex(DeployError, "minute 70"):
                self.operate(action, manifest)
        self.assertEqual((before, 2), (host.load_state(), len(self.deployed)))

    def test_a_late_failure_restores_only_inside_minute_93(self):
        self.operate("deploy", R2)
        self.launched(69)
        self.fail, ends = {"aws-release/3"}, []
        inner = stacks.Stack.deploy

        def timed(stack, *args):
            start = stacks.launched(self.state)
            ends.append(((datetime.datetime.now(datetime.timezone.utc) - start).total_seconds()
                         + stack.deadline - stacks.time.monotonic()) / 60)
            return inner(stack, *args)
        with mock.patch.object(stacks.Stack, "deploy", timed):
            self.operate("deploy", R3)
        self.assertLessEqual(ends[0], 84.1)
        self.assertLessEqual(ends[1], 92)
        # the arithmetic of the worst case: latest start, its whole budget, diagnostics, restore, diagnostics
        diagnostics = datetime.timedelta(seconds=host.DIAGNOSTIC_SECONDS)
        worst = host.REPLACE_STARTS_BEFORE + host.REPLACE_WITHIN + diagnostics
        self.assertLessEqual(host.REPLACE_STARTS_BEFORE + host.REPLACE_WITHIN, host.REPLACE_ENDS_BY)
        self.assertLessEqual(worst + datetime.timedelta(seconds=120), host.RESTORE_ENDS_BY - diagnostics)
        self.assertLess(host.RESTORE_ENDS_BY, deploy.COMMAND_ENDS)
        self.assertLess(deploy.COMMAND_ENDS + datetime.timedelta(seconds=75), datetime.timedelta(minutes=95))

    def test_an_exhausted_budget_skips_the_restore_and_says_so(self):
        self.operate("deploy", R2)
        self.fail = {"aws-release/3"}
        with mock.patch.object(host, "RESTORE_ENDS_BY", minutes(5)):
            report, ok = self.operate("deploy", R3)
        self.assertEqual((False, ["aws-release/2", "aws-release/3"]), (ok, self.deployed))
        self.assertIn("no time left", report["restoreFailed"])
        self.assertEqual(("failed", "aws-release/2"),
                         (host.load_state()["status"], host.load_state()["previous"]["releaseTag"]))

    def test_an_interrupted_restoration_can_be_repaired(self):
        self.operate("deploy", R2)
        self.fail = {"aws-release/3"}
        with self.stalling({"aws-release/2"}), mock.patch.object(host, "RESTORE_SECONDS", 120), \
                mock.patch.object(host, "within", self.shortened("deploying aws-release/2")):
            report, ok = self.operate("deploy", R3)
        self.assertIn("out of time while deploying aws-release/2", report["restoreFailed"])
        state = host.load_state()
        self.assertEqual(("failed", "aws-release/2"), (state["status"], state["previous"]["releaseTag"]))
        self.fail = set()
        self.assertTrue(self.operate("deploy", R2)[1])
        self.assertEqual("ready", host.load_state()["status"])

    def shortened(self, what, seconds=0.2):
        real = host.within
        return lambda given, doing: real(seconds if doing == what else given, doing)

    def test_a_hang_in_any_stage_ends_and_slow_diagnostics_do_not_block_the_restore(self):
        self.operate("deploy", R2)
        before = host.load_state()
        with mock.patch.object(host, "prepare", lambda run, ip=None: stacks.time.sleep(30)), \
                mock.patch.object(host, "within", self.shortened("preparing the host")), \
                self.assertRaisesRegex(DeployError, "preparing the host"):
            self.operate("deploy", R3)
        self.assertEqual(before, host.load_state())  # nothing was touched
        with self.stalling({"aws-release/3"}), \
                mock.patch.object(host, "within", self.shortened("deploying aws-release/3")), \
                mock.patch.object(host, "DIAGNOSTIC_SECONDS", 0.2), \
                mock.patch.object(stacks.Stack, "diagnostics", lambda s: stacks.time.sleep(30)):
            began = stacks.time.monotonic()
            report, ok = self.operate("deploy", R3)
        self.assertLess(stacks.time.monotonic() - began, 10)
        self.assertEqual((False, "aws-release/2"), (ok, report["restored"]["release"]))

    def test_the_alarm_passes_through_retry_loops_and_stops_the_child(self):
        began = stacks.time.monotonic()
        with self.assertRaisesRegex(DeployError, "out of time while testing"):
            with host.within(0.3, "testing"):
                for _ in range(3):
                    try:
                        subprocess.run(["sleep", "30"], check=True)
                    except Exception:
                        pass
        self.assertLess(stacks.time.monotonic() - began, 5)

    def test_restoring_has_its_own_short_budget(self):
        self.operate("deploy", R2)
        self.fail = {"aws-release/3"}
        deadlines = []
        inner = stacks.Stack.deploy

        def timed(stack, *args):
            deadlines.append(stack.deadline - stacks.time.monotonic())
            return inner(stack, *args)
        with mock.patch.object(stacks.Stack, "deploy", timed):
            self.operate("deploy", R3)
        self.assertGreater(deadlines[0], 800)
        self.assertLessEqual(deadlines[1], host.RESTORE_SECONDS)

    def test_a_refused_migration_check_changes_nothing(self):
        self.operate("deploy", R2)
        before = host.load_state()
        self.schema.side_effect = DeployError("different migrations")
        with self.assertRaisesRegex(DeployError, "migrations"):
            self.operate("deploy", R3)
        self.assertEqual((before, ["aws-release/2"], True), (host.load_state(), self.deployed, self.marked()))

    def test_the_report_of_a_failed_first_deployment_says_how_it_ends(self):
        self.fail = {"aws-release/2"}
        self.assertIn("powers off", self.operate("deploy", R2)[0]["termination"])


class Migrations(unittest.TestCase):
    """host.require_same_migrations against a real, throw-away git repository."""
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = pathlib.Path(tmp.name)
        self.git("init", "-q")
        self.one = self.commit("svc/src/main/resources/db/migration/V1__a.sql", "1")
        self.code = self.commit("svc/Code.java", "2")
        self.schema = self.commit("svc/src/main/resources/db/migration/V2__b.sql", "3")

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.root), "-c", "user.name=t", "-c", "user.email=t@example.test",
                               "-c", "commit.gpgsign=false", *args], check=True, capture_output=True, text=True).stdout

    def commit(self, path, text):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)
        self.git("add", "-A")
        self.git("commit", "-q", "-m", text)
        return self.git("rev-parse", "HEAD").strip()

    def require(self, new, **state):
        host.require_same_migrations({"commit": new}, {k: {"commit": v} for k, v in state.items()},
                                     root=self.root, url=str(self.root / "missing"))

    def test_only_identical_migrations_are_replaced(self):
        self.require(self.one)  # nothing deployed yet
        self.require(self.code, current=self.one, previous=self.code)
        for state in ({"current": self.one}, {"current": self.schema, "previous": self.code}):
            with self.subTest(state), self.assertRaisesRegex(DeployError, "different migrations"):
                self.require(self.schema if state["current"] == self.one else self.one, **state)

    def test_what_cannot_be_compared_is_refused(self):
        with self.assertRaisesRegex(DeployError, "could not fetch"):
            self.require("9" * 40, current=self.one)


class FromTheOwner(unittest.TestCase):
    minute = 20  # after the launch

    def git(self, **answers):
        def run(*args):
            answer = answers.get(args[0].replace("-", "_"), "")
            if isinstance(answer, Exception):
                raise answer
            return answer
        return run

    def test_only_committed_and_pushed_source(self):
        self.assertEqual("abc", deploy.reviewed_source(self.git(rev_parse="abc")))
        with self.assertRaisesRegex(DeployError, "uncommitted"):
            deploy.reviewed_source(self.git(status=" M x"))
        with self.assertRaisesRegex(DeployError, "push it"):
            deploy.reviewed_source(self.git(rev_parse="abc", merge_base=DeployError("no")))

    def test_the_manifest_must_be_its_tag_s_and_migrations_must_not_differ(self):
        with tempfile.NamedTemporaryFile("w", suffix=".json") as f:
            json.dump(R2, f)
            f.flush()
            deploy.check_manifest(f.name, self.git(rev_parse=R2["commit"]))
            with self.assertRaisesRegex(DeployError, "does not point"):
                deploy.check_manifest(f.name, self.git(rev_parse="9" * 40))
        deploy.check_schema("a", "b", self.git())
        with self.assertRaisesRegex(DeployError, "migrations"):
            deploy.check_schema("a", "b", self.git(diff="x/db/migration/V9.sql"))

    def test_the_host_command_carries_no_secret_or_account_and_pins_the_commit(self):
        command = deploy.host_command("a" * 40, "deploy", R2)
        self.assertEqual(0, subprocess.run(["sh", "-n"], input=command, text=True).returncode)
        self.assertIn('test "$(git rev-parse HEAD)" = ' + "a" * 40, command)
        self.assertNotRegex(command, r"(?i)password|secret|token|\b\d{12}\b|latest")
        encoded = command.split("echo ")[1].split(" |")[0]
        self.assertEqual(R2, json.loads(base64.b64decode(encoded)))
        self.assertLess(len(command), 8000)

    def execute(self, action, aws, record, output, manifest=None, evidence=None):
        aws.guard = output
        record["deadlines"]["launched"] = LAUNCH.isoformat()
        a = argparse.Namespace(action=action, run_id=RUN, evidence=evidence)
        with contextlib.redirect_stdout(io.StringIO()):
            return deploy.execute(aws, a, record, lambda: None, "a" * 40, manifest, quiet, lambda x, y: None,
                                  now=LAUNCH + minutes(self.minute))

    def test_history_advances_only_on_success_and_evidence_is_saved_without_identifiers(self):
        aws, record = live_run()
        line = lambda commit: ["account %s at 203.0.113.9" % ("123456789012"), "REPORT " + json.dumps({"commit": commit})]
        with tempfile.TemporaryDirectory() as tmp:
            self.execute("deploy", aws, record, line("r2"), R2, tmp)
            self.execute("deploy", aws, record, line("r3"), R3, tmp)
            self.assertEqual(["r2", "r3"], record["releases"])
            self.execute("rollback", aws, record, line("r2"), None, tmp)
            self.assertEqual(["r2"], record["releases"])
            with self.assertRaisesRegex(DeployError, "no earlier"):
                self.execute("rollback", aws, record, line("r2"), None, tmp)
            saved = "".join(p.read_text() for p in pathlib.Path(tmp, RUN).iterdir())
            self.assertIn("account ACCOUNT at ADDRESS", saved)
            self.assertNotIn("203.0.113.9", saved)
        limit = aws.did("send-command")[-1][3]["Parameters"]["executionTimeout"]
        self.assertEqual(["2400"], limit)

    def test_nothing_is_sent_late_and_a_command_cannot_outlive_minute_93_and_a_half(self):
        aws, record = live_run()
        sent = len(aws.did("send-command"))
        self.minute = 70
        for action, manifest in (("deploy", R2), ("rollback", None)):
            with self.subTest(action), self.assertRaisesRegex(DeployError, "minute 70"):
                self.execute(action, aws, record, [], manifest)
        self.assertEqual(sent, len(aws.did("send-command")))
        with tempfile.TemporaryDirectory() as tmp:
            self.execute("status", aws, record, [], None, tmp)  # looking stays possible
        self.assertEqual(33 * 60 + 30, deploy.command_seconds("deploy", record, LAUNCH + minutes(60)))
        with self.assertRaisesRegex(DeployError, "no launch time"):
            deploy.command_seconds("deploy", {}, LAUNCH)

    def test_waiting_ends_by_the_clock_even_when_the_calls_are_slow(self):
        aws, record = live_run()
        now = [0]

        def cloud(service, operation, *args, body=None):
            if operation == "send-command":
                return {"Command": {"CommandId": "c"}}
            now[0] += 60
            return {"Status": "InProgress"}
        with self.assertRaisesRegex(DeployError, "did not finish"):
            deploy.certificate.run_on_host(cloud, "i", "true", quiet, attempts=520, limit=100, wait=115,
                                           clock=lambda: now[0])
        self.assertEqual(120, now[0])
        record["deadlines"]["launched"] = LAUNCH.isoformat()
        with self.assertRaisesRegex(DeployError, "teardown"):
            deploy.certificate.issue(aws, RUN, record, False, quiet, now=LAUNCH + minutes(80))

    def test_a_missing_report_or_lost_data_is_not_a_success(self):
        aws, record = live_run()
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(DeployError, "without a readable report"):
                self.execute("deploy", aws, record, ["output cut off", "REPORT {\"comm"], R2, tmp)
            self.assertEqual([], record["releases"])
            report = {"commit": "r2", "data": {"unchanged": False, "lost": ["marketplace_order.orders"]}}
            with self.assertRaisesRegex(DeployError, "less than before: marketplace_order.orders"):
                self.execute("deploy", aws, record, ["REPORT " + json.dumps(report)], R2, tmp)
            self.assertEqual(["r2"], record["releases"])  # it is running all the same

    def test_an_open_port_80_stops_the_deployment(self):
        aws, record = live_run()
        aws.groups[0]["IpPermissions"].append(
            {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "IpRanges": [{"CidrIp": "0.0.0.0/0"}]})
        with self.assertRaisesRegex(DeployError, "--close"):
            self.execute("deploy", aws, record, [], R2)
        self.assertEqual(1, len(aws.did("send-command")))  # provisioning's own host check only
        with tempfile.TemporaryDirectory() as tmp:
            self.execute("status", aws, record, [], None, tmp)
        self.assertEqual(2, len(aws.did("send-command")))

    def test_without_apply_nothing_is_called(self):
        with mock.patch.object(deploy, "Cloud", side_effect=AssertionError), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            deploy.main(["deploy", "--run-id", RUN])
        self.assertIn("Nothing was called", out.getvalue())


class FakeMarketplace:
    """The public API as far as demo.py uses it, with orders that confirm at once."""
    def __init__(self):
        self.orders, self.keys, self.cart, self.image = [], {}, [], None

    def fetch(self, url):
        return self.image

    def ask(self, path, body, headers):
        if path.endswith("/images"):
            self.image = body.split(b"\r\n\r\n", 1)[1].rsplit(b"\r\n--B--", 1)[0]
            return 200, b"{}"
        request = json.loads(body)
        query, v = request["query"], request["variables"]
        if "placeOrder" in query:
            if v["k"] not in self.keys:
                self.keys[v["k"]] = len(self.orders) + 1
                self.orders.append(self.keys[v["k"]])
                self.cart = []
            data = {"placeOrder": {"id": self.keys[v["k"]], "status": "PENDING"}}
        elif "findById" in query:
            data = {"findById": {"status": "CONFIRMED"}}
        elif "sellerDashboard" in query:
            data = {"sellerDashboard": {"orders": [{"id": str(o)} for o in self.orders]}}
        elif "findAllNotifications" in query:
            data = {"findAllNotifications": [{"message": "order #%s" % o} for o in self.orders for _ in range(3)]}
        elif "addToCart" in query:
            self.cart = [1]
            data = {"addToCart": {"id": 1}}
        elif "getCart" in query:
            data = {"getCart": {"items": self.cart}}
        elif "product(id" in query:
            data = {"product": {"images": [{"url": "https://b.example/k?X-Amz-Signature=synthetic-signature"}]}}
        else:
            name = query.split("{", 1)[1].split("(")[0]
            data = {name: {"id": 7, "token": "synthetic-token"}}
        return 200, json.dumps({"data": data}).encode()


class DemoData(unittest.TestCase):
    def test_create_then_verify_then_a_new_order_without_printing_secrets(self):
        market, said = FakeMarketplace(), []
        d = demo.Demo(market.ask, market.fetch, said.append, quiet)
        state = d.create()
        d.verify(state)
        d.order(state)
        d.verify(state)
        self.assertEqual([1, 2], [o["id"] for o in state["orders"]])
        for secret in (state["password"], "synthetic-token", "synthetic-signature"):
            self.assertNotIn(secret, " ".join(said))

    def test_lost_data_is_noticed(self):
        for name, lose in {
            "idempotency": lambda m: m.keys.clear(),
            "notifications": lambda m: m.orders.clear(),
            "image": lambda m: setattr(m, "image", b"other"),
        }.items():
            with self.subTest(name):
                market = FakeMarketplace()
                d = demo.Demo(market.ask, market.fetch, quiet, quiet)
                state = d.create()
                lose(market)
                with self.assertRaises(DeployError):
                    d.verify(state)

    def test_the_state_file_stays_out_of_the_repository(self):
        with self.assertRaises(SystemExit) as raised:
            demo.main(["create", "--ip", "127.0.0.1", "--state", str(ROOT / "state.json")])
        self.assertIn("outside the repository", str(raised.exception))


class DemoImage(unittest.TestCase):
    def test_the_png_is_complete_and_every_checksum_is_right(self):
        """The catalog service decodes the whole file: a wrong CRC or zlib checksum is a 400."""
        self.assertEqual(b"\x89PNG\r\n\x1a\n", demo.PNG[:8])
        at, chunks = 8, []
        while at < len(demo.PNG):
            length, = struct.unpack(">I", demo.PNG[at:at + 4])
            kind, data = demo.PNG[at + 4:at + 8], demo.PNG[at + 8:at + 8 + length]
            crc, = struct.unpack(">I", demo.PNG[at + 8 + length:at + 12 + length])
            self.assertEqual(zlib.crc32(kind + data), crc, kind)
            chunks.append((kind, data))
            at += 12 + length
        self.assertEqual([b"IHDR", b"IDAT", b"IEND"], [kind for kind, _ in chunks])  # no metadata chunks
        self.assertEqual((1, 1, 8, 6, 0, 0, 0), struct.unpack(">IIBBBBB", chunks[0][1]))
        self.assertEqual(bytes((0, 255, 255, 255, 255)), zlib.decompress(chunks[1][1]))  # one filter byte, one pixel


class Diagnostics(unittest.TestCase):
    SECRETS = ("synthetic.jwt.value", "X-Amz-Signature=synthetic", "synthetic-access-key-id",
               "made-up-passphrase")

    def test_an_upload_failure_names_the_status_operation_and_known_reason_only(self):
        for body, expected in (
                (b'{"error":"Image file is damaged or unreadable"}', "Image file is damaged or unreadable"),
                (json.dumps({"error": " ".join(self.SECRETS)}).encode(), "no recognised error text"),
                (("<html>%s</html>" % " ".join(self.SECRETS) * 200).encode(), "no recognised error text"),
                (json.dumps({"errors": [{"message": self.SECRETS[1],
                                         "extensions": {"classification": self.SECRETS[0]}}]}).encode(),
                 "no recognised error text"),
                (b'{"errors":[{"message":"secret","extensions":{"classification":"BAD_REQUEST"}}]}', "BAD_REQUEST"),
                (b"[1]", "no recognised error text"), (b"\xff\xfe", "no recognised error text")):
            with self.subTest(expected=expected, body=body[:40]):
                said = demo.failure("catalog", "image upload", 400, body, 1.25)
                self.assertRegex(said, r"^catalog image upload: HTTP 400 after 1\.2s at \d{4}-\d\d-\d\dT[\d:]{8}Z: ")
                self.assertIn(expected, said)
                self.assertLess(len(said), 250)
                for secret in self.SECRETS:
                    self.assertNotIn(secret, said)

    def test_the_demonstration_reports_a_refused_upload_and_a_broken_connection_without_secrets(self):
        class Refusing(FakeMarketplace):
            def ask(self, path, body, headers):
                if path.endswith("/images"):
                    return 400, b'{"error":"Image file is damaged or unreadable"}'
                return super().ask(path, body, headers)

        market = Refusing()
        with self.assertRaises(DeployError) as raised:
            demo.Demo(market.ask, market.fetch, quiet, quiet).create()
        self.assertIn("catalog image upload: HTTP 400", str(raised.exception))
        self.assertIn("damaged or unreadable", str(raised.exception))
        self.assertNotIn("synthetic-token", str(raised.exception))

        def broken(path, body, headers):
            raise ConnectionResetError("Bearer synthetic-token")

        with self.assertRaises(DeployError) as raised:
            demo.Demo(broken, market.fetch, quiet, quiet).register("a@demo.example.test", self.SECRETS[1])
        self.assertRegex(str(raised.exception), r"^auth register: ConnectionResetError after ")
        self.assertNotIn("synthetic-token", str(raised.exception))


class Observer(unittest.TestCase):
    """e2e_checkout.observe against a stand-in for the two Kafka commands."""
    def observe(self, ends, records):
        def cli(script, *args):
            if script == "kafka-get-offsets.sh":
                out = "".join("t:%d:%d\n" % item for item in ends.items())
            else:
                self.assertNotIn("--group", args)
                partition = int(args[args.index("--partition") + 1])
                out = "".join("CreateTime:1|Partition:%d|Offset:%d|k|%s\n" % (partition, i, value)
                              for i, value in enumerate(records.get(partition, [])))
            return subprocess.CompletedProcess(args, 0, out, "")

        with mock.patch.object(e2e, "kafka_cli", cli), mock.patch.object(e2e, "say", quiet):
            return e2e.observe("t")

    def test_every_record_up_to_the_end_offsets_is_returned(self):
        found = self.observe({0: 0, 1: 2, 2: 1}, {1: ['{"orderId":1}', "not json"], 2: ['{"orderId":2}']})
        self.assertEqual([{"orderId": 1}, {}, {"orderId": 2}], [value for _, value in found])
        self.assertEqual([], self.observe({0: 0, 1: 0, 2: 0}, {}))

    def test_a_short_read_is_a_failure_not_an_empty_topic(self):
        for ends in ({0: 1}, {}):
            with self.assertRaises(e2e.StepFail):
                self.observe(ends, {})


class Rehearsing(unittest.TestCase):
    def test_samples_keep_the_highest_values_of_each_phase(self):
        sampler = rehearse.Sampler()
        sampler.add("marketplace-mysql-1|50.0%|512MiB / 768MiB\nmarketplace-kafka-1|5.5%|1GiB / 2GiB\nother|9%|1GiB / 2GiB")
        sampler.add("marketplace-mysql-1|10%|100MiB / 768MiB\n")
        peak = sampler.peaks["baseline"]
        self.assertEqual((1536, 56, 512), (peak["totalMiB"], peak["totalCpuPercent"],
                                           peak["containerMiB"]["marketplace-mysql-1"]))

    def test_the_s3_double_stores_plain_and_chunked_uploads(self):
        server = s3_double.server(0)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        url = "http://127.0.0.1:%d/bucket/a" % server.server_port
        chunked = b"5;chunk-signature=x\r\nhello\r\n0\r\nx-amz-checksum-crc32:x\r\n\r\n"
        for body, headers in ((b"hello", {}), (chunked, {"Content-Encoding": "aws-chunked"})):
            urllib.request.urlopen(urllib.request.Request(url, data=body, method="PUT", headers=headers))
            self.assertEqual(b"hello", urllib.request.urlopen(url + "?X-Amz-Signature=any").read())

    def test_the_scan_covers_the_five_pinned_images_and_hides_no_finding(self):
        images = image_scan.pinned()
        self.assertEqual(["CERTBOT_IMAGE", "KAFKA_IMAGE", "MYSQL_IMAGE", "NGINX_IMAGE", "REDIS_IMAGE"], sorted(images))
        self.assertTrue(all("@sha256:" in v for v in images.values()))
        match = lambda severity, fix: {"vulnerability": {"id": "CVE-" + severity, "severity": severity,
                                                         "fix": {"versions": fix}},
                                       "artifact": {"name": "p", "version": "1"}}
        counts, serious = image_scan.summarize({"matches": [match("Critical", []), match("High", ["2"]),
                                                            match("Low", [])]})
        self.assertEqual({"Critical": 1, "High": 1, "Low": 1}, counts)
        self.assertEqual(["no fix", "2"], [row[4] for row in serious])


if __name__ == "__main__":
    unittest.main()
