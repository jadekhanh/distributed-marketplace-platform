"""The live validation checks against stand-ins: each must pass on a good host and fail on a bad one. No AWS."""
import contextlib, copy, io, json, pathlib, sys, tempfile, unittest
from unittest import mock

import demo, host, host_checks, live_checks, render_env, stack as stacks

sys.path.append(str(pathlib.Path(__file__).resolve().parents[1] / "rehearsal"))
import fake_aws, host_stage  # noqa: E402
from common import DeployError
from test_infra import RUN, FakeAWS, apply
from test_stack import R2

REGISTRY = "123456789012.dkr.ecr.us-east-2.amazonaws.com"
CATALOG_MOUNT = {"Source": "/run/marketplace/aws", "Destination": "/var/run/marketplace-aws", "RW": False}


def good_containers():
    images = {s["name"]: "%s/%s@%s" % (REGISTRY, s["repository"], s["digest"]) for s in R2["services"]}
    for name in ("mysql", "redis", "kafka"):
        images[name] = R2["infrastructureImages"][name.upper() + "_IMAGE"]
    images["proxy"] = (host.ROOT / "docker-compose.proxy.yml").read_text().split("image: ", 1)[1].split()[0]
    edge = {s + "-service" for s in stacks.PUBLIC} | {"proxy"}
    ports = {"8443/tcp": [{"HostIp": "127.0.0.1", "HostPort": "443"}],
             "8080/tcp": [{"HostIp": "127.0.0.1", "HostPort": "80"}]}
    return {name: {"Id": name, "Image": name, "Config": {"Image": images[name], "Env": ["PATH=/usr/bin"], "Labels": {}},
                   "State": {"Pid": 100 + n, "StartedAt": "t0", "Health": {"Status": "healthy"}}, "RestartCount": 0,
                   "HostConfig": {"PortBindings": copy.deepcopy(ports)} if name == "proxy" else {},
                   "NetworkSettings": {"Networks": ({"m_edge": {}} if name == "proxy" else
                                                    {"m_default": {}, "m_edge": {}} if name in edge else
                                                    {"m_default": {}})},
                   "Mounts": [CATALOG_MOUNT] if name == "catalog-service" else []}
            for n, name in enumerate(stacks.LONG_RUNNING)}


class Machine:
    """host_checks.run: docker, curl, nsenter, iptables, aws and systemctl."""
    def __init__(self):
        self.containers, self.container_curl, self.host_curl, self.commands = good_containers(), 28, 0, []
        self.roles = ["marketplace-instance/i-0123", "marketplace-catalog-images/catalog-images"]
        self.uids, self.log = {}, "started"
        self.listening = "LISTEN 0 4096 127.0.0.1:443 0.0.0.0:*\nLISTEN 0 4096 127.0.0.1:80 0.0.0.0:*\n" \
                         "LISTEN 0 128 0.0.0.0:22 0.0.0.0:*\n"

    def __call__(self, *command, env=None):
        self.commands.append(command)
        if command[0] == "curl":
            return self.host_curl, ""
        if command[0] == "nsenter":
            return (0, "") if command[-1] == "true" else (self.container_curl, "")
        if command[:2] == ("docker", "image"):
            return 0, json.dumps([self.containers[command[-1]]["Config"]["Image"]])
        if command[:2] == ("docker", "top"):
            name = command[2]
            uid = self.uids.get(name, 101 if name == "proxy" else 10001 if name.endswith("-service") else 999)
            return 0, "PID UID\n%d %d\n" % (self.containers[name]["State"]["Pid"], uid)
        if command[0] == "ss":
            return 0, self.listening
        if command[0] == "sh":
            return 0, self.log
        if command[0] == "aws":
            return 0, json.dumps({"Arn": "arn:aws:sts::123456789012:assumed-role/" + self.roles[1 if env else 0]})
        return 0, ""


