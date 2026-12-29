"""The certificate scripts and the proxy's Compose checks. Stand-in AWS; openssl is real; no network."""
import contextlib, io, pathlib, stat, tempfile, unittest
from unittest import mock

import certificate, check_aws_compose, infra, tls
from common import DeployError
from test_infra import CIDR, RUN, FakeAWS, apply, quiet

PUBLIC_IP = "203.0.113.7"


def live_run():
    aws = FakeAWS()
    record = apply(aws)
    aws.instances[0]["PublicIpAddress"] = PUBLIC_IP
    return aws, record


def open_ports(aws):
    return sorted(p["FromPort"] for p in aws.groups[0]["IpPermissions"])


class PortEighty(unittest.TestCase):
    def test_it_is_open_only_while_the_host_issues(self):
        aws, record = live_run()
        during = []
        real = aws.answer

        def answer(service, operation, args, body):
            if operation == "send-command":
                during.append((open_ports(aws), body["Parameters"]["commands"]))
            return real(service, operation, args, body)
        aws.answer = answer
        certificate.issue(aws, RUN, record, False, quiet)
        self.assertEqual([([80, 443], ["python3 /opt/marketplace/scripts/deploy/tls.py issue --ip " + PUBLIC_IP])],
                         during)
        self.assertEqual([443], open_ports(aws))
        certificate.issue(aws, RUN, record, True, quiet)
        self.assertTrue(aws.did("send-command")[-1][3]["Parameters"]["commands"][0].endswith(" --staging"))

    def test_it_is_closed_after_any_failure(self):
        for name, fail in {
            "opening answer lost": ("authorize-security-group-ingress", ("after", DeployError("timed out"))),
            "command refused": ("send-command", ("before", DeployError("AccessDenied"))),
            "interrupted": ("get-command-invocation", ("before", KeyboardInterrupt())),
        }.items():
            with self.subTest(name):
                aws, record = live_run()
                aws.fail[fail[0]] = fail[1]
                with self.assertRaises(BaseException):
                    certificate.issue(aws, RUN, record, False, quiet)
                self.assertEqual([443], open_ports(aws))

    def test_a_port_that_cannot_be_closed_is_said_loudly(self):
        aws, record = live_run()
        aws.fail["revoke-security-group-ingress"] = ("before", DeployError("AccessDenied"))
        with self.assertRaisesRegex(DeployError, "PORT 80 MAY STILL BE OPEN"):
            certificate.issue(aws, RUN, record, False, quiet)
        self.assertEqual(5, len(aws.did("revoke-security-group-ingress")))

    def test_nothing_is_opened_for_an_unexpected_group_or_instance(self):
        def widen(aws, record):
            aws.groups[0]["IpPermissions"].append(infra.permission(8080, CIDR))
        for name, spoil in {
            "extra rule": widen,
            "not running": lambda a, r: a.instances[0].update(State={"Name": "stopping"}),
            "another run's": lambda a, r: a.instances[0].update(Tags=[]),
            "no group": lambda a, r: a.groups.clear(),
            "terminated": lambda a, r: r.update(terminated=True),
        }.items():
            with self.subTest(name):
                aws, record = live_run()
                spoil(aws, record)
                before = len(aws.did("authorize-security-group-ingress"))
                with self.assertRaises(DeployError):
                    certificate.issue(aws, RUN, record, False, quiet)
                self.assertEqual(before, len(aws.did("authorize-security-group-ingress")))

    def test_without_apply_nothing_is_called(self):
        with mock.patch.object(certificate, "Cloud", side_effect=AssertionError), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            certificate.main(["--run-id", RUN])
        self.assertIn("Nothing was called", out.getvalue())


