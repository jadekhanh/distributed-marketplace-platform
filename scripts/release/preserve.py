#!/usr/bin/env python3
"""
CI: which original archives may be preserved. Read-only GitHub API calls; needs GITHUB_TOKEN.

  preserve.py source <manifest>    the run and artifact the manifest names, checked against the pins below
"""
import os, sys

from common import ReleaseError, output
import manifest as manifests
from release_gate import github

# Release 2's archives as uploaded by the run that published them. A different artifact is refused.
RELEASE_TAG = "aws-release/2"
ARTIFACT_ID = 18123269753
ARTIFACT_DIGEST = "sha256:4504ac8951edf8bfff3a65dc42fc45d13f92f16185ebd27ead0b666a03400dd7"
NAME = "release-images"


def source(api, release):
    """(run id, artifact) of the originals, or ReleaseError."""
    if release["releaseTag"] != RELEASE_TAG:
        raise ReleaseError("only %s is preserved" % RELEASE_TAG)
    run_id = release["releaseRun"]["id"]
    run = api("actions/runs/%d" % run_id)
    expected = {"path": ".github/workflows/release.yml", "event": "push", "conclusion": "success",
                "head_sha": release["commit"], "head_branch": RELEASE_TAG}
    wrong = sorted(k for k, v in expected.items() if run.get(k) != v)
    if wrong:
        raise ReleaseError("run %d is not the release's publishing run: %s" % (run_id, ", ".join(wrong)))
    found = [a for a in api("actions/runs/%d/artifacts?per_page=100" % run_id)["artifacts"] if a["name"] == NAME]
    if len(found) != 1:
        raise ReleaseError("expected one %s artifact, found %d" % (NAME, len(found)))
    artifact = found[0]
    if artifact["expired"]:
        raise ReleaseError("the originals have expired")
    if (artifact["id"], artifact.get("digest")) != (ARTIFACT_ID, ARTIFACT_DIGEST):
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
