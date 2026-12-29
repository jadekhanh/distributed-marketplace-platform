#!/usr/bin/env python3
"""The CI checks must fail on broken input. Throw-away fixtures only; needs no Maven or Docker."""
import os, pathlib, re, shutil, subprocess, sys, tempfile, unittest, zipfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import check_artifacts, check_repo, report_tests, require_jobs

POM = ('<project xmlns="http://maven.apache.org/POM/4.0.0"><modules><module>a-service</module></modules></project>')


class Fixture(unittest.TestCase):
    def setUp(self):
        self.root = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)

    def write(self, path, text):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)
        return target

    def report(self, kind, cls, failures=0, skipped=0, body=""):
        self.write("a-service/target/%s-reports/TEST-%s.xml" % (kind, cls),
                   '<testsuite name="%s" tests="2" failures="%d" errors="0" skipped="%d">%s</testsuite>'
                   % (cls, failures, skipped, body))

    def healthy(self):
        self.write("pom.xml", POM)
        self.write("a-service/pom.xml", "<project>maven-failsafe-plugin</project>")
        self.write("a-service/target/a-service.jar", "")
        self.write("a-service/src/test/java/x/UnitTest.java", "class UnitTest {\n  @Test\n  void a() {}\n}")
        self.write("a-service/src/test/java/x/DbIT.java", "class DbIT {\n  @Test\n  void a() {}\n}")
        self.report("surefire", "x.UnitTest")
        self.report("failsafe", "x.DbIT")
        self.write("a-service/target/failsafe-reports/failsafe-summary.xml", "<failsafe-summary/>")

    def problems(self):
        return "\n".join(report_tests.summarise(self.root)["problems"])


class ReportTest(Fixture):
    def test_complete_reports_pass(self):
        self.healthy()
        result = report_tests.summarise(self.root)
        self.assertEqual([], result["problems"])
        self.assertEqual(4, result["total"]["tests"])
        self.assertEqual(2, result["byPlugin"]["failsafe"]["tests"])

    def test_missing_report_fails(self):
        self.healthy()
        (self.root / "a-service/target/failsafe-reports/TEST-x.DbIT.xml").unlink()
        self.assertIn("no failsafe results for x.DbIT", self.problems())

    def test_missing_failsafe_summary_and_jar_fail(self):
        self.healthy()
        (self.root / "a-service/target/failsafe-reports/failsafe-summary.xml").unlink()
        (self.root / "a-service/target/a-service.jar").unlink()
        self.assertIn("failsafe-summary.xml is missing", self.problems())
        self.assertIn("was not built", self.problems())

    def test_failures_and_skips_fail_without_copying_messages(self):
        self.healthy()
        self.report("surefire", "x.UnitTest", failures=1, body='<testcase classname="x.UnitTest" name="a">'
                    '<failure type="AssertionError" message="token=abc123secret">abc123secret</failure></testcase>')
        self.report("failsafe", "x.DbIT", skipped=1)
        result = report_tests.summarise(self.root)
        self.assertIn("1 failures", "\n".join(result["problems"]))
        self.assertIn("1 skipped", "\n".join(result["problems"]))
        text = report_tests.markdown(result, 0)
        self.assertIn("x.UnitTest.a (AssertionError)", text)
        self.assertNotIn("abc123secret", text + str(result))

    def test_test_class_no_plugin_would_run_fails(self):
        self.healthy()
        self.write("a-service/src/test/java/x/Checks.java", "class Checks {\n  @Test\n  void a() {}\n}")
        self.assertIn("no plugin would run", self.problems())

    def test_integration_test_without_failsafe_fails(self):
        self.healthy()
        self.write("a-service/pom.xml", "<project/>")
        self.assertIn("does not configure Failsafe", self.problems())


class RepoTest(Fixture):
    def test_migration_collision_and_bad_name_fail(self):
        for name in ("V2__a.sql", "V02__b.sql", "V3_c.sql"):
            self.write("a-service/src/main/resources/db/migration/" + name, "")
        found = "\n".join(check_repo.migration_problems(self.root))
        self.assertIn("same version", found)
        self.assertIn("V3_c.sql", found)

    def test_second_kafka_version_fails(self):
        self.write("docker-compose.yml", "image: apache/kafka:3.9.1")
        self.assertEqual([], check_repo.kafka_problems(self.root))
        self.write(".github/workflows/ci.yml", "image: apache/kafka:3.7.0")
        self.assertIn("3.7.0", check_repo.kafka_problems(self.root)[0])


