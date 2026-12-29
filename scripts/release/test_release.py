#!/usr/bin/env python3
"""Negative tests of the release scripts. Synthetic fixtures only: no network, Docker, Maven or AWS."""
import hashlib, io, json, pathlib, re, shutil, sys, tarfile, tempfile, unittest, zipfile
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import common, images, manifest, publish, release_gate, preserve
from common import ReleaseError, SERVICES

SHA = "a" * 40
OTHER = "b" * 40


def digest(name):
    return "sha256:" + hashlib.sha256(name.encode()).hexdigest()


# ------------------------------------------------------------------ gate
class Api:
    """The GitHub answers for a healthy release; a test changes one thing."""

    def __init__(self):
        self.tag_sha, self.compare, self.annotated = SHA, "identical", False
        self.run = {"id": 100, "run_attempt": 1, "head_sha": SHA, "head_branch": common.BRANCH, "event": "push",
                    "path": release_gate.CI_PATH, "status": "completed", "conclusion": "success",
                    "head_repository": {"full_name": common.REPOSITORY}}
        self.runs = [self.run]
        self.jobs = [{"name": n, "conclusion": "success", "head_sha": SHA,
                      "steps": [{"name": s, "conclusion": "success"} for s in steps]}
                     for n, steps in release_gate.REQUIRED_JOBS.items()]

    def __call__(self, path):
        if path.startswith("git/ref/tags/"):
            kind, sha = ("tag", "t" * 40) if self.annotated else ("commit", self.tag_sha)
            return {"ref": "refs/" + path.split("git/ref/")[1], "object": {"type": kind, "sha": sha}}
        if path.startswith("git/tags/"):
            return {"object": {"type": "commit", "sha": self.tag_sha}}
        if path.startswith("compare/"):
            return {"status": self.compare}
        if "/jobs" in path:
            return {"jobs": self.jobs}
        return {"workflow_runs": self.runs}


ENV = {"GITHUB_REF": "refs/tags/aws-release/1", "GITHUB_REPOSITORY": common.REPOSITORY,
       "GITHUB_EVENT_NAME": "push", "GITHUB_SHA": SHA}


class Gate(unittest.TestCase):
    def refused(self, api=None, **env):
        with self.assertRaises(ReleaseError) as caught:
            release_gate.verify(api or Api(), dict(ENV, **env))
        return str(caught.exception)

    def test_healthy_release_and_annotated_tag_pass(self):
        self.assertEqual(100, release_gate.verify(Api(), ENV)["ci_run"])
        api = Api()
        api.annotated = True
        self.assertEqual(SHA, release_gate.verify(api, ENV)["sha"])

    def test_incorrect_tag_branch_push_and_other_events(self):
        for ref in ("refs/tags/v1", "refs/tags/aws-release/", "refs/tags/aws-release/01", "refs/tags/aws-release/x",
                    "refs/tags/aws-release/1/2", "refs/heads/aws-release/1", "refs/heads/main"):
            self.assertIn("not a release tag", self.refused(GITHUB_REF=ref))
        self.assertIn("only a tag push", self.refused(GITHUB_EVENT_NAME="pull_request"))
        self.assertIn("wrong repository", self.refused(GITHUB_REPOSITORY="someone/fork"))

    def test_moved_tag(self):
        api = Api()
        api.tag_sha = OTHER
        self.assertIn("now points at", self.refused(api))

    def test_annotated_tag_object_as_pushed_sha(self):
        api = Api()
        api.annotated = True
        self.assertEqual(SHA, release_gate.verify(api, dict(ENV, GITHUB_SHA="t" * 40))["sha"])
        self.assertIn("now points at", self.refused(api, GITHUB_SHA="c" * 40))

    def test_commit_not_on_the_branch(self):
        for status in ("diverged", "behind"):
            api = Api()
            api.compare = status
            self.assertIn("is not on", self.refused(api))

    def test_ci_of_another_commit_branch_event_or_workflow_does_not_count(self):
        for key, value in (("head_sha", OTHER), ("head_branch", "main"), ("event", "pull_request"),
                           ("path", ".github/workflows/other.yml"), ("head_repository", {"full_name": "x/y"})):
            api = Api()
            api.run[key] = value
            self.assertIn("no push run", self.refused(api), key)

    def test_missing_failed_and_cancelled_ci(self):
        api = Api()
        api.runs = []
        self.assertIn("no push run", self.refused(api))
        for status, conclusion in (("completed", "failure"), ("completed", "cancelled"), ("in_progress", None)):
            api = Api()
            api.run.update(status=status, conclusion=conclusion)
            self.assertIn("CI run 100 is", self.refused(api))
        api = Api()  # an older success does not hide a newer failure
        api.runs.append(dict(api.run, id=101, conclusion="failure"))
        self.assertIn("CI run 101", self.refused(api))

    def test_missing_skipped_or_failed_job_and_step(self):
        api = Api()
        api.jobs.pop()
        self.assertIn("found 0", self.refused(api))
        api = Api()
        api.jobs[0]["conclusion"] = "skipped"
        self.assertIn("skipped", self.refused(api))
        api = Api()
        api.jobs[2]["steps"][0]["conclusion"] = "skipped"
        self.assertIn("mvn clean verify", self.refused(api))
        api = Api()
        api.jobs[1]["steps"] = []
        self.assertIn("missing", self.refused(api))

    def test_required_names_exist_in_ci_yml(self):
        text = (common.ROOT / release_gate.CI_PATH).read_text()
        for job, steps in release_gate.REQUIRED_JOBS.items():
            for name in (job,) + steps:
                self.assertRegex(text, r"(?m)^\s+(- )?name: %s$" % re.escape(name))


