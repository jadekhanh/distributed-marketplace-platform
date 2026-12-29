#!/usr/bin/env python3
"""Deployment files and host scripts. Synthetic values and a stand-in `aws` command: no network, no AWS."""
import contextlib, io, json, os, pathlib, re, stat, subprocess, sys, tempfile, unittest
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
import check_aws_compose, common, provision_parameters, refresh_credentials, render_env
from parameters import PREFIX, REGION, parameters
# CI runs this file, so it brings in the infrastructure tests too
from test_infra import HostGuard, NewPolicies, Provisioning, Teardown  # noqa: E402,F401
from test_tunnel import Cleanup, Listening, OnTheWire, Policy, Provisioned, SafeDefault  # noqa: E402,F401
from test_live_checks import HostSide, OwnerSide  # noqa: E402,F401
from test_certificate import HostCertificate, PortEighty, ProxyModel  # noqa: E402,F401
from test_stack import DemoData, DemoImage, Diagnostics, Observer, Deploying, FromTheOwner, Marker, Migrations, OnTheHost, Rehearsing  # noqa: E402,F401


def policy(name):
    return json.loads((ROOT / "deploy/aws/iam" / (name + ".json")).read_text())["Statement"]


def listed(value):
    return value if isinstance(value, list) else [value]


def released():
    """Region and repository names as the release scripts write them into a manifest. A separate process, because
    scripts/release has its own `common` module."""
    code = ("import json, manifest; from common import SERVICES; "
            "m = manifest.create('aws-release/1', 'a' * 40, {s: 'sha256:%064x' % i for i, s in enumerate(SERVICES)}, "
            "(1, 1), (2, 1)); print(json.dumps([m['region'], [s['repository'] for s in m['services']]]))")
    done = subprocess.run([sys.executable, "-B", "-c", code], cwd=ROOT / "scripts/release",
                          check=True, capture_output=True, text=True)
    return json.loads(done.stdout)


PULL = {"ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"}


class Policies(unittest.TestCase):
    def test_instance_pulls_exactly_the_released_repositories_and_cannot_change_them(self):
        region, repositories = released()
        self.assertEqual(REGION, region)
        statements = policy("instance-role.permissions")
        ecr = [(s, a) for s in statements for a in listed(s["Action"]) if a.startswith("ecr:")]
        self.assertEqual(PULL | {"ecr:GetAuthorizationToken"}, {a for _, a in ecr})  # no push, delete or wildcard
        (pull,) = [s for s in statements if PULL & set(listed(s["Action"]))]
        self.assertEqual(("Allow", PULL), (pull["Effect"], set(pull["Action"])))
        self.assertEqual(["arn:aws:ecr:%s:ACCOUNT_ID:repository/%s" % (region, name) for name in repositories],
                         pull["Resource"])
        self.assertEqual(9, len(set(pull["Resource"])))

    def test_image_role_can_only_put_and_get_under_the_prefix(self):
        statements = policy("catalog-images-role.permissions")
        self.assertEqual(1, len(statements))
        self.assertEqual(["s3:PutObject", "s3:GetObject"], statements[0]["Action"])
        self.assertEqual("arn:aws:s3:::jade-and-plushies-gang-marketplace/deployment/products/*",
                         statements[0]["Resource"])

    def test_only_the_image_role_touches_s3(self):
        for name in ("instance-role.permissions", "secrets-provisioner.permissions"):
            self.assertFalse([a for s in policy(name) for a in listed(s["Action"]) if a.startswith("s3:")])

    def test_instance_reads_project_parameters_only_and_nothing_uses_a_service_wildcard(self):
        for s in policy("instance-role.permissions"):
            actions = listed(s["Action"])
            self.assertFalse([a for a in actions if "*" in a], actions)
            if any(a.startswith("ssm:GetParameter") for a in actions):
                for resource in listed(s["Resource"]):
                    self.assertRegex(resource, r":parameter/marketplace(/\*)?$")

    def test_only_the_instance_role_may_assume_the_image_role(self):
        (trust,) = policy("catalog-images-role.trust")
        self.assertEqual({"AWS": "arn:aws:iam::ACCOUNT_ID:role/marketplace-instance"}, trust["Principal"])
        (trust,) = policy("instance-role.trust")
        self.assertEqual({"Service": "ec2.amazonaws.com"}, trust["Principal"])
        assumed = [s["Resource"] for s in policy("instance-role.permissions") if "sts:AssumeRole" in s["Action"]]
        self.assertEqual(["arn:aws:iam::ACCOUNT_ID:role/marketplace-catalog-images"], assumed)

    def test_every_unrestricted_resource_is_one_that_cannot_be_narrowed(self):
        unrestricted = set()
        for name in ("catalog-images-role.permissions", "instance-role.permissions", "secrets-provisioner.permissions"):
            for s in policy(name):
                if "*" in listed(s["Resource"]):
                    unrestricted.add(s["Sid"])
        self.assertEqual({"EcrLogin", "SystemsManagerAgent", "ListParameterNames"}, unrestricted)

    def test_provisioner_cannot_overwrite_and_touches_only_project_parameters(self):
        statements = {s["Sid"]: s for s in policy("secrets-provisioner.permissions")}
        deny = statements["NeverOverwrite"]
        self.assertEqual(("Deny", "ssm:PutParameter"), (deny["Effect"], deny["Action"]))
        self.assertEqual({"StringEqualsIgnoreCase": {"ssm:Overwrite": "true"}}, deny["Condition"])
        write = statements["WriteAndRemoveProjectParameters"]
        self.assertEqual(write["Resource"], deny["Resource"])
        self.assertRegex(write["Resource"], r":parameter/marketplace/\*$")

    def test_no_account_number_is_committed(self):
        for path in (ROOT / "deploy").rglob("*"):
            if path.is_file():
                self.assertNotRegex(path.read_text(), r"\d{12}", path)


