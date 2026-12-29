"""
What the demonstration host must look like: the requests provision.py sends and the checks on what AWS reports.
No AWS calls here.
"""
import datetime, ipaddress, pathlib, re

from common import DeployError
from parameters import REGION

ROOT = pathlib.Path(__file__).resolve().parents[2]
PROJECT = "marketplace-temp"
INSTANCE_TYPE = "t4g.xlarge"
AMI = "ami-068ce966b6b27ec3a"  # ubuntu-noble-24.04-arm64-server-20261218, us-east-2
AMI_NAME = "ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-arm64-server-20261218"
AMI_OWNER = "099720109477"  # Canonical's public account
ROOT_DEVICE = "/dev/sda1"
VOLUME_GIB = 50
INSTANCE_PROFILE = "marketplace-instance"
SCHEDULER_ROLE = "marketplace-scheduler"
SCHEDULE_GROUP = "marketplace-temp"
ABORT_AFTER = datetime.timedelta(minutes=45)
TEARDOWN_AFTER = datetime.timedelta(minutes=95)
HOST_AFTER = datetime.timedelta(minutes=110)
SCHEDULER_AFTER = datetime.timedelta(minutes=115)
VERIFY_AFTER = datetime.timedelta(minutes=120)
RUN_ID = re.compile(r"^r[0-9]{8}-[0-9a-f]{6}$")


def tags(run_id):
    return [{"Key": "Project", "Value": PROJECT}, {"Key": "RunId", "Value": run_id},
            {"Key": "Name", "Value": "%s-%s" % (PROJECT, run_id)}]


def owned(resource, run_id):
    have = {t["Key"]: t["Value"] for t in resource.get("Tags") or []}
    return have.get("Project") == PROJECT and have.get("RunId") == run_id


def owner_cidr(text):
    """The one address allowed to reach HTTPS: a single public IPv4 address."""
    try:
        network = ipaddress.ip_network(text)
    except ValueError:
        raise DeployError("--allow-cidr is not an address: give your public IPv4 address with /32") from None
    if network.version != 4 or network.prefixlen != 32 or not network.is_global:
        raise DeployError("--allow-cidr must be one public IPv4 address (/32)")
    return str(network)


def permission(port, cidr):
    return {"IpProtocol": "tcp", "FromPort": port, "ToPort": port, "IpRanges": [{"CidrIp": cidr}]}


def ingress(cidr):
    """The inbound rules of a run. `cidr` is None for a tunnel run, which has none."""
    return [permission(443, cidr)] if cidr else []


EGRESS = [permission(443, "0.0.0.0/0"), permission(80, "0.0.0.0/0")]


def ingress_problems(permissions, cidr, certificate_window=False):
    """Only HTTPS from the owner; port 80 to everyone only while a certificate is being issued. A tunnel run
    (`cidr` None) has no inbound rule at all."""
    allowed = {("tcp", 443, 443, cidr)} if cidr else set()
    if certificate_window and cidr:
        allowed.add(("tcp", 80, 80, "0.0.0.0/0"))
    found, problems = set(), []
    for p in permissions:
        if p.get("Ipv6Ranges") or p.get("UserIdGroupPairs") or p.get("PrefixListIds") or not p.get("IpRanges"):
            problems.append("ingress from something other than an IPv4 range")
        for r in p.get("IpRanges") or []:
            found.add((p.get("IpProtocol"), p.get("FromPort"), p.get("ToPort"), r["CidrIp"]))
    problems += ["unexpected ingress: %s %s-%s from %s" % rule for rule in sorted(found - allowed, key=str)]
    if cidr and ("tcp", 443, 443, cidr) not in found:
        problems.append("HTTPS from the owner's address is missing")
    return problems


def user_data():
    template = (ROOT / "deploy/aws/ec2/user-data.sh").read_text()
    guard = (ROOT / "scripts/deploy/deadline.py").read_text().rstrip("\n")
    text = template.replace("@@DEADLINE_PY@@", guard)
    if template.count("@@DEADLINE_PY@@") != 1 or len(text.encode()) > 16384:
        raise DeployError("user data is malformed or over the 16 KB limit")
    return text


def client_token(run_id, zone):
    return "%s-%s" % (run_id, zone)


def launch_request(run_id, zone, subnet_id, group_id):
    return {
        "ImageId": AMI, "InstanceType": INSTANCE_TYPE, "MinCount": 1, "MaxCount": 1,
        "ClientToken": client_token(run_id, zone),
        "IamInstanceProfile": {"Name": INSTANCE_PROFILE},
        "InstanceInitiatedShutdownBehavior": "terminate",
        "CreditSpecification": {"CpuCredits": "unlimited"},
        "MetadataOptions": {"HttpEndpoint": "enabled", "HttpTokens": "required", "HttpPutResponseHopLimit": 1,
                            "HttpProtocolIpv6": "disabled", "InstanceMetadataTags": "disabled"},
        "BlockDeviceMappings": [{"DeviceName": ROOT_DEVICE, "Ebs": {
            "VolumeSize": VOLUME_GIB, "VolumeType": "gp3", "Encrypted": True, "DeleteOnTermination": True}}],
        "NetworkInterfaces": [{"DeviceIndex": 0, "SubnetId": subnet_id, "Groups": [group_id],
                               "AssociatePublicIpAddress": True, "DeleteOnTermination": True}],
        "TagSpecifications": [{"ResourceType": kind, "Tags": tags(run_id)}
                              for kind in ("instance", "volume", "network-interface")],
    }


