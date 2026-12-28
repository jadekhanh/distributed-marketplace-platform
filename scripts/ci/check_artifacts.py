#!/usr/bin/env python3
"""Inspect the nine executable JARs that the images are built from. Run after `mvn package` or `verify`."""
import pathlib, re, sys, zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICES = sorted(p.parent.name for p in ROOT.glob("*-service/pom.xml"))
REQUIRED = ("flyway-core", "flyway-mysql", "mysql-connector-j", "spring-boot")
TEST_ONLY = ("junit", "mockito", "testcontainers", "spring-kafka-test", "spring-boot-test", "spring-test",
             "spring-security-test", "h2-", "assertj")


def broker_version(root):
    found = re.search(r"image: apache/kafka:(\d+\.\d+)\.\d+", (root / "docker-compose.yml").read_text())
    return found.group(1) if found else None


def check_jar(jar, migrations, broker):
    """Problems with one JAR; `migrations` are the file names in the module's sources."""
    problems = []
    with zipfile.ZipFile(jar) as z:
        names = z.namelist()
        manifest = z.read("META-INF/MANIFEST.MF").decode()
    if "Start-Class:" not in manifest:
        problems.append("not a Spring Boot executable JAR")
    libs = [n.rsplit("/", 1)[1] for n in names if n.startswith("BOOT-INF/lib/") and n.endswith(".jar")]
    problems += ["missing runtime dependency %s" % r for r in REQUIRED if not any(l.startswith(r) for l in libs)]
    problems += ["test dependency packaged: %s" % l for l in libs if l.startswith(TEST_ONLY)]
    packaged = sorted(n.rsplit("/", 1)[1] for n in names if re.match(r"BOOT-INF/classes/db/migration/[^/]+\.sql$", n))
    if packaged != sorted(migrations):
        problems.append("packaged migrations %s differ from the sources %s" % (packaged, sorted(migrations)))
    problems += ["test file packaged: %s" % n for n in names if n.startswith("BOOT-INF/classes/")
                 and re.search(r"(application-test|-test\.(yml|properties)|junit-platform|Test\.class|IT\.class)", n)]
    problems += ["environment or key file packaged: %s" % n for n in names
                 if re.search(r"(^|/)(\.env[^/]*|[^/]+\.(pem|p12|pfx|jks|keystore))$", n)
                 and n.startswith("BOOT-INF/classes/")]
    for lib in libs:
        client = re.match(r"kafka-clients-(\d+\.\d+)\.", lib)
        if client and broker and client.group(1) != broker:
            problems.append("%s does not match the %s broker line used in production" % (lib, broker))
    return problems


def main():
    broker = broker_version(ROOT)
    problems = [] if len(SERVICES) == 9 else ["expected 9 services, found %d" % len(SERVICES)]
    if not broker:
        problems.append("no apache/kafka image version in docker-compose.yml")
    for service in SERVICES:
        jars = list((ROOT / service / "target").glob("*-exec.jar"))
        if len(jars) != 1:
            problems.append("%s: expected one *-exec.jar (the Dockerfile copies it), found %d" % (service, len(jars)))
            continue
        migrations = [p.name for p in (ROOT / service / "src/main/resources/db/migration").glob("*.sql")]
        problems += ["%s: %s" % (service, p) for p in check_jar(jars[0], migrations, broker)]
    if problems:
        sys.exit("PROBLEMS:\n - " + "\n - ".join(problems))
    print("OK: %d executable JARs, Flyway and driver present, migrations match, no test content, kafka-clients %s.x"
          % (len(SERVICES), broker))


if __name__ == "__main__":
    main()
