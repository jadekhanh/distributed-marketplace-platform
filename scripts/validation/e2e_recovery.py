#!/usr/bin/env python3
"""
Staged failure and recovery checks against the real service images, in the same kind of isolated, owned Compose
project as e2e_checkout.py (whose helpers it reuses). Faults are injected only into that project: its Kafka broker is
stopped, its services are killed, and rows in its own throw-away databases are edited.

  e2e_recovery.py            exit code 0 only if every scenario and the final invariants passed

Seven JVMs run at once (auth, seller, catalog, inventory, cart, order, payment): the checkout stage of
e2e_checkout.py.
"""
import os, re, secrets, signal, sys, time, uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e_checkout as e
from e2e_checkout import C, StepFail, check, cname, gql, say, sh, sql, step, wait_until

ORDER, INV, PAY = "marketplace_order", "marketplace_inventory", "marketplace_payment"
ADDRESS = {"recipientName": "R", "street": "1 Synthetic Way", "city": "Testville", "state": "TS",
           "postalCode": "00000", "country": "Testland", "phone": "000-000-0000", "saveAddress": False}


def docker(*args):
    sh(["docker", *args], timeout=180)


def healthy(svc):
    wait_until(lambda: sh(["docker", "inspect", "-f", "{{.State.Health.Status}}", cname(svc)],
                          check=False).stdout.strip() == "healthy", 300, 3, svc + " healthy")


def status(order):
    return sql(ORDER, "SELECT status FROM orders WHERE id=%s" % order)[0][0]


def stock(product):
    return "/".join(sql(INV, "SELECT available_quantity,reserved_quantity FROM inventory WHERE product_id=%s" % product)[0])


def payments(order):
    return [r[0] for r in sql(PAY, "SELECT status FROM payments WHERE order_id=%s" % order)]


def reservations(order):
    return [r[0] for r in sql(INV, "SELECT status FROM order_reservations WHERE order_id=%s" % order)]


def outbox(db, order, topic):
    rows = sql(db, "SELECT status,attempts,event_id FROM outbox_events WHERE dedup_key='%s:%s'" % (topic, order))
    return rows[0] if rows else None


def reaches(order, wanted, timeout=180):
    wait_until(lambda: status(order) == wanted, timeout, 2, "order %s %s" % (order, wanted))


def add_to_cart(product, quantity):
    gql("cart", "mutation($r:AddToCartRequest!){addToCart(request:$r){id}}",
        {"r": {"productId": product, "quantity": quantity}}, C.buyer_tok)


def place(product, quantity):
    wait_until(lambda: gql("cart", "{getCart{items{id}}}", None, C.buyer_tok)[1]["data"]["getCart"]["items"] == [],
               120, 2, "previous cart to be cleared")
    add_to_cart(product, quantity)
    _, d = gql("order", "mutation($r:PlaceOrderRequest!,$k:String!){placeOrder(request:$r,idempotencyKey:$k){id status}}",
               {"r": ADDRESS, "k": str(uuid.uuid4())}, C.buyer_tok)
    return d["data"]["placeOrder"]["id"]


def cancel(order, expect_errors=False):
    return gql("order", "mutation($id:ID!){cancelOrder(id:$id){status}}", {"id": order}, C.buyer_tok,
               expect_errors=expect_errors)[1]


