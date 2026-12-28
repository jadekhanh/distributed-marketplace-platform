#!/usr/bin/env bash
# Starts every packaged executable JAR against throw-away MySQL, Redis and the production Kafka version
# (Testcontainers). Run after scripts/ci/verify.sh. Extra arguments go to Maven (e.g. -o).
set -euo pipefail
cd "$(dirname "$0")/../.."
export AWS_EC2_METADATA_DISABLED=true
unset SPRING_PROFILES_ACTIVE
# -am rebuilds only the shared libraries' classes; the packaged service JARs from `verify` are what gets started.
mvn -B -ntp -pl shared-kafka-events,shared-internal-auth,auth-service -am test \
  -Dtest='ServiceJarValidation,AuthExecutableJarSmoke' -Dsurefire.failIfNoSpecifiedTests=false "$@"
python3 scripts/ci/report_tests.py --smoke
