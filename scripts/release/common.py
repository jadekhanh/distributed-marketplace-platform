"""Constants shared by the release scripts. Python standard library only."""
import json, os, pathlib, re

ROOT = pathlib.Path(__file__).resolve().parents[2]
REPOSITORY = "jadekhanh/distributed-marketplace-platform"
BRANCH = "deployment/aws-marketplace"
REGION = "us-east-2"
PLATFORM = "linux/arm64"
PUBLISH_ROLE = "marketplace-gha-publish"
SERVICES = tuple("%s-service" % s for s in
                 "auth cart catalog inventory notification order payment review seller".split())
DIGEST = re.compile(r"^sha256:[0-9a-f]{64}$")
SHA = re.compile(r"^[0-9a-f]{40}$")
TAG = re.compile(r"^aws-release/[1-9][0-9]{0,3}$")


class ReleaseError(Exception):
    pass


def ecr_repository(service):
    return "marketplace/" + service


def image_tag(sha):
    return "sha-" + sha


def env_name(service):
    return service.replace("-", "_").upper() + "_IMAGE"


def infra_images():
    return json.loads((pathlib.Path(__file__).parent / "infra-images.json").read_text())


def output(name, value):
    """A step output, when running in GitHub Actions."""
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as f:
            f.write("%s=%s\n" % (name, value))


def summary(text):
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write(text + "\n")