def setup():
    rid = C.rid
    pw = "Aa1!" + secrets.token_hex(8)

    def reg(email):
        _, d = gql("auth", "mutation($r:RegisterRequest){register(request:$r){token userId}}",
                   {"r": {"email": email, "password": pw, "firstName": "A", "lastName": "B"}})
        return d["data"]["register"]["token"]

    e.harness("up", *e.INFRA, timeout=300)
    wait_until(lambda: sh(["docker", "inspect", "-f", "{{.State.Status}} {{.State.ExitCode}}", cname("kafka-init")],
                          check=False).stdout.strip() == "exited 0", 120, 2, "kafka-init completion")
    e.ensure(up=["auth", "seller", "catalog", "inventory"], label="setup")
    mail = "seller-%s@e2e.example.test" % rid
    tok = reg(mail)
    gql("seller", "mutation($r:CreateSellerProfileRequest!){createSellerProfile(request:$r){id}}",
        {"r": {"storeName": "Recovery " + rid, "description": "synthetic"}}, tok)
    _, d = gql("auth", "mutation($r:LoginRequest){login(request:$r){token}}", {"r": {"email": mail, "password": pw}})
    seller = d["data"]["login"]["token"]
    _, d = gql("catalog", "mutation($r:CreateCategoryRequest!){createCategory(request:$r){id}}",
               {"r": {"name": "C " + rid, "description": "synthetic"}}, seller)
    category = d["data"]["createCategory"]["id"]

    def product(name, quantity):
        _, d = gql("catalog", "mutation($r:CreateProductRequest!){createProduct(request:$r){id}}",
                   {"r": {"name": "%s %s" % (name, rid), "description": "synthetic", "price": 25.0, "quantity": quantity,
                          "categoryId": category, "url": ["https://images.example.test/%s/%s.png" % (rid, name)]}}, seller)
        return d["data"]["createProduct"]["id"]

    C.product, C.doomed = product("Main", 30), product("Doomed", 5)
    C.buyer_tok = reg("buyer-%s@e2e.example.test" % rid)
    e.ensure(up=["cart", "order", "payment"], label="checkout services ready")
    return "products %s and %s, one buyer" % (C.product, C.doomed)


def broker_outage():
    docker("stop", cname("kafka"))
    try:
        order = place(C.product, 2)
        check(status(order) == "PENDING", "order not accepted as PENDING while the broker is down")
        wait_until(lambda: int(outbox(ORDER, order, "order-placed")[1]) >= 1, 150, 3, "a failed publish attempt")
        first = outbox(ORDER, order, "order-placed")
        check(first[0] == "PENDING", "outbox row %s while the broker is down" % first[0])
    finally:
        docker("start", cname("kafka"))
    healthy("kafka")
    reaches(order, "CONFIRMED")
    last = outbox(ORDER, order, "order-placed")
    check(last[0] == "PUBLISHED" and last[2] == first[2], "event not published under its original id")
    check(payments(order) == ["COMPLETED"] and reservations(order) == ["CONFIRMED"], "payment/reservation wrong")
    C.confirmed = order
    return "order %s: %s failed attempt(s), published with the same event id, CONFIRMED" % (order, last[1])


def restart_with_pending_event():
    docker("stop", cname("kafka"))
    try:
        order = place(C.product, 1)
        docker("kill", cname("order"))
    finally:
        docker("start", cname("kafka"))
    healthy("kafka")
    check(outbox(ORDER, order, "order-placed")[0] == "PENDING", "event was not left pending")
    docker("start", cname("order"))
    healthy("order")
    reaches(order, "CONFIRMED", 240)  # a claim left by the killed process expires after its lease
    check(payments(order) == ["COMPLETED"], "payments %s" % payments(order))
    return "order %s committed, service killed before publishing; restarted service published it; CONFIRMED" % order


def cancel_while_payment_is_down():
    before = stock(C.product)
    docker("stop", cname("payment"))
    try:
        order = place(C.product, 2)
        reaches(order, "PROCESSING")
        check(reservations(order) == ["RESERVED"], "no reservation before cancellation")
        cancel(order)
        wait_until(lambda: reservations(order) == ["RELEASED"], 90, 2, "reservation released")
    finally:
        docker("start", cname("payment"))
    healthy("payment")
    wait_until(lambda: len(sql(PAY, "SELECT 1 FROM processed_kafka_events WHERE event_key IN "
                                    "('inventory-reserved:%s','order-cancelled:%s')" % (order, order))) == 2,
               120, 2, "payment to consume both events")
    check("COMPLETED" not in payments(order), "payments %s" % payments(order))
    check(status(order) == "CANCELLED" and stock(C.product) == before, "status/stock %s %s" % (status(order), stock(C.product)))
    return "order %s CANCELLED, payments=%s, stock back to %s" % (order, payments(order) or "none", before)