# ------------------------------------------------------------------ images
def tar_bytes(files):
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
        for name, data in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


def jar_bytes(files=None, start="x.App", major=b"\x00\x41"):
    content = {"META-INF/MANIFEST.MF": "Manifest-Version: 1.0\r\nStart-Class: %s\r\n" % start,
               "BOOT-INF/classes/x/App.class": b"\xca\xfe\xba\xbe\x00\x00" + major,
               "BOOT-INF/classes/application.yml": "spring:\n  datasource:\n    password: ${MYSQL_PASSWORD}\n",
               "BOOT-INF/classes/db/migration/V1__a.sql": "select 1;"}
    for lib in ("flyway-core-1.jar", "flyway-mysql-1.jar", "mysql-connector-j-1.jar", "spring-boot-3.jar"):
        content["BOOT-INF/lib/" + lib] = b""
    content.update(files or {})
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as jar:
        for name, data in content.items():
            jar.writestr(name, data)
    return buffer.getvalue()


def config(**changes):
    c = {"os": "linux", "architecture": "arm64", "config": {
        "User": "10001:10001", "Entrypoint": ["java", "-jar", "/app/app.jar"], "Env": ["JAVA_VERSION=jdk-21.0.1+1", "PLATFORM_REVISION=" + SHA],
        "Labels": {"org.opencontainers.image.title": "auth-service", "org.opencontainers.image.revision": SHA}}}
    c["config"].update({k: v for k, v in changes.items() if k not in c})
    c.update({k: v for k, v in changes.items() if k in c and k != "config"})
    return c


