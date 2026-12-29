# distributed-marketplace-platform

Backend e-commerce marketplace inspired by Amazon. Buyers browse products, manage carts, and place orders. Sellers manage storefronts and listings. Checkout runs through Kafka so inventory, payment, and order status stay in sync across 9 microservices.

Developed by Phuong Khanh Tran (Jade Tran)

## Tech Stack

| Layer      | Tools                                                                           |
| ---------- | ------------------------------------------------------------------------------- |
| Language   | Java 21                                                                         |
| Framework  | Spring Boot 3.5, Spring Security, Spring GraphQL, Spring Kafka, Spring Data JPA |
| API        | GraphQL (per service) + REST `/internal/*` for service-to-service calls         |
| Messaging  | Apache Kafka + shared event library (`shared-kafka-events`)                     |
| Data       | MySQL (one database per service), Redis (catalog + cart cache)                  |
| Storage    | AWS S3 (product images)                                                         |
| Migrations | Flyway (each service owns its schema)                                           |
| Auth       | JWT (issued by auth-service, validated locally in each service)                 |
| Testing    | JUnit 5, Spring Boot Test, Embedded Kafka, H2 (in-process test services)        |
| Deployment | Docker Compose, Kubernetes manifests (`k8s/`)                                   |

## Project Features

- User registration, login, JWT auth, roles (BUYER, SELLER, ADMIN)
- Product catalog with categories, search, and S3 image upload
- Seller profiles, dashboard (products + orders), seller role management
- Shopping cart with Redis cache and stock validation
- Checkout: cart → order → async inventory reserve → payment → confirmation
- Order lifecycle: PENDING, PROCESSING, CONFIRMED, SHIPPED, DELIVERED, CANCELLED
- Seller ship/deliver mutations publish Kafka events (`ORDER_SHIPPED`, `ORDER_DELIVERED`) for buyer notifications
- Simulated payment processing and refunds
- Inventory reserve / confirm / release with MySQL pessimistic locking
- Product reviews with seller notifications; admin review moderation (`moderateDeleteReview`)
- In-app notifications driven by Kafka events
- `PRODUCT_UPDATED` Kafka event invalidates catalog and cart Redis caches across instances
- Admin: list all orders, disable seller (`deactivateSeller`), view failed payments (`failedPayments`)
- Deactivated sellers: products hidden from catalog/search, mutations blocked, SELLER role removed
- Default administrator credential is disabled by Flyway (`V3`); administrators are provisioned manually (see [Administrator account](#administrator-account))
- Kafka consumer idempotency via `processed_kafka_events` table per service
- Dead-letter queue (`marketplace-dlq`) on all Kafka consumers with 2 retries
- JWT required on all `/internal/**` routes (inventory-service and payment-service included)
- DB-per-service (9 MySQL databases, no cross-service foreign keys)
- Dead-letter queue for failed Kafka messages (order-service)

---

## 9 Services

Each service is a separate Spring Boot app with its own MySQL database, JWT security, and (for most) a GraphQL API. Services call each other over HTTP (`/internal/*`) or Kafka events.

### order-service — `:8080` · `marketplace_order`

**What it does:** Main checkout entry point. Creates orders, orchestrates cart/inventory calls, publishes order events, and updates order status from Kafka.

**Inside:**

- `order/` — Order, OrderItem entities, OrderService, OrderRepository
- `shipping/` — shipping addresses
- `payment/` — PaymentService (reads payment-service over HTTP)
- `graphql/` — OrderQuery, OrderMutation, OrderGraphQLController
- `kafka/producer/` — OrderEventProducer
- `order/OrderStatusConsumer` — listens for inventory + payment results
- `client/` — Cart, Inventory, Payment, Notification, Seller HTTP clients
- `security/` — JwtFilter, JwtService, AuthenticatedUser

### auth-service — `:8083` · `marketplace_auth`

**What it does:** Registers users, logs in, issues JWTs, manages roles.

**Inside:**

- `user/` — User entity, UserService
- `security/` — AuthService, JwtService, JwtFilter
- GraphQL — AuthMutation, UserQuery, UserMutation
- `internal/` — InternalUserController (add/remove SELLER role for seller-service)

### catalog-service — `:8084` · `marketplace_catalog`

**What it does:** Products, categories, image uploads. Caches products in Redis.

**Inside:**

- `product/`, `category/` — entities and services; publishes `PRODUCT_UPDATED` on update
- `s3/` — S3Service (private storage, presigned reads), ImageUploadController (REST multipart upload)
- `redis/` — ProductCacheService
- `kafka/` — ProductEventProducer, ProductUpdatedConsumer (cache invalidation)
- GraphQL — ProductQuery/Mutation, CategoryQuery/Mutation
- `client/` — SellerServiceClient, InventoryServiceClient
- `internal/` — InternalProductController

### cart-service — `:8085` · `marketplace_cart`

**What it does:** Per-buyer shopping cart. Validates products and stock before changes.

**Inside:**

- `cart/` — Cart, CartItem, CartService
- `redis/` — CartCacheService
- `kafka/` — ProductUpdatedConsumer (invalidates carts containing updated products)
- GraphQL — CartQuery, CartMutation
- `client/` — CatalogServiceClient, InventoryServiceClient
- `internal/` — InternalCartController (used by order-service at checkout)

### seller-service — `:8086` · `marketplace_seller`

**What it does:** Seller profiles and dashboard (lists products + orders for a seller).

**Inside:**

- `seller/` — SellerProfile, SellerService, SellerDashboardService
- GraphQL — SellerQuery, SellerMutation
- `client/` — CatalogServiceClient, OrderServiceClient, AuthServiceClient
- `internal/` — InternalSellerController

### inventory-service — `:8081` · `marketplace_inventory`

**What it does:** Stock levels and reservations. Runs the inventory steps of checkout via Kafka (no public GraphQL).

**Inside:**

- `inventory/` — Inventory entity, validation, stock, management services
- `reservation/` — OrderReservation tracking
- `fulfillment/` — InventoryFulfillmentService (reserve on order, confirm/release on payment)
- `kafka/` — InventoryConsumer, InventoryEventProducer
- `internal/` — InternalInventoryController (validate/create/update stock for other services)

### payment-service — `:8082` · `marketplace_payment`

**What it does:** Simulated payment after inventory is reserved. Publishes payment success/failure events.

**Inside:**

- `payment/` — Payment entity, PaymentRepository
- `fulfillment/` — PaymentFulfillmentService
- `kafka/` — PaymentConsumer, PaymentEventProducer
- `internal/` — InternalPaymentController

### notification-service — `:8087` · `marketplace_notification`

**What it does:** Saves in-app notifications when marketplace events happen.

**Inside:**

- `notification/` — Notification entity, NotificationService, NotificationConsumer
- GraphQL — NotificationQuery, NotificationMutation
- `internal/` — InternalNotificationController (order-service can also create notifications directly)

### review-service — `:8088` · `marketplace_review`

**What it does:** Buyers create/edit/delete product reviews. Notifies sellers via Kafka.

**Inside:**

- `review/` — Review entity, ReviewService
- GraphQL — ReviewQuery, ReviewMutation
- `client/` — CatalogServiceClient, SellerServiceClient
- `kafka/` — ReviewEventProducer

### shared-kafka-events (library)

Shared topic names (`KafkaTopics`) and event records used by all Kafka producers/consumers. Not deployed on its own.

---

## Controllers, Clients, and Events

### REST controllers (`/internal/*`)

Controllers map HTTP requests to Java methods and return JSON. **`/internal`** routes are for **other microservices only** (not browser clients). Each service exposes what others need:

| Service      | Controller                     | Endpoints (examples)                                                 | Allowed callers (service identity) |
| ------------ | ------------------------------ | -------------------------------------------------------------------- | ---------------------------------- |
| auth         | InternalUserController         | get user by id; add/remove SELLER role (own); admin remove SELLER    | order (get user); seller (role changes; the last also needs an ADMIN user) |
| catalog      | InternalProductController      | get product, list by seller                                          | cart, review (get); seller (list)  |
| catalog      | ImageUploadController          | POST product image (public REST, SELLER role + product ownership)    | end users (not internal)           |
| cart         | InternalCartController         | get/clear the calling buyer's cart                                   | order (with the buyer's JWT)       |
| seller       | InternalSellerController       | get seller profile (`/me` and by id)                                 | order, catalog (`/me`, with the seller's JWT); catalog, review (by id) |
| order        | InternalOrderController        | orders by seller                                                     | seller                             |
| inventory    | InternalInventoryController    | validate stock; create / update stock                                | order, cart (validate); catalog (create, update) |
| payment      | InternalPaymentController      | get payment by id or order; list failed (also needs an ADMIN user)   | order                              |
| notification | InternalNotificationController | create notification                                                  | order                              |
| order        | HealthController               | GET `/health`                                                        | public                             |

GraphQL uses `@Controller` resolvers too (e.g. `OrderGraphQLController` fills nested `buyer` and `product` fields when the client asks for them).

### HTTP clients (`*ServiceClient`)

WebClient wrappers that call another service's `/internal/*` API. Each call carries the end user's JWT (`Authorization`, via `AuthHeaderProvider`, where the operation is on behalf of a user) **and** a short-lived signed service token (`X-Service-Authorization`) that identifies the calling service (see [Internal service authentication](#authorization-model-and-internal-service-authentication)).

| Client                    | Lives in                                       | Calls                |
| ------------------------- | ---------------------------------------------- | -------------------- |
| CartServiceClient         | order-service                                  | cart-service         |
| InventoryServiceClient    | order-service, cart-service, catalog-service   | inventory-service    |
| CatalogServiceClient      | cart-service, review-service, seller-service   | catalog-service      |
| SellerServiceClient       | catalog-service, order-service, review-service | seller-service       |
| PaymentServiceClient      | order-service                                  | payment-service      |
| NotificationServiceClient | order-service                                  | notification-service |
| OrderServiceClient        | seller-service                                 | order-service        |
| AuthServiceClient         | seller-service                                 | auth-service         |

### Kafka events

Events are JSON messages on Kafka topics. **Producers** publish; **consumers** listen with `@KafkaListener`. Spring calls consumer methods automatically when a message arrives.

| Topic                          | Published by         | Consumed by                                              | What happens                        |
| ------------------------------ | -------------------- | -------------------------------------------------------- | ----------------------------------- |
| `order-placed`                 | order-service        | inventory-service, notification-service                  | Reserve stock; notify buyer         |
| `inventory-reserved`           | inventory-service    | payment-service, order-service                           | Charge payment; order → PROCESSING  |
| `inventory-reservation-failed` | inventory-service    | order-service, notification-service                      | Order → CANCELLED; notify buyer     |
| `payment-processed`            | payment-service      | inventory-service, order-service, notification-service   | Confirm stock; order → CONFIRMED    |
| `payment-failed`               | payment-service      | inventory-service, order-service, notification-service   | Release stock; order → CANCELLED    |
| `order-confirmed`              | order-service        | notification-service                                     | Notify buyer order is confirmed     |
| `order-shipped`                | order-service        | notification-service                                     | Notify buyer order has shipped      |
| `order-delivered`              | order-service        | notification-service                                     | Notify buyer order was delivered    |
| `order-cancelled`              | order-service        | inventory-service, payment-service, notification-service | Release stock / refund; notify      |
| `product-updated`              | catalog-service      | catalog-service, cart-service                            | Invalidate product/cart Redis cache |
| `review-added`                 | review-service       | notification-service                                     | Notify seller                       |
| `notification-created`         | notification-service | (published for downstream use)                           | Fired after a notification is saved |
| `marketplace-dlq`              | any consumer         | ops / debugging                                          | Failed messages after retries       |

Event classes live in `shared-kafka-events` (e.g. `OrderPlacedEvent`, `PaymentProcessedEvent`).

### Kafka reliability

- **Idempotency:** Each consuming service stores `(consumer_group, event_key)` in `processed_kafka_events` before skipping duplicate deliveries.
- **DLQ:** `KafkaDlqListenerFactory` (in `shared-kafka-events`) retries failed messages twice (1s apart), then routes to `marketplace-dlq`.

---

## Architecture

### All 9 services together

```mermaid
flowchart TB
    Client[Browser / GraphQL client]

    subgraph api [GraphQL APIs]
        Order[order-service :8080]
        Auth[auth-service :8083]
        Catalog[catalog-service :8084]
        Cart[cart-service :8085]
        Seller[seller-service :8086]
        Notif[notification-service :8087]
        Review[review-service :8088]
    end

    subgraph async [Kafka-driven — no GraphQL]
        Inv[inventory-service :8081]
        Pay[payment-service :8082]
    end

    subgraph infra [Infrastructure]
        Kafka[(Kafka)]
        MySQL[(MySQL x9 DBs)]
        Redis[(Redis)]
        S3[(AWS S3)]
    end

    Client --> Order
    Client --> Auth
    Client --> Catalog
    Client --> Cart
    Client --> Seller
    Client --> Notif
    Client --> Review

    Order -->|HTTP /internal| Cart
    Order -->|HTTP /internal| Inv
    Order -->|HTTP /internal| Pay
    Order -->|HTTP /internal| Seller
    Order -->|HTTP /internal| Notif

    Cart -->|HTTP /internal| Catalog
    Cart -->|HTTP /internal| Inv
    Catalog -->|HTTP /internal| Seller
    Catalog -->|HTTP /internal| Inv
    Seller -->|HTTP /internal| Catalog
    Seller -->|HTTP /internal| Order
    Seller -->|HTTP /internal| Auth
    Review -->|HTTP /internal| Catalog
    Review -->|HTTP /internal| Seller

    Order -->|publish| Kafka
    Inv -->|publish/consume| Kafka
    Pay -->|publish/consume| Kafka
    Catalog -->|publish/consume| Kafka
    Cart -->|consume| Kafka
    Review -->|publish| Kafka
    Notif -->|consume| Kafka

    api --> MySQL
    async --> MySQL
    Catalog --> Redis
    Cart --> Redis
    Catalog --> S3
```

### Checkout flow (main async path)

```mermaid
sequenceDiagram
    participant C as Client
    participant O as order-service
    participant Cart as cart-service
    participant K as Kafka
    participant I as inventory-service
    participant P as payment-service
    participant N as notification-service

    C->>O: GraphQL placeOrder (idempotencyKey)
    O->>Cart: GET /internal/carts/me
    O->>O: one transaction: order (PENDING) + outbox row
    O-->>K: ORDER_PLACED (relay)
    K->>Cart: take the checked-out units
    K->>I: reserve all lines or none
    I-->>K: INVENTORY_RESERVED (relay)
    K->>O: PENDING → PROCESSING
    K->>P: simulated charge
    P-->>K: PAYMENT_PROCESSED (relay)
    K->>I: confirm stock
    K->>O: → CONFIRMED + outbox row
    O-->>K: ORDER_CONFIRMED (relay)
    K->>N: notify buyer
```

### Checkout consistency and recovery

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

#### Stuck orders and failed events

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

#### Upgrading an existing deployment

New migrations: order `V3`, `V4`; inventory `V3`; payment `V3`; cart `V3`. All only add tables, a column or an index, and run with the existing migration accounts. Upgrade cart-service before or together with order-service: an older cart-service returns no row identity, so a new order-service would leave carts uncleared. An older client that omits `idempotencyKey` is rejected. Orders already cancelled by the old code are not re-examined, so stock or charges the old defects left behind must be reconciled by hand.

**Limitations.** No dead-letter replay or alerting beyond log lines. Published outbox rows, consumer markers and checkout keys are never purged. None of this is exactly-once delivery, complete fault tolerance or production readiness.

### Seller fulfillment flow

```mermaid
sequenceDiagram
    participant S as Seller client
    participant O as order-service
    participant K as Kafka
    participant N as notification-service

    S->>O: GraphQL markOrderShipped
    O->>O: order → SHIPPED
    O->>K: ORDER_SHIPPED
    K->>N: notify buyer

    S->>O: GraphQL markOrderDelivered
    O->>O: order → DELIVERED
    O->>K: ORDER_DELIVERED
    K->>N: notify buyer
```

### Product update cache invalidation

```mermaid
sequenceDiagram
    participant C as catalog-service
    participant K as Kafka
    participant Cat as catalog Redis
    participant Cart as cart-service

    C->>C: updateProduct → remove cache after commit
    C->>K: PRODUCT_UPDATED
    K->>C: ProductUpdatedConsumer → remove product cache (other instances)
    K->>Cart: ProductUpdatedConsumer → clear carts containing product
```

### Per-service flows (short)

**order-service**

```
GraphQL placeOrder → CartServiceClient (get cart)
                   → InventoryServiceClient (validate stock, sync)
                   → save order (PENDING) → Kafka ORDER_PLACED
                   → clear cart
Kafka handlers     → OrderStatusConsumer updates status (PROCESSING / CONFIRMED / CANCELLED)
GraphQL payment    → PaymentService → PaymentServiceClient (read from payment-service)
```

**auth-service**

```
GraphQL register/login → save/load user → issue JWT
Internal REST          → add/remove SELLER role (called by seller-service)
```

**catalog-service**

```
GraphQL createProduct → SellerServiceClient (seller profile)
                      → save product → InventoryServiceClient (create stock)
                      → Redis cache update
GraphQL updateProduct → save product → Redis cache remove → Kafka PRODUCT_UPDATED
Kafka PRODUCT_UPDATED → ProductUpdatedConsumer → remove product from Redis (all instances)
REST image upload     → S3 → save image URL on product
```

**cart-service**

```
GraphQL addToCart → CatalogServiceClient (product exists)
                 → InventoryServiceClient (stock ok) → save cart → Redis cache
Internal GET /me  → order-service reads cart at checkout
Kafka PRODUCT_UPDATED → ProductUpdatedConsumer → clear Redis cache for carts containing product
```

**seller-service**

```
GraphQL registerSeller → AuthServiceClient (add SELLER role) → save profile
GraphQL dashboard      → CatalogServiceClient (products)
                       → OrderServiceClient (orders for seller)
```

**inventory-service**

```
Kafka ORDER_PLACED           → reserve stock → Kafka INVENTORY_RESERVED (or FAILED)
Kafka PAYMENT_PROCESSED      → confirm reserved stock
Kafka PAYMENT_FAILED/CANCEL  → release reserved stock
Internal REST validate/create/update → cart, catalog, order call over HTTP
```

**payment-service**

```
Kafka INVENTORY_RESERVED → simulate charge → save Payment → Kafka PAYMENT_PROCESSED (or FAILED)
Kafka ORDER_CANCELLED    → refund if needed
Internal REST GET        → order-service reads payment for GraphQL
```

**notification-service**

```
Kafka (order/payment/inventory/review/shipment events) → NotificationConsumer → save notification
GraphQL → buyer/seller reads and marks notifications read
Internal REST → order-service can also create notifications directly
```

**review-service**

```
GraphQL createReview → CatalogServiceClient (product exists)
                     → SellerServiceClient (seller info)
                     → save review → Kafka REVIEW_ADDED → notification-service
GraphQL moderateDeleteReview (admin) → delete any review
```

### Admin GraphQL (requires ADMIN role)

| Service | Operation              | Description                       |
| ------- | ---------------------- | --------------------------------- |
| order   | `findAllOrders`        | Lists all orders (buyers see own) |
| order   | `failedPayments`       | Lists failed payment records      |
| seller  | `deactivateSeller(id)` | Disables a seller profile         |
| review  | `moderateDeleteReview` | Removes any review                |

---

## Databases (one per service)

Init script: `scripts/mysql/init-accounts.sh` (creates the nine schemas and the 18 service accounts; see [Database accounts and privileges](#database-accounts-and-privileges)).

| Database                   | Service              | Main tables                             |
| -------------------------- | -------------------- | --------------------------------------- |
| `marketplace_auth`         | auth-service         | users, user_roles                       |
| `marketplace_catalog`      | catalog-service      | categories, products, product_images    |
| `marketplace_seller`       | seller-service       | seller_profiles                         |
| `marketplace_cart`         | cart-service         | carts, cart_items                       |
| `marketplace_order`        | order-service        | orders, order_items, shipping_addresses |
| `marketplace_payment`      | payment-service      | payments                                |
| `marketplace_inventory`    | inventory-service    | inventory, order_reservations           |
| `marketplace_notification` | notification-service | notifications                           |
| `marketplace_review`       | review-service       | reviews                                 |

Consuming services also maintain a `processed_kafka_events` table for Kafka idempotency.

Order line items store product name and seller id as snapshots — no FK to catalog or seller databases.

---

## Run Instructions

### Create `.env` at project root

Copy the template and fill in the values. `.env.example` is tracked and contains
variable names only (sensitive values are empty). `.env` is git-ignored and holds
your real local values; never commit it.

```bash
cp .env.example .env
```

| Variable              | Required | Notes                                                                                   |
| --------------------- | -------- | --------------------------------------------------------------------------------------- |
| `MYSQL_ROOT_PASSWORD` | Yes      | Non-empty. Used **only** by the MySQL container (initialization and health check). It is not passed to any application container. |
| `MYSQL_<SVC>_APP_PASSWORD`, `MYSQL_<SVC>_MIGRATION_PASSWORD` | Yes | 18 variables, one runtime and one migration password for each of `AUTH CART CATALOG INVENTORY NOTIFICATION ORDER PAYMENT REVIEW SELLER`. At least 20 characters from `A-Za-z0-9+/=_.:@%^*,~-`, all different. Generate them with `scripts/mysql/generate-db-passwords.sh <file>` (see below). |
| `JWT_SECRET`          | Yes      | Non-empty, at least 32 characters, shared by all nine services (e.g. `openssl rand -base64 48`). Compose and each service refuse to start without it. |
| `INTERNAL_AUTH_KEY_ORDER_SERVICE`, `INTERNAL_AUTH_KEY_CART_SERVICE`, `INTERNAL_AUTH_KEY_CATALOG_SERVICE`, `INTERNAL_AUTH_KEY_SELLER_SERVICE`, `INTERNAL_AUTH_KEY_REVIEW_SERVICE` | Yes | One independent random key per **calling** service, each at least 32 characters, different from `JWT_SECRET` and from each other (e.g. `openssl rand -base64 48`). Compose refuses to start without them; each service maps its own key to `INTERNAL_AUTH_SIGNING_KEY` and receivers read the keys of the callers they accept. |
| `GRAPHIQL_ENABLED`    | No       | `false` by default. Set `true` only on a development machine to serve `/graphiql`.       |
| `MYSQL_PORT`          | No       | Host (loopback) port for MySQL, default `3306`.                                         |
| `REDIS_PORT`          | No       | Host (loopback) port for Redis, default `6379`.                                         |
| `APP_MEM_LIMIT`, `MYSQL_MEM_LIMIT`, `REDIS_MEM_LIMIT`, `KAFKA_MEM_LIMIT`, `KAFKA_HEAP_OPTS_BROKER` | No | Container memory limits and Kafka broker heap; defaults `640m`, `768m`, `128m`, `640m`, `-Xms128m -Xmx384m`. |
| `KAFKA_HOST_PORT`     | No       | Host (loopback) port for Kafka's host listener, default `9092`. Also used in the advertised address `localhost:<port>`. |
| `AWS_REGION`          | Yes      | e.g. `us-east-2`.                                                                       |
| `AWS_S3_BUCKET`       | Image upload | Bucket name only. AWS credentials are not read from `.env`.                         |

There are no default values for `JWT_SECRET` or the database password in the
application configuration. When running a service outside Docker Compose, export
`JWT_SECRET`, `MYSQL_USER` and `MYSQL_PASSWORD` (that service's own runtime account, for example `mp_auth_app`) in your shell. To let Flyway use the separate migration account also set `MYSQL_MIGRATION_USER` and `MYSQL_MIGRATION_PASSWORD`; if they are unset Flyway uses the runtime account, which has no DDL privileges and will fail on a schema that needs migrating.

### Database accounts and privileges

Each service has two MySQL accounts, both restricted to its own schema. No application uses `root`, no account has `GRANT OPTION` or any global privilege, and no password is shared.

| Account               | Used by            | Privileges on its own schema (`marketplace\_<svc>`.*)            |
| --------------------- | ------------------ | ---------------------------------------------------------------- |
| `mp_<svc>_app`        | the running service (Hibernate, JDBC) | `SELECT, INSERT, UPDATE, DELETE`                |
| `mp_<svc>_migrate`    | Flyway only (`MYSQL_MIGRATION_USER`)  | the above plus `CREATE, ALTER, INDEX, REFERENCES` |

- The audit found no cross-schema SQL or Java: services reach each other's data only through HTTP and Kafka.
- Underscores in database names are escaped in the grants (`marketplace\_auth`), because an unescaped `_` is a one-character wildcard that would also match, for example, `marketplaceXauth`. Automated tests check this against decoy schemas.
- `DROP` is deliberately **not** granted. At database level it would also allow `DROP DATABASE` on the account's own schema. Existing migrations need only `CREATE TABLE`, `CREATE INDEX`, `ALTER TABLE`, data statements and foreign keys. A future migration that needs `DROP TABLE`, `RENAME` or triggers needs a deliberate, reviewed administrator grant.
- Spring Boot wiring: `spring.datasource.username/password` come from `MYSQL_USER`/`MYSQL_PASSWORD` with no default (the service refuses to start if they are blank); `spring.flyway.user/password` come from `MYSQL_MIGRATION_USER`/`MYSQL_MIGRATION_PASSWORD`. The application's own connection pool never holds DDL rights.

**Recommended local setup**

```bash
cp .env.example .env                                   # then set MYSQL_ROOT_PASSWORD, JWT_SECRET, INTERNAL_AUTH_KEY_*
scripts/mysql/generate-db-passwords.sh /tmp/db.env     # writes 18 random passwords (mode 600), prints none; refuses to overwrite
cat /tmp/db.env >> .env && rm /tmp/db.env              # append them to your git-ignored .env
```

**Fresh initialization.** The `mysql:8.4` image runs `/docker-entrypoint-initdb.d/*` **only when the data directory is empty**. `scripts/mysql/init-accounts.sh` is mounted there (it must stay executable, mode 755). It validates every password against the pattern above (so nothing needs escaping and an invalid value aborts without being echoed), uses `CREATE DATABASE/USER IF NOT EXISTS` and re-applies the grants, and never alters or drops anything. Passwords are read from the container environment, never from argv or committed SQL, and are not logged. The MySQL health check passes only when all nine schemas and all 18 `mp_*` accounts exist, so Compose does not start applications earlier.

**Important:** changing a password variable in `.env` does **not** change an account that already exists in a data volume, because the script does not run again. Recreating the container with the same volume keeps the old passwords (verified). Rotate by `ALTER USER` as an administrator, then update `.env`.

### Moving an existing database to these accounts (non-destructive)

If you already have a development volume created by the older layout (everything connected as `root`), the init script will not run on it. Nothing below deletes data, resets the volume or rewrites Flyway history. Take a backup first (for example `mysqldump` of each schema, or a copy of the volume while MySQL is stopped).

1. **Assess.** As an administrator, list `SELECT user, host FROM mysql.user` and `SHOW GRANTS FOR ...` for any account the services use. Check that the nine schemas exist and, per schema, that `flyway_schema_history` exists. Do not print or store password hashes.
2. **Provision.** Add the 18 password variables to `.env`, then run the same script against the running server as `root`, from the container so that the passwords come from its environment: `docker compose exec mysql bash /docker-entrypoint-initdb.d/01-init-accounts.sh` (the container must have been recreated with the 18 variables, which does not touch the volume). The script only creates missing accounts and re-applies grants, so it can be repeated.
3. **Transition.** Verify as each new account (`mysql -u mp_<svc>_app`) that it can read its schema and cannot read another. Then start the services with the new `docker-compose.yml`; they now connect with their own accounts. Flyway runs as the migrate account and finds the existing history.
4. **Validate.** Check `flyway_schema_history.installed_by` for new migrations, the processlist for `mp_*_app` connections, and run a read and a write through each service.
5. **Roll back.** The old `root` login still exists. Restore the previous `docker-compose.yml` and `.env`, or point `MYSQL_USER`/`MYSQL_PASSWORD` back at root. Optionally `DROP USER` the `mp_*` accounts afterwards.
6. **Schemas without Flyway history.** If a schema has tables but no `flyway_schema_history` (for example created by Hibernate `update`), do **not** let Flyway baseline it automatically. Compare its tables with the migrations by hand, and only then decide on a deliberate `baseline` or repair as a separate, reviewed step.

### Configure AWS (for image upload)

catalog-service uses the AWS SDK default credential provider chain (for example an `aws configure` profile locally, or an IAM role when deployed). Do not put AWS access keys in `.env` or in tracked files.

```
aws configure
```

### Start infrastructure

```bash
docker compose up -d mysql redis kafka kafka-init
```

This starts MySQL (nine databases via init script), Redis, Kafka and the one-shot `kafka-init` job that creates the Kafka topics (see "Startup order, health checks and Kafka topics" below). `docker compose up -d` (no names) starts everything.

### Run all services

```bash
docker compose up -d --build
```

Or run each service locally:

```bash
docker compose up -d mysql redis kafka kafka-init

mvn spring-boot:run -pl order-service
mvn spring-boot:run -pl inventory-service
mvn spring-boot:run -pl payment-service
mvn spring-boot:run -pl auth-service
mvn spring-boot:run -pl catalog-service
mvn spring-boot:run -pl cart-service
mvn spring-boot:run -pl seller-service
mvn spring-boot:run -pl notification-service
mvn spring-boot:run -pl review-service
```

### GraphiQL endpoints

GraphiQL is **disabled by default** (`GRAPHIQL_ENABLED=false`; order-service also enables it under the `dev` profile). Set `GRAPHIQL_ENABLED=true` for local development only; the URLs below return 404 otherwise.

| Service                           | URL                            | Use for                         |
| --------------------------------- | ------------------------------ | ------------------------------- |
| **order-service (main checkout)** | http://localhost:8080/graphiql | Orders, shipping, payment reads |
| auth-service                      | http://localhost:8083/graphiql | Register, login                 |
| catalog-service                   | http://localhost:8084/graphiql | Products, categories            |
| cart-service                      | http://localhost:8085/graphiql | Cart                            |
| seller-service                    | http://localhost:8086/graphiql | Seller profile, dashboard       |
| notification-service              | http://localhost:8087/graphiql | Notifications                   |
| review-service                    | http://localhost:8088/graphiql | Reviews                         |

GraphQL endpoint: `http://localhost:8080/graphql`  
Health check: `http://localhost:8080/health`

**Note:** Orders stay `PENDING` if inventory-service and payment-service are not running (Kafka checkout won't complete).

Each service runs its own Flyway migrations on startup against its database.

### Registration and GraphQL contracts

auth-service runs **one root field per request**: aliased or repeated `login`/`register` calls in one request are refused before anything runs. catalog-service answers `{ platformRelease }` with the commit its image was built from (`unknown` for local builds).

**Registration** (`register` mutation, auth-service): `role` is optional.

| Input | Result |
|---|---|
| `role` omitted, or explicitly `null` | account is created as `BUYER` |
| `role: BUYER` | accepted |
| `role: SELLER` | accepted (existing behavior, unchanged for now) |
| `role: ADMIN` | rejected, nothing is saved |
| any other value (for example `SUPERUSER`) | rejected by the GraphQL `Role` enum before the service runs |

Example: `mutation { register(request: {email: "a@example.test", password: "...", firstName: "A", lastName: "B"}) { token userId email roles } }`

**Cross-service references are IDs.** Each service's GraphQL schema is self-contained; related objects owned by another service are exposed as IDs, not nested objects:

| Service | Type.field (before → after) |
|---|---|
| seller-service | `SellerProfile.user: User!` → `userId: ID!`; `SellerDashboard.orders/products` now use local `SellerOrder`, `SellerOrderItem`, `SellerProduct` types |
| review-service | `Review.product: Product!` → `productId: ID!`; `Review.user: User!` → `userId: ID!`; `Review.comment` is now nullable; `UpdateReviewRequest.reviewId` is now required (`ID!`) |
| cart-service | `Cart.user: User!` → `userId: ID!`; `CartItem.product: Product!` → `productId: ID!`; `CartItem.id` is nullable (absent when the cart is served from the Redis cache) |
| catalog-service | `Product.sellerProfile: SellerProfile!` → `sellerId: ID!` (the seller profile id) |

The old fields could not be resolved (the types were not defined in those services), so those services did not start before this change.

**Profiles.** No Spring profile is active by default. order-service's SQL logging and development settings are in `application-dev.yml`; enable them explicitly with `SPRING_PROFILES_ACTIVE=dev`.

### Administrator account

There is no default administrator login. `auth-service` Flyway `V2__seed_admin_user.sql` still creates an `admin@marketplace.local` row with ADMIN and BUYER roles (existing migrations are immutable), but `V3__disable_seeded_admin_default_credential.sql` replaces its previously published password with a marker that can never authenticate, provided the password was never changed. An administrator whose password was changed is left untouched. Anyone who ran the old seed should treat that password as public.

Administrator provisioning is currently a manual, out-of-band database operation: set a BCrypt hash that you generate yourself on the `admin@marketplace.local` row, or add the `ADMIN` role to an existing user in `user_roles`. Self-registration with the `ADMIN` role is rejected. A supported provisioning flow is not implemented yet.

Status: the V1–V3 migrations are applied to a real MySQL 8.4 container by the auth-service integration tests (test environment only). They have not been run by a started service against a deployed database.

### Authorization model and internal service authentication

**End users.** Callers authenticate with the JWT issued by auth-service (`Authorization: Bearer ...`, HS256, `JWT_SECRET`). Roles are `BUYER`, `SELLER`, `ADMIN`. Each service verifies the JWT itself. A missing, malformed, expired or wrongly signed token is treated as anonymous: REST answers `401`, GraphQL answers HTTP 200 with `errors: [{message: "Access Denied"}]` and `data: null`. A valid token without the required role gets `403` (REST) or the same GraphQL `Access Denied` error. `register` cannot create `ADMIN` accounts (an omitted role is `BUYER`; `SELLER` may still be chosen at registration, see limitations).

**Ownership rules (enforced in the service layer).** Orders and their payments are readable by their buyer or an admin; only the buyer cancels; a seller ships/delivers only orders containing that seller's products; saved shipping addresses, notifications and reviews are changed only by their owner; carts are always the caller's own; a seller updates, deletes or uploads images for only their own products (`updateProduct` now also applies `categoryId`, after the ownership check and before any side effect); admin-only operations are payment failure listing, review moderation, seller deactivation and category update/delete.

**Internal service authentication.** `/internal/**` endpoints are service-to-service APIs. A user's JWT alone is never enough:

1. The calling service signs a short-lived (60 s) JWT with its own key (`INTERNAL_AUTH_SIGNING_KEY`; issuer = caller, audience = target service, unique `jti`) and sends it as `X-Service-Authorization`. The end user's `Authorization` header is forwarded unchanged, so user-level checks (`/me` endpoints, ADMIN checks) still see the real user. Library: jjwt (already used for user tokens); no custom cryptography.
2. The receiving service's `InternalServiceAuthenticationFilter` (module `shared-internal-auth`) picks the caller's verification key from its own configuration (`internal-auth.callers.<service>`), verifies signature, expiry, audience and that issuer = key owner, and only then adds the authority `SERVICE_<caller>`. A plain service-name header is never trusted; an invalid service token is rejected with `401`.
3. Every `/internal/**` request must carry some verified service authority (URL-level default), and each endpoint then lists the exact callers allowed (`@PreAuthorize`, table above). Endpoints that act for a user also require an end-user role, so a service token alone cannot read a user's cart or seller profile.
4. Configuration fails closed: a service that calls others refuses to start without `INTERNAL_AUTH_SIGNING_KEY`; a declared caller with a blank or short (<32 bytes) key, a key equal to `JWT_SECRET`, or a missing service name also stops startup. A receiver with no configured callers rejects every internal call. There are no default keys.

Variable names (values are never committed; see `.env.example` and `k8s/secret.example.yaml`): `INTERNAL_AUTH_KEY_ORDER_SERVICE`, `INTERNAL_AUTH_KEY_CART_SERVICE`, `INTERNAL_AUTH_KEY_CATALOG_SERVICE`, `INTERNAL_AUTH_KEY_SELLER_SERVICE`, `INTERNAL_AUTH_KEY_REVIEW_SERVICE` (Compose / Kubernetes secret), `INTERNAL_AUTH_SIGNING_KEY` (set per service to its own key). Outside Compose, export the matching variables for each service you start. Existing deployments must add these before upgrading: services without them no longer start.

Other hardening: `/actuator/health` and `/actuator/info` remain public (no details), `/graphiql` is off by default, GraphQL error messages no longer expose raw exception text or stack traces, the default generated Spring Security user/password is no longer created or logged, and container error dispatches keep the original `401/403/404` status.

Verified protections (automated, synthetic identities; see the test classes `InternalEndpointSecurityTest`, `*GraphQlHttpSecurityTest`, `*OwnershipTest`, `ServiceToServiceHttpIntegrationTest`, `AuthExecutableJarSmoke`):

- every internal endpoint through the real Spring Security filter chain: anonymous `401`, user token alone (BUYER/SELLER/ADMIN) `403`, entitled caller admitted, valid-but-not-entitled caller `403`, wrong key / wrong audience / unknown caller / user token used as service token `401`, no data and no collaborator call on denial;
- real HTTP between order-service's clients and in-process inventory-service and payment-service, and against the packaged auth-service JAR;
- GraphQL over HTTP (status, `data`, `errors`) for product, order, payment, review, seller and registration operations.

Remaining limitations:

- Each calling service has one key shared with every receiver that accepts it. A compromised receiver can therefore present a caller's token to other receivers that accept that caller (tokens are audience-bound and expire in 60 s, so they cannot be replayed to a different service, but a stolen key can be used until it is rotated). Asymmetric keys, mTLS or a service mesh would remove this; not implemented.
- No replay cache for service tokens within their 60 s lifetime; keys are rotated by redeploying with new values (no online rotation).
- End-user JWTs remain HS256 with one secret shared by all nine services, 24 h lifetime, no revocation; a service that holds `JWT_SECRET` can mint user tokens. Per-service role claims are trusted until expiry (auth-service reloads roles from its database).
- Business-policy questions that were **not** changed: self-registration as `SELLER` is allowed; any authenticated user may create a seller profile; `createCategory` is allowed for sellers; sellers can place orders; any user can review any product without a purchase check; seller listings and seller profiles (including the owning user id) are public. Decide these before production use.
- Network isolation is still advisable: do not publish service ports other than the public entry points. The full multi-service checkout over Compose/Kubernetes has not been run with these changes (see Task 12 notes in the project report).

### Service-to-service HTTP timeouts

Every internal client uses the Boot `WebClient.Builder`, which `shared-internal-auth` configures with these bounds:

| Variable | Default | Meaning |
|---|---|---|
| `REMOTE_HTTP_CONNECT_TIMEOUT` | `2s` | TCP connect (DNS lookup is not included) |
| `REMOTE_HTTP_RESPONSE_TIMEOUT` | `5s` | longest silence while waiting for or reading a response; not a total deadline |
| `REMOTE_HTTP_POOL_ACQUIRE_TIMEOUT` | `2s` | wait for a free pooled connection |
| `REMOTE_HTTP_MAX_CONNECTIONS` | `50` | connections per destination |

The base `docker-compose.yml` does not pass these through; the production overlay does. Catalog's stock-availability lookup keeps its own 3 s limit and falls back to the listed quantity. Timeouts nest: order-service waits 5 s for cart-service, which calls catalog-service once per cart line, so a slow catalog fails the outer call first.

**Nothing is retried**, including Reactor Netty's built-in resend. A failed call is reported to GraphQL clients as one of: unavailable (never connected, 5xx or broken read), timed out, rejected (4xx), or **unknown result** (a write that may have been applied). None of these is turned into a business decline. Internal REST endpoints still answer 500 when their own downstream call fails.

The S3 client is limited to 10 s per attempt and 30 s in total, with the SDK's default retries (each upload has its own key).

### Transaction boundaries around remote calls

| Operation | Remote calls | Database transaction or lock held during them |
|---|---|---|
| `placeOrder` | cart, stock check per line | none: reads first, then one short transaction claims the key and writes order and outbox |
| ship / deliver order | seller | none |
| add / update cart item | catalog, inventory | none |
| internal cart read for checkout | catalog per line | none |
| create / update / deactivate / delete seller profile | auth (write) | **held**, including the changed row |
| create review | catalog, seller | **connection held** |
| update / delete product | seller, inventory (write) | **connection held** |
| product image upload | seller, S3 | **connection held** |

Duplicate `placeOrder` requests with one key wait for each other inside one process; the key's unique row still allows only one order across processes. The stock check is advisory, as before: inventory-service reserves atomically from the event. The held cases are bounded by the timeouts above. Where a write is involved (seller role, product quantity), an unknown result can leave the two services disagreeing; fixing that needs an outbox or reconciliation and is not done.

### Kafka data

Kafka stores records, committed offsets and KRaft metadata in the `kafka_data` volume (`KAFKA_LOG_DIRS`), with a fixed `CLUSTER_ID` (override with `KAFKA_CLUSTER_ID` only before the volume is first used). `scripts/validation/kafka_persistence.py` recreates the broker in an isolated project and checks topic ids, offsets and records. **This is not replication, high availability or a backup:** losing the host volume loses the data, and unconsumed events already marked `PUBLISHED` in an outbox are not resent. `docker compose down -v` deletes the volume.

A broker container created before this change kept its data inside the container. The first `docker compose up` afterwards replaces it and starts from an empty volume, so let consumers catch up first.

### Product image upload rules

`POST /products/{id}/images` (role `SELLER`, own product) accepts only JPEG and PNG. The leading bytes, the declared content type and a full decode must agree, so SVG, GIF, WebP, mislabeled and truncated files are refused. Limits: 5 MB (`UPLOAD_MAX_FILE_SIZE` for the request, `catalog.image.max-bytes` for the check), 12 megapixels, 8000 px per side, two decodes at a time. Files are stored as sent, so photo metadata such as GPS tags is **not** removed.

**Storage is private.** The object key is `deployment/products/{id}/{random UUID}.{jpg|png}` (the client's file name is ignored). The database holds the key (`product_images.object_key`) and the unsigned object address; the bucket needs no public access. Whenever catalog-service returns such an image (GraphQL `ProductImage.url` and the upload response) it signs a fresh temporary `GET` URL.

| Variable | Default | |
|---|---|---|
| `AWS_S3_PREFIX` | `deployment/products/` | lowercase path segments ending in `/` |
| `AWS_S3_PRESIGNED_URL_TTL` | `PT10M` | 1 minute to 1 hour; startup fails outside this |

- A URL also stops working when the credentials that signed it expire, which can be sooner than the lifetime above. A client with an expired URL queries the product again.
- Product queries are public, so anyone who can read a product gets a working URL for its images until it expires. A URL already handed out keeps working after the image is removed from the product.
- Signed URLs are never stored, cached in Redis or logged.
- Only a key this service generated for that same product is signed. `createProduct` and `updateProduct` still accept external image URLs, which are returned as stored and never fetched; they refuse already signed URLs and URLs of the bucket's managed prefix. Sending back a URL previously returned for one of the product's own images keeps that image.
- The service needs `s3:PutObject` and `s3:GetObject` on the prefix, and no delete or list permission. Objects therefore stay in the bucket when an image or product is removed, or when the database write after an upload fails (the key is then logged as orphaned). Clean them up by hand or with a lifecycle rule limited to the prefix.
- Images stored before this change keep their URL unchanged, so a bucket URL from then is readable only if the bucket allows it.

### Production Compose overlay

`docker-compose.prod.yml` is applied on top of the base file. It removes all published ports and build steps, requires every image as `repository@sha256:...` (`<SERVICE>_SERVICE_IMAGE`, `MYSQL_IMAGE`, `REDIS_IMAGE`, `KAFKA_IMAGE`), requires `AWS_REGION` and `AWS_S3_BUCKET`, bounds logs to 5 x 10 MB per container, turns Redis into a non-persistent LRU cache, limits Kafka retention to 64 MiB per partition and drops Kafka's host listener. All other variables are the ones in the `.env` table above.

```bash
python3 scripts/validation/check_prod_compose.py   # renders with synthetic values and checks; starts nothing
docker compose -f docker-compose.yml -f docker-compose.prod.yml --env-file <file> config --quiet
```

It has been started once, on the Release 1 build runner, never on AWS. Its only entry point is the HTTPS proxy of a further overlay, `docker-compose.proxy.yml` ([routes, limits, certificate](docs/aws-https-proxy.md)). AWS credentials come from a further overlay, `docker-compose.aws.yml` (below). Compose itself does not verify that an image reference is a digest; the deployment step must. The overlay needs Docker Compose 2.24 or later for `!reset`.

### Failure diagnostics

When a validation script fails, it writes a bundle before removing its project: container state (exit code, OOM flag, health), stats, Docker events, host load and memory pressure, the last 400 log lines per container, consumer lag, outbox counts and recent orders. It goes to `$E2E_EVIDENCE_DIR`, or `<temp>/e2e-diagnostics`. Only selected `docker inspect` fields are read (never the environment), and text is redacted. Redaction is pattern based: review a bundle before sharing it.

### Run tests

Requires **Java 21** (`java -version`; on macOS, `JAVA_HOME=$(/usr/libexec/java_home -v 21)`). Run Maven sequentially (the default; avoid `-T` with more than one thread on small machines).

| Command | What runs | Docker needed |
|---|---|---|
| `mvn clean test` | All `*Test` classes (Surefire): authorization, ownership, GraphQL contract, Embedded Kafka and marketplace-flow tests (H2, in-process), dead-letter recovery, configuration and isolation-guard tests | No |
| `mvn clean verify` | The above **plus** the `*IT` classes (Failsafe): auth-service migration tests, cart-service Redis tests and cart/checkout race tests on MySQL 8.4, and order-service's checkout tests on MySQL 8.4 (order, inventory and payment with their real migrations and embedded Kafka: saga compensation, concurrency invariants, outbox relay, request idempotency, stuck-order replay, upgrade of populated databases); then packages the JARs | **Yes** |

`mvn verify` fails (it does not skip) if Docker is unavailable. Naming convention: `*Test` = Surefire, no Docker; `*IT` = Failsafe, may need Docker. Failsafe is configured in auth-, cart- and order-service.

Isolation guarantees (verified by the tests themselves):

- H2 tests refuse non-in-memory datasources, real service URLs, non-synthetic JWT secrets and non-embedded Kafka.
- MySQL tests only connect to a container started by the test JVM (loopback, its mapped port, a throw-away `authit_*` database, synthetic random credentials), checked before Flyway or Hibernate run. The container is never reused, has no host mounts and is stopped at JVM exit (the Testcontainers reaper is the backstop).
- Tests do not read `.env` or use `MYSQL_*` / `SPRING_DATASOURCE_*` environment values.

Current limitations:

- Real-MySQL tests cover the auth, order, inventory, payment and cart migrations; the other services' migrations are exercised only by the Compose runs.
- Maven tests use embedded Kafka (3.9.2, the client version Spring Boot manages; the production broker image is 3.9.1). A real broker is used by the packaged-JAR smoke classes and the scripts under `scripts/validation/`. S3 is mocked and URL signing uses made-up credentials; nothing contacts S3.
- Testcontainers is pinned to 1.21.4 in auth-service because the Spring Boot-managed 1.21.0 failed to connect to Docker Engine 29 on the development machine.

### Continuous integration

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on pull requests to `main`, pushes to `main` and `deployment/aws-marketplace`, and on manual dispatch. It publishes and deploys nothing; publishing is a separate workflow, below.

| Job | Runner | What it does | Docker |
|---|---|---|---|
| Static checks | `ubuntu-24.04` | actionlint, shellcheck, Python and YAML syntax, tests of the check scripts, migration version collisions, one Kafka version everywhere, the three Compose models | config rendering only |
| Secret scan | `ubuntu-24.04` | gitleaks over the whole history | no |
| Build, test and packaged JARs | `ubuntu-24.04-arm` | `mvn clean verify`, report summary, JAR contents, every JAR started against real MySQL, Redis and Kafka 3.9.1 | yes |
| Kafka persistence | `ubuntu-24.04-arm` | recreates the production broker and checks data and offsets | yes |
| **CI passed** | `ubuntu-24.04` | succeeds only if all four succeeded and published their evidence (`require_jobs.py`); this is the check to require | no |

**First runs on GitHub** (push, `deployment/aws-marketplace`, 2026-12-28):

| Commit | Run | Result |
|---|---|---|
| `9034228` | [52402668560](https://github.com/jadekhanh/distributed-marketplace-platform/actions/runs/52402668560) | failed: `mvn clean verify` passed, the packaged-JAR smoke called `/usr/sbin/lsof`, which Linux runners lack; **CI passed** failed as intended |
| `85e5544` | [52404629958](https://github.com/jadekhanh/distributed-marketplace-platform/actions/runs/52404629958) | all five jobs passed |

On `85e5544`, with no dependency cache: 484 tests (365 Surefire, 119 Failsafe), no failures, errors or skips, in all 11 modules (Maven also counts the parent POM, so its log says 12 projects); 9 executable JARs inspected and started; 8 Kafka persistence checks passed; secret scan clean. The build job took 8 min 56 s (of which `mvn clean verify` 5 min 25 s), Kafka persistence 1 min 27 s, static checks 11 s, secret scan 6 s. These runs do **not** include the staged checkout or recovery scenarios, and say nothing about AWS or production readiness.

Kinds of test, and what runs them:

| Kind | Examples | Run by |
|---|---|---|
| Unit and in-process (no Docker) | `*Test` | Surefire |
| Container integration | `*IT` (MySQL, Redis) | Failsafe |
| Executable JAR smoke | `ServiceJarValidation`, `AuthExecutableJarSmoke` | `scripts/ci/jar_smoke.sh`, **not** by `mvn verify` |
| Broker persistence | `kafka_persistence.py` | its own CI job |
| Staged checkout and recovery (needs built images, about 15 minutes each) | `e2e_checkout.py`, `e2e_recovery.py`, `dlq_probe.py` | **by hand only; not in CI** |

Local equivalents (Java 21; Docker where marked above):

```bash
python3 scripts/ci/test_ci_checks.py && python3 scripts/validation/test_diagnostics.py
python3 scripts/release/test_release.py
python3 scripts/ci/check_repo.py
scripts/validation/validate-network.sh config && python3 scripts/validation/check_prod_compose.py
GITLEAKS=/path/to/gitleaks scripts/ci/scan_secrets.sh
scripts/ci/verify.sh                       # add -o to work offline
python3 scripts/ci/report_tests.py
python3 scripts/ci/check_artifacts.py
scripts/ci/jar_smoke.sh
python3 scripts/validation/kafka_persistence.py
```

`report_tests.py` derives the expected suites from the sources, so there is no fixed test count. It fails on a missing or empty report, any failure, error or skip, a test class that no plugin would run, or a module without a JAR.

**Diagnostics.** The job summary lists counts per module and plugin, and failed test names with exception types. The only artifact is that summary, kept 7 days. Surefire XML and service logs are not uploaded because they can contain tokens; reproduce locally with the commands above.

**Security.** The CI workflow token is `contents: read`, no job has `id-token: write` or any secret, checkouts do not keep credentials, pull requests use `pull_request` (never `pull_request_target`), and no event data is interpolated into shell commands. Actions are pinned to commit SHAs; the actionlint and gitleaks downloads are checksum-verified. The scan uses gitleaks' default rules with no exceptions. Those rules do **not** flag the low-entropy default credentials that older commits contain (for example the former `k8s/secret.yaml`); treat every value from history as public and never reuse one.

### Dependency versions

Spring Boot 3.5.16, the last 3.5 release, manages most versions. The root `pom.xml` overrides five with newer releases for security fixes: Tomcat 10.1.63, Netty 4.1.142, Jackson 2.21.10, snappy-java 1.1.10.13 (patch releases) and lz4-java 1.11.4 (a minor release above what kafka-clients declares). Remove an override once a managed version reaches it. Known findings that remain are listed in [the plan](docs/aws-deployment-plan.md), section 12.1.

### AWS runtime access

On the planned EC2 host only catalog-service can use S3, with temporary credentials the host renews, and secrets come from Parameter Store. Design, policies and owner steps: [docs/aws-runtime-access.md](docs/aws-runtime-access.md). Check the files with `python3 scripts/deploy/test_deploy.py` and `python3 scripts/deploy/check_aws_compose.py`.

### Release images

[`.github/workflows/release.yml`](.github/workflows/release.yml) publishes the nine `linux/arm64` images to private Amazon ECR.

**Release 1** (`aws-release/1`, commit `8f4ea69`) was [published](https://github.com/jadekhanh/distributed-marketplace-platform/releases/tag/aws-release/1) on 2026-12-29 and verified: the archived, validated, ECR and manifest digests are identical for all nine; 1.80 GB compressed in total. During its build all nine services and MySQL, Redis and Kafka reported healthy under the production overlay, using about 4.1 GiB idle. That is a startup check, **not** an end-to-end test, and nothing has been deployed. Its images have known vulnerabilities in operating system packages and in Java libraries (see [the plan](docs/aws-deployment-plan.md), section 12.1), so do not expose them to the internet without assessing them.

**Current state.** Release 2 (`aws-release/2`, dependency and OS updates, private S3 images) is published. The AWS runtime and EC2 infrastructure ([details](docs/aws-ec2-infrastructure.md)) is prepared and tested offline, and **nothing is deployed**. The plan is one EC2 instance in `us-east-2` for at most 2 hours, within a USD 5 total project budget. Rollback is to be demonstrated between Release 2 and a later Release 3, not back to Release 1. Security findings remain open and unaccepted.

Trigger: pushing a protected tag `aws-release/<number>`, nothing else.

1. **Gate:** the tag still points at the pushed commit, the commit is on `deployment/aws-marketplace`, and the newest CI push run for exactly that commit succeeded, including every required job and step.
2. **Build** (no AWS access): builds the images as OCI archives, checks each archived image and the JAR inside it, then starts all nine together with MySQL, Redis and Kafka under the production overlay.
3. **Publish** (environment `aws-publish`, reviewer approval, GitHub OIDC): pushes the archived bytes and builds nothing. Tags are `sha-<commit>`; an existing tag is accepted only if its digest is identical.
4. **Record:** once all nine digests are confirmed in ECR, attaches `release-manifest.json` (digests only, no account data) to a GitHub release for the tag.

To retry a failed publish, use **Re-run failed jobs** (within 7 days), which reuses the same archives. A full re-run rebuilds different bytes and is refused if any tag was already pushed; release a new commit instead.

To deploy, the image variables of the production overlay are rendered from a manifest:

```bash
gh release download aws-release/1 --pattern release-manifest.json
AWS_ACCOUNT_ID=<12 digits> python3 scripts/release/manifest.py render release-manifest.json
```

**Base image updates.** Both base images are pinned by digest in `Dockerfile` and `release.yml` (a test requires them to match). The runtime stage also installs Ubuntu updates as of `ARG UBUNTU_SNAPSHOT`, so a commit rebuilds with the same package versions. To take new fixes, move that timestamp forward (and the digests when newer base images are published), rebuild, and check the new image scan.

Details and limits: [docs/aws-deployment-plan.md](docs/aws-deployment-plan.md), "Image publishing".

### Networking (Docker Compose)

Inside the Compose network, containers reach each other by **service name and container port**; `localhost` inside a container is the container itself and must never be used.

| Purpose | From another container | From your machine (loopback only) |
| --- | --- | --- |
| MySQL | `mysql:3306` | `127.0.0.1:${MYSQL_PORT:-3306}` |
| Redis | `redis:6379` | `127.0.0.1:${REDIS_PORT:-6379}` |
| Kafka | `kafka:9092` (INTERNAL listener) | `localhost:${KAFKA_HOST_PORT:-9092}` (HOST listener, container port 9094) |
| Kafka controller | `kafka:9093` (KRaft quorum, internal only, never published) | not available |
| order / inventory / payment / auth | `order-service:8080`, `inventory-service:8081`, `payment-service:8082`, `auth-service:8083` | `127.0.0.1:8080` … `8083` |
| catalog / cart / seller / notification / review | `catalog-service:8084`, `cart-service:8085`, `seller-service:8086`, `notification-service:8087`, `review-service:8088` | `127.0.0.1:8084` … `8088` |

- Every published port is bound to `127.0.0.1`; nothing is reachable from other machines. Kafka's listeners are PLAINTEXT with no authentication, which is acceptable only because of this loopback binding.
- Kafka advertises two addresses: `kafka:9092` to clients on the Compose network and `localhost:<KAFKA_HOST_PORT>` to host clients. A host-side app (`mvn spring-boot:run`) therefore uses the defaults (`localhost:9092`, `localhost:3306`, ...), while containers receive `KAFKA_BOOTSTRAP_SERVERS=kafka:9092`, `MYSQL_HOST=mysql`, `REDIS_HOST=redis` and `*_SERVICE_URL=http://<service>:<port>` from `docker-compose.yml`.
- Service-to-service calls also need the `INTERNAL_AUTH_*` keys listed above; Compose wires each service's own key as `INTERNAL_AUTH_SIGNING_KEY` and the keys of its accepted callers as `INTERNAL_AUTH_KEY_<CALLER>_SERVICE`.
- Containers have no fixed `container_name`, so several Compose projects can coexist (`docker compose -p other up`); only the loopback host ports must differ (override `MYSQL_PORT`, `REDIS_PORT`, `KAFKA_HOST_PORT`; the application ports 8080-8088 are fixed).
- `EXPOSE` is deliberately not set in the shared `Dockerfile`: it is only metadata, the nine services listen on different ports (`SERVER_PORT`), and one image recipe cannot name the right one.
- Upgrading from the previous layout: older containers named `marketplace-*` are not reused. Remove them yourself if you no longer need them; the `mysql_data` volume keeps its name and is reused.
- Isolated check (no `.env`, synthetic secrets, unique project name, nothing published): `scripts/validation/validate-network.sh config` renders and statically checks the Compose files without starting anything; `up SERVICE...`, `exec`, `down` run and remove a test-owned project from the locally built `task09-*:t9` images (rebuild them first: they must contain the code under test).

Known limitations: Redis has no authentication, and MySQL is protected only by its per-service accounts. See also the limitations at the end of the next section.

### Startup order, health checks and Kafka topics

**Health checks (Compose)**

| Service | Healthy when | Notes |
| --- | --- | --- |
| `mysql` | the real server answers over TCP **and** all nine `marketplace*` schemas exist | the temporary socket-only server used while the init script runs does not count; the password is read from the container environment and never printed. A pre-existing `mysql_data` volume that lacks one of the nine schemas will never become healthy: create the schema or reset the volume. |
| `redis` | `redis-cli ping` returns `PONG` | |
| `kafka` | a Kafka protocol request (`kafka-broker-api-versions.sh`) to the INTERNAL listener succeeds | not just an open TCP port; the probe JVM is capped at 64 MB |
| `kafka-init` | exits 0 | one-shot, see below |
| each application | `GET /actuator/health/readiness` on its own container port returns HTTP 200 | readiness = Spring readiness state + database connectivity |

- Application `GET /actuator/health/liveness` reports only the process state and never depends on MySQL, Redis, Kafka or other services, so an outage elsewhere cannot make an orchestrator restart healthy services. Compose does not restart on "unhealthy"; the Compose probe uses readiness only to order startup. `GET /actuator/health/liveness|readiness|` are unauthenticated and return only `{"status":"UP|DOWN"}` (details and components are hidden); everything else keeps its previous authorization.
- The probes use `curl`, which the `eclipse-temurin:21-jre` runtime image already contains. Probe timing: interval 15 s, start period 90 s (checked every 3 s while starting).

**Startup dependencies (long-form `depends_on`)**

| Service | Waits for |
| --- | --- |
| auth, seller | `mysql` healthy |
| payment, notification, order, review | `mysql` healthy, `kafka-init` completed successfully |
| inventory, catalog, cart | `mysql` healthy, `redis` healthy, `kafka-init` completed successfully |

Application services never depend on each other (order ↔ seller, cart ↔ catalog, ... call each other at run time and would form cycles); runtime calls to a peer that is not up yet fail until it is. Because each service declares only what it needs, you can start a subset: `docker compose up -d --wait inventory-service` starts and waits for MySQL, Redis, Kafka and `kafka-init` first, then the service.

**Kafka topic provisioning**

- Single source of truth: `scripts/kafka/topics.txt` (12 business topics + `marketplace-dlq`, each 3 partitions, replication factor 1 for the single-broker setup). `scripts/kafka/init-topics.sh` runs in the one-shot `kafka-init` service: it creates missing topics only, never alters or deletes existing ones, and **exits non-zero** if an existing topic has a different partition count or replication factor, or if `marketplace-dlq` has fewer partitions than any other topic. Running it again is a no-op.
- The broker has `auto.create.topics.enable=false`, so a consumer or producer can no longer create a 1-partition topic by accident.
- The applications still declare the same topics as Spring `NewTopic` beans (order-service all of them; others the dead-letter topic and `product-updated`). They use the same settings and are harmless duplicates; `KafkaTopicProvisioningConsistencyTest` fails the build if `topics.txt` and the `KafkaTopics` constants in `shared-kafka-events` drift apart. If you change a topic, change both.
- Running services from your IDE against Compose infrastructure: start `kafka-init` once (see "Start infrastructure").

**Failure recovery and the dead-letter topic** (all Kafka consumers use `KafkaDlqListenerFactory` from `shared-kafka-events`)

| Failure | Behaviour |
| --- | --- |
| listener throws (business error) | retried twice, 1 s apart, then the event is published as JSON to `marketplace-dlq` (same partition number as the source) |
| value cannot be deserialized (malformed JSON, missing `__TypeId__` header, class outside `com.jade.marketplace.shared.kafka.events`) | **not retried**; the original raw bytes are published to `marketplace-dlq`; the next record in the same partition is processed normally |
| event type valid but not what the listener accepts | not retried; dead-lettered |
| dead-letter publication fails (broker unreachable) | the offset is **not** committed; the record is retried at a bounded rate; it is not silently dropped |

Dead-letter records carry `kafka_dlt-*` headers (original topic, partition, offset, exception class and message). Parse errors do not copy the payload text into logs or headers. Nothing consumes `marketplace-dlq` yet and there is no replay tool.

A dead-letter record is per consumer group: one bad `order-placed` record yields one dead letter from each of its consumer groups (inventory, notification, cart), in the same partition number as the source.

**Limitations:** no DLQ alerting or replay; only readiness gates startup, so a dependency that fails later is not detected by Compose; the single Kafka broker keeps data in an anonymous volume; a migration that needs `DROP`/`RENAME` needs a manual grant (see Database accounts); all accounts allow any host (`'%'`) and rely on the Compose network and loopback port binding; the nine services together do not fit a 3.8 GiB Docker VM (see Resource measurements).

### Build Docker images

One multi-stage `Dockerfile` builds every service; choose it with `SERVICE_MODULE`:

```bash
docker build --build-arg SERVICE_MODULE=auth-service -t marketplace/auth-service:local .
```

Requires BuildKit (default in current Docker). The first build downloads Maven dependencies into a BuildKit cache mount (`id=marketplace-m2`); later builds, including after source changes, reuse it. The build uses `maven:3.9-eclipse-temurin-21` and the runtime image is `eclipse-temurin:21-jre` (override with `--build-arg MAVEN_IMAGE=... JRE_IMAGE=...`). Tests are not run in the image build (`mvn clean verify` does that).

- `.dockerignore` keeps the build context to about 56 kB: it excludes `.git`, `.env*`, key/certificate/credential/secret files, `k8s/`, `target/`, `src/test/`, logs and IDE files. Do not add a real secret file to the repository root and assume it is safe: the ignore list is a safety net, not a secret store.
- The image contains only the executable JAR, runs as non-root `10001:10001` and has no secrets. Everything (database, `JWT_SECRET`, `INTERNAL_AUTH_*`, service URLs, `SERVER_PORT`) is supplied at run time. JVM options default to `-XX:MaxRAMPercentage=50 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError` (see [Resource measurements](#resource-measurements-and-capacity-planning)) and can be replaced with `-e JDK_JAVA_OPTIONS=...`.
- The root filesystem can be read-only if `/tmp` is a writable tmpfs (`--read-only --tmpfs /tmp`); this was verified for auth-service.
- Built and tested natively on arm64 only; an amd64 build has not been performed. There is no image `HEALTHCHECK` (use `/actuator/health` from the orchestrator). Images are local only and are not pushed anywhere.

### End-to-end checkout smoke test

`scripts/validation/e2e_checkout.py` drives the real public GraphQL APIs in an isolated Compose project (unique `task09-*` name, synthetic secrets, fresh MySQL with the 18 service accounts, real Kafka and Redis, nothing published to the host, the real `.env` is never read). API calls are made with `curl` inside each service's own container and credentials travel over stdin. It prints only identifiers, never tokens, passwords or raw responses; it removes everything it created in a `finally` block and exits non-zero if any mandatory step fails. Steps are reported as PASS, FAIL or SKIPPED (not executed because a prerequisite failed).

```bash
# build the images first (they must contain the code under test), then:
python3 -I scripts/validation/e2e_checkout.py --mode staged   # small Docker VM: services start in groups
python3 -I scripts/validation/e2e_checkout.py --mode all      # all nine at once; needs a larger VM / CI runner
```

Environment override for images: `E2E_IMAGE_OVERRIDES=VAL_IMG_CART=my-cart:tag` (comma separated, any `VAL_IMG_<SERVICE>`).

**Workflow (verified):** register seller -> `createSellerProfile` (seller-service asks auth-service to grant `SELLER`; a new login is required because roles live in the JWT) -> `createCategory` (seller or admin) -> `createProduct` (catalog-service resolves the seller profile and creates the inventory row; the API requires at least one image URL string, no upload happens) -> buyer registers, reads the product, `addToCart` x2, reads the cart twice (MySQL, then Redis), `placeOrder` (two simultaneous requests with one key give one order; a retry after the cart is cleared returns it) -> asynchronous `order-placed` -> inventory reservation -> simulated payment (approved unless the simulator limit is set; the validation project sets it to 100.00) -> `order-confirmed` -> order CONFIRMED. The harness then checks MySQL (one order, one item, quantity 2 at 25.00, total 50.00, one reservation of 2, available stock 8, one COMPLETED payment), the idempotency tables, one Kafka record per topic for the order, read up to each topic's end offsets without joining a consumer group, an empty DLQ, the cart cleared by the `order-placed` consumer, stock 8 shown by both catalog and the seller dashboard, the buyer's three notifications (ORDER_PLACED, PAYMENT_PROCESSED, ORDER_CONFIRMED), the seller dashboard (1 order, revenue 50.0, 1 pending fulfilment), a review with its `review-added` event and the seller's notification, and three denial cases (another buyer reading the order, a buyer opening the seller dashboard, another buyer editing the review).

**Runtime dependencies discovered:** `catalog-service` calls `seller-service` on every product read, so seller-service must stay up while buyers browse, add to cart or check out; cart and order read products through catalog-service; order-service needs only cart and inventory synchronously (auth-service only for resolving the `buyer` field); notification-service can start late because its consumers read from the earliest offset.

**Local result (Apple M1, Docker VM 3.83 GiB, host under memory pressure):** 24/24 steps passed in staged mode (about 13 minutes); an earlier run on the same images timed out waiting for `CONFIRMED` (cause not established). Container memory at stage boundaries peaked at about 2.7 GiB. Starting **all nine services at once** has not completed on this machine; use a larger VM or CI runner for `--mode all`. The test checks one successful order. After the timeout and transaction-boundary changes, two staged runs gave 24/25 (the harness's Kafka console consumer exceeded 90 s) and then 25/25; the cause of the first is not established.

Failure and recovery paths have their own scripts, same isolation:

```bash
python3 -I scripts/validation/e2e_recovery.py   # broker outage, killed publisher, service down + cancel, decline, refund, duplicate, missing stock
python3 -I scripts/validation/dlq_probe.py      # accounts for every dead letter per consumer group
```

Results and what remains unverified: [docs/checkout-correctness-evidence.md](docs/checkout-correctness-evidence.md).

### Resource measurements and capacity planning

Measured on an Apple M1 (8 GB host, host swap already in use) with Docker Desktop at 8 CPUs / 3.83 GiB, Java 21, one service at a time on top of MySQL 8.4, Redis 7 and Kafka 3.9.1 (isolated harness, synthetic credentials, the new non-root database accounts). Values are `docker stats` / cgroup readings: **container memory includes page cache (30-80 MiB) and is not the same as heap**. Samples are about one per second over a 30-60 s window. These are single runs on a shared laptop: startup times varied up to 2x between identical configurations (one service booted in 7.2 s and 14.5 s), so treat timings as indicative and memory as the more reliable figure. Nothing here is a load test or a throughput claim.

| Service (limit 640 MiB) | Boot (log) | Peak memory during start + smoke | Idle memory | Idle CPU avg |
| --- | --- | --- | --- | --- |
| auth | 11.9 s | 333 MiB | 334 MiB | 1.7 % |
| seller | 11.7 s | 381 MiB | 317 MiB | 1.3 % |
| catalog | 10.6 s | 485 MiB | 458 MiB | 2.7 % |
| cart | 8.7 s | 460 MiB | 388 MiB | 3.0 % |
| review | 6.2 s | 394 MiB | 321 MiB | 1.4 % |
| order | 7.9 s | 429 MiB | 365 MiB | 6.4 % |
| inventory | 8.0 s | 432 MiB | 379 MiB | 8.0 % |
| payment | 5.8 s | 378 MiB | 321 MiB | 3.9 % |
| notification | 6.7 s | 416 MiB | 363 MiB | 7.6 % |

All nine started with their own migration and runtime accounts, 0 restarts, no OOM kills. Start-up uses about three CPU cores for roughly ten seconds per JVM; idle use is a few percent of one core. Infrastructure (steady state): MySQL about 480 MiB (452-500), Kafka about 345 MiB (306-435; it was 500-630 MiB with the image's default 1 GiB heap), Redis about 12 MiB, `kafka-init` at most 87 MiB for ten seconds.

Where the memory goes (auth, `-Xlog:gc`, exit heap report): live heap after collection 35-55 MiB, committed heap 75-125 MiB, **Metaspace 90-135 MiB**, the rest code cache, thread stacks and buffers. Non-heap memory is therefore 250-330 MiB per service and dominates, so the heap setting hardly changes the footprint.

| Experiment (auth / catalog / inventory, 512 MiB limit, identical workload) | Result |
| --- | --- |
| Previous default `MaxRAMPercentage=70` (the JVM picks Serial GC below 1792 MiB) | idle 346-352 / 410-416 / 388 MiB |
| `MaxRAMPercentage=50` + explicit Serial GC | idle 343 / 416 / 362 MiB: no measurable difference in memory; it only lowers the heap ceiling |
| Above + `-XX:TieredStopAtLevel=1` (C1 only) | about 30-50 MiB less (298-327 / 376-381 / 325 MiB) and a lower start-up CPU peak, but bcrypt-heavy auth requests were 25-35 % slower (about 190-215 ms vs 134-167 ms average); not adopted, available as an opt-in |
| No container limit (JVM sees the whole VM, picks G1, 70 % heap) | idle 457 / 561 MiB: 110-150 MiB more per service for the same work |

The workloads were 100 register + 100 login (auth), 150 category + 150 product GraphQL reads (catalog), and 300 unauthenticated requests plus 100 malformed Kafka records through the real listener to the DLQ (inventory); latency differences between runs of the same configuration were as large as those between configurations.

Decisions: every application container is limited to **640 MiB** (`APP_MEM_LIMIT`), heap ceiling 320 MiB (`MaxRAMPercentage=50`), Serial GC pinned so a larger limit does not silently switch to G1; with 50 % the heap ceiling plus the measured non-heap memory still fits the limit, whereas 70 % of 512 MiB (360 MiB) plus 250-330 MiB did not. MySQL 768 MiB, Redis 128 MiB (`maxmemory 96mb`, `noeviction`), Kafka 640 MiB with `-Xms128m -Xmx384m`, `kafka-init` 256 MiB. No CPU limits. Override with `APP_MEM_LIMIT`, `MYSQL_MEM_LIMIT`, `REDIS_MEM_LIMIT`, `KAFKA_MEM_LIMIT`, `KAFKA_HEAP_OPTS_BROKER`, or `JDK_JAVA_OPTIONS` in a `docker-compose.override.yml`.

**Preliminary budget (estimate: services were measured one at a time, not all together).** Nine applications about 3.2 GiB idle and about 4.0 GiB as a planning figure with workload headroom, plus MySQL, Kafka and Redis about 1.0 GiB, plus the operating system and container runtime about 0.5-0.8 GiB: roughly 5.5-6 GiB, with the sum of all hard limits about 7.4 GiB.

| Machine memory | Verdict for a temporary demonstration |
| --- | --- |
| 4 GiB | Unsuitable for all nine services (idle container memory alone is about 4.2 GiB); a subset of about five services plus infrastructure is plausible. |
| 8 GiB | Reasonable but with limited headroom (about 2 GiB): start services in groups rather than all at once and avoid running builds on the same host. |
| 16 GiB | Comfortable; room to raise `APP_MEM_LIMIT` to 768m and for concurrent workload. |

Also assume at least 4 vCPUs so that start-up does not stretch (unverified; measured on 8). The Kubernetes manifests carry the same memory figures as **proposals** (requests 448 MiB, limit 640 MiB, no CPU limit) and have not been deployed.

### Stop dependencies

```bash
docker compose down
```

Reset databases (destroys all data in the volume, then re-runs initialization): `docker compose down -v && docker compose up -d`

### Kubernetes (local)

```bash
kubectl config use-context docker-desktop
./scripts/build-k8s-images.sh
kubectl apply -k k8s/

kubectl get pods -n marketplace
kubectl get svc order-service -n marketplace
# GraphiQL: http://localhost:8080/graphiql
```

Tear down: `kubectl delete -k k8s/`

### Monitoring

```
http://localhost:8080/actuator/health
http://localhost:8080/actuator/info
```
