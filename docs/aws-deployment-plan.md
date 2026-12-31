# AWS deployment plan

> **Historical design record.** Written before the 2026-12-30 demonstration; statements below that something has not run describe that earlier time. What actually ran is in [aws-demo-evidence.md](aws-demo-evidence.md). All AWS resources it created were removed afterwards.

> The status table below is as of 2026-12-29. This was a temporary educational portfolio deployment, not a continuously hosted production application.

| Item | State |
|---|---|
| Application, production Compose overlay, CI | implemented; CI **GitHub-verified** (484 tests on `8f4ea69`) |
| GitHub OIDC provider, publishing role and boundary, nine ECR repositories | **provisioned and verified in AWS** |
| Release 1: `aws-release/1`, commit `8f4ea69` | **published and verified** (section 10.1); has known OS vulnerabilities (section 12.1) |
| Release 2: `aws-release/2`, commit `00b3c27` | **published and verified** (section 10.1); ECR OS findings 0 critical, 0 high, 9 medium, 1 low |
| EC2 host, network, provisioning and teardown ([infrastructure](aws-ec2-infrastructure.md)) | **implemented, tested offline**; Ohio inventory read; nothing created |
| Runtime infrastructure: IAM policy files, credential renewal, Parameter Store scripts, AWS Compose overlay | **prepared locally** ([runtime access](aws-runtime-access.md)); nothing created in AWS |
| Outstanding security findings | 19 Java library matches (9 critical), **not accepted** by the owner (section 12.1) |
| Full-stack rehearsal, EC2, S3 access from AWS, HTTPS, deployment, teardown | **proposed**; nothing exists |

Labels used below: **Measured** (observed on the development machine), **Estimate** (calculated or judged),
**Published** (from vendor price lists or documentation), **Unverified** (general knowledge not confirmed for this plan).

## 1. Constraints and recommendation

- **Live window: at most 2 hours** of EC2 runtime, then complete teardown. All preparation happens before launch.
- **Spending target: USD 5** for the whole project. Existing account-wide budget alerts are reused; no new budget.
- No domain purchase, no load balancer, NAT gateway or managed data services, no automatic ECR lifecycle policy.

Run the whole system on **one temporary ARM64 EC2 instance (`t4g.xlarge`, 4 vCPU, 16 GiB, Unlimited CPU credits) with Docker Compose** in `us-east-2`:
nine services, MySQL 8.4, Kafka 3.9.1, Redis 7 and an HTTPS reverse proxy. Images come from private ECR pinned by digest,
GitHub Actions authenticates with OIDC, and administration is through SSM.

It does not give high availability, horizontal scaling or backups.

## 2. Current system inventory

### 2.1 Services

| Service | Port | Public GraphQL | Calls over HTTP | MySQL | Kafka | Redis | Other |
|---|---|---|---|---|---|---|---|
| order | 8080 | yes | cart, inventory, seller, auth, payment, notification | yes | produce + consume | no | outbox, stuck-order monitor |
| inventory | 8081 | **no** | none | yes | produce + consume | yes | outbox |
| payment | 8082 | **no** | none | yes | produce + consume | no | simulated payment, outbox |
| auth | 8083 | yes | none | yes | no | no | issues JWTs |
| catalog | 8084 | yes | seller, inventory | yes | produce + consume | yes | S3 upload (`POST /products/{id}/images`) |
| cart | 8085 | yes | catalog, inventory | yes | consume | yes | |
| seller | 8086 | yes | catalog, order, auth | yes | no | no | |
| notification | 8087 | yes | none | yes | consume | no | |
| review | 8088 | yes | catalog, seller | yes | produce | no | |

Health endpoints: `/actuator/health/liveness` and `/actuator/health/readiness` (readiness includes the database). Actuator exposes only `health` and `info`.

### 2.2 Public and internal APIs

- **Public:** `/graphql` on seven services, plus the catalog image upload (SELLER role and product ownership).
- **Internal REST:** `/internal/users`, `/internal/carts/me`, `/internal/products`, `/internal/inventory`, `/internal/notifications`,
  `/internal/orders/by-seller`, `/internal/payments`, `/internal/sellers`. All need a verified service token and authority.
- **User authentication:** HS256 JWT, 24 h expiry, one `JWT_SECRET` shared by all nine services. Self-registration allows BUYER or SELLER.
  No default admin; provisioning is manual.
- **Service authentication:** one HMAC key per calling service (order, cart, catalog, seller, review). Receivers hold the keys of callers they accept,
  so a compromised receiver could impersonate those callers.
- **Edge protections:** no rate limiting. GraphiQL is off by default, introspection is on by default. CORS is configured only in order-service (localhost).

### 2.3 Data stores

- **MySQL:** schemas `marketplace_<service>` with a runtime and a migration account each (18 accounts).
  Runtime: `SELECT, INSERT, UPDATE, DELETE`. Migration: adds `CREATE, ALTER, INDEX, REFERENCES` (no `DROP`).
  Accounts are created by `scripts/mysql/init-accounts.sh`, which runs only on an empty data directory.
  Flyway is forward-only. Latest versions: order V4; inventory, payment, cart, auth V3; catalog, notification, seller V2; review V1.
