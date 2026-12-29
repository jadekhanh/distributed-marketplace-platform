#!/usr/bin/env python3
"""
CI runner: check that downloaded release archives are the manifest's images, byte for byte, and put them into a
disposable local registry without changing their digests. Nothing is rebuilt.

  load_images.py <manifest> <archive directory> <registry host:port> [--delete]
"""
import json, pathlib, subprocess, sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "release"))
import images, manifest as manifests  # noqa: E402
from common import SERVICES, ReleaseError, ecr_repository, image_tag, summary  # noqa: E402


def main():
    try:
        path, directory, registry = sys.argv[1:4]
        release = manifests.load(path)
        manifests.validate(release)
        images.verify(directory, {s["name"]: {"digest": s["digest"]} for s in release["services"]})
        layers = images.layer_report(directory)
        summary("%s layers: %s" % (release["releaseTag"], json.dumps(layers)))
        print("%s archives match the manifest; layers %s" % (release["releaseTag"], json.dumps(layers)))
        for service in SERVICES:
            archive = images.archive_path(directory, service)
            subprocess.run(["skopeo", "copy", "--preserve-digests", "--dest-tls-verify=false",
                            "oci-archive:%s" % archive, "docker://%s/%s:%s" % (
                                registry, ecr_repository(service), image_tag(release["commit"]))],
                           check=True, stdout=subprocess.DEVNULL, timeout=600)
            if "--delete" in sys.argv:  # the runner's disk is small
                archive.unlink()
    except (ReleaseError, ValueError, KeyError, subprocess.SubprocessError) as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
