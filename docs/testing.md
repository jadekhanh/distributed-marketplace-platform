# Testing, CI and releases

## Run tests

Requires **Java 21** (`java -version`; on macOS, `JAVA_HOME=$(/usr/libexec/java_home -v 21)`). Run Maven sequentially (the default; avoid `-T` with more than one thread on small machines).

| Command | What runs | Docker needed |
|---|---|---|
| `mvn clean test` | All `*Test` classes (Surefire): authorization, ownership, GraphQL contract, Embedded Kafka and marketplace-flow tests (H2, in-process), dead-letter recovery, configuration and isolation-guard tests | No |
| `mvn clean verify` | The above **plus** the `*IT` classes (Failsafe): auth-service migration tests, cart-service Redis tests and cart/checkout race tests on MySQL 8.4, and order-service's checkout tests on MySQL 8.4 (order, inventory and payment with their real migrations and embedded Kafka: saga compensation, concurrency invariants, outbox relay, request idempotency, stuck-order replay, upgrade of populated databases); then packages the JARs | **Yes** |

`mvn verify` fails (it does not skip) if Docker is unavailable. Naming convention: `*Test` = Surefire, no Docker; `*IT` = Failsafe, may need Docker. Failsafe is configured in the auth, cart, catalog, order and review services.

Isolation guarantees (verified by the tests themselves):

- H2 tests refuse non-in-memory datasources, real service URLs, non-synthetic JWT secrets and non-embedded Kafka.
- MySQL tests only connect to a container started by the test JVM (loopback, its mapped port, a throw-away `authit_*` database, synthetic random credentials), checked before Flyway or Hibernate run. The container is never reused, has no host mounts and is stopped at JVM exit (the Testcontainers reaper is the backstop).
- Tests do not read `.env` or use `MYSQL_*` / `SPRING_DATASOURCE_*` environment values.

Current limitations:

- Real-MySQL tests cover the auth, catalog, cart, order, inventory, payment and review migrations; the other services' migrations are exercised only by the Compose runs.
- Maven tests use embedded Kafka (3.9.2, the client version Spring Boot manages; the production broker image is 3.9.1). A real broker is used by the packaged-JAR smoke classes and the scripts under `scripts/validation/`. S3 is mocked and URL signing uses made-up credentials; nothing contacts S3.
- Testcontainers is pinned to 1.21.4 in auth-service because the Spring Boot-managed 1.21.0 failed to connect to Docker Engine 29 on the development machine.

## Continuous integration

[`ci.yml`](../.github/workflows/ci.yml) runs on pull requests to `main`, pushes to `main` and `deployment/aws-marketplace`, and on manual dispatch. It publishes and deploys nothing; publishing is a separate workflow, below.

| Job | Runner | What it does | Docker |
|---|---|---|---|
| Static checks | `ubuntu-24.04` | actionlint, shellcheck, Python and YAML syntax, tests of the check scripts, migration version collisions, one Kafka version everywhere, the three Compose models | config rendering only |
| Secret scan | `ubuntu-24.04` | gitleaks over the whole history | no |
| Build, test and packaged JARs | `ubuntu-24.04-arm` | `mvn clean verify`, report summary, JAR contents, every JAR started against real MySQL, Redis and Kafka 3.9.1 | yes |
| Kafka persistence | `ubuntu-24.04-arm` | recreates the production broker and checks data and offsets | yes |
| **CI passed** | `ubuntu-24.04` | succeeds only if all four succeeded and published their evidence (`require_jobs.py`); this is the check to require | no |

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

**Security.** The CI workflow token is `contents: read`, no job has `id-token: write` or any secret, checkouts do not keep credentials, pull requests use `pull_request` (never `pull_request_target`), and no event data is interpolated into shell commands. Actions are pinned to commit SHAs; the actionlint and gitleaks downloads are checksum-verified. The scan uses gitleaks' default rules with no exceptions. Those rules do **not** flag the low-entropy default credentials that older commits contain (for example a Kubernetes secret file that was once tracked); treat every value from history as public and never reuse one.

## End-to-end checkout smoke test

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

Results and what remains unverified: [checkout correctness evidence](checkout-correctness-evidence.md).

## Release images

[`release.yml`](../.github/workflows/release.yml) publishes nine `linux/arm64` images to private Amazon ECR when a protected tag `aws-release/<number>` is pushed. It builds only after CI passed for that exact commit, starts all nine under the production overlay, publishes the archived bytes through GitHub OIDC after reviewer approval, and records the digests in a release manifest. Details: [deployment plan](aws-deployment-plan.md), "Image publishing".

The ECR repositories and publishing role used for the demonstration were deleted afterwards, so the recorded manifests point to images that no longer exist and publishing again needs that setup recreated.

Both base images are pinned by digest in `Dockerfile` and `release.yml` (a test requires them to match). Spring Boot 3.5.16 manages most dependency versions; the root `pom.xml` overrides Tomcat, Netty, Jackson, snappy-java and lz4-java with newer releases for security fixes.