class Images(unittest.TestCase):
    def setUp(self):
        self.root = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)
        source = self.root / "auth-service/src/main/java/x/App.java"
        source.parent.mkdir(parents=True)
        source.write_text("@SpringBootApplication\nclass App {}\n")
        migration = self.root / "auth-service/src/main/resources/db/migration/V1__a.sql"
        migration.parent.mkdir(parents=True)
        migration.write_text("select 1;")

    def problems(self, conf=None, jar=None, extra=None):
        files = {"app/app.jar": jar or jar_bytes()}
        files.update(extra or {})
        image = {"config": conf or config(), "layers": [tar_bytes(files)]}
        return "\n".join(images.check_image("auth-service", SHA, image, self.root, "3.9"))

    def test_good_image_passes(self):
        self.assertEqual("", self.problems())

    def test_wrong_architecture_user_runtime_and_identity(self):
        self.assertIn("not linux/arm64", self.problems(config(architecture="amd64")))
        self.assertIn("runtime user", self.problems(config(User="0")))
        self.assertIn("not 21", self.problems(config(Env=["JAVA_VERSION=jdk-17"])))
        for env in (["JAVA_VERSION=jdk-21"], ["JAVA_VERSION=jdk-21", "PLATFORM_REVISION=" + OTHER]):
            self.assertIn("PLATFORM_REVISION", self.problems(config(Env=env)))
        self.assertIn("title label", self.problems(config(Labels={"org.opencontainers.image.title": "cart-service"})))
        self.assertIn("revision label", self.problems(config(Labels={"org.opencontainers.image.revision": OTHER})))
        self.assertIn("Start-Class", self.problems(jar=jar_bytes(start="x.Other")))
        self.assertIn("Java 21", self.problems(jar=jar_bytes(major=b"\x00\x3d")))

    def test_secrets_profiles_and_test_content(self):
        env = ["JAVA_VERSION=jdk-21", "JWT_SECRET=x", "SPRING_PROFILES_ACTIVE=dev"]
        found = self.problems(config(Env=env))
        self.assertIn("JWT_SECRET", found)
        self.assertIn("SPRING_PROFILES_ACTIVE", found)
        self.assertIn("secret-like file", self.problems(extra={"app2/.env": b"A=1"}))
        yml = "BOOT-INF/classes/application.yml"
        for text in ("jwt:\n  secret: hunter2\n", "a: ${JWT_SECRET:hunter2}\n"):
            self.assertIn("literal credential", self.problems(jar=jar_bytes({yml: text})))
        self.assertIn("activates a profile", self.problems(jar=jar_bytes({yml: "spring:\n  profiles:\n    active: dev\n"})))
        self.assertIn("test dependency", self.problems(jar=jar_bytes({"BOOT-INF/lib/junit-5.jar": b""})))
        self.assertIn("migrations", self.problems(jar=jar_bytes({"BOOT-INF/classes/db/migration/V2__b.sql": b""})))
        self.assertIn("exactly app.jar", self.problems(extra={"app/other.jar": b""}))

    def test_packaged_configuration_passes_the_credential_rule(self):
        # the image check runs only in the release build; this finds a refused line in CI, before a tag exists
        for service in SERVICES:
            for path in (common.ROOT / service / "src/main/resources").glob("application*.yml"):
                text = path.read_text()
                self.assertIsNone(images.LITERAL_DEFAULT.search(text), path)
                self.assertIsNone(images.LITERAL_VALUE.search(text), path)

    def test_missing_and_duplicate_service_images(self):
        self.assertEqual([], images.check_set(list(SERVICES)))
        self.assertIn("missing image: seller-service", images.check_set(list(SERVICES[:-1])))
        self.assertIn("duplicate service: auth-service", images.check_set(list(SERVICES) + ["auth-service"]))

    def archive(self, media="application/vnd.oci.image.manifest.v1+json", corrupt=False):
        blobs = {}

        def put(data):
            d = hashlib.sha256(data).hexdigest()
            blobs["blobs/sha256/" + d] = data
            return {"digest": "sha256:" + d, "size": len(data)}

        layer = put(tar_bytes({"app/app.jar": b"jar"}))
        body = json.dumps({"config": put(json.dumps(config()).encode()), "layers": [layer]}).encode()
        entry = dict(put(body), mediaType=media)
        if corrupt:
            blobs["blobs/sha256/" + layer["digest"][7:]] = b"changed"
        blobs["index.json"] = json.dumps({"manifests": [entry]}).encode()
        path = self.root / "auth-service.oci.tar"
        with tarfile.open(path, "w") as archive:
            for name, data in blobs.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        return path, entry["digest"]

    def test_archive_integrity(self):
        path, expected = self.archive()
        self.assertEqual(expected, images.read_archive(path)["manifest_digest"])
        with self.assertRaisesRegex(ReleaseError, "corrupt"):
            images.read_archive(self.archive(corrupt=True)[0])
        with self.assertRaisesRegex(ReleaseError, "exactly one image manifest"):
            images.read_archive(self.archive(media="application/vnd.oci.image.index.v1+json")[0])
        self.archive()
        with self.assertRaisesRegex(ReleaseError, "missing image"):
            images.verify(self.root, {"auth-service": {"digest": expected}})


    def test_artifact_with_an_extra_file_is_rejected(self):
        (self.root / "notes.env").write_text("x")
        with self.assertRaisesRegex(ReleaseError, "unexpected file"):
            images.verify(self.root, {})


# ------------------------------------------------------------------ publishing
EXPECTED = {s: digest(s) for s in SERVICES}


