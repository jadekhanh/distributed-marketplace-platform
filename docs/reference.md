# Reference

Configuration, security model, runtime behaviour and tooling. Start with the [README](../README.md).

## Environment variables

Copy `.env.example` (names only) to `.env` (git-ignored) and fill it in.

| Variable              | Required | Notes                                                                                   |
| --------------------- | -------- | --------------------------------------------------------------------------------------- |
| `MYSQL_ROOT_PASSWORD` | Yes      | Non-empty. Used **only** by the MySQL container (initialization and health check). It is not passed to any application container. |
| `MYSQL_<SVC>_APP_PASSWORD`, `MYSQL_<SVC>_MIGRATION_PASSWORD` | Yes | 18 variables, one runtime and one migration password for each of `AUTH CART CATALOG INVENTORY NOTIFICATION ORDER PAYMENT REVIEW SELLER`. At least 20 characters from `A-Za-z0-9+/=_.:@%^*,~-`, all different. Generate them with `scripts/mysql/generate-db-passwords.sh <file>` (see below). |
| `JWT_SECRET`          | Yes      | Non-empty, at least 32 characters, shared by all nine services (e.g. `openssl rand -base64 48`). Compose and each service refuse to start without it. |
| `INTERNAL_AUTH_KEY_ORDER_SERVICE`, `INTERNAL_AUTH_KEY_CART_SERVICE`, `INTERNAL_AUTH_KEY_CATALOG_SERVICE`, `INTERNAL_AUTH_KEY_SELLER_SERVICE`, `INTERNAL_AUTH_KEY_REVIEW_SERVICE` | Yes | One independent random key per **calling** service, each at least 32 characters, different from `JWT_SECRET` and from each other (e.g. `openssl rand -base64 48`). Compose refuses to start without them; each service maps its own key to `INTERNAL_AUTH_SIGNING_KEY` and receivers read the keys of the callers they accept. |
| `GRAPHIQL_ENABLED`    | No       | `false` by default. Serves `/graphiql` for a service run outside Compose (`mvn spring-boot:run`); the Compose file does not pass it to containers. |
| `MYSQL_PORT`          | No       | Host (loopback) port for MySQL, default `3306`.                                         |
| `REDIS_PORT`          | No       | Host (loopback) port for Redis, default `6379`.                                         |
| `APP_MEM_LIMIT`, `MYSQL_MEM_LIMIT`, `REDIS_MEM_LIMIT`, `KAFKA_MEM_LIMIT`, `KAFKA_HEAP_OPTS_BROKER` | No | Container memory limits and Kafka broker heap; defaults `640m`, `768m`, `128m`, `640m`, `-Xms128m -Xmx384m`. |
| `KAFKA_HOST_PORT`     | No       | Host (loopback) port for Kafka's host listener, default `9092`. Also used in the advertised address `localhost:<port>`. |
| `AWS_REGION`          | Yes      | e.g. `us-east-2`.                                                                       |
| `AWS_S3_BUCKET`       | Image upload | Bucket name only. AWS credentials are not read from `.env`.                         |

