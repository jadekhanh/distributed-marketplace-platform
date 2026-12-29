"""The private access mode: nothing inbound, loopback only, one forwarded port. Stand-ins only; no AWS."""
import contextlib, io, json, os, re, signal, socket, subprocess, sys, tempfile, time, unittest
from unittest import mock

import certificate, demo, deploy, host, infra, provision, stack as stacks, tls, tunnel
from common import DeployError
from test_infra import ACCOUNT, CIDR, LAUNCH, RUN, FakeAWS, apply, minutes, quiet
from test_stack import OnTheHost, R2

PEM = "-----BEGIN CERTIFICATE-----\nc3ludGhldGlj\n-----END CERTIFICATE-----"
RULE = {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "IpRanges": [{"CidrIp": CIDR}]}


def tunnel_run():
    aws = FakeAWS()
    return aws, apply(aws, cidr=None, access="tunnel")


def aws_with_ca(aws):
    aws.guard = [PEM]
    return aws


class Provisioned(unittest.TestCase):
    def test_nothing_is_opened_and_the_run_remembers_why(self):
        aws, record = tunnel_run()
        self.assertEqual(("tunnel", []), (record["access"], aws.groups[0]["IpPermissions"]))
        self.assertEqual([], aws.did("authorize-security-group-ingress"))
        self.assertTrue(record["hostTimerVerified"])
        (launch,) = aws.did("run-instances")  # still a public address: the only way out of this VPC
        self.assertTrue(launch[3]["NetworkInterfaces"][0]["AssociatePublicIpAddress"])

    def test_an_address_or_a_change_of_mode_is_refused(self):
        with self.assertRaisesRegex(DeployError, "opens nothing"):
            apply(FakeAWS(), cidr=CIDR, access="tunnel")
        aws, record = tunnel_run()
        with self.assertRaisesRegex(DeployError, "new run"):
            apply(aws, record, access="public")

    def test_any_inbound_rule_is_a_problem(self):
        self.assertEqual([], infra.ingress_problems([], None))
        for window in (False, True):
            for port in (443, 80):
                rule = dict(RULE, FromPort=port, ToPort=port)
                self.assertTrue(infra.ingress_problems([rule], None, window), port)

    def test_port_80_is_never_opened(self):
        aws, record = tunnel_run()
        aws.calls.clear()
        with self.assertRaisesRegex(DeployError, "never opens port 80"):
            certificate.issue(aws, RUN, record, False, quiet, now=LAUNCH + minutes(5))
        self.assertEqual([], aws.calls)


