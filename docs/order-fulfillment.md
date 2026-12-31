# Per-seller fulfilment

**Implemented and tested on a development machine (MySQL 8.4, Testcontainers). Not released, not deployed and not run
on AWS.**

Each seller in an order has a row in `order_fulfillments` (`PENDING`, `SHIPPED`, `DELIVERED`), written at checkout.
The order becomes `SHIPPED` when every seller has shipped and `DELIVERED` when every seller has delivered. Once any
seller has shipped, the order cannot be cancelled.

## Upgrade

`V5__create_order_fulfillments.sql` adds the table and backfills it from each order's status. Which seller actually
shipped an older order was never recorded, so every seller in it gets the order's status, with no timestamps. MySQL
does not roll back DDL: if the backfill fails, the table stays and Flyway needs a manual repair.

## Rollback: the schema is compatible, the behaviour is not

An older order-service starts on the upgraded database, because it ignores a table and a migration it does not know.
That does not make rolling back safe. The older code knows only the order's status, and a partly shipped order is still
`CONFIRMED` there, so it would:

- let the buyer cancel it, which refunds the payment and restocks goods that have already left;
- let any one of its sellers ship or deliver the whole order.

**Older versions must not process orders with partial fulfilment**, and must not run beside this one. This finds them:

```sql
SELECT o.id FROM orders o JOIN order_fulfillments f ON f.order_id = o.id
WHERE o.status = 'CONFIRMED' AND f.status <> 'PENDING' GROUP BY o.id;
```

Before rolling back, this must return nothing, with no traffic in between. Nothing enforces that, and a partly shipped
order cannot be un-shipped. Orders an older version creates or advances have no rows or stale ones; this version reads
a seller as never behind the order's own status.

The deployment scripts refuse to swap releases whose migrations differ, in either direction
([aws-deployment-automation.md](aws-deployment-automation.md)).

## Limitations

- A seller who never ships leaves a partly shipped order neither cancellable nor complete. There is no partial refund
  or partial cancellation.
- Each seller has one shipment per order.
- Buyers see the order's status, not each seller's, and are notified when all sellers have shipped or delivered.
