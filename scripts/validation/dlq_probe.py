#!/usr/bin/env python3
"""
Accounts for every dead-letter record produced by a batch of malformed records on order-placed, in an isolated, owned
Compose project (helpers from e2e_checkout.py). Uses inventory-service and notification-service, two of the consumer
groups of that topic.

For each phase it prints the source end offsets, each group's committed offsets, and the dead-letter records grouped by
the kafka_dlt-original-* headers (consumer group, partition, offset) and by the synthetic message key.
"""
import collections, os, re, secrets, struct, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e_checkout as e
from e2e_checkout import C, StepFail, check, cname, say, sh, wait_until

N = 20
GROUPS = ("inventory-service-order-placed", "notification-service-order-placed")


def kafka(*args, input=None, timeout=90):
    cmd = ["docker", "exec", "-i", "-e", "KAFKA_HEAP_OPTS=-Xmx64m -Xms16m", cname("kafka")]
    return sh(cmd + ["/opt/kafka/bin/" + args[0], "--bootstrap-server", "kafka:9092", *args[1:]],
              input=input, timeout=timeout, check=False).stdout


def end_offsets(topic):
    return {int(p): int(o) for _, p, o in (l.split(":") for l in kafka("kafka-get-offsets.sh", "--topic", topic).split())}


def committed(group):
    out = {}
    for line in kafka("kafka-consumer-groups.sh", "--describe", "--group", group).splitlines():
        f = line.split()
        if len(f) > 4 and f[0] == group and f[1] == "order-placed" and f[3].isdigit():
            out[int(f[2])] = int(f[3])
    return out


def produce(batch):
    keys = ["probe-%s-%s-%02d" % (C.rid, batch, i) for i in range(N)]
    # acks=all: the producer exits successfully only after the broker acknowledged; end offsets confirm the count
    kafka("kafka-console-producer.sh", "--topic", "order-placed", "--producer-property", "acks=all",
          "--property", "parse.key=true", "--property", "key.separator=|",
          input="".join("%s|not-json\n" % k for k in keys))


def number(escaped):
    raw = re.sub(r"\\x([0-9A-Fa-f]{2})", lambda m: chr(int(m.group(1), 16)), escaped)
    return int.from_bytes(raw.encode("latin-1"), "big")


def dead_letters():
    group = "probe-observer-%s-%d" % (C.rid, int(time.time() * 1000))
    out = kafka("kafka-console-consumer.sh", "--topic", "marketplace-dlq", "--from-beginning", "--group", group,
                "--timeout-ms", "12000", "--property", "print.headers=true", "--property", "print.key=true",
                "--property", "key.separator=|",
                # header values as escaped bytes: partition and offset headers are binary, stack traces multi-line
                "--property", "headers.deserializer=org.apache.kafka.common.serialization.BytesDeserializer")
    records = []
    for line in out.splitlines():
        key = re.search(r"\|(probe-[\w-]+)\|", line)
        who = re.search(r"kafka_dlt-original-consumer-group:([\w-]+)", line)
        part = re.search(r"kafka_dlt-original-partition:(.*?),kafka_dlt-", line)
        off = re.search(r"kafka_dlt-original-offset:(.*?),kafka_dlt-", line)
        if key and who and part and off:
            records.append((who.group(1), key.group(1), number(part.group(1)), number(off.group(1))))
    return records


def report(phase):
    records = dead_letters()
    by_group = collections.Counter(r[0] for r in records)
    pairs = collections.Counter((r[0], r[1]) for r in records)
    say("\n== %s" % phase)
    say("   order-placed end offsets   %s" % end_offsets("order-placed"))
    for g in GROUPS:
        say("   committed %-34s %s" % (g, committed(g) or "no commit yet"))
    say("   dead-letter end offsets    %s" % end_offsets("marketplace-dlq"))
    say("   dead-letter records        %d total; per group %s; distinct keys %d; repeated (group,key) pairs %d"
        % (len(records), dict(by_group), len({r[1] for r in records}), sum(1 for v in pairs.values() if v > 1)))
    for g in GROUPS:
        offsets = collections.defaultdict(list)
        for _, _, partition, offset in (r for r in records if r[0] == g):
            offsets[partition].append(offset)
        if offsets:
            say("   original offsets, %-26s %s" % (g.split("-service")[0], "  ".join(
                "p%d:%d..%d (%d records, %d distinct)" % (p, min(o), max(o), len(o), len(set(o)))
                for p, o in sorted(offsets.items()))))
    return records, by_group


def total(topic):
    return sum(end_offsets(topic).values())


def settle(group, timeout=180):
    wait_until(lambda: sum(committed(group).values()) == total("order-placed"), timeout, 3, group + " caught up")


def app(action, svc):
    sh(["docker", action, cname(svc)], timeout=120)


def main():
    C.rid = secrets.token_hex(3)
    C.vdir = os.path.join(os.environ.get("TMPDIR", "/tmp"), "e2e-" + C.rid)
    ok = False
    try:
        os.makedirs(C.vdir, mode=0o700, exist_ok=True)
        e.harness("config")
        C.project = open(os.path.join(C.vdir, "project")).read().strip()
        assert C.project.startswith("task09-"), "unexpected project name"
        e.harness("up", *e.INFRA, timeout=300)
        wait_until(lambda: sh(["docker", "inspect", "-f", "{{.State.Status}} {{.State.ExitCode}}", cname("kafka-init")],
                              check=False).stdout.strip() == "exited 0", 120, 2, "kafka-init completion")

        produce("a")
        check(total("order-placed") == N and total("marketplace-dlq") == 0, "unexpected starting offsets")
        report("A0: %d records acknowledged, no consumer running" % N)

        e.ensure(up=["inventory"])
        settle(GROUPS[0])
        check(len(report("A1: first consumer group")[0]) == N, "expected one dead letter per record")

        app("stop", "inventory")
        e.ensure(up=["notification"])
        settle(GROUPS[1])
        check(len(report("A2: second group reads the same retained records")[0]) == 2 * N, "expected %d" % (2 * N))

        app("start", "inventory")
        time.sleep(30)
        check(len(report("A3: first group restarted")[0]) == 2 * N, "restart redelivered committed records")

        # stop a consumer while it is working through a backlog, then start it again
        app("stop", "inventory")
        app("stop", "notification")
        for i in range(5):
            produce("b%d" % i)
        app("start", "inventory")
        wait_until(lambda: total("marketplace-dlq") > 2 * N, 180, 0.2, "first dead letter of the backlog")
        app("stop", "inventory")
        report("B1: stopped during a backlog of %d" % (5 * N))
        app("start", "inventory")
        settle(GROUPS[0], 300)
        records, by_group = report("B2: restarted and caught up")
        keys = {r[1] for r in records if r[0] == GROUPS[0]}
        check(len(keys) == 6 * N, "a record never reached the dead-letter topic (%d of %d)" % (len(keys), 6 * N))
        say("\nredelivered duplicates for the interrupted group: %d" % (by_group[GROUPS[0]] - len(keys)))
        ok = True
    except StepFail as ex:
        say("FAIL %s" % ex)
        e.save_evidence()
    finally:
        try:
            e.harness("down", timeout=300, check=False)
        finally:
            sh(["rm", "-rf", C.vdir], check=False)
        left = sh(["docker", "ps", "-a", "-q", "--filter",
                   "label=com.docker.compose.project=" + getattr(C, "project", "none")], check=False).stdout.split()
        say("cleanup: %d owned containers left" % len(left))
    say("RESULT: %s" % ("PASS" if ok else "FAIL"))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
