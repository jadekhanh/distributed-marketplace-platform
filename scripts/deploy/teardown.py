#!/usr/bin/env python3
"""
Owner side: remove what one run created, and check that it is gone. Without --apply nothing is changed.

  teardown.py window --profile P --account-id N --run-id R [--apply]   instance, schedule, security group, demo images
  teardown.py verify --profile P --account-id N --run-id R             read-only: what is left
  teardown.py final                                                   prints the end-of-project checklist

Only resources carrying this run's Project and RunId tags are touched. ECR images, IAM roles and the bucket are not.
Parameters are removed with provision_parameters.py and its own profile.
"""
import argparse, datetime, os, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import infra
from cloud import Cloud, run_record, verify_account
from common import DeployError
from parameters import REGION

BUCKET = "jade-and-plushies-gang-marketplace"
PREFIX = "deployment/products/"
FINAL = """End of the project, in the console, only after you approve final cleanup:
 1. provision_parameters.py delete --apply (MarketplaceSecrets); check /marketplace/ is empty
 2. roles marketplace-instance (and its instance profile), marketplace-catalog-images, marketplace-scheduler
 3. schedule group marketplace-temp; permission sets MarketplaceProvision, MarketplaceTeardown, MarketplaceSecrets
 4. ECR: the images, then the nine repositories
 5. marketplace-gha-publish, marketplace-publish-boundary, the OIDC provider, MarketplaceFoundation
 6. GitHub secret AWS_ROLE_ARN; local SSO profiles
 7. billing after 24-72 hours and at month end
KEEP: the bucket and everything outside deployment/products/, the default VPC, account budgets, existing IAM users."""


def found(cloud, run_id):
    """This run's resources as AWS reports them; the tags are checked again here, not only by the filter."""
    f = ("Name=tag:Project,Values=" + infra.PROJECT, "Name=tag:RunId,Values=" + run_id)

    def mine(operation, key, *extra):
        return [r for r in cloud("ec2", operation, "--filters", *f, *extra).get(key, []) if infra.owned(
            dict(r, Tags=r.get("Tags") or r.get("TagSet")), run_id)]

    reservations = cloud("ec2", "describe-instances", "--filters", *f).get("Reservations", [])
    name = "%s-%s" % (infra.PROJECT, run_id)
    try:
        schedules = cloud("scheduler", "list-schedules", "--group-name", infra.SCHEDULE_GROUP,
                          "--name-prefix", name).get("Schedules", [])
    except DeployError as e:
        if "ResourceNotFoundException" not in str(e):  # no group, so no schedule; anything else is unknown
            raise
        schedules = []
    return {
        "instances": [i["InstanceId"] for r in reservations for i in r["Instances"]
                      if infra.owned(i, run_id) and i["State"]["Name"] != "terminated"],
        "volumes": [v["VolumeId"] for v in mine("describe-volumes", "Volumes")],
        "interfaces": [n["NetworkInterfaceId"] for n in mine("describe-network-interfaces", "NetworkInterfaces")],
        "securityGroups": [g["GroupId"] for g in mine("describe-security-groups", "SecurityGroups")
                           if g["GroupName"] != "default"],
        "schedules": [s["Name"] for s in schedules if s["Name"] == name],
    }


def demo_objects(cloud, since):
    """Versions and delete markers under the project prefix written since this run's launch."""
    answer = cloud("s3api", "list-object-versions", "--bucket", BUCKET, "--prefix", PREFIX)
    result = []
    for v in answer.get("Versions", []) + answer.get("DeleteMarkers", []):
        modified = datetime.datetime.fromisoformat(v["LastModified"].replace("Z", "+00:00"))
        if v["Key"].startswith(PREFIX) and modified >= since:
            result.append({"Key": v["Key"], "VersionId": v["VersionId"]})
    return result


def window(cloud, run_id, record, save, apply):
    left = found(cloud, run_id)
    if record.get("instance") and set(left["instances"]) - {record["instance"]}:
        raise DeployError("an instance tagged for this run is not the recorded one: look before deleting")
    launched = (record.get("deadlines") or {}).get("launched")
    objects = demo_objects(cloud, datetime.datetime.fromisoformat(launched)) if launched else []
    for kind, ids in left.items():
        print("%s: %s" % (kind, ", ".join(ids) or "none"))
    print("demo object versions: %d" % len(objects) if launched else "demo objects: no launch time recorded, not touched")
    if not apply:
        print("dry run: nothing changed")
        return
    if left["instances"]:
        cloud("ec2", "terminate-instances", "--instance-ids", *left["instances"])
        cloud("ec2", "wait", "instance-terminated", "--instance-ids", *left["instances"])
    record["terminated"] = True
    save()
    for name in left["schedules"]:
        cloud("scheduler", "delete-schedule", "--name", name, "--group-name", infra.SCHEDULE_GROUP)
    for group in left["securityGroups"]:
        cloud("ec2", "delete-security-group", "--group-id", group)
    for start in range(0, len(objects), 1000):
        answer = cloud("s3api", "delete-objects", body={"Bucket": BUCKET,
                       "Delete": {"Objects": objects[start:start + 1000], "Quiet": True}})
        if answer.get("Errors"):
            raise DeployError("%d object versions could not be deleted" % len(answer["Errors"]))


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("window", "verify", "final"))
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--region", default=REGION)
    p.add_argument("--run-id")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    a = p.parse_args(argv)
    if a.action == "final":
        print(FINAL)
        return
    try:
        if not a.run_id or not infra.RUN_ID.match(a.run_id):
            raise DeployError("--run-id is required")
        cloud = Cloud(a.profile)
        verify_account(cloud, a.account_id or "", a.region)
        with run_record(a.state_dir, a.run_id, even_if_busy=True) as (record, save):
            if a.action == "window":
                window(cloud, a.run_id, record, save, a.apply)
                if not a.apply:
                    return
            left = found(cloud, a.run_id)
            remaining = ["%s: %s" % (k, ", ".join(v)) for k, v in left.items() if v]
            print("\n".join(remaining) or "nothing of this run is left")
            sys.exit(1 if remaining else 0)
    except DeployError as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