class FakeEcr:
    def __init__(self, existing=None, fail=None, completes_anyway=False, wrong=None):
        self.tags, self.fail, self.pushed = dict(existing or {}), dict(fail or {}), []
        self.completes_anyway, self.wrong = completes_anyway, wrong

    def digest(self, service, tag):
        return self.tags.get(service)

    def push(self, service, tag):
        if self.fail.get(service, 0):
            self.fail[service] -= 1
            if self.completes_anyway:
                self.tags[service] = EXPECTED[service]
            raise ReleaseError("push of %s failed" % service)
        self.pushed.append(service)
        self.tags[service] = digest("changed") if service == self.wrong else EXPECTED[service]


class Publish(unittest.TestCase):
    def run_publish(self, ecr, expected=EXPECTED):
        publish.publish(ecr, expected, "sha-" + SHA, pause=0)

    def test_first_publish_and_identical_rerun(self):
        ecr = FakeEcr()
        self.run_publish(ecr)
        self.assertEqual(list(SERVICES), ecr.pushed)
        ecr.pushed = []
        self.run_publish(ecr)
        self.assertEqual([], ecr.pushed)

    def test_existing_tag_with_another_image_stops_before_any_push(self):
        ecr = FakeEcr({"seller-service": digest("other build")})
        with self.assertRaisesRegex(ReleaseError, "different image"):
            self.run_publish(ecr)
        self.assertEqual([], ecr.pushed)

    def test_partial_failure_then_resume(self):
        ecr = FakeEcr(fail={"order-service": 3})
        with self.assertRaisesRegex(ReleaseError, "No manifest"):
            self.run_publish(ecr)
        self.assertNotIn("order-service", ecr.tags)
        done = list(ecr.pushed)
        ecr.pushed = []
        self.run_publish(ecr)
        self.assertEqual(set(SERVICES) - set(done), set(ecr.pushed))

    def test_interrupted_upload_that_completed_and_transient_failure(self):
        self.run_publish(FakeEcr(fail={"auth-service": 1}, completes_anyway=True))
        self.run_publish(FakeEcr(fail={"auth-service": 2}))

    def test_wrong_digest_after_push_and_missing_service(self):
        with self.assertRaisesRegex(ReleaseError, "does not hold"):
            self.run_publish(FakeEcr(wrong="cart-service"))
        with self.assertRaisesRegex(ReleaseError, "missing image"):
            self.run_publish(FakeEcr(), {s: EXPECTED[s] for s in SERVICES[1:]})


# ------------------------------------------------------------------ manifest
def good():
    return manifest.create("aws-release/1", SHA, EXPECTED, (100, 1), (200, 1))


class Manifest(unittest.TestCase):
    def invalid(self, change):
        m = good()
        change(m)
        with self.assertRaises((ReleaseError, KeyError, TypeError)):
            manifest.validate(m)

    def test_incomplete_or_altered_manifest_is_rejected(self):
        self.invalid(lambda m: m["services"].pop())
        self.invalid(lambda m: m["services"].__setitem__(0, dict(m["services"][1])))
        self.invalid(lambda m: m["services"][0].update(digest="latest"))
        self.invalid(lambda m: m["services"][0].update(digest=m["services"][1]["digest"]))
        self.invalid(lambda m: m["services"][0].update(repository="other/auth-service"))
        self.invalid(lambda m: m["services"][0].update(tag="sha-" + OTHER))
        self.invalid(lambda m: m.update(region="us-east-1"))
        self.invalid(lambda m: m.update(accountId="123456789012"))
        self.invalid(lambda m: m.pop("ciRun"))
        self.invalid(lambda m: m["ciRun"].update(url="https://example.test"))
        self.invalid(lambda m: m["infrastructureImages"].update(MYSQL_IMAGE="mysql:8.4"))
        with self.assertRaisesRegex(ReleaseError, "invalid manifest"):
            manifest.create("aws-release/1", SHA, {"auth-service": digest("a")}, (1, 1), (2, 1))

    def test_holds_no_account_data(self):
        text = json.dumps(good())
        for forbidden in ("dkr.ecr", "arn:", "amazonaws"):
            self.assertNotIn(forbidden, text)

    def test_manifest_of_another_release_is_not_recorded(self):
        env = {"RELEASE_TAG": "aws-release/1", "RELEASE_SHA": SHA, "CI_RUN": "100",
               "EXPECTED_IMAGES": json.dumps({s: {"digest": d} for s, d in EXPECTED.items()})}
        manifest.check_matches(good(), env)
        for key, value in (("RELEASE_TAG", "aws-release/2"), ("RELEASE_SHA", OTHER), ("CI_RUN", "101"),
                           ("EXPECTED_IMAGES", "{}")):
            with self.assertRaisesRegex(ReleaseError, "not this release"):
                manifest.check_matches(good(), dict(env, **{key: value}))

    def test_same_release_ignores_only_time_and_release_run(self):
        other = good()
        other["releaseRun"] = manifest.run_reference(201, 2)
        self.assertTrue(manifest.same_release(good(), other))
        other["services"][0]["digest"] = digest("z")
        self.assertFalse(manifest.same_release(good(), other))

    def test_render_covers_every_variable_of_the_production_overlay(self):
        lines = manifest.render(good(), "0" * 12)
        rendered = {l.split("=", 1)[0] for l in lines}
        overlay = (common.ROOT / "docker-compose.prod.yml").read_text()
        self.assertEqual(set(re.findall(r"\$\{([A-Z_]+_IMAGE):", overlay)), rendered)
        self.assertTrue(all(re.search(r"@sha256:[0-9a-f]{64}$", l) for l in lines))
        with self.assertRaises(ReleaseError):
            manifest.render(good(), "not-an-account")


