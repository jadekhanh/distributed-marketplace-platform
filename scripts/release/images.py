#!/usr/bin/env python3
"""
Builds the nine ARM64 images as OCI archives and inspects exactly those bytes.

usage: images.py build <directory>     one OCI archive per service, also loaded into Docker as release/<service>
       images.py inspect <directory>   checks every archive (writes the `images` output: service -> digests)
       images.py verify <directory>    archives still match $EXPECTED_IMAGES (the output of `inspect`)

`build` needs: RELEASE_SHA, MAVEN_IMAGE, JRE_IMAGE, SYNTAX_IMAGE and a buildx builder that can export OCI archives.
"""
import hashlib, io, json, os, pathlib, re, subprocess, sys, tarfile, tempfile, time, zipfile

from common import DIGEST, PLATFORM, ROOT, SERVICES, SHA, ReleaseError, output, summary

sys.path.insert(0, str(ROOT / "scripts" / "ci"))
import check_artifacts  # noqa: E402  (the same JAR rules CI applies to the Maven output)

MANIFEST_TYPES = ("application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json")
ENTRYPOINT = ["java", "-jar", "/app/app.jar"]
SECRET_FILE = re.compile(r"(^|/)(\.env(\..*)?|\.aws/.*|credentials(\.json)?|id_(rsa|ed25519)|[^/]+\.(p12|pfx|keystore))$")
SECRET_ENV = re.compile(r"PASSWORD|SECRET|TOKEN|ACCESS_KEY|CREDENTIAL|PRIVATE_KEY")
# a ${SOMETHING_PASSWORD:literal} default in packaged configuration would be an embedded credential
LITERAL_DEFAULT = re.compile(r"\$\{[A-Z0-9_]*(?:PASSWORD|SECRET|KEY)[A-Z0-9_]*:[^}$]+\}")
LITERAL_VALUE = re.compile(r"^\s*(?:password|secret|signing-key|access-key|secret-key|token)\s*:\s*(?!\$\{)[^\s#]", re.M)
KEY_MATERIAL = re.compile(rb"AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----")


# ------------------------------------------------------------------ reading an archive
def read_archive(path):
    """Image manifest, config and layer blobs of a one-image OCI archive; every blob is hash-checked."""
    with tarfile.open(path) as archive:
        def member(name):
            try:
                return archive.extractfile(name).read()
            except (KeyError, AttributeError):
                raise ReleaseError("%s: not in the archive" % name)

        def blob(descriptor):
            algorithm, _, value = descriptor["digest"].partition(":")
            if not DIGEST.match(descriptor["digest"]):
                raise ReleaseError("unexpected digest form")
            data = member("blobs/%s/%s" % (algorithm, value))
            if hashlib.sha256(data).hexdigest() != value:
                raise ReleaseError("blob %s is corrupt" % descriptor["digest"])
            return data

        entries = json.loads(member("index.json"))["manifests"]
        if len(entries) != 1 or entries[0].get("mediaType") not in MANIFEST_TYPES:
            raise ReleaseError("expected exactly one image manifest (no index, no attestations)")
        manifest = json.loads(blob(entries[0]))
        config = json.loads(blob(manifest["config"]))
        layers = [blob(layer) for layer in manifest["layers"]]
    return {"manifest_digest": entries[0]["digest"], "config_digest": manifest["config"]["digest"],
            "config": config, "layers": layers}


def layer_files(layers):
    """Paths present in any layer, and the bytes of the final /app/app.jar."""
    paths, jar = set(), None
    for data in layers:
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:*") as layer:
            for entry in layer:
                name = entry.name[2:] if entry.name.startswith("./") else entry.name.lstrip("/")
                if not entry.isdir():
                    paths.add(name)
                if name == "app/app.jar" and entry.isfile():
                    jar = layer.extractfile(entry).read()
    return paths, jar


# ------------------------------------------------------------------ rules
def start_class(service, root=ROOT):
    sources = root / service / "src/main/java"
    found = [p for p in sources.rglob("*.java") if re.search(r"^@SpringBootApplication", p.read_text(), re.M)]
    if len(found) != 1:
        raise ReleaseError("%s: expected one @SpringBootApplication class" % service)
    return ".".join(found[0].relative_to(sources).with_suffix("").parts)