def declined_payment():
    before = stock(C.product)
    order = place(C.product, 5)  # 125.00, above the simulator limit of this validation project
    reaches(order, "CANCELLED")
    wait_until(lambda: reservations(order) == ["RELEASED"], 90, 2, "reservation released")
    check(payments(order) == ["FAILED"] and stock(C.product) == before, "payments %s stock %s" % (payments(order), stock(C.product)))
    return "order %s CANCELLED, payment FAILED, stock unchanged at %s" % (order, before)


def cancel_after_confirmation():
    before = stock(C.product)
    order = place(C.product, 2)
    reaches(order, "CONFIRMED")
    wait_until(lambda: reservations(order) == ["CONFIRMED"], 90, 2, "stock confirmed")
    cancel(order)
    wait_until(lambda: payments(order) == ["REFUNDED"] and stock(C.product) == before, 90, 2, "refund and restock")
    check(cancel(order, expect_errors=True).get("errors"), "a second cancellation was accepted")
    return "order %s: one refund, stock restored to %s, second cancellation rejected" % (order, before)


# ------------------------------------------------------------------ F6
# Delivery is at least once: the relay gives up waiting on a send after 10 s, while the producer may still deliver that
# record once the broker is back, so the relay's retry is a second copy of the same event. How many copies the topic
# already holds is therefore not fixed. What is fixed: every copy is the same event, the duplicate injected here is on
# the topic once, the consumers have read past it, and no business data changed.
TOPIC, MARKER = "order-placed", "e2eInjected"
TYPE = "com.jade.marketplace.shared.kafka.events.OrderPlacedEvent"
GROUPS = {"inventory": ("inventory-service-order-placed", INV),
          "cart": ("cart-service-order-placed", "marketplace_cart"),
          "notification": ("notification-service-order-placed", "marketplace_notification")}
# every table a repeated order-placed (or anything it could set off) would write to
STATE = {ORDER: ("orders", "order_items", "outbox_events", "processed_kafka_events"),
         INV: ("inventory", "order_reservations", "order_inventory_state", "outbox_events", "processed_kafka_events"),
         PAY: ("payments", "outbox_events", "processed_kafka_events"),
         "marketplace_cart": ("carts", "cart_items", "processed_kafka_events"),
         "marketplace_catalog": ("products", "processed_kafka_events")}
NOTIFICATIONS = {"marketplace_notification": ("notifications", "processed_kafka_events")}


def consumers():
    """(group, database) of every running service that listens to order-placed."""
    return [GROUPS[s] for s in ("inventory", "cart", "notification") if s != "notification" or s in C.running]


def business_state():
    tables = dict(STATE, **(NOTIFICATIONS if "notification" in C.running else {}))
    return {"%s.%s" % (db, t): sql(db, "SELECT * FROM %s ORDER BY 1,2" % t) for db, names in tables.items()
            for t in names}


def settled():
    """Nothing is on its way: every outbox row is published and every consumer group has read all it was given."""
    def idle():
        return e.unpublished() == 0 and all(end == 0 or committed == end
                                            for committed, end in e.group_offsets().values())
    wait_until(idle, 120, 2, "no unpublished event and no consumer lag")


def business_identity(order):
    """What the event of this order must say, from the order database."""
    buyer = sql(ORDER, "SELECT buyer_id FROM orders WHERE id=%s" % order)[0][0]
    items = sql(ORDER, "SELECT product_id,quantity FROM order_items WHERE order_id=%s" % order)
    return {"orderId": int(order), "buyerId": int(buyer), "items": sorted((int(p), int(q)) for p, q in items)}


def identity_of(value):
    try:
        return {"orderId": value["orderId"], "buyerId": value["buyerId"],
                "items": sorted((i["productId"], i["quantity"]) for i in value["items"])}
    except (KeyError, TypeError):
        return None


def copies_of(found, order, event_id):
    """The records that claim to be this order's event, by key, payload or event id."""
    return [r for r in found if r["key"] == str(order) or str(r["value"].get("orderId")) == str(order)
            or r["headers"].get("eventId") == event_id]


