#!/usr/bin/env python3
"""
Does a recreated Kafka container keep its topics, records and committed offsets?

Runs only the broker and topic init, in the same kind of isolated, owned Compose project as the other checks
(validate-network.sh: synthetic secrets, no published ports), and removes the project afterwards.
"""
import os, secrets, subprocess, sys, tempfile

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
HARNESS = os.path.join(REPO, "scripts", "validation", "validate-network.sh")
VDIR = os.path.join(tempfile.gettempdir(), "kafka-persist-" + secrets.token_hex(3))
BOOT = ["--bootstrap-server", "kafka:9092"]
TOPIC, EXTRA, GROUP = "order-placed", "persistence-probe", "persistence-check"


def run(args, stdin=None, timeout=240):
    p = subprocess.run(args, input=stdin, capture_output=True, text=True, timeout=timeout,
                       env=dict(os.environ, VALIDATION_DIR=VDIR))
    if p.returncode:
        raise RuntimeError("%s failed: %s" % (args[1:4], p.stderr[-800:]))
    return p.stdout


def harness(*args, **kw):
    return run([HARNESS, *args], **kw)


def tool(script, *args, stdin=None):
    return harness("exec", "-e", "KAFKA_HEAP_OPTS=-Xms16m -Xmx96m", "kafka", "/opt/kafka/bin/" + script, *args,
                   stdin=stdin)


def produce(values):
    tool("kafka-console-producer.sh", *BOOT, "--topic", TOPIC, "--property", "parse.key=true",
         "--property", "key.separator=:", stdin="".join("k:%s\n" % v for v in values))


def consume(count):
    out = tool("kafka-console-consumer.sh", *BOOT, "--topic", TOPIC, "--group", GROUP, "--max-messages", str(count),
               "--timeout-ms", "30000", "--consumer-property", "auto.offset.reset=earliest")
    return [line for line in out.splitlines() if line.startswith("record-")]


def committed():
    rows = [line.split() for line in tool("kafka-consumer-groups.sh", *BOOT, "--describe", "--group", GROUP).splitlines()]
    return {int(r[2]): int(r[3]) for r in rows if len(r) > 4 and r[0] == GROUP and r[3].isdigit()}


def topics():
    out = tool("kafka-topics.sh", *BOOT, "--describe")
    found = {}
    for line in out.splitlines():
        if line.startswith("Topic:") and "PartitionCount" in line:
            f = dict(part.split(": ", 1) for part in line.split("\t") if ": " in part)
            found[f["Topic"]] = (f["TopicId"], f["PartitionCount"])
    return found


def broker():
    cid = harness("compose", "ps", "-q", "kafka").strip()
    volume = run(["docker", "inspect", "-f",
                  '{{range .Mounts}}{{if eq .Destination "/var/lib/kafka/data"}}{{.Name}}{{end}}{{end}}', cid]).strip()
    cluster = tool("kafka-cluster.sh", "cluster-id", *BOOT).strip()
    return cid, volume, cluster


def check(ok, what):
    print("%s %s" % ("PASS" if ok else "FAIL", what), flush=True)
    if not ok:
        raise RuntimeError(what)


def main():
    status = 1
    try:
        harness("config")
        harness("up", "kafka")
        harness("compose", "up", "--no-build", "--no-deps", "--exit-code-from", "kafka-init", "kafka-init")
        tool("kafka-topics.sh", *BOOT, "--create", "--topic", EXTRA, "--partitions", "2", "--replication-factor", "1")
        first = ["record-%02d" % i for i in range(20)]
        produce(first)
        seen = consume(8)
        offsets, before, (cid, volume, cluster) = committed(), topics(), broker()
        check(len(seen) == 8 and sum(offsets.values()) == 8, "20 records written, 8 consumed and committed")
        check(volume.endswith("_kafka_data"), "data is on the named volume " + volume)

        harness("compose", "up", "-d", "--no-build", "--no-deps", "--force-recreate", "--wait", "kafka")
        cid2, volume2, cluster2 = broker()
        check(cid2 != cid, "the broker container was replaced")
        check(volume2 == volume and cluster2 == cluster, "same volume and cluster id " + cluster2)
        check(topics() == before and EXTRA in before, "%d topics with unchanged ids and partitions" % len(before))
        check(committed() == offsets, "committed offsets unchanged %s" % offsets)
        rest = consume(12)
        check(sorted(seen + rest) == first, "the other 12 records were delivered, none repeated or lost")

        more = ["record-%02d" % i for i in range(20, 25)]
        produce(more)
        check(sorted(consume(5)) == more, "records written after recreation are consumed")
        status = 0
    except (RuntimeError, subprocess.TimeoutExpired) as e:
        print("FAIL", e)
    finally:
        try:
            harness("down")
        finally:
            project = open(os.path.join(VDIR, "project")).read().strip()
            label = "label=com.docker.compose.project=" + project
            left = [run(["docker", kind, "ls", "-q", "--filter", label]).split() for kind in ("container", "volume", "network")]
            print("cleanup: containers=%d volumes=%d networks=%d left for %s" % (*map(len, left), project))
            run(["rm", "-rf", VDIR])
    sys.exit(status)


if __name__ == "__main__":
    main()