- **Kafka:** single KRaft node, plaintext, 13 topics with 3 partitions and replication factor 1 (`scripts/kafka/topics.txt`), auto-creation off.
  Topics: order-placed, inventory-reserved, inventory-reservation-failed, payment-processed, payment-failed, order-confirmed, order-shipped,
  order-delivered, order-cancelled, product-updated, review-added, notification-created, marketplace-dlq.
  Consumer groups belong to cart, catalog, inventory, notification (9 groups), order and payment.
- **Redis:** cache only, no persistence needed, `maxmemory` 96 MB, `noeviction`.
- **Persistence:** MySQL and Kafka use named volumes. Recreating the Kafka container was tested locally (topics, records,
  committed offsets and cluster id survive). One broker on one disk: no replication or backup.

### 2.4 S3

**Decided:** reuse the existing bucket in `us-east-2`, writing only under `deployment/products/`. The bucket and its existing objects are preserved.

**Implemented (not yet run against AWS).** Release 1 writes `products/...` and returns unsigned URLs, so its images are unreadable from a private bucket. The current code:

- uploads under `deployment/products/<product id>/<uuid>.{jpg|png}` and records the key in `product_images.object_key` (migration V3);
- signs a `GET` URL (10 minutes, 1 to 60 configurable) on every read, only for a key of that product, after the Redis cache;
- needs `s3:PutObject` and `s3:GetObject` on `deployment/products/*`, and no delete or list right.

Upload rules, external URLs, expiry and orphaned objects are described in the README under "Product image upload rules".

**Prepared (Task 19B):** IAM policies, credential delivery, secrets and the validation plan are in
[aws-runtime-access.md](aws-runtime-access.md). Nothing has been created in AWS, and no upload or read has run against S3.

### 2.5 Configuration and secrets per service

