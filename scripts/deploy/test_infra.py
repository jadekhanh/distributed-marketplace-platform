"""Host guard, provisioning, teardown and their IAM policies, against a stand-in AWS. No network, no AWS."""
import argparse, contextlib, copy, datetime, io, json, pathlib, tempfile, unittest
from unittest import mock

import cloud, deadline, infra, provision, teardown
from common import DeployError

ROOT = infra.ROOT
UTC = datetime.timezone.utc
LAUNCH = datetime.datetime(2027, 1, 10, 12, 0, tzinfo=UTC)
ACCOUNT = "0" * 12
RUN, OTHER = "r20270110-aaaaaa", "r20270109-bbbbbb"
CIDR = "8.8.8.8/32"
minutes = lambda n: datetime.timedelta(minutes=n)
quiet = lambda _: None


class FakeAWS:
    """Just enough EC2, Scheduler, SSM and S3, keeping state so that retries and teardown can be observed."""
    def __init__(self):
        self.calls, self.fail, self.instances, self.groups, self.schedules, self.objects = [], {}, [], [], {}, []
        self.guard = ["enabled", "active", json.dumps({"launched": LAUNCH.isoformat()})]
        self.shutdown, self.credits, self.encrypted = "terminate", "unlimited", True

    def filtered(self, items, args):
        for f in args:
            if isinstance(f, str) and f.startswith("Name="):
                name, values = f[5:].split(",Values=")
                values = values.split(",")
                tag = lambda r, k: {t["Key"]: t["Value"] for t in r.get("Tags", [])}.get(k)
                key = {"instance-id": "InstanceId", "client-token": "ClientToken", "group-name": "GroupName", "group-id": "GroupId",
                       "vpc-id": "VpcId"}.get(name)
                if name.startswith("tag:"):
                    items = [r for r in items if tag(r, name[4:]) in values]
                elif name == "instance-state-name":
                    items = [r for r in items if r["State"]["Name"] in values]
                elif key:
                    items = [r for r in items if r.get(key) in values]
        return items

    def __call__(self, service, operation, *args, body=None):
        self.calls.append((service, operation, args, copy.deepcopy(body)))
        after = self.fail.get(operation)
        if after and after[0] == "before":
            raise after[1]
        answer = self.answer(service, operation, args, body)
        if after:
            raise after[1]
        return answer

    def answer(self, service, operation, args, body):
        if operation == "get-caller-identity":
            return {"Account": ACCOUNT}
        if operation == "describe-images":
            return {"Images": [{"OwnerId": infra.AMI_OWNER, "Name": infra.AMI_NAME, "Architecture": "arm64",
                                "State": "available"}]}
        if operation == "describe-subnets":
            return {"Subnets": [{"SubnetId": "subnet-default", "VpcId": "vpc-default"}]}
        if operation == "describe-instances":
            return {"Reservations": [{"Instances": self.filtered(self.instances, args)}]}
        if operation == "describe-security-groups":
            return {"SecurityGroups": self.filtered(self.groups, args)}
        if operation == "create-security-group":
            self.groups.append({"GroupId": "sg-%d" % len(self.groups), "GroupName": body["GroupName"],
                                "VpcId": body["VpcId"], "Tags": body["TagSpecifications"][0]["Tags"],
                                "IpPermissions": []})
        if operation == "authorize-security-group-ingress":
            group = next(g for g in self.groups if g["GroupId"] == body["GroupId"])
            if body["IpPermissions"][0] in group["IpPermissions"]:
                raise DeployError("x failed: InvalidPermission.Duplicate")
            group["IpPermissions"] += body["IpPermissions"]
        if operation == "revoke-security-group-ingress":
            group = next(g for g in self.groups if g["GroupId"] == body["GroupId"])
            if body["IpPermissions"][0] not in group["IpPermissions"]:
                raise DeployError("x failed: InvalidPermission.NotFound")
            group["IpPermissions"].remove(body["IpPermissions"][0])
        if operation == "run-instances":
            same = [i for i in self.instances if i["ClientToken"] == body["ClientToken"]]
            if not same:
                same = [{"InstanceId": "i-%d" % len(self.instances), "ClientToken": body["ClientToken"],
                         "LaunchTime": "2027-01-10T12:00:00+00:00", "InstanceType": body["InstanceType"],
                         "ImageId": body["ImageId"], "Tags": body["TagSpecifications"][0]["Tags"],
                         "MetadataOptions": body["MetadataOptions"], "State": {"Name": "running"},
                         "BlockDeviceMappings": [{"Ebs": {"VolumeId": "vol-1", "DeleteOnTermination": True}}]}]
                self.instances += same
            return {"Instances": copy.deepcopy(same)}
        if operation == "describe-volumes":
            live = [i for i in self.instances if i["State"]["Name"] != "terminated" and i["Tags"] == infra.tags(RUN)]
            return {"Volumes": [] if args[:1] == ("--filters",) and not live else
                    [{"VolumeId": "vol-1", "Encrypted": self.encrypted, "VolumeType": "gp3", "Size": 50,
                      "Tags": infra.tags(RUN)}]}
        if operation == "describe-instance-attribute":
            return {"InstanceInitiatedShutdownBehavior": {"Value": self.shutdown}}
        if operation == "describe-instance-credit-specifications":
            return {"InstanceCreditSpecifications": [{"CpuCredits": self.credits}]}
        if operation == "terminate-instances":
            for i in self.instances:
                if i["InstanceId"] in args:
                    i["State"] = {"Name": "terminated"}
        if operation == "create-schedule":
            self.schedules[body["Name"]] = body
        if operation == "get-schedule":
            return self.schedules[args[1]]
        if operation == "list-schedules":
            return {"Schedules": [{"Name": n} for n in self.schedules]}
        if operation == "delete-schedule":
            del self.schedules[args[1]]
        if operation == "delete-security-group":
            self.groups = [g for g in self.groups if g["GroupId"] != args[1]]
        if operation == "send-command":
            return {"Command": {"CommandId": "c-1"}}
        if operation == "get-command-invocation":
            return {"Status": "Success", "StandardOutputContent": "\n".join(self.guard)}
        if operation == "list-object-versions":
            return {"Versions": self.objects}
        return {}

    def did(self, operation):
        return [c for c in self.calls if c[1] == operation]


