#!/usr/bin/env python3
"""
CI: which original archives may be preserved. Read-only GitHub API calls; needs GITHUB_TOKEN.

  preserve.py source <manifest>    the run and artifact the manifest names, checked against the pins below
"""
import os, sys

from common import ReleaseError, output
import manifest as manifests
from release_gate import github

# Each release's archives as uploaded by the run that published them. A different commit or artifact is refused.
PINS = {
    "aws-release/2": {
        "commit": "00b3c273bc0245e7306808d2a4c315fe7c30731b",
        "artifact": 18123269753,
        "digest": "sha256:4504ac8951edf8bfff3a65dc42fc45d13f92f16185ebd27ead0b666a03400dd7"},
    "aws-release/3": {
        "commit": "2d8fb12a5bb67378a11933391bfa9622c982c2e8",
        "artifact": 18132057409,
        "digest": "sha256:79f85bdfbf2a916cef859774ee54e6611221ba925f100b7ded849274ce291900"},
}
NAME = "release-images"


def source(api, release):
    """(run id, artifact) of the originals, or ReleaseError."""
    tag = release["releaseTag"]
    pin = PINS.get(tag)
    if pin is None:
        raise ReleaseError("only %s are preserved" % " and ".join(sorted(PINS)))
    if release["commit"] != pin["commit"]:
        raise ReleaseError("the manifest is not of the pinned commit of %s" % tag)
    run_id = release["releaseRun"]["id"]
    run = api("actions/runs/%d" % run_id)
    expected = {"path": ".github/workflows/release.yml", "event": "push", "conclusion": "success",
                "head_sha": pin["commit"], "head_branch": tag}
    wrong = sorted(k for k, v in expected.items() if run.get(k) != v)
    if wrong:
        raise ReleaseError("run %d is not the release's publishing run: %s" % (run_id, ", ".join(wrong)))
    found = [a for a in api("actions/runs/%d/artifacts?per_page=100" % run_id)["artifacts"] if a["name"] == NAME]
    if len(found) != 1:
        raise ReleaseError("expected one %s artifact, found %d" % (NAME, len(found)))
    artifact = found[0]
    if artifact["expired"]:
        raise ReleaseError("the originals have expired")
    if (artifact["id"], artifact.get("digest")) != (pin["artifact"], pin["digest"]):
        raise ReleaseError("the artifact is not the pinned original")
    return run_id, artifact


def main():
    try:
        command, path = sys.argv[1:3]
        if command != "source":
            sys.exit(__doc__)
        release = manifests.load(path)
        manifests.validate(release)
        run_id, artifact = source(github, release)
        output("run_id", run_id)
        print("OK: run %d, artifact %d, %d bytes, expires %s" % (
            run_id, artifact["id"], artifact["size_in_bytes"], artifact["expires_at"]))
    except (ReleaseError, ValueError, KeyError) as e:
        sys.exit("REFUSED: %s" % e)


if __name__ == "__main__":
    main()
