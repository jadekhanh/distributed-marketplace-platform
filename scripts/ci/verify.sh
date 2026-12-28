#!/usr/bin/env bash
# The CI build: the whole reactor, unit and integration tests. Extra arguments go to Maven (e.g. -o).
# Needs Java 21 and a Docker daemon (Testcontainers).
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT="${CI_OUT:-${TMPDIR:-/tmp}/marketplace-ci}"
mkdir -p "$OUT"

# Tests bring their own databases and brokers. Point every default at a closed port so that a test can never
# reach a developer's (or a runner's) local MySQL or Redis by accident.
export MYSQL_HOST=127.0.0.1 MYSQL_PORT=1
export REDIS_HOST=127.0.0.1 REDIS_PORT=1 SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=1
# KAFKA_BOOTSTRAP_SERVERS is left unset on purpose: configuration tests check the application's own default.
unset KAFKA_BOOTSTRAP_SERVERS
export AWS_EC2_METADATA_DISABLED=true
unset SPRING_PROFILES_ACTIVE

start=$(date +%s)
status=0
mvn -B -ntp clean verify "$@" || status=$?
echo $(($(date +%s) - start)) >"$OUT/build-seconds"
exit "$status"