class HostSide(unittest.TestCase):
    def run_check(self, check, machine):
        with mock.patch.object(host_checks, "run", machine):
            check(machine.containers, {"current": R2})

    def test_a_good_host_passes_and_every_container_is_probed(self):
        machine = Machine()
        for check in (host_checks.identity, host_checks.images, host_checks.metadata_block, host_checks.isolation):
            self.run_check(check, machine)
        probed = [c for c in machine.commands if c[0] == "nsenter" and "curl" in c]
        self.assertEqual(len(stacks.LONG_RUNNING), len(probed))

    def test_each_departure_is_caught(self):
        def change(name, **values):
            return lambda m: m.containers[name].update(values)

        departures = {
            "role": (host_checks.identity, lambda m: m.roles.__setitem__(0, "Admin/x")),
            "catalog role": (host_checks.identity, lambda m: m.roles.__setitem__(1, "marketplace-instance/x")),
            "host cannot reach metadata": (host_checks.identity, lambda m: setattr(m, "host_curl", 28)),
            "container reaches metadata": (host_checks.metadata_block, lambda m: setattr(m, "container_curl", 0)),
            "probe broken": (host_checks.metadata_block, lambda m: setattr(m, "container_curl", 127)),
            "host network": (host_checks.metadata_block, change("redis", HostConfig={"NetworkMode": "host"})),
            "not running": (host_checks.images, lambda m: m.containers.pop("order-service")),
            "other image": (host_checks.images, lambda m: m.containers["order-service"]["Config"].update(
                Image=REGISTRY + "/x@sha256:" + "0" * 64)),
            "mount elsewhere": (host_checks.isolation, change("order-service", Mounts=[CATALOG_MOUNT])),
            "writable mount": (host_checks.isolation, change("catalog-service", Mounts=[dict(CATALOG_MOUNT, RW=True)])),
            "keys in environment": (host_checks.isolation, lambda m: m.containers["auth-service"]["Config"].update(
                Env=["AWS_SECRET_ACCESS_KEY=x"])),
            "docker socket": (host_checks.isolation, change("auth-service", Mounts=[{"Source": "/var/run/docker.sock"}])),
        }
        for what, (check, spoil) in departures.items():
            machine = Machine()
            spoil(machine)
            with self.subTest(what), self.assertRaises(DeployError):
                self.run_check(check, machine)

    def test_users_ports_networks_health_and_logs(self):
        def change(name, *path, value):
            def apply(m):
                target = m.containers[name]
                for key in path[:-1]:
                    target = target[key]
                target[path[-1]] = value
            return apply

        with tempfile.TemporaryDirectory() as tmp:
            secrets, credentials = pathlib.Path(tmp) / "secrets.env", pathlib.Path(tmp) / "credentials"
            secrets.write_text("".join("%s=hidden-%d\n" % (name, n) for n, name in
                                       enumerate(render_env.parameters())))
            credentials.write_text("[default]\naws_secret_access_key = key-value\naws_session_token = token-value\n")
            with mock.patch.multiple(host_checks, SECRETS=str(secrets), CREDENTIALS=str(credentials),
                                     access=lambda: "tunnel"):
                good = (host_checks.confinement, host_checks.exposure, host_checks.networks, host_checks.health,
                        host_checks.logs)
                for check in good:
                    self.run_check(check, Machine())
                departures = {
                    "root application": (host_checks.confinement, lambda m: m.uids.update({"auth-service": 0})),
                    "root proxy": (host_checks.confinement, lambda m: m.uids.update({"proxy": 0})),
                    "root database": (host_checks.confinement, lambda m: m.uids.update({"mysql": 0})),
                    "database published": (host_checks.exposure, change("mysql", "HostConfig", value={
                        "PortBindings": {"3306/tcp": [{"HostIp": "127.0.0.1", "HostPort": "3306"}]}})),
                    "proxy public": (host_checks.exposure, change("proxy", "HostConfig", "PortBindings", "8443/tcp",
                                                                  value=[{"HostIp": "0.0.0.0", "HostPort": "443"}])),
                    "port open to all": (host_checks.exposure, lambda m: setattr(
                        m, "listening", m.listening + "LISTEN 0 1 [::]:8080 [::]:*\n")),
                    "nothing on 443": (host_checks.exposure, lambda m: setattr(m, "listening", "")),
                    "database on the edge": (host_checks.networks, change(
                        "mysql", "NetworkSettings", "Networks", value={"m_edge": {}})),
                    "unhealthy": (host_checks.health, change("redis", "State", "Health", value={"Status": "starting"})),
                    "restarted": (host_checks.health, change("kafka", "RestartCount", value=1)),
                    "secret logged": (host_checks.logs, lambda m: setattr(m, "log", "password hidden-3")),
                    "token logged": (host_checks.logs, lambda m: setattr(m, "log", "x token-value")),
                    "signed url logged": (host_checks.logs, lambda m: setattr(m, "log", "?X-Amz-Signature=1")),
                }
                for what, (check, spoil) in departures.items():
                    machine = Machine()
                    spoil(machine)
                    with self.subTest(what), self.assertRaises(DeployError) as caught:
                        self.run_check(check, machine)
                    self.assertNotIn("hidden-3", str(caught.exception))

    def test_the_rehearsal_runs_everything_that_does_not_need_ec2(self):
        names = [name for name, _ in host_checks.checks(True)]
        self.assertLessEqual(set(host_stage.NEEDS_EC2), set(names))
        ran = []
        with mock.patch.object(host_checks, "checks", lambda rotate: [(n, lambda f, s: ran.append(1)) for n in names
                                                                      if n != "images-and-digests"]), \
                mock.patch.object(host_checks, "containers", lambda: {}), contextlib.redirect_stdout(io.StringIO()):
            results = host_stage.verify(R2, "localhost:5000", True)
        self.assertEqual(set(names) - set(host_stage.NEEDS_EC2) - {"images-and-digests"}, set(results))

    def test_the_stand_in_answers_three_calls_and_no_others(self):
        self.assertIn("Account", fake_aws.answer(["sts", "get-caller-identity"]))
        first, second = (fake_aws.answer(["sts", "assume-role"])["Credentials"]["SessionToken"] for _ in range(2))
        self.assertNotEqual(first, second)
        found = {p["Name"]: p["Value"] for p in fake_aws.answer(["ssm", "get-parameters-by-path"])["Parameters"]}
        render_env.render(found)
        for other in (["ssm", "put-parameter"], ["s3", "ls"], ["ecr", "get-login-password"]):
            self.assertIsNone(fake_aws.answer(other))

    def test_rotation_needs_a_new_file_and_the_same_container(self):
        for new_file, restarted, good in ((True, False, True), (False, False, False), (True, True, False)):
            with tempfile.TemporaryDirectory() as tmp:
                path = pathlib.Path(tmp) / "credentials"
                path.write_text("synthetic-old")
                container = good_containers()["catalog-service"]

                def need(*command, env=None):
                    if command[:2] == ("systemctl", "start"):
                        if new_file:
                            path.write_text("synthetic-new")
                        if restarted:
                            container["State"]["StartedAt"] = "t1"
                    return ""

                with mock.patch.object(host_checks, "CREDENTIALS", str(path)), \
                        mock.patch.object(host_checks, "need", need), mock.patch.object(host_checks, "modes"), \
                        mock.patch.object(host_checks, "containers",
                                          lambda: {"catalog-service": copy.deepcopy(container)}):
                    with contextlib.nullcontext() if good else self.assertRaises(DeployError):
                        host_checks.rotation({}, {})

    def test_output_is_names_and_reasons_only_and_a_failure_is_an_exit_status(self):
        said = []
        machine = Machine()
        machine.containers["auth-service"]["Config"]["Env"] = ["AWS_SESSION_TOKEN=very-secret-value"]
        with mock.patch.object(host_checks, "run", machine), mock.patch.object(host_checks, "modes"), \
                mock.patch.object(host_checks, "containers", lambda: machine.containers), \
                mock.patch.object(host, "load_state", lambda: {"current": R2}), self.assertRaises(SystemExit) as ended:
            host_checks.main([], said.append)
        self.assertEqual(1, ended.exception.code)
        self.assertEqual(["PASS", "PASS", "PASS", "FAIL", "PASS"], [line.split()[0] for line in said[:5]])
        self.assertEqual(len(host_checks.checks(False)), len(said))
        self.assertNotIn("very-secret-value", "\n".join(said))