def check_copies(copies, order, event_id, identity, payload):
    """Every copy is the one event of this business operation, byte for byte."""
    for r in copies:
        where = "%s[%d]@%d" % (TOPIC, r["partition"], r["offset"])
        check(r["headers"].get("eventId") == event_id, "%s has another event id than the outbox row" % where)
        check(r["headers"].get("__TypeId__") == TYPE, "%s has another event type" % where)
        check(r["key"] == str(order) and identity_of(r["value"]) == identity,
              "%s does not describe order %s" % (where, order))
        check(r["raw"] == payload, "%s has another payload than the other copies" % where)


def position(r):
    return r["partition"], r["offset"]


def evidence(label, found):
    """Where each copy is and what identifies it; never the payload."""
    for r in found:
        line = {"topic": TOPIC, "partition": r["partition"], "offset": r["offset"], "createTime": r["created"],
                "eventId": r["headers"].get("eventId"), "orderId": r["value"].get("orderId"),
                "injected": r["headers"].get(MARKER, "no")}
        C.duplicate.setdefault(label, []).append(line)
        say("      [F6 %s] %s" % (label, " ".join("%s=%s" % kv for kv in line.items())))


def relay_log(event_id):
    """The relay's own account of failed sends of this event: attempt number and exception class only."""
    out = sh(["docker", "logs", cname("order")], check=False).stdout
    pattern = r"^(\S+) .*Publishing outbox event %s .* failed \(attempt (\d+), (\w+)\)" % re.escape(event_id)
    return ["%s attempt %s %s" % m for m in re.findall(pattern, out, re.M)]


def inject(record, marker):
    """Publish one more copy with the same key, event id, type and payload, plus a header only this test sets."""
    headers = "__TypeId__:%s,eventId:%s,%s:%s" % (record["headers"]["__TypeId__"], record["headers"]["eventId"],
                                                  MARKER, marker)
    p = sh(["docker", "exec", "-i", "-e", "KAFKA_HEAP_OPTS=-Xmx64m -Xms16m", cname("kafka"),
            "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server", "kafka:9092", "--topic", TOPIC,
            "--property", "parse.key=true", "--property", "parse.headers=true", "--property", "key.separator=|",
            "--producer-property", "acks=all"],
           input="%s\t%s|%s\n" % (headers, record["key"], record["raw"]), check=False, timeout=90)
    check(p.returncode == 0, "the duplicate could not be published")


def consumed(copies, offsets, order):
    """True when every consumer has committed past every copy and remembers this order's event."""
    for group, db in consumers():
        for r in copies:
            committed = offsets.get((group, TOPIC, r["partition"]), (None, 0))[0]
            if committed is None or committed <= r["offset"]:
                return False
        if sql(db, "SELECT COUNT(*) FROM processed_kafka_events WHERE consumer_group='%s' "
                   "AND event_key='%s:%s'" % (group, TOPIC, order))[0][0] != "1":
            return False
    return True