class ArtifactTest(Fixture):
    def jar(self, entries):
        path = self.root / "a-exec.jar"
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("META-INF/MANIFEST.MF", "Start-Class: x.App\n")
            for entry in entries:
                z.writestr(entry, "")
        return path

    GOOD = ["BOOT-INF/lib/%s-1.jar" % n for n in ("flyway-core", "flyway-mysql", "mysql-connector-j", "spring-boot")] \
        + ["BOOT-INF/classes/db/migration/V1__a.sql"]

    def test_good_jar_passes(self):
        self.assertEqual([], check_artifacts.check_jar(self.jar(self.GOOD), ["V1__a.sql"], "3.9"))

    def test_each_defect_is_reported(self):
        entries = self.GOOD[1:] + ["BOOT-INF/classes/application-test.yml", "BOOT-INF/lib/junit-jupiter-5.jar",
                                   "BOOT-INF/lib/kafka-clients-3.7.0.jar"]
        found = "\n".join(check_artifacts.check_jar(self.jar(entries), ["V1__a.sql", "V2__b.sql"], "3.9"))
        for expected in ("missing runtime dependency flyway-core", "differ from the sources", "application-test",
                         "junit-jupiter", "kafka-clients-3.7.0"):
            self.assertIn(expected, found)


class GateTest(unittest.TestCase):
    def needs(self):
        return {job: {"result": "success", "outputs": {o: "true" for o in outputs}}
                for job, outputs in require_jobs.REQUIRED.items()}

    def test_all_green_with_evidence_passes(self):
        self.assertEqual([], require_jobs.problems(self.needs()))

    def test_any_other_result_fails(self):
        for job in require_jobs.REQUIRED:
            for result in ("failure", "skipped", "cancelled", None):
                needs = self.needs()
                needs[job]["result"] = result
                self.assertTrue(require_jobs.problems(needs), (job, result))

    def test_missing_evidence_or_job_fails(self):
        for job, outputs in require_jobs.REQUIRED.items():
            for output in outputs:
                needs = self.needs()
                del needs[job]["outputs"][output]
                self.assertIn("no evidence '%s'" % output, "\n".join(require_jobs.problems(needs)))
            needs = self.needs()
            del needs[job]
            self.assertTrue(require_jobs.problems(needs), job)

    def test_workflow_needs_and_outputs_match_the_rules(self):
        workflow = (pathlib.Path(__file__).resolve().parents[2] / ".github/workflows/ci.yml").read_text()
        self.assertIn("needs: [%s]" % ", ".join(require_jobs.REQUIRED), workflow)
        for outputs in require_jobs.REQUIRED.values():
            for output in outputs:
                self.assertIn("\n      %s: ${{ steps." % output, workflow)


class FailuresAreNotSuccess(unittest.TestCase):
    """A failed command must end its script, and its workflow step, as a failure."""
    ROOT = pathlib.Path(__file__).resolve().parents[2]

    def failing_maven(self, script):
        with tempfile.TemporaryDirectory() as tmp:
            fake = pathlib.Path(tmp, "mvn")
            fake.write_text("#!/bin/sh\necho '[INFO] BUILD FAILURE'\nexit 7\n")
            fake.chmod(0o755)
            env = {"PATH": "%s:%s" % (tmp, os.environ["PATH"]), "CI_OUT": tmp}
            return subprocess.run(["bash", str(self.ROOT / "scripts/ci" / script)], env=env, capture_output=True,
                                  timeout=60).returncode

    def test_a_failed_build_fails_the_ci_scripts(self):
        for script in ("verify.sh", "jar_smoke.sh"):
            with self.subTest(script):
                self.assertEqual(7, self.failing_maven(script))

    def test_every_workflow_step_runs_with_pipefail(self):
        workflows = sorted((self.ROOT / ".github/workflows").glob("*.yml"))
        self.assertGreaterEqual(len(workflows), 4)
        for path in workflows:
            with self.subTest(path.name):
                text = path.read_text()
                self.assertRegex(text, r"(?m)^defaults:\n  run:\n    shell: bash\n")
                self.assertEqual(1, len(re.findall(r"(?m)^\s+shell:", text)))  # no step or job overrides it
                self.assertNotRegex(text, r"continue-on-error|set \+e|set \+o pipefail")


if __name__ == "__main__":
    unittest.main()
