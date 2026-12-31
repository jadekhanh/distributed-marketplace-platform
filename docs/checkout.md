# Checkout consistency and recovery

Stock and product checks before the order is written are advisory; inventory-service reserves atomically when it handles the event.

**Transaction boundaries.** Each step is one local MySQL transaction. There is no distributed transaction.

| Step (owner) | Committed together | Published through the outbox |
|---|---|---|
| place order (order) | idempotency claim, order, items, address | `order-placed` |
| reserve (inventory) | order state row, reservations, stock, consumer marker | `inventory-reserved` / `inventory-reservation-failed` |
| charge (payment) | order state row, payment, consumer marker | `payment-processed` / `payment-failed` |
| status change (order) | order row (locked), consumer marker | `order-confirmed` |
| cancel (order) | order row (locked) | `order-cancelled` |
| confirm / release / restock (inventory), refund (payment) | state row, reservations or payment, marker | none |
| clear ordered items (cart) | cart row (locked), cart items, marker | none |

**Outbox.** order-, inventory- and payment-service write events to `outbox_events` in the business transaction; a relay in each service publishes them with key = order id and header `eventId`, and marks a row `PUBLISHED` only after the broker acknowledges. A row is claimed by a compare-and-set update with a 90 s lease, so two relays do not send it concurrently and a dead relay's claim expires. Failures back off 1 s to 60 s; after 500 attempts (roughly 8 hours) the row is `FAILED` (see "Stuck orders and failed events"). Delivery is **at least once**: a crash between acknowledgement and marking publishes the same event again. Catalog, review and notification events are still sent directly.

**Idempotency and ordering.** Consumers record `(consumer group, topic:orderId)` in the same transaction as their change, so a duplicate (even with a different event id) has no effect and a rollback removes the marker. A unique outbox `dedup_key` stops one operation enqueuing two events. Events on different topics arrive in any order, so inventory and payment lock a per-order state row and record cancellation as a tombstone, and order status only moves forward from `PENDING`/`PROCESSING`; `CANCELLED` never regresses.

**Compensation** (payments are simulated; there is no provider):

| Situation | Result |
|---|---|
| insufficient stock or no inventory record | nothing reserved, no charge, order `CANCELLED` |
| declined charge (`payment.simulator.decline-above`, unset by default) | payment `FAILED`, stock released, order `CANCELLED` |
| cancel before reservation or charge | a service that sees the cancellation first does nothing later (tombstone). Payment consumes the two events from different topics, so it can still charge a just-cancelled order and then refund it; no completed charge remains |
| cancel while reserved / after confirmation | release / restock once; refund a completed payment once |
| database or other infrastructure error | not treated as a decline or a stock failure; retried with backoff for about 8 minutes, then dead-lettered |

**Stock.** inventory-service owns it. catalog-service shows `available - reserved` read from inventory on each request (`products.quantity` is only what the seller last listed, and is shown if inventory is unreachable).

**Request idempotency: one order per checkout attempt.** This is separate from consumer idempotency above, which makes a *redelivered event* harmless; it cannot stop two *requests* from creating two orders.

```graphql
mutation($r: PlaceOrderRequest!, $k: String!) { placeOrder(request: $r, idempotencyKey: $k) { id status } }
```

**Breaking API change:** `idempotencyKey` is a required argument (8-128 characters from `A-Z a-z 0-9 . _ : -`). A client generates one per checkout attempt (a UUID) and repeats it when it retries.

- Scope is the authenticated buyer; keys are case-sensitive. A primary key on `checkout_requests` enforces it.
- The claim commits with the order. A failed checkout leaves the key free. A concurrent request with the same key waits for the first, then returns its order (or runs itself if the first failed). A request that waits longer than MySQL's lock wait timeout (50 s by default) gets an error and can be retried with the same key.
- A repeat returns the existing order in its current state, including `CANCELLED`, without reading the cart, which is normally empty by then. No second event, address or charge results.
- The fingerprint is a SHA-256 of the `placeOrder` request fields. The same key with different fields is rejected. The cart is not part of it, so reusing a key after changing only the cart returns the old order: use a new key for a new checkout.
- Keys are never purged. Two *different* keys are two checkouts, even over the same cart contents.

**Cart consistency.** Every cart change locks the buyer's cart row; stock and catalog calls happen before the lock. `order-placed` names the cart rows checkout read (`cartItemId`, `revision`, quantity), and cart-service takes units only from a row that is still the same:

| After checkout read the cart, the buyer... | Effect of clearing |
|---|---|
| added a product, or more of an ordered one | only the checked-out units leave |
| removed an ordered product and added it again | the new row is untouched |
| set a new quantity with `updateCart` | the row is untouched: the buyer's value wins, ordered units included |
| checked out the same rows again with another key | the units are taken once |

An `order-placed` event without `cartLines` (all history from before this change) never changes a cart, whatever offsets the consumer group starts from. The cart is cleared asynchronously, so it can show ordered items for a moment. The rules err towards leaving an item in the cart: in the last two rows of the table the buyer may see units there that were ordered.

## Stuck orders and failed events

| Situation | What happens automatically |
|---|---|
| an event cannot be published | retried with backoff; after 500 attempts `FAILED`, then one attempt every 15 min, 96 more times (about a day), then left `FAILED` |
| `FAILED` rows, or events unpublished for 5 min | counted and logged each minute by the owning service (`Outbox backlog: ...`) |
| a consumer keeps failing on infrastructure errors | retried for about 8 min, then dead-lettered; nothing replays it |
| an order `PENDING`/`PROCESSING` for 15 min | logged each minute (`Order N stuck in ...`); never changed |
| a payment result arrives late | applied: the order is confirmed or cancelled as usual; if it was cancelled meanwhile, the charge is refunded |

Thresholds: `orders.stuck.threshold-ms`, `orders.stuck.scan-interval-ms`, `outbox.relay.max-attempts`, `outbox.relay.failed-retry-interval-ms`, `outbox.relay.failed-retries`, `outbox.relay.overdue-after-ms`. Orders are deliberately not cancelled or refunded on a timeout: with the payment outcome unknown and no reconciliation with a provider, either could be wrong.

**Manual intervention.** Fix the cause, find the first step that did not happen, and replay the event that should have triggered it from the database of the service that published it (`order-placed`: order, `inventory-reserved`: inventory, `payment-processed`: payment). Consumers that already handled it ignore the repeat:

```sql
UPDATE outbox_events SET status='PENDING', attempts=0, next_attempt_at=UTC_TIMESTAMP(6), claimed_by=NULL, claimed_until=NULL
WHERE dedup_key='order-placed:123';
```

## Upgrading an existing deployment

All schema changes are Flyway migrations that run with the migration accounts. Two recent ones need care:

- order `V5` adds per-seller fulfillment. An older order-service must not process partly shipped orders.
- review `V2` enforces one review per buyer and product and a rating of 1 to 5. Rows that break either rule are moved to `removed_reviews`, not deleted.

The deployment tooling refuses to swap releases whose migrations differ. Upgrade cart-service before or together with order-service, and make sure clients send `idempotencyKey`.

**Limitations.** No dead-letter replay or alerting beyond log lines. Published outbox rows, consumer markers and checkout keys are never purged. None of this is exactly-once delivery, complete fault tolerance or production readiness.