def duplicate_publication():
    order = str(C.confirmed)
    C.duplicate = {}
    settled()
    row = outbox(ORDER, order, TOPIC)
    check(row is not None and row[0] == "PUBLISHED", "order %s has no published %s row" % (order, TOPIC))
    attempts, event_id = row[1], row[2]
    check(status(order) == "CONFIRMED" and payments(order) == ["COMPLETED"] and reservations(order) == ["CONFIRMED"],
          "order %s is not in its confirmed state" % order)

    # baseline: the original exists and is this order's event
    baseline = copies_of(e.records(TOPIC), order, event_id)
    check(baseline, "no original %s record for order %s" % (TOPIC, order))
    identity, payload = business_identity(order), baseline[0]["raw"]
    check_copies(baseline, order, event_id, identity, payload)
    check(not any(MARKER in r["headers"] for r in baseline), "the baseline already holds an injected record")
    evidence("baseline", baseline)
    log = relay_log(event_id)
    say("      [F6 relay] order %s eventId=%s failedAttempts=%s %s" % (order, event_id, attempts, "; ".join(log)))
    state, dead = business_state(), len(e.observe("marketplace-dlq", 12000))

    marker = str(uuid.uuid4())
    inject(baseline[0], marker)

    def verified():
        # read again on every try: a late natural retry counts too and must be consumed like the others
        copies = copies_of(e.records(TOPIC), order, event_id)
        injected = [r for r in copies if r["headers"].get(MARKER) == marker]
        return (copies, injected) if injected and consumed(copies, e.group_offsets(), order) else None

    try:
        copies, injected = wait_until(verified, 90, 2, "the injected duplicate to be published and consumed")
    except StepFail:
        found = copies_of(e.records(TOPIC), order, event_id)
        evidence("unverified", found)
        for (group, topic, partition), (committed, end) in sorted(e.group_offsets().items()):
            if topic == TOPIC:
                say("      [F6 group] %s partition=%d committed=%s end=%d" % (group, partition, committed, end))
        raise
    check(len(injected) == 1, "the injected duplicate is on the topic %d times" % len(injected))
    check_copies(copies, order, event_id, identity, payload)
    known = {position(r) for r in baseline}
    check(known <= {position(r) for r in copies}, "a baseline record disappeared")
    later = [r for r in copies if position(r) not in known and MARKER not in r["headers"]]
    evidence("injected", injected)
    evidence("later-natural", later)

    settled()  # whatever the duplicate might have set off has had its turn
    time.sleep(5)
    after = business_state()
    changed = sorted(t for t in set(state) | set(after) if state.get(t) != after.get(t))
    check(not changed, "the duplicate had a business effect: %s changed" % ", ".join(changed))
    check(len(e.observe("marketplace-dlq", 12000)) == dead, "a record was dead-lettered")
    C.duplicate.update(orderId=int(order), eventId=event_id, failedAttempts=int(attempts), relayLog=log,
                       naturalCopiesBefore=len(baseline) - 1, injected=1, naturalCopiesDuring=len(later),
                       consumers=[g for g, _ in consumers()], tablesUnchanged=len(state))
    return ("order %s: 1 original, %d natural retry copies before and %d during, 1 injected duplicate at %s[%d]@%d; "
            "consumed by %d groups; %d tables unchanged, no new dead letter"
            % (order, len(baseline) - 1, len(later), TOPIC, injected[0]["partition"], injected[0]["offset"],
               len(consumers()), len(state)))


def missing_stock_record():
    docker("stop", cname("kafka"))
    try:
        order = place(C.doomed, 1)  # passes the pre-check; the record disappears before the reservation step
        sql(INV, "DELETE FROM inventory WHERE product_id=%s" % C.doomed)
    finally:
        docker("start", cname("kafka"))
    healthy("kafka")
    reaches(order, "CANCELLED")
    check(payments(order) == [] and reservations(order) == [], "payments/reservations exist")
    return "order %s CANCELLED (not stuck PENDING), no charge" % order


def insufficient_stock():
    before = stock(C.product)
    docker("stop", cname("kafka"))
    try:
        order = place(C.product, 2)  # passes the pre-check; the stock is gone before the reservation step
        available = sql(INV, "SELECT available_quantity FROM inventory WHERE product_id=%s" % C.product)[0][0]
        sql(INV, "UPDATE inventory SET available_quantity=1 WHERE product_id=%s" % C.product)
    finally:
        docker("start", cname("kafka"))
    healthy("kafka")
    try:
        reaches(order, "CANCELLED")
        check(payments(order) == [] and reservations(order) == [], "payments/reservations exist")
        check(stock(C.product).startswith("1/"), "stock changed by a refused reservation: %s" % stock(C.product))
    finally:
        sql(INV, "UPDATE inventory SET available_quantity=%s WHERE product_id=%s" % (available, C.product))
    check(stock(C.product) == before, "stock %s, was %s" % (stock(C.product), before))
    return "order %s CANCELLED: not enough stock, no reservation, no charge" % order