class OnTheWire(unittest.TestCase):
    def test_one_port_of_the_instance_itself(self):
        command = tunnel.session_command("p", "i-0", 8443)
        self.assertEqual("AWS-StartPortForwardingSession", command[command.index("--document-name") + 1])
        self.assertNotIn("RemoteHost", " ".join(command))
        self.assertEqual({"portNumber": ["443"], "localPortNumber": ["8443"]},
                         json.loads(command[command.index("--parameters") + 1]))

    def test_the_certificate_comes_over_run_command_and_only_a_certificate_is_taken(self):
        aws, record = tunnel_run()
        aws.guard = [PEM]
        self.assertEqual(("i-0", PEM + "\n"), tunnel.prepare(aws, RUN, record, quiet))
        self.assertEqual(["cat /etc/marketplace/tls/ca.pem"],
                         aws.did("send-command")[-1][3]["Parameters"]["commands"])
        for answer in ([""], ["cat: no such file"], [PEM, PEM],
                       [PEM, "-----BEGIN PRIVATE KEY-----", "x", "-----END PRIVATE KEY-----"]):
            aws.guard = answer
            with self.subTest(answer[-1][:20]), self.assertRaises(DeployError):
                tunnel.prepare(aws, RUN, record, quiet)

    def test_a_public_run_or_an_open_rule_is_refused(self):
        aws = FakeAWS()
        record = apply(aws)
        with self.assertRaisesRegex(DeployError, "not started with"):
            tunnel.prepare(aws, RUN, record, quiet)
        aws, record = tunnel_run()
        aws.groups[0]["IpPermissions"].append(RULE)
        with self.assertRaisesRegex(DeployError, "no inbound rule"):
            tunnel.prepare(aws, RUN, record, quiet)

    def test_without_apply_nothing_is_called(self):
        with mock.patch.object(tunnel, "Cloud", side_effect=AssertionError), \
                mock.patch.object(subprocess, "call", side_effect=AssertionError), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            tunnel.main(["--run-id", RUN])
        self.assertIn("Nothing was called", out.getvalue())

    def test_the_host_is_told_to_listen_on_loopback(self):
        command = deploy.host_command("a" * 40, "deploy", R2, "tunnel")
        self.assertTrue(command.endswith("--access tunnel") or " --access tunnel --manifest" in command, command[-200:])
        self.assertEqual(0, subprocess.run(["sh", "-n"], input=command, text=True).returncode)
        self.assertIn(" --access tunnel", deploy.host_command("a" * 40, "deploy", R2))
        self.assertIn(" --access public", deploy.host_command("a" * 40, "deploy", R2, "public"))
        self.assertNotIn("--access", deploy.host_command("a" * 40, "status", None, "tunnel"))

    def test_the_demo_verifies_the_certificate_on_the_forwarded_port(self):
        with mock.patch.object(demo.stacks, "call", side_effect=OSError("refused")) as call, \
                self.assertRaises(SystemExit):
            demo.main(["create", "--ip", "127.0.0.1", "--port", "8443", "--cafile", "ca.pem",
                       "--state", "/nonexistent/state.json"])
        self.assertEqual({"cafile": "ca.pem", "port": 8443, "connect": "127.0.0.1"}, call.call_args.kwargs)


class Listening(unittest.TestCase):
    """host.operate for a tunnel run: the certificate is for loopback and Compose publishes there only."""
    setUp = OnTheHost.setUp  # the replaced machine, without running that class's tests again

    def test_tunnel_run(self):
        asked, seen = [], []
        real = stacks.Stack.__init__

        def init(stack, *a, **k):
            seen.append(k["env"].get("PROXY_BIND"))
            real(stack, *a, **k)

        def prepare(run, ip=None):
            asked.append(ip)
            return "0" * 12, ip or "203.0.113.9", "s"

        with mock.patch.object(host, "prepare", prepare), mock.patch.object(stacks.Stack, "__init__", init):
            _, ok = host.operate("deploy", R2, say=quiet, access="tunnel")
        self.assertEqual((True, ["127.0.0.1"], ["127.0.0.1"]), (ok, asked, seen))
        seen.clear()
        for access, bind, address in ((None, "127.0.0.1", "127.0.0.1"), ("public", "0.0.0.0", None)):
            seen.clear(), asked.clear()
            with mock.patch.object(host, "prepare", prepare), mock.patch.object(stacks.Stack, "__init__", init):
                host.operate("deploy", R2, say=quiet, access=access)
            self.assertEqual(([bind], [address]), (seen, asked), access)


class Policy(unittest.TestCase):
    def test_sessions_are_one_document_on_tagged_instances_and_one_s_own(self):
        statements = json.loads((infra.ROOT / "deploy/aws/iam/provisioner.permissions.json").read_text())["Statement"]
        start = [s for s in statements if "ssm:StartSession" in s.get("Action", [])]
        self.assertEqual(["arn:aws:ssm:us-east-2::document/" + tunnel.DOCUMENT,
                          "arn:aws:ec2:us-east-2:ACCOUNT_ID:instance/*"], [s["Resource"] for s in start])
        self.assertNotIn("ToRemoteHost", json.dumps(statements))
        self.assertEqual({"StringEquals": {"ssm:resourceTag/Project": infra.PROJECT},
                          "BoolIfExists": {"ssm:SessionDocumentAccessCheck": "true"}}, start[1]["Condition"])
        (own,) = [s for s in statements if "ssm:TerminateSession" in s.get("Action", [])]
        self.assertEqual("arn:aws:ssm:us-east-2:ACCOUNT_ID:session/*", own["Resource"])
        self.assertEqual({"StringEquals": {"ssm:resourceTag/aws:ssmmessages:session-id": "${aws:userid}"}},
                         own["Condition"])


