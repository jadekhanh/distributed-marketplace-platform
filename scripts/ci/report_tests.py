#!/usr/bin/env python3
"""
Summarise the Surefire and Failsafe XML reports and fail if anything expected is missing.

What is expected is derived from the sources, not from a fixed count: every test class in every reactor module
needs a report from the right plugin, so new tests are picked up and a suite that silently stops running fails.

The summary holds counts, class and method names and exception types only. Report messages and captured output
are never copied, because they can contain tokens.

  report_tests.py [--root DIR] [--json FILE] [--markdown FILE]   after `mvn clean verify`
  report_tests.py --smoke                                        after the packaged-JAR smoke classes
"""
import argparse, json, os, pathlib, re, sys
import xml.etree.ElementTree as ET

# Run by scripts/ci/jar_smoke.sh after packaging; deliberately outside the Surefire and Failsafe name patterns.
SMOKE = {"ServiceJarValidation", "AuthExecutableJarSmoke"}
TEST_ANNOTATION = re.compile(r"^\s*@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b", re.M)
SUREFIRE_NAME = re.compile(r"^(Test.*|.*Test|.*Tests|.*TestCase)$")
FAILSAFE_NAME = re.compile(r"^(IT.*|.*IT|.*ITCase)$")
KINDS = ("surefire", "failsafe")
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def modules(root):
    pom = ET.parse(root / "pom.xml").getroot()
    return [m.text.strip() for m in pom.findall("m:modules/m:module", NS)]


def expected(root, module, problems):
    """{class name: kind} for the module's test classes."""
    found = {}
    uses_failsafe = "maven-failsafe-plugin" in (root / module / "pom.xml").read_text()
    for path in sorted((root / module / "src/test/java").rglob("*.java")):
        text = path.read_text()
        name = path.stem
        if not TEST_ANNOTATION.search(text) or re.search(r"\babstract\s+class\s+%s\b" % name, text) or name in SMOKE:
            continue
        cls = ".".join(path.relative_to(root / module / "src/test/java").with_suffix("").parts)
        if FAILSAFE_NAME.match(name):
            if not uses_failsafe:
                problems.append("%s: %s is an integration test but the module does not configure Failsafe" % (module, cls))
            found[cls] = "failsafe"
        elif SUREFIRE_NAME.match(name):
            found[cls] = "surefire"
        else:
            problems.append("%s: %s has tests that no plugin would run (name matches no pattern)" % (module, cls))
    return found


def read_reports(directory, problems):
    """{suite name: counts} from one surefire-reports or failsafe-reports directory."""
    suites = {}
    for path in sorted(directory.glob("TEST-*.xml")) if directory.is_dir() else []:
        try:
            suite = ET.parse(path).getroot()
            counts = {k: int(suite.get(k, "0")) for k in ("tests", "failures", "errors", "skipped")}
        except (ET.ParseError, ValueError):
            problems.append("unreadable report: %s" % path.name)
            continue
        counts["failed"] = []
        for case in suite.findall("testcase"):
            for tag in ("failure", "error"):
                for detail in case.findall(tag):
                    counts["failed"].append("%s.%s (%s)" % (case.get("classname"), case.get("name", "")[:120],
                                                            detail.get("type", tag)))
        suites[path.name[len("TEST-"):-len(".xml")]] = counts
    return suites