def apply(aws, record=None, now=None, cidr=CIDR, az="us-east-2a", access="public"):
    record = {} if record is None else record
    args = argparse.Namespace(run_id=RUN, account_id=ACCOUNT, allow_cidr=cidr, az=az, access=access)
    with contextlib.redirect_stderr(io.StringIO()) as errors:
        try:
            provision.apply(aws, args, record, lambda: None, quiet, now or (lambda: LAUNCH + minutes(1)))
        finally:
            record["stderr"] = errors.getvalue()
    return record


class Provisioning(unittest.TestCase):
    def test_a_successful_run_is_complete_and_records_the_timeline(self):
        aws = FakeAWS()
        record = apply(aws)
        self.assertEqual(("i-0", True, ["vol-1"]), (record["instance"], record["hostTimerVerified"], record["volumes"]))
        self.assertEqual("2027-01-10T13:50:00+00:00", record["deadlines"]["hostShutdown"])
        (schedule,) = aws.schedules.values()
        self.assertEqual(("at(2027-01-10T13:55:00)", "UTC", {"Mode": "OFF"}, "DELETE"),
                         (schedule["ScheduleExpression"], schedule["ScheduleExpressionTimezone"],
                          schedule["FlexibleTimeWindow"], schedule["ActionAfterCompletion"]))
        self.assertEqual({"InstanceIds": ["i-0"]}, json.loads(schedule["Target"]["Input"]))
        order = [c[1] for c in aws.calls]
        self.assertLess(order.index("create-schedule"), order.index("wait"))  # nothing slow comes before it
        self.assertNotIn(ACCOUNT, json.dumps(record))
        self.assertEqual([], aws.did("terminate-instances"))

    def test_running_it_again_cannot_launch_a_second_instance(self):
        aws = FakeAWS()
        first = apply(aws)
        apply(aws, first)
        self.assertEqual(1, len(aws.instances))
        self.assertEqual({"%s-us-east-2a" % RUN}, {c[3]["ClientToken"] for c in aws.did("run-instances")})
        with self.assertRaises(DeployError):
            apply(aws, first, az="us-east-2b")

    def test_another_run_that_is_still_alive_stops_the_launch(self):
        aws = FakeAWS()
        aws.instances.append({"InstanceId": "i-old", "ClientToken": "x", "Tags": infra.tags(OTHER),
                              "State": {"Name": "running"}})
        with self.assertRaisesRegex(DeployError, "another run"):
            apply(aws)
        self.assertEqual([], aws.did("run-instances") + aws.did("create-security-group"))

    def test_every_failure_after_the_launch_terminates_the_instance(self):
        breakages = {
            "scheduler refused": lambda a: a.fail.update({"create-schedule": ("before", DeployError("AccessDenied"))}),
            "launch answer lost": lambda a: a.fail.update({"run-instances": ("after", DeployError("timed out"))}),
            "interrupted": lambda a: a.fail.update({"wait": ("before", KeyboardInterrupt())}),
            "host timer off": lambda a: a.guard.__setitem__(1, "inactive"),
            "host counts wrong": lambda a: a.guard.__setitem__(2, json.dumps({"launched": "2027-01-10T13:00:00+00:00"})),
            "agent never online": lambda a: a.fail.update({"send-command": ("before", DeployError("InvalidInstanceId"))}),
            "stop, not terminate": lambda a: setattr(a, "shutdown", "stop"),
            "standard credits": lambda a: setattr(a, "credits", "standard"),
            "volume unencrypted": lambda a: setattr(a, "encrypted", False),
        }
        for name, break_it in breakages.items():
            with self.subTest(name):
                aws, record = FakeAWS(), {}
                break_it(aws)
                with self.assertRaises(BaseException):
                    apply(aws, record)
                self.assertEqual(["terminated"], [i["State"]["Name"] for i in aws.instances])
                self.assertTrue(record["terminated"])
                with self.assertRaisesRegex(DeployError, "over"):
                    apply(aws, record)

    def test_a_failure_before_the_launch_launches_nothing(self):
        aws = FakeAWS()
        aws.fail["authorize-security-group-egress"] = ("before", DeployError("x failed: UnauthorizedOperation"))
        with self.assertRaises(DeployError):
            apply(aws)
        self.assertEqual([], aws.instances)

    def test_an_unterminable_instance_is_reported_loudly(self):
        aws, record = FakeAWS(), {}
        aws.fail.update({"create-schedule": ("before", DeployError("no")),
                         "terminate-instances": ("before", DeployError("no"))})
        with self.assertRaises(DeployError):
            apply(aws, record)
        self.assertIn("Terminate it in the EC2 console NOW", record["stderr"])

    def test_a_run_resumed_too_late_is_ended(self):
        aws = FakeAWS()
        record = apply(aws)
        with self.assertRaisesRegex(DeployError, "too old"):
            apply(aws, record, now=lambda: LAUNCH + minutes(46))
        self.assertEqual("terminated", aws.instances[0]["State"]["Name"])

    def test_two_commands_cannot_work_on_one_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            with cloud.run_record(tmp, RUN) as (record, save):
                save()
                with self.assertRaisesRegex(DeployError, "another command"):
                    with cloud.run_record(tmp, RUN):
                        pass
            self.assertEqual(0o600, (pathlib.Path(tmp) / (RUN + ".json")).stat().st_mode & 0o777)

    def test_wrong_account_region_profile_or_credentials_are_refused(self):
        cloud.verify_account(FakeAWS(), ACCOUNT, "us-east-2")
        for account, region in (("1" * 12, "us-east-2"), (ACCOUNT, "us-east-1"), ("", "us-east-2")):
            with self.assertRaises(DeployError):
                cloud.verify_account(FakeAWS(), account, region)
        with mock.patch.dict("os.environ", {}, clear=True):
            cloud.Cloud("synthetic")
            for profile in (None, "", "default"):
                with self.assertRaises(DeployError):
                    cloud.Cloud(profile)
        with mock.patch.dict("os.environ", {"AWS_ACCESS_KEY_ID": "synthetic"}):
            with self.assertRaises(DeployError):
                cloud.Cloud("synthetic")

    def test_plan_and_apply_without_the_flag_call_nothing(self):
        for argv in (["plan"], ["apply", "--profile", "synthetic", "--run-id", RUN]):
            out = io.StringIO()
            with mock.patch.object(provision, "Cloud") as made, contextlib.redirect_stdout(out):
                provision.main(argv)
            made.assert_not_called()
            self.assertIn("nothing was called", out.getvalue())

    def test_a_weakened_launch_request_is_refused(self):
        good = infra.launch_request(RUN, "us-east-2a", "subnet-1", "sg-1")
        self.assertEqual([], infra.launch_problems(good, RUN))
        ebs = lambda r: r["BlockDeviceMappings"][0]["Ebs"]
        for change in (lambda r: r.update(InstanceType="t4g.2xlarge"), lambda r: r.update(MaxCount=2),
                       lambda r: r.update(KeyName="k"), lambda r: ebs(r).update(Encrypted=False),
                       lambda r: ebs(r).pop("DeleteOnTermination"), lambda r: ebs(r).update(VolumeSize=500),
                       lambda r: r["MetadataOptions"].update(HttpPutResponseHopLimit=2),
                       lambda r: r.update(InstanceInitiatedShutdownBehavior="stop"),
                       lambda r: r["CreditSpecification"].update(CpuCredits="standard"),
                       lambda r: r["TagSpecifications"].pop(), lambda r: r["TagSpecifications"][0].update(
                           Tags=infra.tags(OTHER))):
            bad = copy.deepcopy(good)
            change(bad)
            self.assertTrue(infra.launch_problems(bad, RUN), bad)

    def test_only_https_from_one_address_may_be_open(self):
        fine = infra.ingress(CIDR)
        self.assertEqual([], infra.ingress_problems(fine, CIDR))
        web = infra.permission(80, "0.0.0.0/0")
        self.assertTrue(infra.ingress_problems(fine + [web], CIDR))
        self.assertEqual([], infra.ingress_problems(fine + [web], CIDR, certificate_window=True))
        for extra in (infra.permission(22, CIDR), infra.permission(3306, "0.0.0.0/0"), infra.permission(8080, CIDR),
                      infra.permission(443, "0.0.0.0/0"), {"IpProtocol": "-1", "IpRanges": [{"CidrIp": CIDR}]},
                      {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "IpRanges": [],
                       "Ipv6Ranges": [{"CidrIpv6": "::/0"}]}):
            self.assertTrue(infra.ingress_problems(fine + [extra], CIDR, certificate_window=True), extra)
        for text in ("0.0.0.0/0", "8.8.8.0/24", "10.0.0.1/32", "2001:4860:4860::8888/128", "nonsense"):
            with self.assertRaises(DeployError, msg=text):
                infra.owner_cidr(text)

    def test_dotted_error_codes_are_recognised(self):
        done = argparse.Namespace(returncode=254, stdout="", stderr="An error occurred (InvalidPermission.Duplicate) x")
        with mock.patch("common.subprocess.run", return_value=done):
            with self.assertRaisesRegex(DeployError, "InvalidPermission.Duplicate"):
                __import__("common").aws("ec2", "authorize-security-group-ingress")


