#!/usr/bin/env bash
# One-shot, idempotent topic provisioning for Docker Compose (service: kafka-init).
#
#  * creates every topic in topics.txt that does not exist yet (--if-not-exists, safe to repeat)
#  * NEVER alters, deletes or recreates an existing topic
#  * fails (exit 1) if an existing topic has a different partition count / replication factor
#    than topics.txt, or if the dead-letter topic has fewer partitions than any other topic
#    (failed records keep their source partition number in marketplace-dlq)
#
# Environment: KAFKA_BOOTSTRAP_SERVERS (default kafka:9092), TOPICS_FILE (default /scripts/topics.txt)
set -uo pipefail

BS="${KAFKA_BOOTSTRAP_SERVERS:-kafka:9092}"
FILE="${TOPICS_FILE:-/scripts/topics.txt}"
KT=/opt/kafka/bin/kafka-topics.sh
export KAFKA_HEAP_OPTS="${KAFKA_HEAP_OPTS:--Xms32m -Xmx128m}"
DLQ=marketplace-dlq

# prints "<topic> <partitions> <replication>" for every existing topic
existing() {
  "$KT" --bootstrap-server "$BS" --describe 2>/dev/null | awk '/^Topic: /{
    pc=""; rf=""; for (i=1;i<=NF;i++) { if ($i=="PartitionCount:") pc=$(i+1); if ($i=="ReplicationFactor:") rf=$(i+1) }
    print $2, pc, rf }'
}

# broker must answer a metadata request (Compose also gates this service on the broker health check)
for i in $(seq 1 30); do
  "$KT" --bootstrap-server "$BS" --list >/dev/null 2>&1 && break
  [ "$i" = 30 ] && { echo "kafka-init: broker $BS not answering metadata requests" >&2; exit 1; }
  sleep 2
done

declare -A want_p want_r have_p have_r
order=()
while read -r name p r _; do
  [[ -z "$name" || "$name" == \#* ]] && continue
  want_p[$name]=$p; want_r[$name]=$r; order+=("$name")
done < "$FILE"
[ "${#order[@]}" -gt 0 ] || { echo "kafka-init: no topics in $FILE" >&2; exit 1; }

load_existing() { have_p=(); have_r=(); while read -r n p r; do have_p[$n]=$p; have_r[$n]=$r; done < <(existing); }

load_existing
created=0
for t in "${order[@]}"; do
  if [ -z "${have_p[$t]:-}" ]; then
    if "$KT" --bootstrap-server "$BS" --create --if-not-exists --topic "$t" \
        --partitions "${want_p[$t]}" --replication-factor "${want_r[$t]}" >/dev/null 2>&1; then
      created=$((created+1)); echo "kafka-init: created $t (${want_p[$t]} partitions, rf ${want_r[$t]})"
    else
      echo "kafka-init: ERROR creating topic $t" >&2
    fi
  fi
done

load_existing
bad=0; ok=0; maxp=0
for t in "${order[@]}"; do
  if [ -z "${have_p[$t]:-}" ]; then echo "kafka-init: ERROR topic $t does not exist after creation" >&2; bad=$((bad+1)); continue; fi
  if [ "${have_p[$t]}" != "${want_p[$t]}" ] || [ "${have_r[$t]}" != "${want_r[$t]}" ]; then
    echo "kafka-init: ERROR incompatible existing topic $t: has ${have_p[$t]} partitions / rf ${have_r[$t]}, expected ${want_p[$t]} / ${want_r[$t]} (not modified)" >&2
    bad=$((bad+1)); continue
  fi
  ok=$((ok+1))
  [ "$t" != "$DLQ" ] && [ "${have_p[$t]}" -gt "$maxp" ] && maxp=${have_p[$t]}
done
if [ -n "${have_p[$DLQ]:-}" ] && [ "${have_p[$DLQ]}" -lt "$maxp" ]; then
  echo "kafka-init: ERROR $DLQ has ${have_p[$DLQ]} partitions but a source topic has $maxp" >&2; bad=$((bad+1))
fi

echo "kafka-init: ${#order[@]} topics in spec, $created created, $ok verified, $bad problems"
[ "$bad" -eq 0 ]
