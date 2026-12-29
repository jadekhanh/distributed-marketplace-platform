#!/usr/bin/env python3
"""
F6 (duplicate publication) against a fake broker and database: what it must accept under at-least-once delivery, and
what it must still refuse. No Docker, Kafka or MySQL.
"""
import json, os, sys, unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e_checkout as e
import e2e_recovery as recovery

EVENT = "69173599-e6ee-4222-9c99-fb9fb7475b38"
PAYLOAD = '{"orderId":3,"buyerId":7,"totalAmount":50.00,"items":[{"productId":4,"quantity":2}],"cartLines":null}'
GROUPS = [g for g, _ in recovery.GROUPS.values()]


def line(offset, event=EVENT, payload=PAYLOAD, marker=None, key="3", kind=recovery.TYPE):
    """A console line in the format the broker's tools print (checked against apache/kafka:3.9.1)."""
    headers = "eventId:%s,__TypeId__:%s" % (event, kind)
    if marker:
        headers += ",%s:%s" % (recovery.MARKER, marker)
    return "CreateTime:%d|Partition:0|Offset:%d|%s|%s|%s" % (1798570395000 + offset, offset, headers, key, payload)


class World:
    """One confirmed order (3), its event on the topic and three consumers. A test changes one thing."""

    def __init__(self, copies=1):
        self.log = [line(i) for i in range(copies)]
        self.tables = {}
        self.dead = []
        self.remembered = set(GROUPS)
        self.stuck = set()  # groups that never read past the baseline
        self.baseline_end = copies
        self.publish = True  # False: the injected record never reaches the topic
        self.injected_as = {}  # changes to the injected record
        self.natural_during = []  # records that arrive between the baseline and the final observation
        self.effect = None  # run when the injected record is consumed

    def records(self, topic, wait_ms=15000):
        return [e.parse_record(l) for l in self.log]

    def inject(self, record, marker):
        for extra in self.natural_during:
            self.log.append(line(len(self.log), **extra))
        if self.publish:
            fields = dict({"marker": marker}, **self.injected_as)
            self.log.append(line(len(self.log), **fields))
        if self.effect:
            self.effect(self)

    def group_offsets(self):
        end = len(self.log)
        return {(g, recovery.TOPIC, 0): (self.baseline_end if g in self.stuck else end, end) for g in GROUPS}

    def sql(self, db, query):
        if query.startswith("SELECT buyer_id FROM orders"):
            return [["7"]]
        if query.startswith("SELECT product_id,quantity FROM order_items"):
            return [["4", "2"]]
        if query.startswith("SELECT COUNT(*) FROM processed_kafka_events"):
            return [["1" if any("'%s'" % g in query for g in self.remembered) else "0"]]
        table = query.split(" FROM ")[1].split()[0]
        return [list(r) for r in self.tables.get("%s.%s" % (db, table), [["1", "unchanged"]])]