def invariants():
    check(not sql(INV, "SELECT 1 FROM inventory WHERE available_quantity<0 OR reserved_quantity<0"), "negative stock")
    open_res = sql(INV, "SELECT COUNT(*) FROM order_reservations WHERE status='RESERVED'")[0][0]
    reserved = sql(INV, "SELECT COALESCE(SUM(reserved_quantity),0) FROM inventory")[0][0]
    check(open_res == "0" and reserved == "0", "abandoned reservations=%s reserved=%s" % (open_res, reserved))
    # of this product only: the database may hold orders made before these scenarios (the rehearsal's)
    sold = sql(INV, "SELECT COALESCE(SUM(quantity),0) FROM order_reservations WHERE status='CONFIRMED' "
                    "AND product_id=%s" % C.product)[0][0]
    check(stock(C.product) == "%d/0" % (30 - int(sold)), "stock %s does not match %s sold" % (stock(C.product), sold))
    check(not sql(PAY, "SELECT order_id FROM payments GROUP BY order_id HAVING COUNT(*)>1"), "duplicate payments")
    orders = dict((r[0], r[1]) for r in sql(ORDER, "SELECT id,status FROM orders"))
    charged = {r[0] for r in sql(PAY, "SELECT order_id FROM payments WHERE status='COMPLETED'")}
    check(charged == {o for o, s in orders.items() if s == "CONFIRMED"}, "completed charges %s vs orders %s" % (charged, orders))
    for db in (ORDER, INV, PAY):
        wait_until(lambda db=db: sql(db, "SELECT COUNT(*) FROM outbox_events WHERE status<>'PUBLISHED'")[0][0] == "0",
                   60, 2, "empty outbox in " + db)
    dlq = e.observe("marketplace-dlq", 12000)
    check(not dlq, "%d dead-lettered records" % len(dlq))
    return "orders=%d statuses=%s; stock %s; no open reservation, unpublished event or DLQ record" % (
        len(orders), sorted(orders.values()), stock(C.product))


def scenarios():
    step("0 setup", setup)
    needs = ["0 setup"]
    step("F1 broker outage during checkout", broker_outage, needs=needs)
    step("F2 order-service killed with an unpublished event", restart_with_pending_event, needs=needs)
    step("F3 cancellation while payment-service is down", cancel_while_payment_is_down, needs=needs)
    step("F4 declined payment", declined_payment, needs=needs)
    step("F5 cancellation after confirmation", cancel_after_confirmation, needs=needs)
    step("F6 duplicate publication", duplicate_publication, needs=["F1 broker outage during checkout"])
    step("F7 inventory record missing at reservation time", missing_stock_record, needs=needs)
    step("F9 insufficient stock at reservation time", insufficient_stock, needs=needs)
    step("F8 final invariants", invariants, needs=needs)


def main():
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))
    C.rid = secrets.token_hex(3)
    C.vdir = os.path.join(os.environ.get("TMPDIR", "/tmp"), "e2e-" + C.rid)
    start = time.time()
    disk0 = os.statvfs("/")
    try:
        os.makedirs(C.vdir, mode=0o700, exist_ok=True)
        e.harness("config")
        C.project = open(os.path.join(C.vdir, "project")).read().strip()
        assert C.project.startswith("task09-"), "unexpected project name"
        used = e.apply_image_overrides(os.path.join(C.vdir, "synthetic.env"))
        say("project %s (run id %s); image overrides: %s" % (C.project, C.rid, ", ".join(used) or "none"))
        scenarios()
    except (StepFail, KeyboardInterrupt) as ex:
        C.results.append(("harness", "FAIL", str(ex), True))
        say("FAIL harness: %s" % ex)
    finally:
        if any(r[3] and r[1] == "FAIL" for r in C.results):
            e.save_evidence()
        try:
            e.harness("down", timeout=300, check=False)
        finally:
            sh(["rm", "-rf", C.vdir], check=False)
        left = sh(["docker", "ps", "-a", "-q", "--filter",
                   "label=com.docker.compose.project=" + getattr(C, "project", "none")], check=False).stdout.split()
        say("cleanup: %d owned containers left" % len(left))
    disk1 = os.statvfs("/")
    e.report(time.time() - start, disk0.f_bavail * disk0.f_frsize / 2**30, disk1.f_bavail * disk1.f_frsize / 2**30)
    sys.exit(1 if not C.results or any(r[1] != "PASS" for r in C.results) else 0)


if __name__ == "__main__":
    main()