def summarise(root):
    problems, rows, failed, built = [], [], [], []
    total = {k: dict(tests=0, failures=0, errors=0, skipped=0, suites=0) for k in KINDS}
    names = modules(root)
    for module in names:
        target = root / module / "target"
        if any(target.glob("*.jar")):
            built.append(module)
        else:
            problems.append("%s: no packaged jar, the module was not built" % module)
        want = expected(root, module, problems)
        have = {k: read_reports(target / (k + "-reports"), problems) for k in KINDS}
        for cls, kind in want.items():
            ran = [s for s in have[kind] if s == cls or s.startswith(cls + "$")]
            if not ran or sum(have[kind][s]["tests"] for s in ran) == 0:
                problems.append("%s: no %s results for %s" % (module, kind, cls))
        for kind in KINDS:
            if kind in want.values() and kind == "failsafe" and not (target / "failsafe-reports/failsafe-summary.xml").is_file():
                problems.append("%s: failsafe-summary.xml is missing" % module)
        both = set(have["surefire"]) & set(have["failsafe"])
        if both:
            problems.append("%s: run twice (both plugins): %s" % (module, ", ".join(sorted(both))))
        for kind in KINDS:
            if not have[kind]:
                continue
            row = dict(module=module, kind=kind, suites=len(have[kind]), tests=0, failures=0, errors=0, skipped=0)
            for counts in have[kind].values():
                failed += counts["failed"]
                for k in ("tests", "failures", "errors", "skipped"):
                    row[k] += counts[k]
            rows.append(row)
            for k in ("tests", "failures", "errors", "skipped", "suites"):
                total[kind][k] += row[k]
    all_of = {k: sum(total[kind][k] for kind in KINDS) for k in ("tests", "failures", "errors", "skipped")}
    if all_of["tests"] == 0:
        problems.append("no tests were run")
    if all_of["failures"] or all_of["errors"]:
        problems.append("%d failures, %d errors" % (all_of["failures"], all_of["errors"]))
    if all_of["skipped"]:
        problems.append("%d skipped tests (no test is expected to be skipped)" % all_of["skipped"])
    return dict(modules=len(names), built=len(built), total=all_of, byPlugin=total, rows=rows,
                failed=failed, problems=problems)


def smoke(root):
    """The packaged-JAR classes must have run once per executable service, with nothing skipped."""
    problems = []
    suites = read_reports(root / "auth-service/target/surefire-reports", problems)
    services = [m for m in modules(root) if m.endswith("-service")]
    for simple, count in (("ServiceJarValidation", len(services) - 1), ("AuthExecutableJarSmoke", 1)):
        got = [c for s, c in suites.items() if s.endswith("." + simple)]
        ran = sum(c["tests"] - c["skipped"] for c in got)
        bad = sum(c["failures"] + c["errors"] for c in got)
        print("%s: %d passed of %d expected" % (simple, ran - bad, count))
        if ran != count or bad:
            problems.append("%s did not pass for every service" % simple)
    return problems


def markdown(result, seconds):
    t = result["total"]
    out = ["## Maven verification", "",
           "**%d tests, %d failures, %d errors, %d skipped** in %d of %d modules%s"
           % (t["tests"], t["failures"], t["errors"], t["skipped"], result["built"], result["modules"],
              ", %d min %02d s" % divmod(seconds, 60) if seconds else ""),
           "", "| Module | Plugin | Suites | Tests | Failures | Errors | Skipped |", "|---|---|---|---|---|---|---|"]
    out += ["| {module} | {kind} | {suites} | {tests} | {failures} | {errors} | {skipped} |".format(**r)
            for r in result["rows"]]
    out += ["| **all** | %s | %d | %d | %d | %d | %d |" % (k, *[result["byPlugin"][k][c] for c in
            ("suites", "tests", "failures", "errors", "skipped")]) for k in KINDS]
    for title, items in (("Failed tests", result["failed"]), ("Problems", result["problems"])):
        if items:
            out += ["", "### " + title, ""] + ["- `%s`" % i.replace("`", "'") for i in items[:50]]
    return "\n".join(out) + "\n"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=pathlib.Path(__file__).resolve().parents[2], type=pathlib.Path)
    ap.add_argument("--json")
    ap.add_argument("--markdown")
    ap.add_argument("--smoke", action="store_true")
    args = ap.parse_args()
    if args.smoke:
        problems = smoke(args.root)
    else:
        result = summarise(args.root)
        stamp = pathlib.Path(os.environ.get("CI_OUT", "/nonexistent")) / "build-seconds"
        seconds = int(stamp.read_text()) if stamp.is_file() else 0
        text = markdown(result, seconds)
        print(text)
        for path, content in ((args.json, json.dumps(result, indent=1)), (args.markdown, text)):
            if path:
                pathlib.Path(path).write_text(content)
        problems = result["problems"]
    if problems:
        sys.exit("FAILED:\n - " + "\n - ".join(problems))


if __name__ == "__main__":
    main()