def check_config(service, sha, config):
    problems = []
    if (config.get("os"), config.get("architecture")) != tuple(PLATFORM.split("/")):
        problems.append("platform is %s/%s, not %s" % (config.get("os"), config.get("architecture"), PLATFORM))
    c = config.get("config") or {}
    labels = c.get("Labels") or {}
    if labels.get("org.opencontainers.image.title") != service:
        problems.append("title label is %s" % labels.get("org.opencontainers.image.title"))
    if labels.get("org.opencontainers.image.revision") != sha:
        problems.append("revision label is not the released commit")
    if c.get("User") != "10001:10001":
        problems.append("runtime user is '%s', not 10001:10001" % c.get("User", ""))
    if c.get("Entrypoint") != ENTRYPOINT or c.get("Cmd"):
        problems.append("unexpected entrypoint or command")
    env = dict(e.split("=", 1) for e in c.get("Env") or [])
    if env.get("PLATFORM_REVISION") != sha:
        problems.append("PLATFORM_REVISION is not the released commit")
    if not env.get("JAVA_VERSION", "").startswith("jdk-21"):
        problems.append("Java runtime is '%s', not 21" % env.get("JAVA_VERSION", "unknown"))
    problems += ["environment variable %s baked into the image" % n for n in sorted(env)
                 if SECRET_ENV.search(n) or n.startswith("SPRING_")]
    if "spring.profiles" in env.get("JDK_JAVA_OPTIONS", ""):
        problems.append("a Spring profile is set in JDK_JAVA_OPTIONS")
    return problems


def check_jar_content(data, expected_start_class):
    """Rules beyond check_artifacts: identity, class version, no active profile, no literal credentials."""
    problems = []
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        manifest = jar.read("META-INF/MANIFEST.MF").decode()
        found = re.search(r"^Start-Class: (\S+)", manifest.replace("\r\n ", "").replace("\n ", ""), re.M)
        if not found or found.group(1) != expected_start_class:
            problems.append("Start-Class is %s, expected %s" % (found and found.group(1), expected_start_class))
        else:
            entry = "BOOT-INF/classes/%s.class" % expected_start_class.replace(".", "/")
            if entry not in jar.namelist() or jar.read(entry)[6:8] != b"\x00\x41":  # class file major 65 = Java 21
                problems.append("application class missing or not compiled for Java 21")
        for name in jar.namelist():
            if not name.startswith("BOOT-INF/classes/") or name.endswith("/"):
                continue
            content = jar.read(name)
            if KEY_MATERIAL.search(content):
                problems.append("key material in %s" % name)
            if re.search(r"/application[^/]*\.(yml|yaml|properties)$", name):
                text = content.decode("utf-8", "replace")
                if re.search(r"^\s*(active|include)\s*:", text, re.M) and "profiles" in text or "spring.profiles." in text:
                    problems.append("%s activates a profile" % name)
                if LITERAL_DEFAULT.search(text) or LITERAL_VALUE.search(text):
                    problems.append("%s contains a literal credential or default" % name)
    return problems


def check_image(service, sha, image, root=ROOT, broker=None):
    problems = check_config(service, sha, image["config"])
    paths, jar = layer_files(image["layers"])
    problems += ["secret-like file in the image: %s" % p for p in sorted(paths) if SECRET_FILE.search(p)]
    problems += ["build or cache content in the runtime image: %s" % p for p in sorted(paths)
                 if p.startswith(("build/", "root/.m2/"))][:3]
    if sorted(p for p in paths if p.startswith("app/")) != ["app/app.jar"] or jar is None:
        return problems + ["/app must contain exactly app.jar"]
    migrations = [p.name for p in (root / service / "src/main/resources/db/migration").glob("*.sql")]
    with tempfile.NamedTemporaryFile(suffix=".jar") as f:
        f.write(jar)
        f.flush()
        problems += check_artifacts.check_jar(f.name, migrations, broker or check_artifacts.broker_version(root))
    return problems + check_jar_content(jar, start_class(service, root))


def layer_report(directory):
    """How much the nine images share: layers are stored and pulled once, however many images use them."""
    sizes, listed = {}, 0
    for service in SERVICES:
        for data in read_archive(archive_path(directory, service))["layers"]:
            sizes[hashlib.sha256(data).hexdigest()] = len(data)
            listed += len(data)
    return {"uniqueLayers": len(sizes), "uniqueBytes": sum(sizes.values()), "sumOverImagesBytes": listed}