There are no default values for `JWT_SECRET` or the database password in the
application configuration. When running a service outside Docker Compose, export
`JWT_SECRET`, `MYSQL_USER` and `MYSQL_PASSWORD` (that service's own runtime account, for example `mp_auth_app`) in your shell. To let Flyway use the separate migration account also set `MYSQL_MIGRATION_USER` and `MYSQL_MIGRATION_PASSWORD`; if they are unset Flyway uses the runtime account, which has no DDL privileges and will fail on a schema that needs migrating.

## Database accounts and privileges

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

## Moving an existing database to these accounts (non-destructive)

If you already have a development volume created by the older layout (everything connected as `root`), the init script will not run on it. Nothing below deletes data, resets the volume or rewrites Flyway history. Take a backup first (for example `mysqldump` of each schema, or a copy of the volume while MySQL is stopped).

1. **Assess.** As an administrator, list `SELECT user, host FROM mysql.user` and `SHOW GRANTS FOR ...` for any account the services use. Check that the nine schemas exist and, per schema, that `flyway_schema_history` exists. Do not print or store password hashes.
2. **Provision.** Add the 18 password variables to `.env`, then run the same script against the running server as `root`, from the container so that the passwords come from its environment: `docker compose exec mysql bash /docker-entrypoint-initdb.d/01-init-accounts.sh` (the container must have been recreated with the 18 variables, which does not touch the volume). The script only creates missing accounts and re-applies grants, so it can be repeated.
3. **Transition.** Verify as each new account (`mysql -u mp_<svc>_app`) that it can read its schema and cannot read another. Then start the services with the new `docker-compose.yml`; they now connect with their own accounts. Flyway runs as the migrate account and finds the existing history.
4. **Validate.** Check `flyway_schema_history.installed_by` for new migrations, the processlist for `mp_*_app` connections, and run a read and a write through each service.
5. **Roll back.** The old `root` login still exists. Restore the previous `docker-compose.yml` and `.env`, or point `MYSQL_USER`/`MYSQL_PASSWORD` back at root. Optionally `DROP USER` the `mp_*` accounts afterwards.
6. **Schemas without Flyway history.** If a schema has tables but no `flyway_schema_history` (for example created by Hibernate `update`), do **not** let Flyway baseline it automatically. Compare its tables with the migrations by hand, and only then decide on a deliberate `baseline` or repair as a separate, reviewed step.

## Registration and GraphQL contracts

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

## Authorization model and internal service authentication

**End users.** Callers authenticate with the JWT issued by auth-service (`Authorization: Bearer ...`, HS256, `JWT_SECRET`). Roles are `BUYER`, `SELLER`, `ADMIN`. Each service verifies the JWT itself. A missing, malformed, expired or wrongly signed token is treated as anonymous: REST answers `401`, GraphQL answers HTTP 200 with `errors: [{message: "Access Denied"}]` and `data: null`. A valid token without the required role gets `403` (REST) or the same GraphQL `Access Denied` error. `register` cannot create `ADMIN` accounts (an omitted role is `BUYER`; `SELLER` may still be chosen at registration, see limitations).

**Ownership rules (enforced in the service layer).** Orders and their payments are readable by their buyer or an admin; only the buyer cancels; a seller ships/delivers only orders containing that seller's products; saved shipping addresses, notifications and reviews are changed only by their owner; carts are always the caller's own; a seller updates, deletes or uploads images for only their own products (`updateProduct` now also applies `categoryId`, after the ownership check and before any side effect); admin-only operations are payment failure listing, review moderation, seller deactivation and category update/delete. A seller ships only their own part of an order and sees only the address they need; see [order fulfillment](order-fulfillment.md).

**Internal service authentication.** `/internal/**` endpoints are service-to-service APIs. A user's JWT alone is never enough:

1. The calling service signs a short-lived (60 s) JWT with its own key (`INTERNAL_AUTH_SIGNING_KEY`; issuer = caller, audience = target service, unique `jti`) and sends it as `X-Service-Authorization`. The end user's `Authorization` header is forwarded unchanged, so user-level checks (`/me` endpoints, ADMIN checks) still see the real user. Library: jjwt (already used for user tokens); no custom cryptography.
2. The receiving service's `InternalServiceAuthenticationFilter` (module `shared-internal-auth`) picks the caller's verification key from its own configuration (`internal-auth.callers.<service>`), verifies signature, expiry, audience and that issuer = key owner, and only then adds the authority `SERVICE_<caller>`. A plain service-name header is never trusted; an invalid service token is rejected with `401`.
3. Every `/internal/**` request must carry some verified service authority (URL-level default), and each endpoint then lists the exact callers allowed (`@PreAuthorize`, table above). Endpoints that act for a user also require an end-user role, so a service token alone cannot read a user's cart or seller profile.
4. Configuration fails closed: a service that calls others refuses to start without `INTERNAL_AUTH_SIGNING_KEY`; a declared caller with a blank or short (<32 bytes) key, a key equal to `JWT_SECRET`, or a missing service name also stops startup. A receiver with no configured callers rejects every internal call. There are no default keys.

Variable names (values are never committed; see `.env.example`): `INTERNAL_AUTH_KEY_ORDER_SERVICE`, `INTERNAL_AUTH_KEY_CART_SERVICE`, `INTERNAL_AUTH_KEY_CATALOG_SERVICE`, `INTERNAL_AUTH_KEY_SELLER_SERVICE`, `INTERNAL_AUTH_KEY_REVIEW_SERVICE`, `INTERNAL_AUTH_SIGNING_KEY` (set per service to its own key). Outside Compose, export the matching variables for each service you start. Existing deployments must add these before upgrading: services without them no longer start.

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
- Network isolation is still advisable: do not publish service ports other than the public entry points. The full multi-service checkout over Compose is run by `scripts/validation/e2e_checkout.py` and the AWS rehearsal, not by the Maven tests.

## Service-to-service HTTP timeouts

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

## Transaction boundaries around remote calls

| Operation | Remote calls | Database transaction or lock held during them |
|---|---|---|
| `placeOrder` | cart, stock check per line | none: reads first, then one short transaction claims the key and writes order and outbox |
| ship / deliver order | seller | none |
| add / update cart item | catalog, inventory | none |
| internal cart read for checkout | catalog per line | none |
| create seller profile | auth (write) | **held**, including the changed row |
| update / deactivate / delete seller profile | none | |
| create review | catalog, seller | **connection held** |
| create / update / delete product | seller, inventory (write) | **connection held** |
| product image upload | seller, S3 | **connection held** |

Duplicate `placeOrder` requests with one key wait for each other inside one process; the key's unique row still allows only one order across processes. The stock check is advisory, as before: inventory-service reserves atomically from the event. The held cases are bounded by the timeouts above. Where a write is involved (seller role, product quantity), an unknown result can leave the two services disagreeing; fixing that needs an outbox or reconciliation and is not done. `createProduct` keeps a product only if its stock record was created; after a timeout an unused inventory row may remain, which is harmless and is not deleted blindly.

## Kafka data

Kafka stores records, committed offsets and KRaft metadata in the `kafka_data` volume (`KAFKA_LOG_DIRS`), with a fixed `CLUSTER_ID` (override with `KAFKA_CLUSTER_ID` only before the volume is first used). `scripts/validation/kafka_persistence.py` recreates the broker in an isolated project and checks topic ids, offsets and records. **This is not replication, high availability or a backup:** losing the host volume loses the data, and unconsumed events already marked `PUBLISHED` in an outbox are not resent. `docker compose down -v` deletes the volume.

A broker container created before this change kept its data inside the container. The first `docker compose up` afterwards replaces it and starts from an empty volume, so let consumers catch up first.

## Product image upload rules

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

## Production Compose overlay

`docker-compose.prod.yml` is applied on top of the base file. It removes all published ports and build steps, requires every image as `repository@sha256:...` (`<SERVICE>_SERVICE_IMAGE`, `MYSQL_IMAGE`, `REDIS_IMAGE`, `KAFKA_IMAGE`), requires `AWS_REGION` and `AWS_S3_BUCKET`, bounds logs to 5 x 10 MB per container, turns Redis into a non-persistent LRU cache, limits Kafka retention to 64 MiB per partition and drops Kafka's host listener. All other variables are the ones in the `.env` table above.

```bash
python3 scripts/validation/check_prod_compose.py   # renders with synthetic values and checks; starts nothing
docker compose -f docker-compose.yml -f docker-compose.prod.yml --env-file <file> config --quiet
```

It ran on AWS during the [demonstration](aws-demo-evidence.md). Its only entry point is the HTTPS proxy of a further overlay, `docker-compose.proxy.yml` ([routes, limits, certificate](aws-https-proxy.md)). AWS credentials come from a further overlay, `docker-compose.aws.yml` (below). Compose itself does not verify that an image reference is a digest; the deployment step must. The overlay needs Docker Compose 2.24 or later for `!reset`.

## Failure diagnostics

When a validation script fails, it writes a bundle before removing its project: container state (exit code, OOM flag, health), stats, Docker events, host load and memory pressure, the last 400 log lines per container, consumer lag, outbox counts and recent orders. It goes to `$E2E_EVIDENCE_DIR`, or `<temp>/e2e-diagnostics`. Only selected `docker inspect` fields are read (never the environment), and text is redacted. Redaction is pattern based: review a bundle before sharing it.

## Networking (Docker Compose)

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

## Startup order, health checks and Kafka topics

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
| inventory, payment, notification, order, review | `mysql` healthy, `kafka-init` completed successfully |
| catalog, cart | `mysql` healthy, `redis` healthy, `kafka-init` completed successfully |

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

**Limitations:** no DLQ alerting or replay; only readiness gates startup, so a dependency that fails later is not detected by Compose; the single Kafka broker keeps its data on one local volume; a migration that needs `DROP`/`RENAME` needs a manual grant (see Database accounts); all accounts allow any host (`'%'`) and rely on the Compose network and loopback port binding; the nine services together do not fit a 3.8 GiB Docker VM (see Resource measurements).

## Build Docker images

One multi-stage `Dockerfile` builds every service; choose it with `SERVICE_MODULE`:

```bash
docker build --build-arg SERVICE_MODULE=auth-service -t marketplace/auth-service:local .
```

Requires BuildKit (default in current Docker). The first build downloads Maven dependencies into a BuildKit cache mount (`id=marketplace-m2`); later builds, including after source changes, reuse it. The build uses `maven:3.9-eclipse-temurin-21` and the runtime image is `eclipse-temurin:21-jre` (override with `--build-arg MAVEN_IMAGE=... JRE_IMAGE=...`). Tests are not run in the image build (`mvn clean verify` does that).

- `.dockerignore` keeps the build context to about 56 kB: it excludes `.git`, `.env*`, key/certificate/credential/secret files, `target/`, `src/test/`, logs and IDE files. Do not add a real secret file to the repository root and assume it is safe: the ignore list is a safety net, not a secret store.
- The image contains only the executable JAR, runs as non-root `10001:10001` and has no secrets. Everything (database, `JWT_SECRET`, `INTERNAL_AUTH_*`, service URLs, `SERVER_PORT`) is supplied at run time. JVM options default to `-XX:MaxRAMPercentage=50 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError` (see [Resource measurements](#resource-measurements-and-capacity-planning)) and can be replaced with `-e JDK_JAVA_OPTIONS=...`.
- The root filesystem can be read-only if `/tmp` is a writable tmpfs (`--read-only --tmpfs /tmp`); this was verified for auth-service.
- Built and tested natively on arm64 only; an amd64 build has not been performed. There is no image `HEALTHCHECK` (use `/actuator/health` from the orchestrator). Local builds are not pushed anywhere; publishing is done only by the release workflow.

## Resource measurements and capacity planning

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

Also assume at least 4 vCPUs so that start-up does not stretch (unverified; measured on 8).