class HostGuard(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = pathlib.Path(tmp.name) / "state"
        self.stopped = []

    def check(self, minute, fetch=lambda: "2027-01-10T12:00:00Z"):
        with contextlib.redirect_stdout(io.StringIO()):
            return deadline.check(self.state, fetch, LAUNCH + minutes(minute), lambda: self.stopped.append(minute), quiet)

    def mark(self, launched="2027-01-10T12:00:00+00:00"):
        (self.state / "healthy").write_text(json.dumps({"launched": launched}))

    def test_only_this_launch_s_marker_counts(self):
        self.check(0)
        for text in ("", "{}", "yes", '{"launched": "2027-01-09T12:00:00+00:00"}'):
            (self.state / "healthy").write_text(text)
            self.assertIn("not healthy", self.check(45), text)
        self.mark("2027-01-10T12:00:00Z")
        self.assertIsNone(self.check(45))

    def test_unhealthy_is_ended_at_45_and_healthy_at_110(self):
        self.assertIsNone(self.check(44))
        self.assertIn("healthy", self.check(45))
        self.mark()
        self.assertIsNone(self.check(109))
        self.assertIn("110", self.check(110))

    def test_a_reboot_keeps_the_original_deadline(self):
        self.check(0)
        self.mark()

        def unreachable():
            raise AssertionError("metadata must not be read again")

        self.assertIsNone(self.check(100, unreachable))
        self.assertIsNotNone(self.check(300, unreachable))  # first run after a missed deadline
        later = lambda: "2027-01-10T15:00:00Z"
        self.assertIsNotNone(self.check(111, later))

    def test_anything_unknown_counts_as_expired(self):
        def broken():
            raise OSError("no metadata")

        self.assertIn("cannot be established", self.check(1, broken))
        self.state.mkdir(exist_ok=True)
        for text in ("", "{}", '{"launched": "yesterday"}', '{"launched": "2027-01-10T12:00:00"}'):
            (self.state / "deadline.json").write_text(text)
            self.assertIn("cannot be established", self.check(1), text)

    def test_user_data_arms_the_guard_before_anything_slow(self):
        data = infra.user_data()
        for earlier, later in (("shutdown -P +108", "cat >/opt"), ("trap 'shutdown -P now' ERR", "cat >/opt"),
                               ("enable --now marketplace-deadline.timer", "apt-get -o"),
                               ("test -s /var/lib/marketplace/deadline.json", "apt-get -o")):
            self.assertLess(data.index(earlier), data.index(later))
        self.assertIn("set -euo pipefail", data)
        embedded = data.split("<<'GUARD'\n")[1].split("\nGUARD\n")[0]
        self.assertEqual((ROOT / "scripts/deploy/deadline.py").read_text().rstrip("\n"), embedded)
        self.assertNotRegex(data, r"(?i)password|secret_access|AKIA")


class Teardown(unittest.TestCase):
    def world(self):
        aws = FakeAWS()
        record = apply(aws)
        aws.instances.append({"InstanceId": "i-unrelated", "Tags": [{"Key": "Name", "Value": "ev"}],
                              "State": {"Name": "running"}})
        aws.groups.append({"GroupId": "sg-default", "GroupName": "default", "VpcId": "vpc-default", "Tags": []})
        aws.schedules["someone-elses"] = {}
        item = lambda key, when: {"Key": key, "VersionId": "v", "LastModified": when}
        aws.objects = [item("deployment/products/1/a.png", "2027-01-10T12:30:00+00:00"),
                       item("deployment/products/1/older.png", "2027-01-01T00:00:00+00:00"),
                       item("products/original.png", "2027-01-10T12:30:00+00:00")]
        aws.calls.clear()
        return aws, record

    def run_window(self, aws, record, apply_it):
        with contextlib.redirect_stdout(io.StringIO()):
            teardown.window(aws, RUN, record, lambda: None, apply_it)

    def test_a_hung_command_holding_the_run_does_not_block_teardown(self):
        with tempfile.TemporaryDirectory() as tmp:
            with cloud.run_record(tmp, RUN) as (record, save):
                record["instance"] = "i-1"
                save()
                with self.assertRaisesRegex(DeployError, "another command"):
                    with cloud.run_record(tmp, RUN):
                        pass
                with contextlib.redirect_stderr(io.StringIO()) as warned, \
                        cloud.run_record(tmp, RUN, even_if_busy=True) as (other, write):
                    other["instance"] = "changed"
                    write()
                self.assertIn("WARNING", warned.getvalue())
            with cloud.run_record(tmp, RUN) as (record, _):
                self.assertEqual("i-1", record["instance"])  # the holder's record was not overwritten

    def test_dry_run_changes_nothing(self):
        aws, record = self.world()
        self.run_window(aws, record, False)
        self.assertFalse([c for c in aws.calls if not c[1].startswith(("describe-", "list-"))])

    def test_only_this_runs_resources_are_removed(self):
        aws, record = self.world()
        self.run_window(aws, record, True)
        self.assertEqual([("--instance-ids", "i-0")], [c[2] for c in aws.did("terminate-instances")])
        self.assertEqual(["sg-default"], [g["GroupId"] for g in aws.groups])
        self.assertEqual(["someone-elses"], list(aws.schedules))
        (deleted,) = aws.did("delete-objects")
        self.assertEqual(["deployment/products/1/a.png"], [o["Key"] for o in deleted[3]["Delete"]["Objects"]])
        self.assertEqual({"ec2", "scheduler", "s3api"}, {c[0] for c in aws.calls})  # never ECR, IAM or SSM
        self.assertEqual("running", aws.instances[-1]["State"]["Name"])
        self.assertEqual([], [v for v in teardown.found(aws, RUN).values() if v])

    def test_a_filter_that_returned_too_much_is_not_believed(self):
        aws, record = self.world()
        aws.filtered = lambda items, args: items
        self.assertEqual(["i-0"], teardown.found(aws, RUN)["instances"])
        self.assertEqual(["sg-0"], teardown.found(aws, RUN)["securityGroups"])

    def test_a_missing_schedule_group_means_no_schedules_but_a_denial_is_not_nothing(self):
        aws, _ = self.world()
        aws.fail["list-schedules"] = ("before", DeployError("x failed: ResourceNotFoundException"))
        self.assertEqual([], teardown.found(aws, RUN)["schedules"])
        aws.fail["list-schedules"] = ("before", DeployError("x failed: AccessDeniedException"))
        with self.assertRaises(DeployError):
            teardown.found(aws, RUN)

    def test_a_record_that_disagrees_stops_everything(self):
        aws, record = self.world()
        record["instance"] = "i-something-else"
        with self.assertRaises(DeployError):
            self.run_window(aws, record, True)
        self.assertEqual([], aws.did("terminate-instances"))


class NewPolicies(unittest.TestCase):
    def statements(self, name):
        return json.loads((ROOT / "deploy/aws/iam" / (name + ".json")).read_text())["Statement"]

    def allowed(self, name):
        listed = lambda v: v if isinstance(v, list) else [v]
        return [(s, a) for s in self.statements(name) if s["Effect"] == "Allow" for a in listed(s["Action"])]

    def test_no_wildcard_action_long_lived_key_or_registry_write(self):
        for name in ("provisioner", "teardown", "scheduler-role"):
            for s, action in self.allowed(name + ".permissions"):
                self.assertNotIn("*", action, name)
                self.assertFalse(action.startswith("ecr:"), name)
                self.assertFalse(action.startswith("iam:") and action not in (
                    "iam:PassRole", "iam:GetRole", "iam:GetInstanceProfile"), name)

    def test_scheduler_role_only_terminates_tagged_instances_from_its_group(self):
        ((s, action),) = self.allowed("scheduler-role.permissions")
        self.assertEqual("ec2:TerminateInstances", action)
        self.assertEqual({"StringEquals": {"ec2:ResourceTag/Project": infra.PROJECT}}, s["Condition"])
        (trust,) = self.statements("scheduler-role.trust")
        self.assertEqual({"Service": "scheduler.amazonaws.com"}, trust["Principal"])
        self.assertIn("schedule-group/" + infra.SCHEDULE_GROUP, trust["Condition"]["StringEquals"]["aws:SourceArn"])

    def test_roles_are_passed_only_to_their_service(self):
        passed = {s["Resource"].split("/")[-1]: s["Condition"]["StringEquals"]["iam:PassedToService"]
                  for s, a in self.allowed("provisioner.permissions") if a == "iam:PassRole"}
        self.assertEqual({infra.INSTANCE_PROFILE: "ec2.amazonaws.com",
                          infra.SCHEDULER_ROLE: "scheduler.amazonaws.com"}, passed)

    def test_launch_conditions_match_what_the_script_requests(self):
        by_sid = {s["Sid"]: s for s in self.statements("provisioner.permissions")}
        request = infra.launch_request(RUN, "us-east-2a", "s", "g")
        instance = by_sid["LaunchInstance"]["Condition"]
        self.assertEqual(request["InstanceType"], instance["StringEquals"]["ec2:InstanceType"])
        self.assertEqual("1", instance["NumericLessThanEquals"]["ec2:MetadataHttpPutResponseHopLimit"])
        volume = by_sid["LaunchVolume"]["Condition"]
        self.assertEqual("true", volume["Bool"]["ec2:Encrypted"])
        self.assertEqual(str(infra.VOLUME_GIB), volume["NumericLessThanEquals"]["ec2:VolumeSize"])
        self.assertTrue(by_sid["LaunchFromThePinnedImage"]["Resource"].endswith("image/" + infra.AMI))

    def test_destruction_needs_the_project_tag_or_the_project_prefix(self):
        for s, action in self.allowed("teardown.permissions"):
            if action.startswith(("ec2:Terminate", "ec2:Delete")):
                self.assertEqual({"StringEquals": {"ec2:ResourceTag/Project": infra.PROJECT}}, s["Condition"], action)
            if action.startswith("s3:Delete"):
                self.assertTrue(s["Resource"].endswith("/deployment/products/*"), action)
        self.assertNotIn("ec2:RunInstances", [a for _, a in self.allowed("teardown.permissions")])
