#!/usr/bin/env python3
"""
Owner side: open port 80, have the host issue its certificate, close port 80 again, whatever happened.

  certificate.py --profile P --account-id N --run-id R [--staging] --apply
  certificate.py --profile P --account-id N --run-id R --close --apply      only close port 80

Without --apply it only says what it would do.
"""
import argparse, datetime, os, signal, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import infra
from cloud import Cloud, run_record, verify_account
from common import DeployError, access_mode
from parameters import REGION

HOST_SCRIPT = "/opt/marketplace/scripts/deploy/tls.py"
LAST_ISSUE = datetime.timedelta(minutes=80)  # after the launch: this holds the run's lock, which teardown needs


def group_and_owner(cloud, run_id, group_id, access="tunnel"):
    """(the run's security group, the one address allowed on 443, or None for a tunnel run)."""
    groups = cloud("ec2", "describe-security-groups", "--filters", "Name=group-id,Values=" + group_id)
    found = groups.get("SecurityGroups", [])
    if len(found) != 1:
        raise DeployError("the security group was not found")
    group = found[0]
    if not infra.owned(group, run_id):
        raise DeployError("the security group is not this run's")
    if access_mode(access) == "tunnel":
        return group, None
    https = [r["CidrIp"] for p in group["IpPermissions"] if p.get("FromPort") == 443 for r in p["IpRanges"]]
    if len(https) != 1:
        raise DeployError("expected exactly one address allowed on 443")
    return group, infra.owner_cidr(https[0])


def close_port_80(cloud, run_id, group_id, sleep=time.sleep):
    for attempt in range(5):
        try:
            try:
                cloud("ec2", "revoke-security-group-ingress",
                      body={"GroupId": group_id, "IpPermissions": [infra.permission(80, "0.0.0.0/0")]})
            except DeployError as e:
                if "InvalidPermission.NotFound" not in str(e):
                    raise
            group, cidr = group_and_owner(cloud, run_id, group_id, "public")
            problems = infra.ingress_problems(group["IpPermissions"], cidr)
            if problems:
                raise DeployError("; ".join(problems))
            return
        except DeployError as e:
            last = e
            sleep(3)
    raise DeployError("PORT 80 MAY STILL BE OPEN (%s): remove the rule in the EC2 console now" % last)


def run_on_host(cloud, instance_id, command, sleep=time.sleep, attempts=60, limit=300, wait=None,
                clock=time.monotonic):
    """Waits up to attempts x 5 s, and no longer than `wait` s of wall-clock time whatever the AWS calls take. The
    host stops the command after `limit` s even if this side is gone."""
    sent = cloud("ssm", "send-command", "--instance-ids", instance_id, "--document-name", "AWS-RunShellScript",
                 body={"Parameters": {"commands": [command], "executionTimeout": [str(limit)]}})["Command"]["CommandId"]
    give_up = None if wait is None else clock() + wait
    for _ in range(attempts):
        if give_up is not None and clock() >= give_up:
            break
        sleep(5)
        try:
            result = cloud("ssm", "get-command-invocation", "--command-id", sent, "--instance-id", instance_id)
        except DeployError as e:
            if "InvocationDoesNotExist" not in str(e):
                raise
            continue
        if result.get("Status") not in ("Pending", "InProgress", "Delayed"):
            if result.get("Status") != "Success":
                error = DeployError("the host command ended as %s: %s" % (
                    result.get("Status"), result.get("StandardErrorContent", "")[-600:]))
                error.output = result.get("StandardOutputContent", "")
                raise error
            return result.get("StandardOutputContent", "")
    raise DeployError("the host command did not finish")


def live_instance(cloud, run_id, record):
    """(instance, group id) of this run's running instance, checked by tags."""
    instance_id, group_id = record.get("instance"), record.get("securityGroup")
    if not instance_id or not group_id or record.get("terminated"):
        raise DeployError("this run has no live instance")
    answer = cloud("ec2", "describe-instances", "--filters", "Name=instance-id,Values=" + instance_id)
    (instance,) = [i for r in answer.get("Reservations", []) for i in r["Instances"]]
    if not infra.owned(instance, run_id) or instance["State"]["Name"] != "running":
        raise DeployError("the recorded instance is not this run's running instance")
    return instance, group_id


def issue(cloud, run_id, record, staging, sleep=time.sleep, now=None):
    if access_mode(record.get("access")) != "public":
        raise DeployError("a tunnel run has no public certificate and never opens port 80")
    launched = (record.get("deadlines") or {}).get("launched")
    now = now or datetime.datetime.now(datetime.timezone.utc)
    if launched and now >= datetime.datetime.fromisoformat(launched) + LAST_ISSUE:
        raise DeployError("too close to the teardown to issue a certificate")
    instance, group_id = live_instance(cloud, run_id, record)
    instance_id, ip = instance["InstanceId"], instance["PublicIpAddress"]
    group, cidr = group_and_owner(cloud, run_id, group_id, "public")
    problems = infra.ingress_problems(group["IpPermissions"], cidr, certificate_window=True)
    if problems:
        raise DeployError("unexpected rules before issuing: " + "; ".join(problems))
    try:  # the close runs even if opening failed half way, or the terminal is interrupted
        try:
            cloud("ec2", "authorize-security-group-ingress",
                  body={"GroupId": group_id, "IpPermissions": [infra.permission(80, "0.0.0.0/0")]})
        except DeployError as e:
            if "InvalidPermission.Duplicate" not in str(e):
                raise
        return run_on_host(cloud, instance_id, "python3 %s issue --ip %s%s" % (
            HOST_SCRIPT, ip, " --staging" if staging else ""), sleep)
    finally:
        close_port_80(cloud, run_id, group_id, sleep)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--region", default=REGION)
    p.add_argument("--run-id")
    p.add_argument("--staging", action="store_true")
    p.add_argument("--close", action="store_true")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    a = p.parse_args(argv)
    if not a.apply:
        print("would open tcp 80 to 0.0.0.0/0, run tls.py issue on the instance, then close it. Nothing was called.")
        return
    try:
        if not a.run_id or not infra.RUN_ID.match(a.run_id):
            raise DeployError("--run-id is required")

        def interrupted(number, frame):
            raise KeyboardInterrupt
        for number in (signal.SIGTERM, signal.SIGHUP):
            signal.signal(number, interrupted)
        cloud = Cloud(a.profile)
        verify_account(cloud, a.account_id or "", a.region)
        with run_record(a.state_dir, a.run_id) as (record, _):
            if a.close and access_mode(record.get("access")) != "public":
                raise DeployError("a tunnel run never opens port 80")
            if a.close:
                close_port_80(cloud, a.run_id, record.get("securityGroup", ""))
            else:
                print(issue(cloud, a.run_id, record, a.staging), end="")
            print("port 80 is closed")
    except DeployError as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
