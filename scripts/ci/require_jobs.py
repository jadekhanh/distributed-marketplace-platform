#!/usr/bin/env python3
"""
The "CI passed" gate. Reads `toJSON(needs)` from $NEEDS and fails unless every required job succeeded and
published its evidence outputs. An output is written only by the step that produced the evidence, so a job that
"succeeds" with that step skipped or removed still fails here.
"""
import json, os, sys

REQUIRED = {
    "static": ("checks",),
    "secrets": ("scan",),
    "verify": ("tests", "jars", "smoke", "summary"),
    "kafka": ("persistence",),
}


def problems(needs):
    found = ["%s: not among this job's needs" % j for j in REQUIRED if j not in needs]
    found += ["%s: needed but has no evidence rule" % j for j in needs if j not in REQUIRED]
    for job, outputs in REQUIRED.items():
        if job not in needs:
            continue
        result = needs[job].get("result")
        if result != "success":
            found.append("%s: result is %s" % (job, result))
        published = needs[job].get("outputs") or {}
        found += ["%s: no evidence '%s'" % (job, o) for o in outputs if published.get(o) in (None, "", "0")]
    return found


def main():
    needs = json.loads(os.environ["NEEDS"])
    for job, data in needs.items():
        print("%s: %s %s" % (job, data.get("result"), json.dumps(data.get("outputs") or {}, sort_keys=True)))
    found = problems(needs)
    if found:
        sys.exit("FAILED:\n - " + "\n - ".join(found))


if __name__ == "__main__":
    main()