def check_set(names):
    """Exactly the nine services, each once."""
    problems = ["duplicate service: %s" % n for n in sorted({n for n in names if names.count(n) > 1})]
    problems += ["missing image: %s" % n for n in SERVICES if n not in names]
    problems += ["unknown service: %s" % n for n in names if n not in SERVICES]
    return problems


# ------------------------------------------------------------------ commands
def archive_path(directory, service):
    return pathlib.Path(directory) / (service + ".oci.tar")


def build(directory):
    sha = os.environ["RELEASE_SHA"]
    if not SHA.match(sha):
        raise ReleaseError("RELEASE_SHA is not a full commit SHA")
    pathlib.Path(directory).mkdir(parents=True, exist_ok=True)
    # one after another on one builder: the Maven cache mount is filled once and reused
    for service in SERVICES:
        print("::group::" + service, flush=True)
        started = time.monotonic()
        subprocess.run(
            ["docker", "buildx", "build", "--platform", PLATFORM, "--provenance=false", "--sbom=false",
             "--build-arg", "SERVICE_MODULE=" + service,
             "--build-arg", "REVISION=" + sha,
             "--build-arg", "BUILDKIT_SYNTAX=" + os.environ["SYNTAX_IMAGE"],
             "--build-arg", "MAVEN_IMAGE=" + os.environ["MAVEN_IMAGE"],
             "--build-arg", "JRE_IMAGE=" + os.environ["JRE_IMAGE"],
             "--label", "org.opencontainers.image.revision=" + sha,
             "--output", "type=oci,dest=%s" % archive_path(directory, service),
             "--output", "type=docker,name=release/%s:latest" % service, str(ROOT)], check=True)
        print("::endgroup::", flush=True)
        print("built %s in %.0f s" % (service, time.monotonic() - started), flush=True)


def inspect(directory):
    sha = os.environ["RELEASE_SHA"]
    names = [p.name[:-len(".oci.tar")] for p in pathlib.Path(directory).glob("*.oci.tar")]
    problems = check_set(names)
    result = {}
    for service in SERVICES:
        if service not in names:
            continue
        image = read_archive(archive_path(directory, service))
        problems += ["%s: %s" % (service, p) for p in check_image(service, sha, image)]
        result[service] = {"digest": image["manifest_digest"], "config": image["config_digest"]}
    if len({r["digest"] for r in result.values()}) != len(result):
        problems.append("two services have the same image")
    if problems:
        raise ReleaseError("image validation failed:\n - " + "\n - ".join(problems))
    output("images", json.dumps(result, sort_keys=True, separators=(",", ":")))
    layers = layer_report(directory)
    summary("Layers: %(uniqueLayers)d unique, %(uniqueBytes)d bytes to download; %(sumOverImagesBytes)d bytes "
            "counted per image" % layers)
    print("layers: %s" % json.dumps(layers))
    summary("Validated %d images\n\n| service | digest |\n|---|---|\n%s" % (
        len(result), "\n".join("| %s | `%s` |" % (s, result[s]["digest"]) for s in SERVICES)))
    print("OK: %d images, %s, non-root, Java 21, JAR contents verified" % (len(result), PLATFORM))


def verify(directory, expected):
    """The downloaded archives are the validated ones. `expected` comes from the build job's outputs."""
    problems = check_set(list(expected))
    wanted = {archive_path(directory, s).name for s in SERVICES}
    problems += ["unexpected file in the artifact: %s" % p.name
                 for p in sorted(pathlib.Path(directory).iterdir()) if p.name not in wanted]
    for service in SERVICES:
        if service in expected:
            image = read_archive(archive_path(directory, service))
            if image["manifest_digest"] != expected[service]["digest"]:
                problems.append("%s: archive is not the validated image" % service)
    if problems:
        raise ReleaseError("\n - ".join(["archive verification failed:"] + problems))


def main():
    try:
        command, directory = sys.argv[1], sys.argv[2]
        if command == "build":
            build(directory)
        elif command == "inspect":
            inspect(directory)
        elif command == "verify":
            verify(directory, json.loads(os.environ["EXPECTED_IMAGES"]))
            print("OK: all archives match the validated digests")
        else:
            sys.exit(__doc__)
    except ReleaseError as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