class HostCertificate(unittest.TestCase):
    def test_the_private_ca_is_bound_to_one_address_and_the_key_is_not_world_readable(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = pathlib.Path(tmp) / "tls"
            tls.private_ca(PUBLIC_IP, d, None)
            self.assertEqual(["ca.pem", "fullchain.pem", "privkey.pem"], sorted(p.name for p in d.iterdir()))
            self.assertEqual((0o750, 0o640), (stat.S_IMODE(d.stat().st_mode),
                                              stat.S_IMODE((d / "privkey.pem").stat().st_mode)))
            text = tls.run("openssl", "x509", "-in", str(d / "ca.pem"), "-noout", "-text")
            self.assertIn("Name Constraints", text)
            self.assertIn("IP:%s/255.255.255.255" % PUBLIC_IP, text)
            tls.check_address(d / "fullchain.pem", PUBLIC_IP)
            with self.assertRaises(DeployError):
                tls.check_address(d / "fullchain.pem", "198.51.100.1")

    def issue(self, staging, fail=False):
        calls = []

        def run(*command):
            calls.append(command)
            if command[0] == "docker" and fail:
                raise DeployError("docker failed")
            return "IP %s does match certificate" % PUBLIC_IP
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            live = base / "le/live" / ("demo-staging" if staging else "demo")
            live.mkdir(parents=True)
            for name in ("fullchain.pem", "privkey.pem", "cert.pem"):
                (live / name).write_text("synthetic")
            (base / "access").write_text("public\n")
            with mock.patch.multiple(tls, ACME=base / "acme", LETSENCRYPT=base / "le", ACCESS=base / "access", run=run), \
                    mock.patch.object(tls, "install") as install, mock.patch.object(tls, "reload_proxy") as reload, \
                    mock.patch.object(tls, "verify", return_value="later"):
                try:
                    tls.issue(PUBLIC_IP, staging)
                except DeployError:
                    pass
        return calls[0], install.called, reload.called

    def test_staging_installs_nothing_production_installs_and_a_failure_keeps_the_old_one(self):
        command, installed, reloaded = self.issue(True)
        self.assertEqual((True, False, False), ("--staging" in command, installed, reloaded))
        command, installed, reloaded = self.issue(False)
        self.assertEqual((False, True, True), ("--staging" in command, installed, reloaded))
        self.assertIn(tls.CERTBOT, command)
        self.assertEqual(["shortlived", PUBLIC_IP], [command[command.index(f) + 1]
                                                     for f in ("--preferred-profile", "--ip-address")])
        self.assertEqual((False, False), self.issue(False, fail=True)[1:])

    def test_only_an_ipv4_address_is_accepted(self):
        for bad in ("", "example.com", "1.2.3.4; reboot", "::1"):
            with self.assertRaises(DeployError):
                tls.address(bad)


def model():
    proxy = {"image": "n@sha256:" + "a" * 64, "user": "101:101", "read_only": True, "cap_drop": ["ALL"],
             "security_opt": ["no-new-privileges:true"], "volumes": [{"read_only": True}], "restart": "unless-stopped",
             "mem_limit": "1", "logging": {"options": {"max-size": "1m"}}, "networks": {"edge": None},
             "ports": [{"published": "443", "target": 8443, "host_ip": "127.0.0.1"},
                       {"published": "80", "target": 8080, "host_ip": "127.0.0.1"}]}
    services = {name: {"networks": {"default": None, "edge": None}} for name in check_aws_compose.EDGE}
    return {"services": dict(services, proxy=proxy, **{"inventory-service": {"networks": {"default": None}}})}


class ProxyModel(unittest.TestCase):
    def test_the_expected_model_passes_and_each_departure_is_reported(self):
        self.assertEqual([], check_aws_compose.proxy_problems(model()))
        departures = {
            "publishes": lambda s: s["inventory-service"].update(ports=[{}]),
            "exactly": lambda s: s["proxy"]["ports"].append({"published": "8081", "target": 8081}),
            "loopback": lambda s: s["proxy"]["ports"][0].update(host_ip="0.0.0.0"),
            "digest": lambda s: s["proxy"].update(image="nginx:latest"),
            "non-root": lambda s: s["proxy"].update(user="0"),
            "writable": lambda s: s["proxy"]["volumes"].append({"source": "/var/run/docker.sock"}),
            "restart": lambda s: s["proxy"].pop("mem_limit"),
            "edge network only": lambda s: s["proxy"]["networks"].update(default=None),
            "edge network has": lambda s: s["inventory-service"]["networks"].update(edge=None),
        }
        for message, depart in departures.items():
            with self.subTest(message):
                cfg = model()
                depart(cfg["services"])
                self.assertIn(message, " ".join(check_aws_compose.proxy_problems(cfg)))


if __name__ == "__main__":
    unittest.main()