class Workflow(unittest.TestCase):
    text = (common.ROOT / ".github/workflows/release.yml").read_text()

    def test_only_release_tags_trigger_and_only_publish_gets_credentials(self):
        trigger = self.text.split("\non:\n")[1].split("\npermissions")[0]
        self.assertEqual('push:\n    tags: ["aws-release/*"]', trigger.strip())
        jobs = dict(re.findall(r"(?ms)^  (\w+):\n(.*?)(?=^  \w+:\n|\Z)", self.text.split("\njobs:\n")[1]))
        for marker in ("id-token: write", "secrets.", "environment: aws-publish", "configure-aws-credentials"):
            self.assertEqual(["publish"], [n for n, body in jobs.items() if marker in body], marker)
        self.assertNotIn("buildx", jobs["publish"])
        self.assertEqual(["record"], [n for n, body in jobs.items() if "contents: write" in body])

    def test_dockerfile_defaults_are_the_release_pins(self):
        dockerfile = (common.ROOT / "Dockerfile").read_text()
        workflow = (common.ROOT / ".github/workflows/release.yml").read_text()
        for name in ("MAVEN_IMAGE", "JRE_IMAGE"):
            default = re.search(rf"^ARG {name}=(\S+)$", dockerfile, re.M).group(1)
            self.assertIn("@sha256:", default)
            self.assertEqual(default, re.search(rf"^\s+{name}: (\S+)$", workflow, re.M).group(1))
        self.assertRegex(dockerfile, r"(?m)^ARG UBUNTU_SNAPSHOT=\d{8}T\d{6}Z$")

    def test_nothing_service_or_commit_specific_comes_before_the_shared_layers(self):
        runtime = (common.ROOT / "Dockerfile").read_text().split(" AS runtime\n")[1]
        instructions = [line for line in runtime.splitlines() if re.match(r"^[A-Z]+ ", line)]
        shared_until = next(i for i, line in enumerate(instructions) if line.startswith("RUN groupadd"))
        before = instructions[:shared_until + 1]
        self.assertEqual(["ARG UBUNTU_SNAPSHOT", "RUN export", "RUN groupadd"],
                         [" ".join(line.split()[:2]).split("=")[0] for line in before])
        after = "\n".join(instructions[shared_until + 1:])
        for needed in ("ARG SERVICE_MODULE", "LABEL org.opencontainers.image.title", "ARG REVISION",
                       "ENV PLATFORM_REVISION", "USER 10001:10001"):
            self.assertIn(needed, after)
        self.assertLess(after.index("COPY --from=build"), after.index("ARG REVISION"))
        self.assertIn("ge 5.40.1-7ubuntu0.7", runtime)
        self.assertIn("ge 3.5.5-1ubuntu3.8", runtime)

    def test_rehearsal_and_preservation_need_no_credential_and_no_main_branch(self):
        for name, pattern in (("rehearsal", "aws-rehearsal/*"), ("preserve-release", "aws-preserve/*")):
            text = (common.ROOT / ".github/workflows" / (name + ".yml")).read_text()
            trigger = text.split("\non:\n")[1].split("\npermissions")[0]
            self.assertEqual('push:\n    tags: ["%s"]' % pattern, trigger.strip())
            for forbidden in ("id-token", "secrets.", "environment:", "configure-aws-credentials", ": write",
                              "docker build", "buildx"):
                self.assertNotIn(forbidden, text, name)
            for used in re.findall(r"uses: (\S+)", text):
                self.assertRegex(used, r"@[0-9a-f]{40}$")
            for used in re.findall(r"(?:image: |registry:2|python:\S*)(@sha256:\S+)?", text):
                self.assertNotIn("latest", used)

    def test_only_the_pinned_original_of_a_release_can_be_preserved(self):
        for number in (2, 3):
            release = manifest.load(common.ROOT / ("deploy/aws/releases/aws-release-%d.json" % number))
            manifest.validate(release)
            tag = "aws-release/%d" % number
            pin = preserve.PINS[tag]
            run = {"path": ".github/workflows/release.yml", "event": "push", "conclusion": "success",
                   "head_sha": pin["commit"], "head_branch": tag}
            original = {"id": pin["artifact"], "digest": pin["digest"], "name": "release-images", "expired": False}

            def api(run_, artifacts):
                return lambda path: {"artifacts": artifacts} if "/artifacts" in path else run_

            self.assertEqual(release["releaseRun"]["id"], preserve.source(api(run, [original]), release)[0])
            other = preserve.PINS["aws-release/%d" % (5 - number)]
            for name, fake in {
                "another commit": api(dict(run, head_sha="f" * 40), [original]),
                "another tag": api(dict(run, head_branch="aws-release/1"), [original]),
                "a failed run": api(dict(run, conclusion="failure"), [original]),
                "another workflow": api(dict(run, path=".github/workflows/ci.yml"), [original]),
                "a second artifact of that name": api(run, [original, original]),
                "none": api(run, []),
                "expired": api(run, [dict(original, expired=True)]),
                "other bytes": api(run, [dict(original, digest="sha256:" + "0" * 64)]),
                "another id": api(run, [dict(original, id=1)]),
                "the other release's": api(run, [dict(original, id=other["artifact"], digest=other["digest"])]),
            }.items():
                with self.subTest(name, release=tag), self.assertRaises(ReleaseError):
                    preserve.source(fake, release)
            for name, changed in {"an unpinned release": {"releaseTag": "aws-release/1"},
                                  "a manifest of another commit": {"commit": "f" * 40}}.items():
                with self.subTest(name, release=tag), self.assertRaises(ReleaseError):
                    preserve.source(api(run, [original]), dict(release, **changed))

    def test_preservation_and_rehearsal_name_the_same_copy(self):
        preservation = (common.ROOT / ".github/workflows/preserve-release.yml").read_text()
        rehearsal = (common.ROOT / ".github/workflows/rehearsal.yml").read_text()
        self.assertEqual(["deploy/aws/releases/aws-release-3.json"] * 2,
                         re.findall(r"MANIFEST: (\S+)", preservation))
        self.assertIn("gh release download aws-release/3 ", preservation)
        self.assertIn("retention-days: 90", preservation)
        self.assertNotIn("release-2-images", preservation)
        for number in (2, 3):
            self.assertIn("-n release-%d-images-preserved" % number, rehearsal)

    def test_layer_report_counts_a_shared_layer_once(self):
        layers = {s: {"layers": [b"base" * 10, s.encode()]} for s in common.SERVICES}
        with mock.patch.object(images, "read_archive", lambda path: layers[path.name[:-len(".oci.tar")]]):
            report = images.layer_report("unused")
        self.assertEqual(1 + len(common.SERVICES), report["uniqueLayers"])
        self.assertEqual(40 + sum(map(len, common.SERVICES)), report["uniqueBytes"])
        self.assertGreater(report["sumOverImagesBytes"], report["uniqueBytes"])

    def test_actions_are_pinned_and_infrastructure_tags_match_compose(self):
        for used in re.findall(r"uses: (\S+)", self.text):
            self.assertRegex(used, r"@[0-9a-f]{40}$")
        compose = (common.ROOT / "docker-compose.yml").read_text()
        for image in common.infra_images().values():
            self.assertIn("image: %s\n" % image["tag"], compose)


if __name__ == "__main__":
    unittest.main()
