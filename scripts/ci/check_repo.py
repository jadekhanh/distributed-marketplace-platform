#!/usr/bin/env python3
"""Repository consistency: Flyway version collisions and one Kafka broker version everywhere."""
import pathlib, re, sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
NAME = re.compile(r"^V(\d+(?:_\d+)*)__\w+\.sql$")
IMAGE = re.compile(r"apache/kafka:(\d+\.\d+\.\d+)")


def migration_problems(root):
    problems = []
    for directory in sorted(root.glob("*/src/main/resources/db/migration")):
        seen = {}
        for path in sorted(directory.glob("*.sql")):
            found = NAME.match(path.name)
            where = path.relative_to(root)
            if not found:
                problems.append("%s: not a V<version>__<name>.sql migration name" % where)
                continue
            version = tuple(int(x) for x in found.group(1).split("_"))  # V2 and V02 collide
            if version in seen:
                problems.append("%s: same version as %s" % (where, seen[version]))
            seen[version] = path.name
    return problems


def kafka_problems(root):
    """Every file that starts a broker must name the same version as production Compose."""
    files = [root / "docker-compose.yml", *root.glob("docker-compose.*.yml"), *root.glob("k8s/**/*.yaml"),
             *root.glob(".github/workflows/*.yml"), *root.glob("*/src/test/java/**/*.java")]
    versions = {}
    for path in files:
        for version in IMAGE.findall(path.read_text()):
            versions.setdefault(version, set()).add(str(path.relative_to(root)))
    if len(versions) != 1:
        return ["more than one Kafka broker version: "
                + "; ".join("%s in %s" % (v, ", ".join(sorted(f))) for v, f in sorted(versions.items()))]
    return []


def main():
    problems = migration_problems(ROOT) + kafka_problems(ROOT)
    if problems:
        sys.exit("PROBLEMS:\n - " + "\n - ".join(problems))
    print("OK: migration versions are unique and one Kafka broker version is used")


if __name__ == "__main__":
    main()
