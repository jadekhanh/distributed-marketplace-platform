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
- Platform admin seeded via Flyway (`admin@marketplace.local` / `Admin123!`)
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

| Service      | Controller                     | Endpoints (examples)                                                 |
| ------------ | ------------------------------ | -------------------------------------------------------------------- |
| auth         | InternalUserController         | add/remove SELLER role; get user by id; admin remove SELLER for user |
| catalog      | InternalProductController      | get product, list by seller                                          |
| catalog      | ImageUploadController          | POST product image (public REST)                                     |
| cart         | InternalCartController         | get/clear buyer cart                                                 |
| seller       | InternalSellerController       | get seller profile                                                   |
| order        | InternalOrderController        | orders by seller                                                     |
| inventory    | InternalInventoryController    | validate, create, update stock                                       |
| payment      | InternalPaymentController      | get payment by id or order; list failed (admin)                      |
| notification | InternalNotificationController | create notification                                                  |
| order        | HealthController               | GET `/health`                                                        |

GraphQL uses `@Controller` resolvers too (e.g. `OrderGraphQLController` fills nested `buyer` and `product` fields when the client asks for them).

### HTTP clients (`*ServiceClient`)

WebClient wrappers that call another service's `/internal/*` API and forward the buyer's JWT (`AuthHeaderProvider`).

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

```
APP_NAME=jade-and-plushies-gang-marketplace
SERVER_PORT=8080

MYSQL_ROOT_PASSWORD=root
MYSQL_DATABASE=marketplace_order
MYSQL_USER=root
MYSQL_PASSWORD=root
MYSQL_HOST=localhost
MYSQL_PORT=3306

REDIS_HOST=localhost
REDIS_PORT=6380

KAFKA_BOOTSTRAP_SERVERS=localhost:9092

JWT_SECRET=your_local_secret
JWT_EXPIRATION_MS=86400000

AWS_ACCESS_KEY_ID=your_key
AWS_SECRET_ACCESS_KEY=your_secret
AWS_REGION=us-east-2
AWS_S3_BUCKET=your_bucket_name
```

### Configure AWS (for image upload)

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

### Default admin account

Flyway seed (`auth-service` `V2__seed_admin_user.sql`) creates:

| Email                     | Password    | Roles        |
| ------------------------- | ----------- | ------------ |
| `admin@marketplace.local` | `Admin123!` | ADMIN, BUYER |

Use this account to call admin GraphQL operations (`failedPayments`, `deactivateSeller`, `moderateDeleteReview`, admin `findAllOrders`). Change the password after first login in production.

### Run tests

```bash
mvn test
```

`MarketplaceFlowIntegrationTest` starts inventory-service and payment-service in-process (H2 + Embedded Kafka) automatically.

Optional tests (disabled by default — remove `@Disabled` to run):

- `S3IntegrationTest`, `ImageUploadIntegrationTest` — need real AWS credentials
- `KafkaIntegrationTest` — needs Kafka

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