class Parameters(unittest.TestCase):
    def test_covers_every_required_secret_of_the_compose_file(self):
        compose = (ROOT / "docker-compose.yml").read_text()
        required = {v for v in re.findall(r"\$\{([A-Z_]+):\?", compose) if re.search(r"PASSWORD|SECRET|_KEY_", v)}
        self.assertEqual(required, set(parameters()))
        self.assertEqual(25, len(set(parameters().values())))


class Scripts(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = pathlib.Path(self.tmp.name)

    def fake_aws(self, body, status=0, error=""):
        script = self.dir / "aws"
        script.write_text("#!/bin/sh\ncat <<'END'\n%s\nEND\necho '%s' >&2\nexit %d\n" % (body, error, status))
        script.chmod(0o755)
        return mock.patch.dict(os.environ, {"PATH": "%s:%s" % (self.dir, os.environ["PATH"])})

    def test_credentials_are_replaced_privately_and_a_failure_keeps_the_old_ones(self):
        answer = {"Credentials": {"AccessKeyId": "SYNTHETICID", "SecretAccessKey": "synthetic-secret",
                                  "SessionToken": "synthetic-token", "Expiration": "2030-01-01T00:00:00Z"}}
        target = self.dir / "credentials"
        with self.fake_aws(json.dumps(answer)):
            for _ in range(2):  # the second run replaces a read-only file
                refresh_credentials.refresh("arn:synthetic", str(self.dir), os.getuid(), os.getgid())
        self.assertEqual(0o400, stat.S_IMODE(target.stat().st_mode))
        before = target.read_text()
        self.assertIn("aws_session_token = synthetic-token", before)
        with self.fake_aws("synthetic-secret", 254, "An error occurred (AccessDenied) when calling"):
            with self.assertRaises(common.DeployError) as failure:
                refresh_credentials.refresh("arn:synthetic", str(self.dir), os.getuid(), os.getgid())
        self.assertIn("AccessDenied", str(failure.exception))
        self.assertNotIn("synthetic-secret", str(failure.exception))
        self.assertEqual(before, target.read_text())
        self.assertEqual([], list(self.dir.glob(".next-*")))

    def test_env_file_needs_every_parameter_with_a_distinct_safe_value(self):
        found = {name: "synthetic-%030d" % i for i, name in enumerate(parameters().values())}
        text = render_env.render(found)
        self.assertEqual(25, len(text.splitlines()))
        first, second = list(found)[:2]
        for broken in (dict(found, **{first: "short"}), dict(found, **{first: "x" * 40 + "$y"}),
                       dict(found, **{first: found[second]}), {k: v for k, v in found.items() if k != first}):
            with self.assertRaises(common.DeployError) as failure:
                render_env.render(broken)
            self.assertNotIn("synthetic-0", str(failure.exception))

    def test_env_file_goes_only_to_a_private_directory_held_in_memory(self):
        root = str(self.dir / "run")
        os.makedirs(root)
        common.private_memory_directory(root + "/marketplace/env/secrets.env", root)
        self.assertEqual(0, stat.S_IMODE(os.stat(root + "/marketplace/env").st_mode) & 0o077)
        os.chmod(root + "/marketplace/env", 0o755)
        for refused in (root + "/marketplace/env/secrets.env", str(self.dir / "disk" / "secrets.env"),
                        root + "/../secrets.env"):
            with self.assertRaises(common.DeployError, msg=refused):
                common.private_memory_directory(refused, root)

    def test_a_hung_or_garbled_cli_answer_is_reported_without_its_content(self):
        hung = subprocess.TimeoutExpired("aws", 60, output="synthetic-secret")
        with mock.patch.object(common.subprocess, "run", side_effect=hung):
            with self.assertRaises(common.DeployError) as failure:
                common.aws("sts", "assume-role")
        self.assertNotIn("synthetic-secret", str(failure.exception))
        with self.fake_aws("synthetic-secret is not JSON"):
            with self.assertRaises(common.DeployError) as failure:
                common.aws("sts", "assume-role")
        self.assertNotIn("synthetic-secret", str(failure.exception))

    def test_provisioning_is_a_dry_run_unless_applied_and_prints_no_value(self):
        out = io.StringIO()
        with mock.patch.object(provision_parameters, "aws") as called, contextlib.redirect_stdout(out):
            provision_parameters.main(["create", "--profile", "synthetic"])
        called.assert_not_called()
        self.assertIn(PREFIX + "/jwt/signing-key", out.getvalue())
        sent = []

        def fake(*args, profile=None):
            sent.append(json.loads(pathlib.Path(args[-1][len("file://"):]).read_text()))
            return {}

        out = io.StringIO()
        with mock.patch.object(provision_parameters, "aws", fake), contextlib.redirect_stdout(out):
            provision_parameters.main(["create", "--profile", "synthetic", "--apply"])
        self.assertEqual(25, len({request["Value"] for request in sent}))
        for request in sent:
            self.assertEqual("SecureString", request["Type"])
            self.assertNotIn("Overwrite", request)
            self.assertRegex(request["Value"], render_env.VALUE)
            self.assertNotIn(request["Value"], out.getvalue())


class Compose(unittest.TestCase):
    def test_a_service_holding_secrets_that_are_not_its_own_is_refused(self):
        every = set(parameters())
        fine = {"mysql": {v for v in every if v.startswith("MYSQL_")},
                "cart-service": {"MYSQL_CART_APP_PASSWORD", "JWT_SECRET"}, "redis": set()}
        self.assertEqual([], check_aws_compose.distribution_problems(fine))
        for held in ({"cart-service": {"MYSQL_AUTH_APP_PASSWORD"}}, {"cart-service": {"MYSQL_ROOT_PASSWORD"}},
                     {"redis": {"JWT_SECRET"}}, {"mysql": every}):
            self.assertTrue(check_aws_compose.distribution_problems(held), held)

    def test_another_service_with_the_credentials_or_host_access_is_refused(self):
        good = {"source": "/run/marketplace/aws", "read_only": True}
        model = lambda **other: {"services": {"catalog-service": {"volumes": [good]}, "other": other}}
        self.assertEqual([], check_aws_compose.problems_in(model()))
        for other in ({"volumes": [good]}, {"network_mode": "host"}, {"privileged": True},
                      {"volumes": [{"source": "/var/run/docker.sock"}]},
                      {"environment": {"AWS_ACCESS_KEY_ID": "synthetic"}}):
            self.assertTrue(check_aws_compose.problems_in(model(**other)), other)
        self.assertTrue(check_aws_compose.problems_in({"services": {"catalog-service": {}}}))


if __name__ == "__main__":
    unittest.main()