class DuplicatePublication(unittest.TestCase):
    def run_f6(self, world):
        def wait_until(fn, timeout, interval=2.0, what="condition"):
            for _ in range(3):
                value = fn()
                if value:
                    return value
            raise recovery.StepFail("timeout: " + what)

        self.said = []
        e.C.confirmed, e.C.running = "3", {"inventory", "cart", "notification"}
        e.C.project = "test"
        patches = [
            mock.patch.object(recovery, "sql", world.sql),
            mock.patch.object(recovery, "wait_until", wait_until),
            mock.patch.object(recovery, "say", self.said.append),
            mock.patch.object(recovery, "inject", world.inject),
            mock.patch.object(recovery, "relay_log", lambda event: ["attempt 1 TimeoutException"]),
            mock.patch.object(recovery, "outbox", lambda *a: ["PUBLISHED", "1", EVENT]),
            mock.patch.object(recovery, "status", lambda order: "CONFIRMED"),
            mock.patch.object(recovery, "payments", lambda order: ["COMPLETED"]),
            mock.patch.object(recovery, "reservations", lambda order: ["CONFIRMED"]),
            mock.patch.object(recovery.time, "sleep", lambda s: None),
            mock.patch.object(e, "records", world.records),
            mock.patch.object(e, "observe", lambda topic, wait_ms=0: list(world.dead)),
            mock.patch.object(e, "unpublished", lambda: 0),
            mock.patch.object(e, "group_offsets", world.group_offsets),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        try:
            return recovery.duplicate_publication()
        finally:
            for p in patches:
                p.stop()

    def refused(self, world, reason):
        with self.assertRaises(recovery.StepFail) as caught:
            self.run_f6(world)
        self.assertIn(reason, str(caught.exception))

    # ---------------------------------------------------------------- accepted: at-least-once delivery
    def test_one_original_and_the_injected_duplicate(self):
        self.assertIn("0 natural retry copies before and 0 during", self.run_f6(World()))
        self.assertEqual(1, e.C.duplicate["injected"])

    def test_copies_left_by_earlier_relay_retries(self):
        # rehearsal 2: the broker outage left two copies, the old check saw three records and failed
        for copies in (2, 4):
            with self.subTest(copies):
                self.assertIn("%d natural retry copies before" % (copies - 1), self.run_f6(World(copies)))

    def test_a_natural_retry_arriving_during_verification(self):
        world = World(2)
        world.natural_during = [{}]
        self.assertIn("1 natural retry copies before and 1 during", self.run_f6(world))

    def test_the_evidence_names_each_copy_and_no_payload(self):
        self.run_f6(World(2))
        said = "\n".join(self.said)
        self.assertIn("topic=order-placed partition=0 offset=1", said)
        self.assertIn("eventId=" + EVENT, said)
        for private in ("buyerId", "totalAmount", "cartLines", "productId"):
            self.assertNotIn(private, said + json.dumps(e.C.duplicate))

    # ---------------------------------------------------------------- refused
    def test_no_original_event(self):
        self.refused(World(0), "no original")

    def test_the_injected_duplicate_is_missing(self):
        for copies in (1, 3):  # enough records on the topic never stands in for the injected one
            with self.subTest(copies):
                world = World(copies)
                world.publish = False
                self.refused(world, "injected duplicate")

    def test_the_injected_duplicate_is_published_twice(self):
        world = World()
        world.effect = lambda w: w.log.append(line(len(w.log), marker=w.records("t")[-1]["headers"][recovery.MARKER]))
        self.refused(world, "on the topic 2 times")

    def test_wrong_event_id_or_business_identity(self):
        other = {"event id": {"event": "00000000-0000-0000-0000-000000000000"},
                 "buyer": {"payload": PAYLOAD.replace('"buyerId":7', '"buyerId":8')},
                 "quantity": {"payload": PAYLOAD.replace('"quantity":2', '"quantity":3')},
                 "order": {"payload": PAYLOAD.replace('"orderId":3', '"orderId":9')},
                 "key": {"key": "9"},
                 "type": {"kind": "com.example.Other"},
                 "another payload": {"payload": PAYLOAD.replace("50.00", "5000.00")}}
        for name, change in other.items():
            for where in ("injected", "a natural retry", "the original"):
                if where == "the original" and name == "another payload":
                    continue  # the first copy is the reference
                with self.subTest(change=name, record=where):
                    world = World(2)
                    if where == "injected":
                        world.injected_as = change
                    elif where == "a natural retry":
                        world.natural_during = [change]
                    else:
                        world.log[0] = line(0, **change)
                    with self.assertRaises(recovery.StepFail):
                        self.run_f6(world)

    def test_a_second_business_effect(self):
        effects = {"marketplace_payment.payments": [["1", "x"], ["2", "x"]],
                   "marketplace_inventory.inventory": [["1", "changed stock"]],
                   "marketplace_inventory.order_reservations": [["1", "RESERVED"]],
                   "marketplace_order.orders": [["1", "another status"]],
                   "marketplace_order.outbox_events": [["1", "x"], ["2", "x"]],
                   "marketplace_cart.cart_items": [],
                   "marketplace_notification.notifications": [["1", "x"], ["2", "x"]]}
        for table, rows in effects.items():
            with self.subTest(table):
                world = World()
                world.effect = lambda w, t=table, r=rows: w.tables.update({t: r})
                self.refused(world, table)

    def test_a_dead_letter(self):
        world = World()
        world.effect = lambda w: w.dead.append(("x", {}))
        self.refused(world, "dead-lettered")

    def test_missing_consumer_evidence(self):
        for group in GROUPS:
            for how in ("never read past the baseline", "no processed marker"):
                with self.subTest(group=group, how=how):
                    world = World()
                    if how.startswith("never"):
                        # settled() would hide it behind a lag timeout: stick only once the duplicate is there
                        world.effect = lambda w, g=group: w.stuck.add(g)
                    else:
                        world.remembered.discard(group)
                    self.refused(world, "published and consumed")


class Parsing(unittest.TestCase):
    def test_record_line(self):
        r = e.parse_record(line(5, marker="abc", payload='{"orderId":3,"note":"a|b"}'))
        self.assertEqual((0, 5, "3", '{"orderId":3,"note":"a|b"}'), (r["partition"], r["offset"], r["key"], r["raw"]))
        self.assertEqual((EVENT, recovery.TYPE, "abc"),
                         (r["headers"]["eventId"], r["headers"]["__TypeId__"], r["headers"][recovery.MARKER]))
        self.assertEqual(3, r["value"]["orderId"])

    def test_group_offsets(self):
        text = ("\nGROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID\n"
                "g1 order-placed 0 3 4 1 c-1 /1.2.3.4 c\n"
                "g2 order-placed 0 - 0 - - - -\n"
                "Consumer group 'g3' has no active members.\n")
        self.assertEqual({("g1", "order-placed", 0): (3, 4), ("g2", "order-placed", 0): (None, 0)},
                         e.parse_group_offsets(text))


if __name__ == "__main__":
    unittest.main()
