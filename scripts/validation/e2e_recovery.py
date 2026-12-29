#!/usr/bin/env python3
"""
Staged failure and recovery checks against the real service images, in the same kind of isolated, owned Compose
project as e2e_checkout.py (whose helpers it reuses). Faults are injected only into that project: its Kafka broker is
stopped, its services are killed, and rows in its own throw-away databases are edited.

  e2e_recovery.py            exit code 0 only if every scenario and the final invariants passed

Seven JVMs run at once (auth, seller, catalog, inventory, cart, order, payment): the checkout stage of
e2e_checkout.py.
"""
import os, secrets, signal, sys, time, uuid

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


def duplicate_publication():
    order, before = C.confirmed, stock(C.product)
    refund_free = payments(order)
    # exactly the state left by a crash between the broker acknowledgement and marking the row
    sql(ORDER, "UPDATE outbox_events SET status='PENDING', published_at=NULL WHERE dedup_key='order-placed:%s'" % order)
    wait_until(lambda: outbox(ORDER, order, "order-placed")[0] == "PUBLISHED", 60, 1, "republication")

    def copies():
        found = [m for m, v in e.observe("order-placed", 12000) if str(v.get("orderId")) == str(order)]
        return found if len(found) >= 2 else None
    n = len(wait_until(copies, 90, 2, "two records on the topic"))
    time.sleep(5)
    check(n == 2 and stock(C.product) == before and payments(order) == refund_free
          and reservations(order) == ["CONFIRMED"], "duplicate had an effect or copies=%d" % n)
    return "order-placed for order %s delivered twice; stock, reservation and payment unchanged" % order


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
