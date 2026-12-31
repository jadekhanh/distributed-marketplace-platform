# Distributed Marketplace Platform

[![CI](https://github.com/jadekhanh/distributed-marketplace-platform/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/jadekhanh/distributed-marketplace-platform/actions/workflows/ci.yml)

A backend marketplace in nine Spring Boot services: buyers browse, fill a cart and order; sellers manage listings and ship their part of each order. The focus is checkout that stays consistent when messages are repeated, delayed or lost along the way, and a release process that can be rehearsed, deployed and rolled back.

Developed by Phuong Khanh Tran (Jade Tran). A personal portfolio project: payments are simulated, and it is not a production system.

**Stack:** Java 21 · Spring Boot 3.5 · Spring GraphQL · Spring Security (JWT) · Kafka · MySQL 8.4 · Redis · Flyway · Docker Compose · GitHub Actions · AWS (EC2, ECR, S3, Parameter Store, IAM)

## Architecture

```mermaid
flowchart LR
    Client([GraphQL client])
    subgraph services [Spring Boot services]
        Auth[auth]
        Catalog[catalog]
        Cart[cart]
        Seller[seller]
        Review[review]
        Order[order]
        Inventory[inventory]
        Payment[payment]
        Notification[notification]
    end
    Kafka[(Kafka)]
    Client --> Auth & Catalog & Cart & Seller & Review & Order & Notification
    Order -- HTTP --> Cart & Inventory & Payment & Seller
    Cart -- HTTP --> Catalog & Inventory
    Catalog -- HTTP --> Seller & Inventory
    Seller -- HTTP --> Auth & Catalog & Order
    Review -- HTTP --> Catalog & Seller
    Order <--> Kafka
    Inventory <--> Kafka
    Payment <--> Kafka
    Catalog <--> Kafka
    Review --> Kafka
    Kafka --> Cart & Notification
```

Each service owns its own MySQL schema, with separate runtime and migration accounts. There are no cross-service joins or foreign keys. Catalog and cart cache in Redis; catalog stores product images in a private S3 bucket. Service-to-service HTTP calls carry a short-lived token signed by the calling service, in addition to the user's JWT.

## Checkout saga

Checkout is a choreographed saga: each step is one local transaction, and the next step is triggered by an event.

```mermaid
sequenceDiagram
    participant B as Buyer
    participant O as order
    participant K as Kafka
    participant I as inventory
    participant P as payment
    B->>O: placeOrder(idempotencyKey)
    O->>O: read cart, check stock, then commit order + outbox row
    O-->>K: order-placed
    K->>I: reserve every line or none
    I-->>K: inventory-reserved
    K->>P: simulated charge
    P-->>K: payment-processed
    K->>I: confirm stock
    K->>O: PENDING → PROCESSING → CONFIRMED
```

Cart clearing and buyer notifications also react to these events. A declined payment or missing stock cancels the order and releases the reservation.

| Problem | Approach |
|---|---|
| A database commit succeeds but the event is never sent | **Transactional outbox** in order, inventory and payment: the event is committed with the business change, then relayed. Delivery is at least once. |
| Kafka delivers an event twice | **Idempotent consumers** record the event key in the same transaction as their change. |
| A client retries or double-clicks checkout | **Request idempotency:** one order per buyer and idempotency key. |
| Cancellation overtakes reservation or payment | Per-order state rows with a cancellation tombstone; order status only moves forward. |
| Broker or service is down | Relay backoff and retries, dead-letter topic, and logged stuck orders. |
| The outcome of a remote call is unknown | Reported as unknown; nothing is deleted or refunded on a guess. |

Details and failure table: [checkout consistency](docs/checkout.md) · [per-seller fulfillment](docs/order-fulfillment.md)

## Run it locally

Needs Docker with about **8 GB** of memory, plus Java 21 and Maven to run the tests.

```bash
cp .env.example .env
# In .env set MYSQL_ROOT_PASSWORD, JWT_SECRET, the five INTERNAL_AUTH_KEY_* values
# (each: openssl rand -base64 48), AWS_REGION and AWS_S3_BUCKET.
scripts/mysql/generate-db-passwords.sh /tmp/db.env && cat /tmp/db.env >> .env && rm /tmp/db.env

docker compose up -d --build
```

Image upload is the only feature that needs real AWS access; a placeholder bucket name is enough for everything else. Once the services are healthy (`docker compose ps`), register a buyer:

```bash
curl -s http://localhost:8083/graphql -H 'Content-Type: application/json' \
  -d '{"query":"mutation { register(request: {email: \"a@example.test\", password: \"change-me-123\", firstName: \"A\", lastName: \"B\"}) { token roles } }"}'
```

Send the token as `Authorization: Bearer <token>` to any service's `/graphql`: order `8080`, auth `8083`, catalog `8084`, cart `8085`, seller `8086`, notification `8087`, review `8088`.

Tests:

```bash
mvn clean verify    # unit, security and contract tests, plus MySQL and Redis integration tests (needs Docker)
```

CI runs this, starts every packaged JAR against real MySQL, Redis and Kafka, checks Kafka persistence and scans for secrets. See [testing and CI](docs/testing.md).

## Deployment

Releases are `linux/arm64` images built once by GitHub Actions, published to ECR through OIDC (no stored AWS keys) and deployed **by digest** to a single EC2 host with Docker Compose. Secrets come from Parameter Store, only catalog-service receives S3 credentials, there are no inbound ports or SSH keys, and access is through a Session Manager tunnel to an HTTPS proxy.

**It was demonstrated on AWS once, on 2026-12-30, for about 17 minutes, and then torn down. Nothing is running now.**

| What | Where it was shown |
|---|---|
| Deploy, private HTTPS, checkout, real S3 upload and presigned read, credential rotation | Live on AWS |
| Order held while payment-service was stopped, then confirmed (one scripted outage) | Live on AWS |
| Upgrade, then a manually commanded rollback, with 37 tables and 18 consumer offsets unchanged | Live on AWS |
| Teardown, independently verified | Live on AWS |
| 28/28 checkout checks, nine failure scenarios, automatic restore after a forced upgrade failure | ARM64 rehearsal on a CI runner, S3 simulated |
| Automatic termination timers firing, load, availability | Not shown anywhere |

![EC2 CPU utilization during the live demonstration](docs/images/cloudwatch-cpu-utilization.png)

The demonstration ran the code at commit `5f17a58`. Later changes (authorization and address protection, per-seller fulfillment, validation, database constraints, error reporting and cleanup) are verified locally and in CI only. Full record: [AWS demonstration evidence](docs/aws-demo-evidence.md).

## Limitations

- One host and one broker: no redundancy, metrics, tracing or alerting, and no load testing.
- One HS256 user-token secret is shared by all services; tokens last 24 hours and cannot be revoked.
- Kafka and Redis are unauthenticated and traffic between containers is plaintext.
- No dead-letter replay, and nothing reconciles seller-role or stock writes whose outcome is unknown.
- GraphQL introspection is on; query complexity limits exist only in auth-service. Uploaded photos keep their metadata.
- Deactivating a seller stops new sales only; they keep the SELLER role and can still ship existing orders.
- `payment(paymentId)` can reveal the order id of another buyer's payment (not its contents).
- Product update and stock update are not atomic; duplicate category or store names give a generic error.
- The demonstration images had known vulnerability findings, accepted only for that private, synthetic-data run.

## Documentation

| Document | Contents |
|---|---|
| [Reference](docs/reference.md) | Configuration, authorization model, timeouts, Kafka, Compose |
| [Checkout consistency](docs/checkout.md) | Transactions, outbox, compensation, stuck orders |
| [Order fulfillment](docs/order-fulfillment.md) | Per-seller shipping and address visibility |
| [Testing and CI](docs/testing.md) | Test layers, workflows, releases |
| [AWS demonstration evidence](docs/aws-demo-evidence.md) | What ran, results and limits |
| AWS design records | [plan](docs/aws-deployment-plan.md) · [infrastructure](docs/aws-ec2-infrastructure.md) · [runtime access](docs/aws-runtime-access.md) · [HTTPS](docs/aws-https-proxy.md) · [automation](docs/aws-deployment-automation.md) |
