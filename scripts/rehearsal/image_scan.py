#!/usr/bin/env python3
"""
CI runner: vulnerability scan of the images that are deployed but not built here (MySQL, Redis, Kafka, nginx and
Certbot), by the digests the repository pins. Reports; accepts nothing and fails only if a scan cannot run.

  image_scan.py <grype binary> <output directory>
"""
import collections, json, os, pathlib, re, subprocess, sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
ORDER = ("Critical", "High", "Medium", "Low", "Negligible", "Unknown")


def pinned():
    images = {k: v["reference"] for k, v in json.loads((ROOT / "scripts/release/infra-images.json").read_text()).items()}
    for name, path, pattern in (
            ("NGINX_IMAGE", "docker-compose.proxy.yml", r"image: (nginx/\S+@sha256:[0-9a-f]{64})"),
            ("CERTBOT_IMAGE", "scripts/deploy/tls.py", r'CERTBOT = "(\S+@sha256:[0-9a-f]{64})"')):
        (images[name],) = re.findall(pattern, (ROOT / path).read_text())
    return images


def summarize(document):
    """(count per severity, sorted critical and high matches)"""
    counts, serious = collections.Counter(), set()
    for m in document["matches"]:
        v, a = m["vulnerability"], m["artifact"]
        counts[v.get("severity", "Unknown")] += 1
        if v.get("severity") in ("Critical", "High"):
            serious.add((v["severity"], v["id"], a["name"], a["version"],
                         ", ".join((v.get("fix") or {}).get("versions") or []) or "no fix"))
    return {s: counts[s] for s in ORDER if counts[s]}, sorted(serious)


def main():
    grype, out = sys.argv[1], pathlib.Path(sys.argv[2])
    out.mkdir(parents=True, exist_ok=True)
    text = ["## Infrastructure image scan (nothing here is accepted)"]
    for name, reference in pinned().items():
        done = subprocess.run([grype, "registry:" + reference, "--platform", "linux/arm64", "-o", "json"],
                              capture_output=True, text=True, timeout=900)
        if done.returncode != 0:
            sys.exit("FAILED: could not scan %s: %s" % (name, done.stderr[-600:]))
        document = json.loads(done.stdout)
        counts, serious = summarize(document)
        (out / (name + ".json")).write_text(done.stdout)
        text += ["", "### %s `%s`" % (name, reference), json.dumps(counts),
                 "", "| severity | id | package | version | fixed in |", "|---|---|---|---|---|"]
        text += ["| %s |" % " | ".join(row) for row in serious]
        print("%s %s" % (name, json.dumps(counts)), flush=True)
    report = "\n".join(text) + "\n"
    (out / "summary.md").write_text(report)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write(report[:900000])


if __name__ == "__main__":
    main()
