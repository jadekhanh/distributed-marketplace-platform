# Checkout correctness and recovery: evidence

The sections up to "Hardening" record the first pass (2026-12-28). Where they give counts or limits, the
"Hardening" section at the end supersedes them.

Recorded 2026-12-28 on an Apple M1 (8 GB), Docker VM 3.83 GiB, heavily loaded host (load average about 11-13, swap
in use). Base commit `880546a`; changes uncommitted at the time of recording. Synthetic data only. The design is in the
README, "Checkout consistency and recovery".

## Defects reproduced before fixing (real MySQL 8.4 unless noted)

| Scenario | Before |
|---|---|
| cancel before reservation | 2 units stayed reserved forever |
| cancel before charge; charge racing cancel | completed charge on a cancelled order |
| cancel after confirmation | stock not returned (3 instead of 5) |
| confirmation racing cancellation | stock not returned |
| payment failure and cancellation releasing together | another order's reservation also released (10/1 instead of 10/4) |
| insufficient stock, two buyers for the last unit | `UnexpectedRollbackException` instead of a failure outcome |
| no inventory record | exception (retried, dead-lettered, order left `PENDING`) |
| payment outcome before reservation outcome | order stuck `PROCESSING` |
| late payment failure | `CONFIRMED` order set to `CANCELLED` |
| buyer cancel racing payment success | accepted cancellation overwritten with `CONFIRMED` |
| `placeOrder` rolled back | `order-placed` already on the topic (embedded Kafka) |
| second update of a product (cart-service, H2) | cache not invalidated |
| cart read overlapping a cart change (real Redis) | old cart written back to the cache |

Also found by reading code, fixed, without a failing test first: any exception in the payment step was recorded as a
declined payment; a seller stock update wrote the row without a lock and could go below reserved stock; events had no
key; database outages were dead-lettered after about two seconds.

Two tests passed on the old code and remain as guards: duplicate concurrent reservation, seller update racing a
reservation.

## Automated tests

`mvn clean verify` (Java 21): 443 tests, 0 failures, 0 skipped (399 before).

## Real images, isolated Compose project

`scripts/validation/e2e_checkout.py --mode staged`
- First run: **15 passed, 1 failed, 8 skipped.** The order was not `CONFIRMED` within 90 s; the cart, cleared by the
  same `order-placed` event, was empty when checked later. Logs were not kept and the cause is **not established**.
- Second run, same images, with failure diagnostics added: **24/24**; `CONFIRMED` in 7.9 s; event order
  `order-placed` +0 ms, `inventory-reserved` +3.8 s, `payment-processed` +6.3 s, `order-confirmed` +7.1 s; DLQ empty.

`scripts/validation/e2e_recovery.py`: **9/9** (broker stopped during checkout; order-service killed with an
unpublished event; cancellation with payment-service down; declined payment; cancellation after confirmation;
duplicate publication; missing inventory record; final database invariants and empty DLQ). An earlier run failed in
setup because the script gave two products the same image URL. In the payment-down scenario the simulated charge was
made and then refunded.

## Dead-letter count (Task 11: 100 malformed records, 197 dead letters)

`scripts/validation/dlq_probe.py`, 20 keyed records on `order-placed`:

| Phase | Dead letters (inventory + notification group) |
|---|---|
| inventory consumes | 20 + 0, original offsets match the source one for one |
| notification started later, reads retained records | 20 + 20 |
| inventory restarted | 20 + 20 (no redelivery) |
| inventory stopped during a backlog of 100 | 23 + 20, matching its committed offsets |
| restarted, caught up | 120 + 20, no duplicates |

Task 11's commands show 100 records on the source topic (so no duplicate sends), all in partition 2, with inventory
and, later, notification consuming that topic on one broker. 197 is therefore consistent with one dead letter per
record per consumer group. Why it was 197 and not 200 **cannot be determined**: that broker is gone and offsets per
group were not recorded. Dead-letter delivery is at least once, per consumer group; this has no business effect.

## Hardening (2026-12-28, second pass)

### Reproduced before fixing

| Scenario (real MySQL 8.4) | Before |
|---|---|
| two simultaneous `placeOrder` calls | 2 orders |
| two simultaneous `addToCart` of one product | one update lost |
| `addToCart` / `updateCart` while checkout clearing ran | the buyer's change failed with `ObjectOptimisticLockingFailureException` |
| `order-placed` event in the pre-change shape | subtracted from the current cart |

Found by reading code, fixed without a failing test first: checkout read the cart from Redis and computed the total
from a second read; a `FAILED` outbox row was never retried or counted; nothing detected a stuck order.

### Populated upgrade (`PopulatedUpgradeMySqlIT`)

MySQL 8.4, accounts and grants created by `scripts/mysql/init-accounts.sh`. Order, inventory, payment and cart
schemas built to `V2`, filled with a few representative rows (orders in four states, reservations, payments, cart,
consumer markers), then migrated with the migration accounts. Observed: every pre-existing row and column unchanged;
Flyway `validate` passes; a second `migrate` applies nothing; the runtime accounts cannot create tables. Order,
inventory and payment then start on that data with `ddl-auto=validate`; cancelling a pre-upgrade `CONFIRMED` order
restocks it and refunds its payment; the pre-upgrade `PENDING` order is reported as stuck and not changed. The cart
schema is checked at SQL level here; cart-service's Hibernate validation runs against a fresh migrated schema in
`CartCheckoutConcurrencyMySqlIT`. Not covered: production-sized tables (migration duration and locking).

### Recovery, in tests

An event marked published but never consumed: the order is reported stuck and left `PENDING`; the README replay
statement takes it to `CONFIRMED`; replaying again has no effect. A delayed payment result confirms a stuck
`PROCESSING` order. A `FAILED` outbox row is retried after the cooldown, a bounded number of times.

### Automated tests

`mvn clean verify` (Java 21, sequential): **465 tests, 0 failures, 0 skipped** (443 before this pass).

### Real images (`task13b-*:t13b`), staged

- Attempt 1: **8 passed, 1 failed, 16 skipped.** The first `addToCart` got no HTTP response. Host load was 17.8
  with swap in use, payment-service had taken about 78 s to start, and no service logged an error. No thread dump was
  taken, so **the cause is not established**.
- A targeted run of the same step (infrastructure, auth, seller, catalog, inventory, cart): 4 of 4 calls succeeded,
  4.6 s for the first, under 1 s after.
- Attempt 2, same images, with curl timing and thread dumps added for requests without a response: **25/25**;
  `CONFIRMED` in 10.6 s; `order-placed` +0 ms, `inventory-reserved` +4.4 s, `payment-processed` +9.0 s,
  `order-confirmed` +9.5 s; DLQ empty.

`scripts/validation/e2e_recovery.py`:
- Run 1: **6 passed, 3 failed.** After F5 the MySQL container stopped running: every service logged
  `UnknownHostException: mysql`, F6 timed out in a Kafka console consumer, F7 and F8 failed with it. Docker no longer
  held the events, so **why MySQL exited is not established** (host memory pressure is a guess).
- Run 2, same images, with infrastructure exit state and `docker events` captured: **9/9**, no MySQL exit or OOM
  event before teardown. In F3 the cancellation reached payment first this time (no charge at all).

On this 8 GB host, staged runs of both passes have failed intermittently and passed on retry. None of those failures
has a proven cause. Run the full stack on a larger machine before relying on it.
