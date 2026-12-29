#!/usr/bin/env python3
"""
Pushes the validated archives to ECR and, only when all nine are verified there, writes the release manifest.

usage: publish.py <archive directory> <manifest output file>

Environment: EXPECTED_IMAGES, RELEASE_TAG, RELEASE_SHA, CI_RUN, CI_ATTEMPT, GITHUB_RUN_ID, GITHUB_RUN_ATTEMPT,
temporary AWS credentials of the publishing role. Prints no account ID or token.

Retry rule: a tag that already exists is accepted only if its digest equals the digest of the archive that was
validated in THIS run. Any other digest stops the release before anything is pushed. Nothing is ever deleted.
"""
import json, os, re, subprocess, sys, tempfile, time

from common import (PUBLISH_ROLE, REGION, SERVICES, ReleaseError, ecr_repository, image_tag, summary)
import images
import manifest


def redact(text):
    return re.sub(r"\d{12}", "<account>", text)


class Ecr:
    """AWS CLI and skopeo. Tests substitute this object."""

    def __init__(self, directory):
        self.directory = directory
        identity = json.loads(self.aws("sts", "get-caller-identity"))
        if ":assumed-role/%s/" % PUBLISH_ROLE not in identity["Arn"]:
            raise ReleaseError("the credentials are not the publishing role")
        self.registry = "%s.dkr.ecr.%s.amazonaws.com" % (identity["Account"], REGION)
        print("::add-mask::" + identity["Account"])
        self.authfile = os.path.join(tempfile.mkdtemp(), "auth.json")
        password = self.aws("ecr", "get-login-password")
        subprocess.run(["skopeo", "login", "--authfile", self.authfile, "--username", "AWS", "--password-stdin",
                        self.registry], input=password, text=True, check=True, stdout=subprocess.DEVNULL)

    @staticmethod
    def aws(*args):
        p = subprocess.run(["aws", *args, "--region", REGION], capture_output=True, text=True)
        if p.returncode:
            raise ReleaseError("aws %s %s: %s" % (args[0], args[1], redact(p.stderr.strip())))
        return p.stdout.strip()

    def digest(self, service, tag):
        """The digest the tag points at, or None. Any other error stops the release."""
        try:
            found = json.loads(self.aws("ecr", "describe-images", "--repository-name", ecr_repository(service),
                                        "--image-ids", "imageTag=" + tag, "--output", "json"))
        except ReleaseError as e:
            if "ImageNotFoundException" in str(e):
                return None
            raise
        return found["imageDetails"][0]["imageDigest"]

    def push(self, service, tag):
        p = subprocess.run(
            ["skopeo", "copy", "--preserve-digests", "--authfile", self.authfile,
             "oci-archive:%s" % images.archive_path(self.directory, service),
             "docker://%s/%s:%s" % (self.registry, ecr_repository(service), tag)], capture_output=True, text=True)
        if p.returncode:
            raise ReleaseError("push of %s failed: %s" % (service, redact(p.stderr.strip()[-600:])))


def plan(expected, existing):
    """(services to push, services already there with exactly this image). Raises on any conflict."""
    problems = images.check_set(list(expected))
    conflicts = [s for s in expected if existing.get(s) not in (None, expected[s])]
    problems += ["%s: the immutable tag already holds a different image" % s for s in conflicts]
    if problems:
        raise ReleaseError("nothing was pushed:\n - " + "\n - ".join(problems)
                           + ("\nRe-run only the failed jobs of the run that published it, or release a new commit."
                              if conflicts else ""))
    return ([s for s in SERVICES if existing.get(s) is None],
            [s for s in SERVICES if existing.get(s) == expected[s]])


def publish(ecr, expected, tag, attempts=3, pause=10):
    """Returns once all nine tags hold exactly the expected digests."""
    to_push, present = plan(expected, {s: ecr.digest(s, tag) for s in SERVICES})
    for service in present:
        print("already published, identical: " + service)
    done = list(present)
    for service in to_push:
        for attempt in range(1, attempts + 1):
            try:
                ecr.push(service, tag)
                break
            except ReleaseError as e:
                # an interrupted push may still have completed
                if ecr.digest(service, tag) == expected[service]:
                    break
                if attempt == attempts:
                    raise ReleaseError("%s\nPublished so far: %s. No manifest was written."
                                       % (e, ", ".join(done) or "none"))
                time.sleep(pause * attempt)
        done.append(service)
        print("published: " + service)
    wrong = [s for s in SERVICES if ecr.digest(s, tag) != expected[s]]
    if wrong:
        raise ReleaseError("ECR does not hold the expected image for: %s. No manifest was written." % ", ".join(wrong))


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    directory, out = sys.argv[1], sys.argv[2]
    try:
        validated = json.loads(os.environ["EXPECTED_IMAGES"])
        images.verify(directory, validated)
        expected = {s: v["digest"] for s, v in validated.items()}
        sha = os.environ["RELEASE_SHA"]
        publish(Ecr(directory), expected, image_tag(sha))
        record = manifest.create(os.environ["RELEASE_TAG"], sha, expected,
                                 (os.environ["CI_RUN"], os.environ["CI_ATTEMPT"]),
                                 (os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"]))
        with open(out, "w") as f:
            json.dump(record, f, indent=2)
            f.write("\n")
        summary("Published and verified all nine images.")
        print("OK: nine images verified in ECR; manifest written")
    except (ReleaseError, subprocess.CalledProcessError) as e:
        sys.exit("FAILED: %s" % redact(str(e)))


if __name__ == "__main__":
    main()