class SafeDefault(unittest.TestCase):
    """Leaving the mode out, or getting it wrong, never opens anything."""
    def plan(self, *extra):
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()):
            provision.main(["plan", "--run-id", RUN, *extra])
        return out.getvalue()

    def test_every_command_line_defaults_to_the_tunnel(self):
        self.assertIn('"ingress": "none"', self.plan())
        self.assertIn("from <your address>/32", self.plan("--access", "public"))
        with mock.patch.object(provision, "Cloud", side_effect=AssertionError), self.assertRaises(SystemExit):
            self.plan("--access", "open")
        with mock.patch.object(host, "operate", return_value=({}, True)) as operate, \
                mock.patch.object(host, "validated", return_value=R2), mock.patch.object(host.fcntl, "flock"), \
                tempfile.TemporaryDirectory() as tmp, mock.patch.object(host, "RUN", host.pathlib.Path(tmp)), \
                contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit) as ended:
            host.main(["deploy", "--manifest", "m.json"])
        self.assertEqual(0, ended.exception.code)
        self.assertEqual("tunnel", operate.call_args.kwargs["access"])

    def test_provisioning(self):
        aws = FakeAWS()
        record = apply(aws, cidr=None, access=None)
        self.assertEqual(("tunnel", []), (record["access"], aws.did("authorize-security-group-ingress")))
        with self.assertRaisesRegex(DeployError, "--access public"):
            apply(FakeAWS(), cidr=CIDR, access=None)  # an address alone asks for nothing public
        for wrong in ("open", "", "Public"):
            aws = FakeAWS()
            with self.subTest(wrong), self.assertRaisesRegex(DeployError, "unknown access mode"):
                apply(aws, cidr=CIDR, access=wrong)
            self.assertEqual([], aws.calls)

    def test_a_record_without_a_mode_or_with_a_wrong_one(self):
        aws = FakeAWS()
        record = apply(aws)
        for value, message in ((None, "never opens port 80"), ("open", "unknown access mode")):
            record.pop("access", None) if value is None else record.update(access=value)
            aws.calls.clear()
            with self.subTest(value), self.assertRaisesRegex(DeployError, message):
                certificate.issue(aws, RUN, record, False, quiet, now=LAUNCH + minutes(5))
            self.assertEqual([], aws.calls)
        with self.assertRaisesRegex(DeployError, "unknown access mode"):
            deploy.host_command("a" * 40, "deploy", R2, "open")
        with self.assertRaisesRegex(DeployError, "unknown access mode"):
            host.operate("deploy", R2, say=quiet, access="open")

    def test_no_certificate_authority_is_contacted_from_a_tunnel_host(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(tls, "run", side_effect=AssertionError):
            marker = host.pathlib.Path(tmp) / "access"
            with mock.patch.object(tls, "ACCESS", marker):
                for content in (None, "tunnel\n", "open\n"):
                    if content:
                        marker.write_text(content)
                    for staging in (True, False):
                        with self.subTest(content), self.assertRaisesRegex(DeployError, "no certificate is requested"):
                            tls.issue("127.0.0.1", staging)

    def test_compose_publishes_on_loopback_unless_told_otherwise(self):
        text = (infra.ROOT / "docker-compose.proxy.yml").read_text()
        self.assertEqual(["127.0.0.1", "127.0.0.1"], re.findall(r'- "\$\{PROXY_BIND:-([0-9.]+)\}:', text))

    def test_verification_is_never_switched_off(self):
        weak = re.compile(r"CERT_NONE|_create_unverified_context|check_hostname\s*=\s*False|verify\s*=\s*False|"
                          r"--insecure\b|--no-verify-ssl|--no-check-certificate|curl[^\n]*\s-[a-zA-Z]*k[a-zA-Z]*\s")
        for folder in ("scripts/deploy", "scripts/rehearsal", "deploy/aws", "scripts/release"):
            for path in (infra.ROOT / folder).rglob("*"):
                if path.is_file() and path.suffix in (".py", ".sh", ".json", ".service", ".template") \
                        and not path.name.startswith("test_"):
                    self.assertIsNone(weak.search(path.read_text()), path.name)


class Cleanup(unittest.TestCase):
    def test_an_interrupted_tunnel_moves_no_deadline_and_reconnecting_gets_only_what_is_left(self):
        aws, record = tunnel_run()
        before = json.dumps(record["deadlines"])
        self.assertEqual(None, tunnel.forward([sys.executable, "-c", "import time; time.sleep(60)"], 0.2,
                                              popen=lambda c, **k: subprocess.Popen(c, stderr=subprocess.DEVNULL, **k)))
        tunnel.prepare(aws_with_ca(aws), RUN, record, quiet)
        self.assertEqual(before, json.dumps(record["deadlines"]))
        self.assertLess(tunnel.seconds_left(record, LAUNCH + minutes(80)), tunnel.seconds_left(record, LAUNCH + minutes(20)))

    def test_no_listener_remains(self):
        with tempfile.TemporaryDirectory() as tmp:
            portfile = os.path.join(tmp, "port")
            listener = ("import socket,time; s=socket.socket(); s.bind(('127.0.0.1',0)); s.listen(); "
                        "open(%r,'w').write(str(s.getsockname()[1])); time.sleep(60)" % portfile)
            program = "import subprocess,sys,time; subprocess.Popen([sys.executable,'-c',%r]); time.sleep(60)" % listener
            quietly = lambda command, **k: subprocess.Popen(command, stderr=subprocess.DEVNULL, **k)
            self.assertIsNone(tunnel.forward([sys.executable, "-c", program], 3, popen=quietly))
            port = int(host.pathlib.Path(portfile).read_text())
        tunnel.require_free(port)

    def test_the_tunnel_ends_with_the_demonstration(self):
        record = {"deadlines": {"startTeardown": (LAUNCH + minutes(95)).isoformat()}}
        self.assertEqual(35 * 60, tunnel.seconds_left(record, LAUNCH + minutes(60)))
        for bad, now in ((record, LAUNCH + minutes(95)), ({}, LAUNCH)):
            with self.assertRaisesRegex(DeployError, "teardown"):
                tunnel.seconds_left(bad, now)

    def test_a_port_in_use_is_refused(self):
        with socket.socket() as taken:
            taken.bind(("127.0.0.1", 0))
            taken.listen()
            with self.assertRaisesRegex(DeployError, "already in use"):
                tunnel.require_free(taken.getsockname()[1])

    def test_the_whole_process_group_is_stopped(self):
        # a stand-in for the CLI starting the plugin: the child's child must not survive the time limit
        with tempfile.TemporaryDirectory() as tmp:
            pidfile = os.path.join(tmp, "pid")
            program = ("import subprocess,sys,time; p=subprocess.Popen([sys.executable,'-c','import time; "
                       "time.sleep(60)']); open(%r,'w').write(str(p.pid)); time.sleep(60)" % pidfile)
            quietly = lambda command, **k: subprocess.Popen(command, stderr=subprocess.DEVNULL, **k)
            self.assertIsNone(tunnel.forward([sys.executable, "-c", program], 2, popen=quietly))
            grandchild = int(host.pathlib.Path(pidfile).read_text())
        for _ in range(50):
            try:
                os.kill(grandchild, 0)
            except ProcessLookupError:
                return
            time.sleep(0.1)
        os.kill(grandchild, signal.SIGKILL)
        self.fail("the grandchild outlived the tunnel")
