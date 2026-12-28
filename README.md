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
- `s3/` — S3Service, ImageUploadController (REST multipart upload)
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

    C->>O: GraphQL placeOrder
    O->>Cart: GET /internal/carts/me
    O->>O: Save order (PENDING)
    O->>K: ORDER_PLACED
    K->>I: reserve stock
    I->>K: INVENTORY_RESERVED
    K->>O: order → PROCESSING
    K->>P: process payment
    P->>K: PAYMENT_PROCESSED
    K->>I: confirm stock
    K->>O: order → CONFIRMED
    K->>N: notify buyer
    O->>Cart: DELETE /internal/carts/me
```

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

    C->>C: updateProduct → remove local cache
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

Init script: `scripts/mysql-init-databases.sql`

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
| `MYSQL_ROOT_PASSWORD` | Yes      | Non-empty. Docker Compose refuses to start if it is missing or empty.                   |
| `JWT_SECRET`          | Yes      | Non-empty, at least 32 characters, shared by all nine services (e.g. `openssl rand -base64 48`). Compose and each service refuse to start without it. |
| `INTERNAL_AUTH_KEY_ORDER_SERVICE`, `INTERNAL_AUTH_KEY_CART_SERVICE`, `INTERNAL_AUTH_KEY_CATALOG_SERVICE`, `INTERNAL_AUTH_KEY_SELLER_SERVICE`, `INTERNAL_AUTH_KEY_REVIEW_SERVICE` | Yes | One independent random key per **calling** service, each at least 32 characters, different from `JWT_SECRET` and from each other (e.g. `openssl rand -base64 48`). Compose refuses to start without them; each service maps its own key to `INTERNAL_AUTH_SIGNING_KEY` and receivers read the keys of the callers they accept. |
| `GRAPHIQL_ENABLED`    | No       | `false` by default. Set `true` only on a development machine to serve `/graphiql`.       |
| `MYSQL_PORT`          | Yes      | Host port for MySQL (e.g. `3306`).                                                      |
| `REDIS_PORT`          | Yes      | Host port for Redis (e.g. `6379`).                                                      |
| `AWS_REGION`          | Yes      | e.g. `us-east-2`.                                                                       |
| `AWS_S3_BUCKET`       | Image upload | Bucket name only. AWS credentials are not read from `.env`.                         |

There are no default values for `JWT_SECRET` or the database password in the
application configuration. When running a service outside Docker Compose, export
`JWT_SECRET` and `MYSQL_PASSWORD` (the MySQL password; Compose maps it from
`MYSQL_ROOT_PASSWORD`) in your shell.

### Configure AWS (for image upload)

catalog-service uses the AWS SDK default credential provider chain (for example an `aws configure` profile locally, or an IAM role when deployed). Do not put AWS access keys in `.env` or in tracked files.

```
aws configure
```

### Start infrastructure

```bash
docker compose up -d
```

This starts MySQL (nine databases via init script), Redis, and Kafka.

### Run all services

```bash
docker compose up -d --build
```

Or run each service locally:

```bash
docker compose up -d mysql redis kafka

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

### Run tests

Requires **Java 21** (`java -version`; on macOS, `JAVA_HOME=$(/usr/libexec/java_home -v 21)`). Run Maven sequentially (the default; avoid `-T` with more than one thread on small machines).

| Command | What runs | Docker needed |
|---|---|---|
| `mvn clean test` | All `*Test` classes (Surefire): 310 tests — authorization regression tests (internal-endpoint filter chain, GraphQL over HTTP, ownership, service-token unit tests, real HTTP between order-service and in-process inventory/payment), H2/MySQL isolation guard unit tests, GraphQL / Embedded Kafka / marketplace-flow integration tests (H2 + Embedded Kafka, in-process), per-service GraphQL contract tests (seller, review, cart, catalog), registration role tests, catalog repository fetch test, configuration tests | No |
| `mvn clean verify` | Everything above (318 tests in total) **plus** the `*IT` classes (Failsafe): 8 tests in auth-service that apply the real Flyway migrations to a temporary MySQL 8.4 container and validate the JPA mappings with Hibernate `validate`; then packages the executable JARs | **Yes** |

`mvn verify` fails (it does not skip) if Docker is unavailable or if no `*IT` class is found in auth-service. The first run pulls `mysql:8.4` and the Testcontainers reaper image.

Naming convention: `*Test` = Surefire, no Docker, runs in `mvn test`; `*IT` = Failsafe, may need Docker, runs only in `mvn verify`. Only auth-service has Failsafe configured so far; add the plugin (see `auth-service/pom.xml`) to a module before adding `*IT` classes there.

Isolation guarantees (verified by the tests themselves):

- H2 tests refuse non-in-memory datasources, real service URLs, non-synthetic JWT secrets and non-embedded Kafka.
- MySQL tests only connect to a container started by the test JVM (loopback, its mapped port, a throw-away `authit_*` database, synthetic random credentials), checked before Flyway or Hibernate run. The container is never reused, has no host mounts and is stopped at JVM exit (the Testcontainers reaper is the backstop).
- Tests do not read `.env` or use `MYSQL_*` / `SPRING_DATASOURCE_*` environment values.

Current limitations:

- Real-MySQL migration tests exist for auth-service only; the other services' migrations are not yet tested against MySQL.
- No test starts a built executable JAR, and nothing exercises real Kafka, Redis or S3.
- Testcontainers is pinned to 1.21.4 in auth-service because the Spring Boot-managed 1.21.0 failed to connect to Docker Engine 29 on the development machine.
- GitHub Actions still runs only `mvn clean test`.

### Stop dependencies

```bash
docker compose down
```

Reset databases: `docker compose down -v && docker compose up -d`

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