URL = ("https://jade-and-plushies-gang-marketplace.s3.us-east-2.amazonaws.com/deployment/products/1/a.png"
       "?X-Amz-Signature=synthetic&X-Amz-Security-Token=")


class OwnerSide(unittest.TestCase):
    def images(self, token="one", refused=403, body=demo.PNG, url=URL, token_file=None):
        answer = json.dumps({"data": {"product": {"images": [{"url": url + token}]}}}).encode()
        seen = []
        said = live_checks.images(lambda path, sent, headers: (200, answer), {"product": 1}, token_file,
                                  fetch=lambda u: body, status=lambda u: seen.append(u) or refused)
        self.assertNotIn("?", seen[0])
        self.assertNotIn("synthetic", said)
        return said

    def test_signed_works_unsigned_is_refused_and_renewal_shows(self):
        self.images()
        for wrong in ({"refused": 200}, {"body": b"other"}, {"url": URL.replace("deployment/", "other/")},
                      {"url": URL.replace(".amazonaws.com", ".example.com")}):
            with self.subTest(str(wrong)[:30]), self.assertRaises(DeployError):
                self.images(**wrong)
        with tempfile.TemporaryDirectory() as tmp:
            noted = pathlib.Path(tmp) / "token"
            self.images(token_file=noted)
            self.assertNotIn("one", noted.read_text())
            with self.assertRaisesRegex(DeployError, "earlier credentials"):
                self.images(token_file=noted)
            self.assertIn("renewed", self.images(token="two", token_file=noted))
            self.assertFalse(noted.exists())

    def test_existing_objects(self):
        def bucket(*items):
            return lambda *a, **k: {"Contents": [{"Key": key, "ETag": tag, "Size": 1} for key, tag in items]}

        with tempfile.TemporaryDirectory() as tmp:
            path = str(pathlib.Path(tmp) / "before.json")
            live_checks.snapshot(bucket(("a", "1"), ("b", "2")), path)
            live_checks.preserved(bucket(("a", "1"), ("b", "2"), ("deployment/products/x", "3"), ("new", "4")), path)
            for now in (bucket(("a", "1")), bucket(("a", "1"), ("b", "changed"))):
                with self.assertRaises(DeployError):
                    live_checks.preserved(now, path)
            with self.assertRaisesRegex(DeployError, "never replaced"):
                live_checks.snapshot(bucket(), path)

    def test_listener(self):
        line = "session-m 1 me 8u IPv4 0x0 0t0 TCP %s (LISTEN)\n"
        live_checks.loopback_only(line % "127.0.0.1:8443")
        for output in ("", line % "*:8443", line % "192.168.1.2:8443", line % "127.0.0.1:8443" + line % "*:8443"):
            with self.subTest(output[-30:]), self.assertRaises(DeployError):
                live_checks.loopback_only(output)

    def test_overwrite_fixture_is_disposable_and_always_removed(self):
        for denied in (True, False):
            calls = []

            def cloud(service, operation, *args, body=None):
                calls.append((operation, body))
                if body and body["Overwrite"] and denied:
                    raise DeployError("aws ssm put-parameter failed: AccessDeniedException")
                return {}

            with contextlib.nullcontext() if denied else self.assertRaisesRegex(DeployError, "ALLOWED"):
                live_checks.overwrite(cloud, RUN)
            self.assertEqual(["put-parameter", "put-parameter", "delete-parameter"], [c[0] for c in calls])
            self.assertEqual("/marketplace/disposable-check/" + RUN, calls[0][1]["Name"])

    def test_nothing_is_called_or_written_without_being_asked(self):
        with mock.patch.object(live_checks, "Cloud", side_effect=AssertionError), \
                contextlib.redirect_stdout(io.StringIO()):
            for check in ("snapshot", "preserved", "host", "images", "overwrite"):
                live_checks.main([check])
        with mock.patch.object(live_checks, "Cloud"), mock.patch.object(live_checks, "overwrite",
                                                                       side_effect=AssertionError), \
                self.assertRaisesRegex(SystemExit, "authorized-write"):
            live_checks.main(["overwrite", "--profile", "p", "--run-id", RUN, "--apply"])

    def test_host_checks_go_over_run_command(self):
        aws = FakeAWS()
        record = apply(aws, cidr=None, access="tunnel")
        aws.guard = ["PASS x"]
        self.assertIn("PASS x", live_checks.on_host(aws, RUN, record, True, sleep=lambda s: None))
        self.assertEqual(['PATH="$PATH:/snap/bin" python3 /opt/marketplace/scripts/deploy/host_checks.py --rotate'],
                         aws.did("send-command")[-1][3]["Parameters"]["commands"])