| Variables | Services |
|---|---|
| `MYSQL_*` including runtime and migration passwords (**secret**), `JWT_SECRET` (**secret**) | all nine |
| `KAFKA_BOOTSTRAP_SERVERS` | order, inventory, payment, catalog, cart, notification, review |
| `REDIS_HOST`, `REDIS_PORT` | inventory, catalog, cart |
| `INTERNAL_AUTH_SIGNING_KEY` (**secret**, the caller's own key) | order, catalog, cart, seller, review |
| `INTERNAL_AUTH_KEY_SELLER_SERVICE` (**secret**, verify) | order, auth, catalog |
| `INTERNAL_AUTH_KEY_ORDER_SERVICE` (**secret**, verify) | inventory, payment, auth, cart, seller, notification |
| `INTERNAL_AUTH_KEY_CART_SERVICE` (**secret**, verify) | inventory, catalog |
| `INTERNAL_AUTH_KEY_CATALOG_SERVICE` (**secret**, verify) | inventory, seller |
| `INTERNAL_AUTH_KEY_REVIEW_SERVICE` (**secret**, verify) | catalog, seller |
| `AWS_REGION`, `AWS_S3_BUCKET` | catalog |
| `*_SERVICE_URL` | order, catalog, cart, seller, review |

The MySQL container also needs the root password and all 18 account passwords. About 25 secrets in total.

### 2.6 Build and automation

- **Dockerfile:** multi-stage Maven/Temurin 21, one `SERVICE_MODULE` argument, non-root UID 10001, `MaxRAMPercentage=50`, SerialGC, exit on OOM.
- **Images (Measured, ARM64):** 634–689 MB each uncompressed; order is about 203 MB compressed, of which the JRE base is 113.5 MB.
  x86-64 images have never been built or tested.
- **Compose:** loopback-only ports, memory limits (apps 640 MB, MySQL 768 MB, Kafka 640 MB, Redis 128 MB), no CPU limits, no log rotation,
  `build:` sections, image tags not pinned by digest, secrets as environment variables.
- **Kubernetes manifests:** present, never deployed; no Kafka volume, `latest` tags with `imagePullPolicy: Never`.
- **GitHub Actions (Task 16; [first green run](https://github.com/jadekhanh/distributed-marketplace-platform/actions/runs/52404629958) on `85e5544`):** full `mvn clean verify` and packaged-JAR smoke on ARM64 with Kafka 3.9.1,
  static, secret and Kafka persistence jobs, one aggregate check. Image publishing is a separate workflow (section 10.1); nothing deploys.

## 3. Architecture options

One EC2 host with Compose was chosen over EC2 with managed data services, ECS and EKS. The alternatives add cost and set-up time
that a two-hour demonstration cannot use: managed databases and brokers, a load balancer or a control plane.
ECS is the natural next step if per-service IAM roles ever matter. The existing Kubernetes manifests are not a reason to choose EKS.

## 4. Proposed design

```mermaid
flowchart TB
  dev[GitHub Actions] -- OIDC --> iam[IAM deploy role]
  iam --> ecr[(Private ECR)]
  iam --> ssmc[SSM Run Command]
  user([Client]) -- HTTPS 443 --> proxy
  subgraph ec2["EC2 t4g.xlarge - public subnet - no SSH"]
    proxy[Reverse proxy]
    subgraph net[Compose network]
      pub["auth, catalog, cart, order, seller, review, notification"]
      priv["inventory, payment"]
      mysql[(MySQL)]
      kafka[(Kafka)]
      redis[(Redis)]
    end
    agent[SSM agent and credential refresher]
    proxy --> pub
    pub --> priv
    pub --> mysql & kafka & redis
    priv --> mysql & kafka
    priv --> redis
  end
  ssmc --> agent
  ecr -- pull by digest --> ec2
  agent --> ps[(Parameter Store)]
  pub -- catalog only, PutObject --> s3[(S3 deployment/products/)]
  sched[EventBridge Scheduler] -- terminate at deadline --> ec2
```

### 4.1 Exposing GraphQL without exposing internal APIs

The proxy allows an explicit list and returns 404 for everything else:

| Public path | Upstream |
|---|---|
| `/auth/graphql` | `auth-service:8083/graphql` |
| `/catalog/graphql` | `catalog-service:8084/graphql` |
| `/catalog/products/{id}/images` (POST) | `catalog-service:8084/products/{id}/images` |
| `/cart/graphql` | `cart-service:8085/graphql` |
| `/order/graphql` | `order-service:8080/graphql` |
| `/seller/graphql` | `seller-service:8086/graphql` |
| `/review/graphql` | `review-service:8088/graphql` |
| `/notification/graphql` | `notification-service:8087/graphql` |

`inventory` and `payment` have no route; they are demonstrated through the order saga. `/internal/**`, `/actuator/**` and `/graphiql` are never routed.
Implemented in Task 21 with nginx: exact-match POST-only routes, per-address rate limits, body limits, TLS and safe
logging, described in [aws-https-proxy.md](aws-https-proxy.md). TLS uses a Let's Encrypt
[certificate for the instance's IP address](https://letsencrypt.org/2026/01/15/6day-and-ip-general-availability.html)
(160 hours), since no domain is bought; a private CA with explicit client trust is the fallback. Issuance has **not** been
tried: rehearse against staging on the instance first.

### 4.2 Credential isolation on a shared host

Containers on one host could otherwise read the instance role from the metadata service. The decided design is in
[aws-runtime-access.md](aws-runtime-access.md): IMDSv2 with [hop limit 1](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-IMDS-new-instances.html)
and a `DOCKER-USER` rule block containers; the host assumes a separate image role and renews a credentials file that only
catalog-service mounts. It isolates containers, not a compromised host.

### 4.3 Secrets

Use **Parameter Store SecureString, standard tier**, encrypted with the AWS managed key: standard parameters have
[no additional charge](https://aws.amazon.com/systems-manager/pricing/). Secrets Manager would add about $10/month for 25 secrets and is worth it only if rotation is wanted.
The deploy script renders a root-only env file on `tmpfs`, and each service receives only its own variables.
Secrets remain visible to anyone with Docker access on the host. Values are never passed through CI logs or SSM command parameters.

### 4.4 Runtime rules

- `docker-compose.prod.yml` (prepared, never started): images by digest, no builds, no published ports. `docker-compose.proxy.yml` (Task 21) adds the proxy, the only published ports.
- Named volumes for MySQL and Kafka on the EBS volume.
- Current memory limits, log rotation (`max-size=10m`, `max-file=5`), Kafka retention limits and a non-persistent Redis cache.
- Staggered start in dependency order: MySQL, Kafka, Redis, topic init; then auth, inventory, payment, notification; then seller, catalog;
  then cart, review, order; then proxy. Each group waits for readiness.
- Compose dependency order is not reapplied after a host reboot. Use a systemd unit for boot ordering and verify reboot behaviour.
- A deployment succeeds only if every service is ready and a smoke checkout reaches CONFIRMED.

### 4.5 Teardown safeguards

All times are minutes after the **original** EC2 launch time.

| Minute | Action |
|---|---|
| 45 | abort and tear down if the full stack is not healthy |
| 95 | manual teardown begins, after evidence has been saved |
| 110 | host timer terminates the instance (instance-initiated shutdown behaviour: *terminate*) |
| 115 | independent EventBridge Scheduler one-time schedule terminates it |
| 120 | termination verified |

Both automatic deadlines are absolute times derived once from the launch time, so a reboot cannot postpone them:
the host writes its deadline to disk at first boot, and the schedule is an `at(launch + 115 min)` expression.
If the schedule cannot be created, terminate at once. Do not stop and start the instance.
The scheduler needs its own role, to be created by the owner before launch.

Implemented in Task 20: [aws-ec2-infrastructure.md](aws-ec2-infrastructure.md), which also covers the failure cases.

## 5. Network exposure matrix

| Endpoint | Internet | Compose network | Host | Notes |
|---|---|---|---|---|
| Proxy 443 | the owner's `/32` | — | yes | only application entry point |
| Proxy 80 | only while a certificate is issued | — | yes | ACME challenge files only, no redirect |
| SSH 22 | **no** | — | SSM Session Manager instead | no key pair |
| Services 8080–8088 | **no** | yes | no published ports | proxy and peers only |
| MySQL 3306, Kafka, Redis 6379 | **no** | yes | no published ports | |
| Instance metadata | — | **blocked** | yes | hop limit 1 |
| Outbound 443 | from host and containers | | | ECR, SSM, S3, ACME |

One public subnet with one public IPv4 address. No NAT gateway and no load balancer. Kafka and Redis stay plaintext on the single-host bridge network.

## 6. Capacity

### 6.1 Memory

| Component | Idle MiB | Peak MiB | Limit MiB | Basis |
|---|---|---|---|---|
| Nine JVMs | ~3,250 | ~3,710 | 5,760 | **Measured**, one service at a time, peaks summed |
| MySQL | ~480 | ~500 | 768 | Measured |
| Kafka | ~345 | ~435 | 640 | Measured |
| Redis | ~12 | ~12 | 128 | Measured |
| Reverse proxy | 20–50 | 100 | 128 | Estimate |
| OS, Docker, SSM agent | 500–800 | 800 | — | Estimate |
| Health checks, deploys, topic init | — | 300 | 256 | Estimate (topic init measured ≤87) |
| **Total** | **~4.7–4.9 GiB** | **~5.7 GiB** | **~7.5 GiB** | |

Staged local runs with seven JVMs and the infrastructure peaked at about 2.4–2.5 GiB of container memory (Measured).
**Release 1 start-up was measured on a GitHub runner (section 10.1); the nine services have never been verified working together.**

| Size | Verdict |
|---|---|
| 8 GiB | Tight. Container limits (~7.4 GiB) plus the OS exceed it. Possible for a demo, with no margin. |
| **16 GiB** | Recommended. Roughly 2.5 × the estimated peak. |
| 32 GiB | Not justified. |

### 6.2 CPU, startup and burst credits

Measured on an Apple M1: startup 5.8–11.9 s per service using about three cores for ten seconds; idle use a few percent of a core per JVM.
Graviton startup times are unknown and likely slower per core.

[`t4g.xlarge` has a 40% per-vCPU baseline](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-credits-baseline-concepts.html)
(1.6 vCPU sustained), earns 96 credits per hour and starts in
[unlimited mode with no launch credits](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-performance-instances-unlimited-mode-concepts.html).
Startup is therefore not throttled, but use above baseline is billed at $0.04 per vCPU-hour when not covered by credits.
If all four vCPUs stayed at 100% for the whole 2-hour window, the surcharge would be about $0.19.

### 6.3 ARM64

ARM64 matches every image tested so far and costs less than x86-64, which has never been built or tested.

### 6.4 Storage

**50 GB gp3** root volume with default performance (Estimate): OS and Docker ~8 GB; current and rollback images ~10 GB;
MySQL and Kafka a few GB; bounded logs under 1 GB; the rest is headroom.

## 7. Cost

One 2-hour window, published on-demand prices (same in `us-east-1` and `us-east-2` for these items), no free tier or credits.

| Item | USD |
|---|---|
| EC2 `t4g.xlarge`, 2 h at $0.1344/h | 0.27 |
| CPU surplus credits, worst case | 0.19 |
| 50 GB gp3 at $0.08/GB-month, 2 h | 0.01 |
| Public IPv4 at $0.005/h | 0.01 |
| Data out, under 1 GB | up to 0.09 |
| ECR at $0.10/GB-month, about 4 GB (**Estimate**) for a few days | about 0.05 |
| S3 demo objects and requests | under 0.01 |
| **Total** | **about 0.65** |

Not included: tax. **ECR keeps billing (about $0.40 a month at 4 GB) until the images are deleted**, since there is no lifecycle policy.

## 8. Resource inventory

| Resource | State | At teardown |
|---|---|---|
| Nine ECR repositories and their images | exist, two releases each | delete at final cleanup only |
| GitHub OIDC provider, `marketplace-gha-publish`, `marketplace-publish-boundary` | exist | delete |
| Identity Center permission set `MarketplaceFoundation` | exists, unassigned | delete |
| Instance, image and scheduler roles; owner permission sets | not created | delete |
| EC2 instance and EBS volume, security group, schedule | not created | delete |
| Parameters under `/marketplace/*` | not created | delete |
| Objects under `deployment/products/` | not created | delete |
| S3 bucket and its earlier objects, default VPC, account budgets | pre-existing | **keep** |

## 9. Deployment blockers and risks

Classes: **1** must fix before deployment, **2** must validate on AWS, **3** acceptable documented limitation for a temporary demo,
**4** future production improvement. Items marked done were addressed in Task 15 and verified only on the development machine.

| # | Item | Class | Note |
|---|---|---|---|
| 1 | Kafka persistence | done locally | Named volume; recreation tested. Still verify across an EC2 reboot (**2**) |
| 2 | HTTP timeouts | done locally | Bounded and configurable; no retries. Values are untuned (**2**) |
| 3 | Production Compose overlay | started on a runner | All twelve containers healthy in the Release 1 build. Ordered start is implemented (`stack.py`); it has not run on the full stack or after a reboot |
| 4 | HTTPS proxy, route allow-list and rate limiting | **1** | implemented and tested locally (Task 21); certificate issuance and real services not yet tried |
| 5 | Per-container AWS credential isolation | prepared locally (**2**) | [Runtime access](aws-runtime-access.md); the instance profile, IMDS block and S3 signatures need the real instance |
| 6 | Images are not readable from a private bucket | **1** | Code done (section 2.4); role, credentials and a real read remain (Task 19B) |
| 7 | Unexplained staged E2E failures and MySQL container stop | **2** | Causes unknown. Capture container state, events, OOM flags and host metrics from the first run |
| 8 | Nine services never verified working together | **2** | Start-up verified (section 10.1); no end-to-end run |
| 9 | Credential file reload by the SDK; hop limit behaviour | **2** | |
| 10 | Outbox late delivery and retries (FAILED rows retried every 15 min, up to 96 times) | **2**, then **3** | Exercise a Kafka outage; delivery is at-least-once, not exactly-once |
| 11 | Remote calls inside transactions | checkout fixed; **3** for seller, review and product writes; **4** to redesign | A timed-out write can leave two services disagreeing. Watch pool exhaustion |
| 12 | Stuck orders only logged; DLQ has no alert | **3** | Check logs and topic depth during the live window; automated handling is **4** |
| 13 | Manual reconciliation | **3** | Write a runbook; tooling is **4** |
| 14 | Payments are simulated | **3** | State it in the demo; real processing is out of scope |
| 15 | `placeOrder` requires `idempotencyKey` (breaking) | **3** | No deployed clients; demo scripts must send it |
| 16 | Historical Kafka events | **3** on a fresh install; **2** before an in-place upgrade | |
| 17 | Cart must deploy before or with order | **3** on a fresh install; encode in the deploy script | |
| 18 | Migration and application rollback compatibility | **2** | See section 11 |
| 19 | Multiple instances of a service never verified | **4** | Run one replica each |
| 20 | Single host, single broker, no backups | **3**; **4** for production | |
| 21 | Shared JWT secret; symmetric service keys; secrets as environment variables | **3**; **4** to harden | |
| 22 | CI did not run integration tests and used Kafka 3.7.0 | resolved | Green on GitHub for `85e5544` (run 52404629958); every release commit needs its own green run |

### 9.1 Task 15 evidence (development machine only, 2026-12-28)

**Verified:**
- `mvn clean verify` (Java 21): 484 tests, no failures, errors or skips.
- Kafka container recreated in an isolated project: same cluster id and topic ids, committed offsets and all records kept.
- Production overlay renders with synthetic values: no published ports or builds, images by digest, bounded logs.
- Staged checkout, two attempts: 24/25, then 25/25.
- Staged recovery, two runs: run 1 stopped in setup (0 of 1; eight scenarios not run), run 2 passed 8 of 9.

**Unexplained (class 2 above, item 7):**
- In checkout attempt 1 and in recovery scenario F6 (duplicate publication), the harness's Kafka console consumer did not
  return within 90 s. F6 is therefore **not verified** with the new images; integration tests cover duplicate delivery.
- In recovery run 1, payment-service exited when its first Flyway connection to MySQL failed with a broken pipe.
  MySQL stayed up and logged no error.
- Checkout attempt 1 took 102 s to place an order, against 7.5 s in attempt 2.

The host was swapping heavily in every run. No cause is established.

**Assumed, not verified:** everything about EC2, ECR, S3, IAM, the proxy, the production overlay at run time,
timeout values under real load, and all nine services running together.

## 10. Deployment sequence (Tasks 15–24)

| Task | Work | State / done when |
|---|---|---|
| 15 | pre-deployment fixes | done |
| 16 | CI | done, green on GitHub |
| 17 | AWS foundation: OIDC, publishing role, ECR | done |
| 18 | image publishing (10.1) | workflow implemented; done when two releases have nine verified digests each |
| — | full-stack ARM64 rehearsal (10.2) | **required before EC2 launch** |
| 19 | S3 prefix, presigned reads, secrets, image role | policy denies access outside `deployment/products/`; presigned reads work |
| 20 | network and EC2: IMDSv2, SSM, volume, safeguards | code and policies tested offline; **open**: SSM, metadata block and both deadlines on a real instance |
| 21 | HTTPS proxy, certificate, allow-list, limits | implemented, tested with stand-in upstreams; **open**: real services, real certificate |
| 22 | deploy and rollback automation, Release 3, rehearsal tooling | implemented (22A, [automation](aws-deployment-automation.md)); **open**: publish Release 3, run the rehearsal (22B) |
| 23 | the live window: validation, rollback demonstration, evidence | within the 2-hour limit |
| 24 | teardown and cost verification | resources removed, billing checked days later, sanitized evidence in README |

**Evidence to keep, saved before teardown** (no account ID, ARNs, public IP, tokens or secrets): release manifests, CI and release runs,
health of all services, a confirmed order trace across the saga, blocked-path checks, the rollback demonstration, cost and teardown confirmation.

### 10.1 Image publishing (`release.yml`; Release 1 published)

**Release 1** (2026-12-29): tag `aws-release/1`, commit `8f4ea69`, all four jobs succeeded after manual approval. Archived, validated, ECR and manifest digests match for nine of nine; 1.80 GB compressed. In the build job, nine application and three infrastructure containers became healthy under the production overlay with no restarts or OOM kills, using about 4.1 GiB idle. This shows start-up only; no request crossed services.

Releases come from `deployment/aws-marketplace` without merging into `main`.

```mermaid
flowchart LR
  tag[push aws-release/N] --> gate --> build["build (arm64, no AWS)"] --> approve{{reviewer approves}} --> publish["publish (OIDC)"] --> record
```

| Job | Permissions | Does |
|---|---|---|
| gate | `contents: read`, `actions: read` | tag syntax; tag (annotated or not) resolves to the pushed commit; commit is on the branch; newest CI push run of `ci.yml` for that SHA succeeded with every required job and step |
| build | `contents: read` | builds nine images one after another; inspects each OCI archive and its JAR; starts all nine under the production overlay |
| publish | `contents: read`, `id-token: write`, environment `aws-publish` | verifies archives and tag, assumes the role, checks all nine tags, pushes, verifies all nine digests, writes the manifest |
| record | `contents: write`, no AWS | checks the manifest against this run's commit and digests, then attaches it to a GitHub release |

**Decisions**
- *One sequential build job, not a matrix.* The Maven cache mount is filled once; a matrix would download dependencies nine times
  and still need the images moved between jobs. No cache is restored from other runs.
- *The publish job builds nothing.* It pushes the validated OCI archives with `skopeo --preserve-digests`, so ECR holds the bytes that were checked.
- *Immutable tags `sha-<commit>`.* All nine are looked up before any push. An existing tag passes only if its digest equals this run's archive;
  otherwise nothing is pushed. Nothing is deleted or overwritten. Only **Re-run failed jobs** (within the 7-day artifact retention) resumes a partial release.
- *The manifest holds digests, not registry URIs*, so it can be kept publicly. `manifest.py render` adds the account ID at deploy time and also pins MySQL, Redis and Kafka.
  A release is complete only if this file exists with all nine.

**What is public.** The repository is public, so:

| Item | Contents | Who can read it | Kept |
|---|---|---|---|
| artifact `release-images` | the nine image archives (compiled application, public base images) | any signed-in GitHub user | 7 days |
| artifact `release-manifest` | commit, run links, digests | any signed-in GitHub user | 7 days |
| GitHub release asset | the same manifest | anyone | until deleted |
| job logs and summaries | build output, image digests; on a failed start, container logs with synthetic credentials | any signed-in GitHub user | repository log retention |

No `.env`, AWS credential or local file is in them: the build context is a clean checkout filtered by `.dockerignore`, and the account ID is masked.

**If the record job fails** the images stay published. Re-run failed jobs, or create the release by hand from the manifest artifact or log
(the job summary prints the commands). `GITHUB_TOKEN` may be refused (403) for a commit that changes workflow files; this is reported by
users, not documented by GitHub, and is **unverified** here.

**Trust boundary.** The workflow and its checks run from the tagged commit. What protects a release is who can push to the repository and create
`aws-release/*` tags, plus the reviewer's approval; today that is one person, who may approve their own run.

**Limits.** Images are rebuilt from the verified commit, not from the JARs CI tested; image checks are static inspection and startup, not the test suite.
Maven dependencies are not checksum-locked. Base images and the Dockerfile frontend are pinned by digest, so updates are manual.
The build needs an estimated 9 GB of disk and stops early below 12 GB free; a standard runner guarantees 14 GB in total (**Published**). ECR scan results do not block a release,
and basic scanning covers operating system packages only.
`order-service` packages an inactive `application-dev.yml` that names the bucket.

**Release 2** (2026-12-29): tag `aws-release/2`, commit `00b3c27`, run 52471542897, approved and published; nine of nine digests match. 2.13 GB compressed. ECR basic scan, identical in all nine images: 10 distinct CVEs (9 medium, 1 low) against 73 in Release 1; none new. The Java findings of section 12.1 are unaffected.

### 10.2 Full-stack rehearsal (implemented as `rehearsal.yml`, not yet run; required before any EC2 launch)

A separate workflow on `ubuntu-24.04-arm` with **no AWS credentials**, so the publishing role needs no new permission and nothing pulls from ECR:

1. Download the build archives of two releases (within 7 days; otherwise rebuild), check them against both manifests.
2. Push them into a throwaway local registry, preserving digests, and deploy with the production overlay by digest.
3. Run all nine services, checkout and recovery scenarios, upgrade from release 1 to 2, roll back, and recreate containers to check persistence.
4. Record memory, CPU, start-up times and disk.

Disk is the constraint (about 14 GB on the runner, **Published**; two releases need an estimated 9 GB): load one release's archives, delete the files, then the next.
The existing E2E scripts need adapting to take images from a manifest.

## 11. Rollback

**First release:** there is no earlier AWS release. Rollback means terminate and redeploy, or fix forward.

**Later releases:**
1. Each release is a manifest of nine image digests plus the Compose file and commit.
2. Before a release with migrations, stop writers and take a logical dump.
3. Roll forward in dependency order, cart before or with order.
4. On a failed health gate or smoke test, redeploy the previous manifest, order before cart.
5. **Do not revert migrations.** Current ones add tables, indexes and nullable or defaulted columns, so older code can ignore them.
   Older order-service code does not enforce idempotency and has no outbox relay: check for unpublished outbox rows and in-flight orders first.
6. Flyway's tolerance of a newer schema under older code, and old consumers reading newer events, must be rehearsed (class 2).
7. **Release 2 to Release 1:** catalog's V3 adds a nullable, unique `object_key`. Release 1 starts against it (checked locally with its own JAR) and leaves it alone.
   What breaks: images uploaded by Release 2 show an unsigned URL that a private bucket refuses; Release 1 uploads go to `products/`, outside the permitted prefix, and fail.
   Updating a product's images with Release 1 recreates the rows and loses their keys. Cache entries are separate (`product:v2:` and `product:`), but an entry Release 1
   cached before the upgrade can be up to 30 minutes stale after a rollback, so restart Redis (it is a disposable cache).
   Rolling back also restores the vulnerable OS packages: do not do it on an internet-facing host without assessing that risk.
8. Restoring a snapshot loses later writes and can leave MySQL and Kafka inconsistent. Restore both together and only as a last resort.

**Release 1 is not a rollback target on a public host** (proposed): it has the unpatched OS packages and the Spring Boot 3.5.0 libraries, uploads outside
the permitted S3 prefix, and loses image keys when a product is edited. Demonstrate rollback between two patched releases instead: **Release 2** as the baseline
and **Release 3**, a later commit with a small visible change and no migration. Deploy 2, upgrade to 3, redeploy the manifest of 2. Same schema, object layout and
cache format, so only the images change. Rehearse it on the GitHub runner first; Release 1 is only needed there if the 1-to-2 upgrade is to be shown.

No lifecycle policy removes images; both demonstration releases stay until teardown.

## 12. Security considerations

- No SSH, no long-lived AWS keys, MFA on the human account.
- Separate publish, deploy, instance and image roles with resource-scoped policies. SSM command permission is effectively root on the instance: restrict it to the tagged instance and a protected GitHub environment.
- Encrypted EBS volume; S3 Block Public Access stays on.
- Public self-registration is open. Introspection is off in the production overlay. No query depth or complexity limit was identified; aliased operations pass the per-request limits. The `/32` rule and short windows reduce exposure.
- Use synthetic data only.

### 12.1 Release 1 image findings and remediation

ECR basic scan (operating system packages only), identical in all nine images: 167 entries, 73 distinct CVEs: 2 critical, 33 high, 32 medium, 5 low, 1 undefined.
All come from the base image, Ubuntu 26.04 in `eclipse-temurin:21-jre`, whose newest tag was still the pinned digest on 2026-12-29.
Ubuntu had released a fix for both critical ([USN-9884-1](https://ubuntu.com/security/notices/USN-9884-1), `perl-base`) and all 33 high ones; some medium and low ones had none yet.

**Remediation (confirmed by the Release 2 ECR scan, section 10.1):** the runtime stage installs Ubuntu updates from the snapshot service at a fixed timestamp.
Checked locally on a rebuilt `catalog-service` image with Grype 0.124.0, which rates many of these lower than ECR does: OS advisories fell from 117 (base image) to 53,
both critical CVEs are gone, and no critical or high OS finding remains. The two left with a listed fix (one medium, one low) are reported against `coreutils`; not investigated.
The image ran as UID 10001 on Java 21, reported ready against a throwaway MySQL, and verified an HTTPS certificate.
The publishing workflow still does not block on findings. MySQL, Redis and Kafka images are not scanned.

**Java dependencies.** ECR basic scanning does not look inside the JARs, so the nine executable JARs are scanned with Grype 0.124.0
(database built 2026-12-28, matching on the machine), before and after the upgrade to Spring Boot 3.5.16 with the overrides listed in the README:

| Advisory-and-library matches | Critical | High | Medium | Low | Total | Distinct advisories |
|---|---|---|---|---|---|---|
| Spring Boot 3.5.0 (as in Release 1) | 42 | 105 | 87 | 19 | 253 | 240 |
| After, including `lz4-java` 1.11.4 | 9 | 5 | 5 | 0 | 19 | 16 |

None were introduced. These are version matches. The "use here" column comes from reading the advisory and searching this code and configuration;
it is not a test and not proof.

**Not accepted by the owner.** All 19 remaining matches:

| Component (matches) | Finding | Exposure assumption | Mitigation proposed | Compatibility of the fix |
|---|---|---|---|---|
| `spring-boot`, `-actuator-autoconfigure` 3.5.16 (2 critical) | trailing slash bypasses `EndpointRequest`/`PathRequest` matchers | neither is used; paths are matched as strings | proxy routes only `/graphql` and the upload; no `/actuator` route | free fix only in Spring Boot 4 |
| `spring-webmvc` 6.2.19 (3 critical matches) | `XsltView` SSRF/code execution; SSE fragment and functional SSE stream corruption | no view rendering, SSE or functional endpoints | same allow-list; keep those features out | Spring Framework 7 (Boot 4) |
| `spring-webflux` 6.2.19 (2 critical, 1 high) | SSE fragments; functional-endpoint header predicate; WebSocket exception reveals headers | used only as an HTTP client (WebClient) beside Spring MVC | none needed beyond not adding server use | Spring Framework 7 |
| `spring-beans` (1 high) | memory exhaustion through data-binding paths | no `@ModelAttribute` or data binder in application code; GraphQL argument binding was not analysed | proxy body-size and rate limits (Task 21) | Spring Framework 7 |
| `spring-web` (1 high, 1 medium) | Jetty cookie loses `SameSite`; XSS through `EscapedErrors` | Tomcat, not Jetty; no HTML error rendering | none needed | Spring Framework 7 |
| `spring-security-core`, `-web` (3 medium matches) | non-constant-time comparisons; `ELRequestMatcher` evaluates unrestricted expressions | `ELRequestMatcher` is not used; which comparisons this code reaches was not analysed | proxy rate limit | no free 6.5 fix listed |
| `kafka-clients` 3.9.2 (2 critical) | **broker** memory exhaustion by any client that can connect | the broker (`apache/kafka:3.9.1`) publishes no port; only the project's containers connect | keep it unpublished; no other containers on its network; memory limit and restart | Kafka 4.2.2: broker and clients, a major upgrade not approved |
| `jjwt-impl` 0.12.6 (1 high) | memory exhaustion by compressed encrypted tokens | only signed tokens are parsed; no decryption key is configured | none needed | no fixed release exists |
| `guava` 32.1.2, inside `graphql-java` (1 high) | deserialization allocates without bound | nothing deserializes Java objects | do not add Java deserialization | needs a `graphql-java` release |
| `log4j-api` 2.24.3 (1 medium) | invalid JSON for non-finite numbers | only the bridge to Logback; no `MapMessage` JSON | none needed | 2.25.5, a minor upgrade not approved |

"Not used" comes from reading the advisories and searching the code and configuration; it is not a test or proof.
The proxy, its allow-list and limits (Task 21) fix none of these. **Internet exposure stays blocked** until these are
removed or the owner accepts them in writing.

**Proposed CI step (not implemented).** In the `verify` job, after the JARs are built: download a pinned Grype release, check its SHA-256
(linux arm64 0.124.0: `aa47fcf12b17facbb55c7d620ce2eb819e2bc4a2fd3f1b5a67c416532cb5f145`), scan the nine JARs, put new and known findings with the database date
in the job summary and upload the JSON. Which findings fail the job:

| Fail on | Effect today |
|---|---|
| every critical | permanently red (9 matches), so it gets ignored |
| critical with a fix | still red: the Kafka "fix" is a major upgrade |
| **critical or high not in a reviewed list (recommended)** | green now; a newly published advisory can fail an unrelated push |

The list is a tracked file of advisory, package, reason and review date. Listed findings are still printed, and an entry past its date fails.

## 13. Known limitations

Single instance and single point of failure; single Kafka broker with replication factor 1; one replica per service; simulated payments;
at-least-once delivery; manual recovery for stuck orders and dead letters; not production ready.

## 14. Teardown checklist

- [ ] Save sanitized evidence **first**.
- [ ] Terminate the instance; confirm the volume is deleted and no Elastic IP or snapshot exists.
- [ ] Delete the schedule, security group and parameters.
- [ ] Delete objects under `deployment/products/` only; keep the bucket and everything else in it.
- [ ] Delete the images and the nine repositories.
- [ ] Delete the project IAM roles, boundary, OIDC provider and permission set; remove the local CLI profile.
- [ ] Remove the `AWS_ROLE_ARN` secret or disable the release workflow.
- [ ] Keep the account budgets. Check billing after 24–72 hours and again at month end.

## 15. Decisions

Settled: `us-east-2`; `t4g.xlarge` with Unlimited credits; 2-hour window; USD 5 target; existing bucket with the `deployment/products/` prefix;
IP-address certificate; no new budget, domain or lifecycle policy. Open: whether the demo is open to registration or limited by source IP,
and whether the existing Marketplace IAM user's permissions are reduced after the project.