def launch_problems(request, run_id):
    """A second, independent reading of the request, so an edit to the builder cannot silently weaken it."""
    problems = []
    if request.get("InstanceType") != INSTANCE_TYPE:
        problems.append("instance type is not " + INSTANCE_TYPE)
    if request.get("ImageId") != AMI:
        problems.append("unexpected image")
    if (request.get("MinCount"), request.get("MaxCount")) != (1, 1):
        problems.append("must launch exactly one instance")
    if "KeyName" in request:
        problems.append("an SSH key pair is set")
    if request.get("InstanceInitiatedShutdownBehavior") != "terminate":
        problems.append("shutdown does not terminate")
    if (request.get("CreditSpecification") or {}).get("CpuCredits") != "unlimited":
        problems.append("CPU credits are not unlimited")
    m = request.get("MetadataOptions") or {}
    if m.get("HttpTokens") != "required" or m.get("HttpPutResponseHopLimit") != 1:
        problems.append("metadata is not IMDSv2 with hop limit 1")
    volumes = [b.get("Ebs") or {} for b in request.get("BlockDeviceMappings") or []]
    if len(volumes) != 1 or (volumes[0].get("VolumeType"), volumes[0].get("VolumeSize")) != ("gp3", VOLUME_GIB):
        problems.append("the root volume is not one %d GiB gp3 volume" % VOLUME_GIB)
    if any(v.get("Encrypted") is not True for v in volumes):
        problems.append("a volume is not encrypted")
    if any(v.get("DeleteOnTermination") is not True for v in volumes):
        problems.append("a volume survives termination")
    tagged = {t["ResourceType"] for t in request.get("TagSpecifications") or [] if owned(t, run_id)}
    if tagged != {"instance", "volume", "network-interface"}:
        problems.append("ownership tags are missing or wrong")
    return problems


def instance_problems(instance, volumes, shutdown_behaviour, credits, run_id):
    """What AWS says was actually created."""
    problems = []
    if instance.get("InstanceType") != INSTANCE_TYPE or instance.get("ImageId") != AMI:
        problems.append("wrong instance type or image")
    if instance.get("KeyName"):
        problems.append("an SSH key pair is attached")
    if not owned(instance, run_id):
        problems.append("the instance lacks its ownership tags")
    m = instance.get("MetadataOptions") or {}
    if m.get("HttpTokens") != "required" or m.get("HttpPutResponseHopLimit") != 1:
        problems.append("metadata is not IMDSv2 with hop limit 1")
    if shutdown_behaviour != "terminate":
        problems.append("shutdown does not terminate")
    if credits != "unlimited":
        problems.append("CPU credits are not unlimited")
    mappings = instance.get("BlockDeviceMappings") or []
    if len(mappings) != 1 or len(volumes) != 1:
        problems.append("expected exactly one volume")
    if not all((b.get("Ebs") or {}).get("DeleteOnTermination") is True for b in mappings):
        problems.append("a volume survives termination")
    for v in volumes:
        if v.get("Encrypted") is not True or v.get("VolumeType") != "gp3" or v.get("Size") != VOLUME_GIB:
            problems.append("the root volume is not encrypted gp3 of %d GiB" % VOLUME_GIB)
    return problems


def schedule_request(run_id, account, instance_id, launched):
    when = (launched + SCHEDULER_AFTER).astimezone(datetime.timezone.utc)
    return {
        "Name": "%s-%s" % (PROJECT, run_id), "GroupName": SCHEDULE_GROUP, "ClientToken": run_id,
        "ScheduleExpression": "at(%s)" % when.strftime("%Y-%m-%dT%H:%M:%S"), "ScheduleExpressionTimezone": "UTC",
        "FlexibleTimeWindow": {"Mode": "OFF"}, "ActionAfterCompletion": "DELETE", "State": "ENABLED",
        "Target": {
            "Arn": "arn:aws:scheduler:::aws-sdk:ec2:terminateInstances",
            "RoleArn": "arn:aws:iam::%s:role/%s" % (account, SCHEDULER_ROLE),
            "Input": '{"InstanceIds":["%s"]}' % instance_id,
            "RetryPolicy": {"MaximumRetryAttempts": 20, "MaximumEventAgeInSeconds": 3600},
        },
    }


def deadlines(launched):
    return {name: (launched + delta).isoformat() for name, delta in (
        ("launched", datetime.timedelta()), ("abortIfUnhealthy", ABORT_AFTER), ("startTeardown", TEARDOWN_AFTER),
        ("hostShutdown", HOST_AFTER), ("schedulerTermination", SCHEDULER_AFTER), ("verifyTerminated", VERIFY_AFTER))}
