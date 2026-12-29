#!/usr/bin/env python3
"""
Owner side: launch the one demonstration instance.

  provision.py plan                                  offline: a new run ID and what would be created
  provision.py check  --profile P --account-id N     read-only preconditions
  provision.py apply  --profile P --account-id N --run-id R --apply
  provision.py apply  --profile P --account-id N --run-id R --access public --allow-cidr A/32 --apply

The default, `tunnel`, opens nothing: the application is reached only through Session Manager (tunnel.py). Public
ingress happens only with `--access public`.
`apply` creates a security group, the instance and the termination schedule. Anything that goes wrong after the
launch terminates the instance. Run it again with the same run ID to resume; it cannot launch a second one.
"""
import argparse, datetime, json, os, secrets, signal, sys, tempfile, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import infra
from cloud import Cloud, run_record, verify_account
from common import DeployError, access_mode
from parameters import REGION

LIVE = ["pending", "running", "shutting-down", "stopping", "stopped"]


def new_run_id():
    return "r%s-%s" % (datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d"), secrets.token_hex(3))


def instances(cloud, *filters):
    answer = cloud("ec2", "describe-instances", "--filters", *filters)
    return [i for r in answer.get("Reservations", []) for i in r["Instances"]]


def preflight(cloud, run_id, zone):
    """Read-only. Returns (subnet, problems)."""
    problems = []
    images = cloud("ec2", "describe-images", "--image-ids", infra.AMI).get("Images", [])
    if not images or (images[0].get("OwnerId"), images[0].get("Name"), images[0].get("Architecture"),
                      images[0].get("State")) != (infra.AMI_OWNER, infra.AMI_NAME, "arm64", "available"):
        problems.append("the pinned image is not Canonical's expected ARM64 image")
    subnets = cloud("ec2", "describe-subnets", "--filters", "Name=default-for-az,Values=true",
                    "Name=availability-zone,Values=" + zone).get("Subnets", [])
    if len(subnets) != 1:
        problems.append("no default subnet in " + zone)
    others = [i for i in instances(cloud, "Name=tag:Project,Values=" + infra.PROJECT,
                                   "Name=instance-state-name,Values=" + ",".join(LIVE))
              if not infra.owned(i, run_id)]
    if others:
        problems.append("an instance of another run exists: tear it down first")
    for what, call in (
            ("instance profile " + infra.INSTANCE_PROFILE,
             ("iam", "get-instance-profile", "--instance-profile-name", infra.INSTANCE_PROFILE)),
            ("role " + infra.SCHEDULER_ROLE, ("iam", "get-role", "--role-name", infra.SCHEDULER_ROLE)),
            ("schedule group " + infra.SCHEDULE_GROUP,
             ("scheduler", "get-schedule-group", "--name", infra.SCHEDULE_GROUP))):
        try:
            cloud(*call)
        except DeployError as e:
            problems.append("%s: %s" % (what, e))
    return (subnets[0] if len(subnets) == 1 else None), problems


def security_group(cloud, run_id, vpc_id, cidr):
    """This run's group with exactly the expected rules, created or completed."""
    name = "%s-%s" % (infra.PROJECT, run_id)
    find = lambda: cloud("ec2", "describe-security-groups", "--filters", "Name=group-name,Values=" + name,
                         "Name=vpc-id,Values=" + vpc_id).get("SecurityGroups", [])
    if not find():
        cloud("ec2", "create-security-group", body={
            "GroupName": name, "Description": "temporary marketplace demonstration", "VpcId": vpc_id,
            "TagSpecifications": [{"ResourceType": "security-group", "Tags": infra.tags(run_id)}]})
    (group,) = find()
    if not infra.owned(group, run_id):
        raise DeployError("a security group with this name is not this run's")
    gid = group["GroupId"]

    def rule(operation, permissions, tolerated):
        try:
            cloud("ec2", operation, body={"GroupId": gid, "IpPermissions": permissions})
        except DeployError as e:
            if tolerated not in str(e):
                raise

    rule("revoke-security-group-egress", [{"IpProtocol": "-1", "IpRanges": [{"CidrIp": "0.0.0.0/0"}]}],
         "InvalidPermission.NotFound")
    for p in infra.EGRESS:
        rule("authorize-security-group-egress", [p], "InvalidPermission.Duplicate")
    if infra.ingress(cidr):
        rule("authorize-security-group-ingress", infra.ingress(cidr), "InvalidPermission.Duplicate")
    (group,) = find()
    problems = infra.ingress_problems(group.get("IpPermissions", []), cidr)
    if problems:
        raise DeployError("security group: " + "; ".join(problems))
    return gid


def launch(cloud, request):
    with tempfile.NamedTemporaryFile("w", suffix=".sh") as data:
        data.write(infra.user_data())
        data.flush()
        # --user-data beside the JSON: the CLI encodes a file given this way
        return cloud("ec2", "run-instances", "--user-data", "file://" + data.name, body=request)


def terminate_run(cloud, run_id, token, known=None, sleep=time.sleep):
    """Terminate whatever this run launched. A launch whose answer never arrived is found by its client token,
    asking several times because a new instance is not listed at once."""
    ids = [known] if known else []
    for attempt in range(1 if known else 6):
        if not ids:
            if attempt:
                sleep(5)
            ids = [i["InstanceId"] for i in instances(cloud, "Name=client-token,Values=" + token)
                   if infra.owned(i, run_id) and i["State"]["Name"] in LIVE]
    if ids:
        cloud("ec2", "terminate-instances", "--instance-ids", *ids)
    return ids


def ensure_schedule(cloud, request):
    try:
        cloud("scheduler", "create-schedule", body=request)
    except DeployError as e:
        if "ConflictException" not in str(e):
            raise
    found = cloud("scheduler", "get-schedule", "--name", request["Name"], "--group-name", request["GroupName"])
    target = found.get("Target") or {}
    if (found.get("ScheduleExpression"), found.get("State"), target.get("Input"), target.get("RoleArn")) != (
            request["ScheduleExpression"], "ENABLED", request["Target"]["Input"], request["Target"]["RoleArn"]):
        raise DeployError("the termination schedule is not the one requested")


def verify_instance(cloud, run_id, instance_id):
    (instance,) = instances(cloud, "Name=instance-id,Values=" + instance_id)
    ids = [b["Ebs"]["VolumeId"] for b in instance.get("BlockDeviceMappings", [])]
    volumes = cloud("ec2", "describe-volumes", "--volume-ids", *ids).get("Volumes", []) if ids else []
    behaviour = cloud("ec2", "describe-instance-attribute", "--instance-id", instance_id,
                      "--attribute", "instanceInitiatedShutdownBehavior")["InstanceInitiatedShutdownBehavior"]["Value"]
    credit = cloud("ec2", "describe-instance-credit-specifications", "--instance-ids", instance_id)
    problems = infra.instance_problems(instance, volumes, behaviour,
                                       credit["InstanceCreditSpecifications"][0]["CpuCredits"], run_id)
    if problems:
        raise DeployError("the instance is not as required: " + "; ".join(problems))
    return ids


GUARD_CHECK = ["systemctl is-enabled marketplace-deadline.timer", "systemctl is-active marketplace-deadline.timer",
               "cat /var/lib/marketplace/deadline.json"]


def verify_host_guard(cloud, instance_id, launched, sleep=time.sleep, attempts=60):
    """Asks the host, through SSM, whether its own timer is armed for this launch. About ten minutes at most."""
    command = None
    for _ in range(attempts):
        sleep(10)
        try:
            if command is None:
                command = cloud("ssm", "send-command", "--instance-ids", instance_id, "--document-name",
                                "AWS-RunShellScript", body={"Parameters": {"commands": GUARD_CHECK}})["Command"]["CommandId"]
                continue
            result = cloud("ssm", "get-command-invocation", "--command-id", command, "--instance-id", instance_id)
        except DeployError as e:
            if "InvalidInstanceId" in str(e) or "InvocationDoesNotExist" in str(e):
                continue  # the agent is not registered yet
            raise
        if result.get("Status") in ("Pending", "InProgress", "Delayed"):
            continue
        lines = result.get("StandardOutputContent", "").split("\n", 2)
        if result.get("Status") == "Success" and lines[:2] == ["enabled", "active"]:
            armed = datetime.datetime.fromisoformat(json.loads(lines[2])["launched"])
            if abs((armed - launched).total_seconds()) <= 120:
                return
            raise DeployError("the host timer counts from a different launch time")
        command = None  # not armed yet: the first boot may still be running
    raise DeployError("the host timer could not be verified")


def apply(cloud, args, record, save, sleep=time.sleep, clock=None):
    now = clock or (lambda: datetime.datetime.now(datetime.timezone.utc))
    access = access_mode(args.access)
    if record.get("access", access) != access:
        raise DeployError("this run was started with --access %s; start a new run to change it" % record["access"])
    if access == "tunnel" and args.allow_cidr:
        raise DeployError("a tunnel run opens nothing: leave out --allow-cidr, or ask for --access public")
    cidr = None if access == "tunnel" else infra.owner_cidr(args.allow_cidr)
    record["access"] = access
    zone = record.setdefault("zone", args.az)
    if zone != args.az:
        raise DeployError("this run belongs to %s; start a new run to use another zone" % zone)
    if record.get("terminated"):
        raise DeployError("this run is over: start a new one")
    subnet, problems = preflight(cloud, args.run_id, zone)
    if problems:
        raise DeployError("preconditions not met:\n - " + "\n - ".join(problems))
    save()
    record["securityGroup"] = security_group(cloud, args.run_id, subnet["VpcId"], cidr)
    save()
    request = infra.launch_request(args.run_id, zone, subnet["SubnetId"], record["securityGroup"])
    problems = infra.launch_problems(request, args.run_id)
    if problems:
        raise DeployError("launch request refused: " + "; ".join(problems))
    token = request["ClientToken"]
    print("Set an alarm for 2 hours now. Within 5 minutes, check that EventBridge Scheduler group %s has a schedule.\n"
          "If this command dies first: EC2 console, %s, terminate the instance tagged Project=%s "
          "(docs/aws-https-proxy.md, section 10)." % (infra.SCHEDULE_GROUP, REGION, infra.PROJECT), file=sys.stderr)
    try:  # from here on, any failure or interruption ends the instance
        instance = launch(cloud, request)["Instances"][0]
        launched = datetime.datetime.fromisoformat(instance["LaunchTime"].replace("Z", "+00:00"))
        record["instance"] = instance["InstanceId"]
        record["deadlines"] = infra.deadlines(launched)
        save()
        if now() >= launched + infra.ABORT_AFTER:
            raise DeployError("this launch is too old to continue")
        ensure_schedule(cloud, infra.schedule_request(args.run_id, args.account_id, instance["InstanceId"], launched))
        record["schedule"] = "%s/%s-%s" % (infra.SCHEDULE_GROUP, infra.PROJECT, args.run_id)
        save()
        cloud("ec2", "wait", "instance-running", "--instance-ids", instance["InstanceId"])
        record["volumes"] = verify_instance(cloud, args.run_id, instance["InstanceId"])
        save()
        verify_host_guard(cloud, instance["InstanceId"], launched, sleep)
        record["hostTimerVerified"] = True
        save()
    except BaseException:
        print("something failed after the launch request: terminating", file=sys.stderr)
        try:
            ended = terminate_run(cloud, args.run_id, token, record.get("instance"), sleep)
            record["terminated"] = True
            save()
            print("terminate requested for: %s" % (", ".join(ended) or
                  "no instance found; confirm in the EC2 console that none is running"), file=sys.stderr)
        except Exception as e:
            print("COULD NOT TERMINATE (%s). Terminate it in the EC2 console NOW." % e, file=sys.stderr)
        raise
    return record


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("plan", "check", "apply"))
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--region", default=REGION)
    p.add_argument("--az", default=REGION + "a", choices=[REGION + z for z in "abc"])
    p.add_argument("--run-id")
    p.add_argument("--allow-cidr")
    p.add_argument("--access", choices=("tunnel", "public"), default="tunnel")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    a = p.parse_args(argv)
    try:
        if a.run_id and not infra.RUN_ID.match(a.run_id):
            raise DeployError("not a run ID from `plan`")
        if a.action == "plan" or (a.action == "apply" and not a.apply):
            run_id = a.run_id or new_run_id()
            example = infra.launch_request(run_id, a.az, "<default subnet>", "<new security group>")
            opened = "none" if a.access == "tunnel" else "tcp 443 from <your address>/32"
            print(json.dumps({"runId": run_id, "access": a.access, "securityGroup": {"ingress": opened,
                              "egress": "tcp 443 and 80"}, "instance": example,
                              "schedule": "terminate at launch + 115 minutes"}, indent=1))
            print("plan only: nothing was called and nothing was created")
            return
        def interrupted(number, frame):  # a closed terminal must reach the abort path too
            raise KeyboardInterrupt
        for number in (signal.SIGTERM, signal.SIGHUP):
            signal.signal(number, interrupted)
        cloud = Cloud(a.profile)
        verify_account(cloud, a.account_id or "", a.region)
        if a.action == "check":
            _, problems = preflight(cloud, a.run_id or "none", a.az)
            print("\n".join("NOT MET: " + x for x in problems) or "all preconditions met")
            sys.exit(1 if problems else 0)
        if not a.run_id or (a.access == "public" and not a.allow_cidr):
            raise DeployError("apply needs --run-id (from plan); --access public also needs --allow-cidr")
        with run_record(a.state_dir, a.run_id) as (record, save):
            apply(cloud, a, record, save)
            print(json.dumps(record["deadlines"], indent=1))
            print("instance %s is running and both timers are verified" % record["instance"])
    except DeployError as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
