# AWS deployment plan (PROPOSED)

> **Status: PROPOSED architecture. Nothing described here has been created or deployed.**
> No AWS account was queried. Prices were read from public AWS price lists on 2026-12-28.
> Code baseline: branch `deployment/aws-marketplace`, commit `b7357be`, plus the Task 15 hardening and Task 16 CI committed after it.
> Sections 2.3, 2.4, 4 and 9 reflect Task 15; see README for settings. None of it has run on AWS.

Labels used below: **Measured** (observed on the development machine), **Estimate** (calculated or judged),
**Published** (from vendor price lists or documentation), **Unverified** (general knowledge not confirmed for this plan).

## 1. Recommendation

Run the whole system on **one temporary ARM64 EC2 instance (`t4g.xlarge`, 4 vCPU, 16 GiB) with Docker Compose**, in `us-east-1`:
nine services, MySQL 8.4, Kafka 3.9.1, Redis 7 and an HTTPS reverse proxy. Images come from private ECR pinned by digest,
GitHub Actions authenticates with OIDC, administration is through SSM, and the instance is torn down after each demo window.

Why:
- It is the simplest shape that runs all nine services with the real Kafka, MySQL and Redis behaviour.
- It reuses the Compose topology that staged end-to-end tests exercised.
- Estimated cost is about $4 per day and $108 per 30 days if left running.
- The tested images are ARM64, the same architecture as Graviton.

What it does not give: high availability, horizontal scaling, or managed backups. It is a portfolio deployment, not a production system.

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

Catalog uses `PutObject` only, under `products/{id}/{uuid}.{jpg|png}`, through the AWS SDK default credential chain.
Only verified JPEG and PNG up to 5 MB are accepted. The default region is `us-east-2`; this plan sets
`AWS_REGION=us-east-1` and a new bucket name.

**Proposed: private bucket with short-lived presigned GET URLs.** Today the database stores full public-style URLs
(`product_images.url`), which would return 403 from a private bucket. Task 19 needs to:

1. Add a new migration with a nullable `object_key`; store the key for uploads. Keep `url` for external links.
2. Sign at read time (`S3Presigner`, for example 15 minutes) wherever images are returned: GraphQL and the upload response.
3. Keep signed URLs out of the Redis product cache: cache the key and sign after reading.
4. Remember that a URL signed with role-session credentials expires no later than that session.
5. Grant the catalog credential `s3:GetObject` as well as `s3:PutObject` on `products/*` (signing uses the signer's rights).
6. Decide whether sellers may still set arbitrary external URLs in `createProduct` and `updateProduct`.
7. Convert any existing rows that hold bucket URLs, and evict cached products.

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
  static, secret and Kafka persistence jobs, one aggregate check. No image builds or deployment.

## 3. Architecture options

Costs are 30-day on-demand estimates in us-east-1 and exclude tax and domain registration.

| | A. One EC2, all in Compose | B. EC2 apps + managed data | C. ECS | D. EKS |
|---|---|---|---|---|
| Estimated 30-day cost | **~$108** | ~$133 (RDS only) to ~$165 (RDS, ElastiCache, MSK) | ~$300 (Fargate, managed data) | ~$200 or more (2 nodes, data in cluster) |
| Main cost drivers | instance | instance, MSK brokers, RDS | 9 tasks, MSK, ALB, public IPv4 | control plane ($73), nodes, ALB |
| Operational complexity | low | medium | medium to high | high |
| CPU and memory | 4 vCPU / 16 GiB shared | 2–4 vCPU / 8–16 GiB plus data services | 9 × 0.5 vCPU / 1 GB (slow JVM startup likely) | at least 2 × large nodes |
| Networking | one public IP, security group | VPC subnets, service security groups | ALB, service discovery, public IPs or NAT | VPC CNI, ingress, load balancer |
| Persistent storage | EBS, self-managed | RDS managed; Kafka on EBS or MSK | managed services needed | EBS CSI volumes |
| Security boundary | containers on one host | data isolated by service | task role per service | pod identity, network policy |
| Deploy and rollback | replace digests, restart | same, plus data-service changes | task-definition revisions | manifests, rollouts |
| Failure domain | whole system | host, or a managed service | per task; data services separate | per pod; more moving parts |
| Temporary portfolio use | **best** | acceptable | heavy | poor |
| Path to production | limited | reasonable step | good | good if a team needs Kubernetes |

ECS on EC2 has no control-plane fee but keeps the instance cost and adds task definitions and service discovery. It is the natural next step
if per-service IAM roles matter. The existing Kubernetes manifests are not a reason to choose EKS.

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
  pub -- catalog only, PutObject --> s3[(S3 products/)]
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
Use exact-match locations, not prefixes. Add per-IP rate limits (stricter on auth), a request body limit (the upload default is 1 MB), and TLS.
nginx with certbot is suggested because rate limiting is built in; Caddy is an alternative with simpler TLS.

TLS needs a certificate. A domain name is the straightforward route. Let's Encrypt also issues
[certificates for IP addresses](https://letsencrypt.org/2026/01/15/6day-and-ip-general-availability.html) valid about six days; client tooling support is unverified.

### 4.2 Credential isolation on a shared host

Containers on one host can otherwise read the instance role from the metadata service.

1. Require IMDSv2 with **hop limit 1**, which [blocks containers on a bridge network](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-IMDS-new-instances.html).
   Add a `DOCKER-USER` firewall rule for `169.254.169.254` as a second layer.
2. The instance role may pull from the project ECR repositories, use SSM, read `/marketplace/*` parameters, write logs,
   and assume one **image role** limited to `s3:PutObject` and `s3:GetObject` on `arn:aws:s3:::<bucket>/products/*`.
3. A host systemd timer assumes the image role every 30–45 minutes and atomically writes a credentials file into a `tmpfs` directory,
   readable by UID 10001.
4. Only catalog-service mounts that directory (read-only) and sets `AWS_SHARED_CREDENTIALS_FILE`.

[AWS documents that the Java SDK reloads a modified profile file](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-profiles.html);
that the default chain in SDK 2.31.70 does so must be verified. Plan for one-hour sessions
([role chaining limit](https://repost.aws/knowledge-center/iam-role-chaining-limit)). No static access keys are used anywhere.

Limit: this isolates AWS credentials only. A container escape or host compromise exposes everything on the instance.

### 4.3 Secrets

Use **Parameter Store SecureString, standard tier**, encrypted with the AWS managed key: standard parameters have
[no additional charge](https://aws.amazon.com/systems-manager/pricing/). Secrets Manager would add about $10/month for 25 secrets and is worth it only if rotation is wanted.
The deploy script renders a root-only env file on `tmpfs`, and each service receives only its own variables.
Secrets remain visible to anyone with Docker access on the host. Values are never passed through CI logs or SSM command parameters.

### 4.4 Runtime rules

- `docker-compose.prod.yml` (prepared, never started): images by digest, no builds, no published ports. The proxy is added in Task 21.
- Named volumes for MySQL and Kafka on the EBS volume.
- Current memory limits, log rotation (`max-size=10m`, `max-file=5`), Kafka retention limits and a non-persistent Redis cache.
- Staggered start in dependency order: MySQL, Kafka, Redis, topic init; then auth, inventory, payment, notification; then seller, catalog;
  then cart, review, order; then proxy. Each group waits for readiness.
- Compose dependency order is not reapplied after a host reboot. Use a systemd unit for boot ordering and verify reboot behaviour.
- A deployment succeeds only if every service is ready and a smoke checkout reaches CONFIRMED.

### 4.5 Automatic teardown safeguard

Two independent mechanisms, both created with the instance:
- an EventBridge Scheduler one-time schedule that terminates the instance at a chosen deadline;
- a host shutdown timer, with instance-initiated shutdown behaviour set to *terminate*.

Add an AWS Budgets alert before any other resource exists.

## 5. Network exposure matrix

| Endpoint | Internet | Compose network | Host | Notes |
|---|---|---|---|---|
| Proxy 443 | yes | — | yes | only application entry point |
| Proxy 80 | yes | — | yes | redirect and ACME challenge only |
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
**The nine services have never been verified running together.**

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
If all four vCPUs stayed at 100%, the surcharge would be about $69 per 30 days. Alarm on CPU surplus credits.
If sustained load is expected, use `m7g.xlarge` (non-burstable, about $21 more per 30 days).

### 6.3 ARM64 or x86-64

ARM64 matches every image tested so far and costs less. The base images are multi-architecture, but an x86-64 choice
(`t3.xlarge`, `t3a.xlarge`) would require building and testing images that have never been run. Build on a native ARM64 runner;
[GitHub offers these for private repositories](https://github.blog/changelog/2026-01-29-arm64-standard-runners-are-now-available-in-private-repositories)
(2 vCPU, 8 GB, billed against minutes).

### 6.4 Storage

**50 GB gp3** root volume with default performance (Estimate): OS and Docker ~8 GB; current and rollback images ~10 GB;
MySQL and Kafka a few GB; bounded logs under 1 GB; the rest is headroom. Set Kafka retention by size as well as time, and alarm at 70% disk use.

## 7. Cost

Assumptions: one `t4g.xlarge`; 50 GB gp3; one public IPv4; 5.4 GB in ECR (three releases of nine ~0.2 GB images, ignoring layer sharing);
1 GB S3; 1 GB of logs, five alarms and three custom metrics per 30 days; 5 GB data out per 30 days; 720-hour month;
no free tier, credits or reservations.

| Item (USD) | 6 h | 24 h | 72 h | 7 d | 30 d |
|---|---|---|---|---|---|
| EC2 `t4g.xlarge` @ $0.1344/h | 0.81 | 3.23 | 9.68 | 22.58 | 96.77 |
| EBS gp3 @ $0.08/GB-month | 0.03 | 0.13 | 0.40 | 0.93 | 4.00 |
| Public IPv4 @ $0.005/h | 0.03 | 0.12 | 0.36 | 0.84 | 3.60 |
| ECR @ $0.10/GB-month | 0.00 | 0.02 | 0.05 | 0.13 | 0.54 |
| S3 @ $0.023/GB-month plus requests | 0.00 | 0.00 | 0.00 | 0.01 | 0.03 |
| CloudWatch | 0.02 | 0.06 | 0.19 | 0.44 | 1.90 |
| Data out @ $0.09/GB | 0.00 | 0.02 | 0.04 | 0.11 | 0.45 |
| Secrets (standard parameters) | 0 | 0 | 0 | 0 | 0 |
| Route 53 zone, if used (not prorated) | 0.50 | 0.50 | 0.50 | 0.50 | 0.50 |
| Load balancer, NAT gateway | 0 | 0 | 0 | 0 | 0 |
| **Total** | **~1.39** | **~4.08** | **~11.23** | **~25.53** | **~107.79** |

| Alternative instance, same other items | 6 h | 24 h | 72 h | 7 d | 30 d |
|---|---|---|---|---|---|
| `t4g.large` (8 GiB) | 0.99 | 2.46 | 6.39 | 14.24 | 59.40 |
| `m7g.xlarge` | 1.57 | 4.77 | 13.30 | 30.37 | 128.52 |
| `t3a.xlarge` (x86-64) | 1.49 | 4.46 | 12.38 | 28.22 | 119.31 |
| `t3.xlarge` (x86-64) | 1.59 | 4.84 | 13.53 | 30.91 | 130.83 |
| `t4g.2xlarge` (32 GiB) | 2.20 | 7.30 | 20.91 | 48.11 | 204.56 |
| Possible CPU surplus, worst case `t4g.xlarge` | +0.58 | +2.30 | +6.91 | +16.13 | +69.12 |

Not included: tax; domain registration (**Unverified**, typically $10–20 per year); CI minutes; EBS snapshots ($0.05/GB-month).
ECR-to-EC2 transfer within a region being free is **Unverified** here.

**Still billing after the instance is stopped:** EBS volume, Elastic IP (same $0.005/h), ECR, S3, snapshots, CloudWatch logs and alarms,
Route 53 zone, any Secrets Manager secrets.
**Still billing after termination:** all of the above except volumes deleted on termination; an allocated Elastic IP keeps billing until released.

Sources: AWS public price list files (`https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/<offer>/current/us-east-1/index.csv`),
retrieved 2026-12-28. Publication dates: AmazonEC2 2026-12-28; AmazonVPC 12-14; AmazonS3 12-14; AmazonCloudWatch 12-17;
AWSDataTransfer 12-16; AmazonRDS 12-18; AmazonElastiCache 12-24; AmazonMSK 12-07; AmazonECS 12-10; AmazonEKS 12-15;
AmazonECR, AWSSecretsManager, AWSELB, AmazonRoute53 12-10. See also [EC2 on-demand](https://aws.amazon.com/ec2/pricing/on-demand/)
and [VPC pricing](https://aws.amazon.com/vpc/pricing/).

## 8. Resource inventory

| Resource | Purpose | Lifetime |
|---|---|---|
| Budget and alert | spending guard | permanent |
| GitHub OIDC provider; publish role and deploy role | CI access without keys | permanent (free) |
| Instance role and profile; S3 image role | runtime access | permanent (free) |
| 9 ECR repositories with lifecycle policy (keep 3) | images | permanent, small cost |
| S3 bucket with lifecycle and ownership controls | product images | per owner decision |
| `/marketplace/*` parameters | secrets | permanent or per window |
| VPC or default VPC, subnet, security group | network | permanent (free) |
| EC2 instance and EBS volume | runtime | **per demo window** |
| Elastic IP (only if a stable address is needed) | DNS target | release at teardown |
| DNS record or zone, certificate | TLS | per owner decision |
| Log group (7-day retention), alarms | monitoring | per window |
| Scheduler schedule and its role | auto-terminate | per window |

## 9. Deployment blockers and risks

Classes: **1** must fix before deployment, **2** must validate on AWS, **3** acceptable documented limitation for a temporary demo,
**4** future production improvement. Items marked done were addressed in Task 15 and verified only on the development machine.

| # | Item | Class | Note |
|---|---|---|---|
| 1 | Kafka persistence | done locally | Named volume; recreation tested. Still verify across an EC2 reboot (**2**) |
| 2 | HTTP timeouts | done locally | Bounded and configurable; no retries. Values are untuned (**2**) |
| 3 | Production Compose overlay | prepared | Rendered and checked, never started (**2**). Boot ordering is still open (**1**, Task 22) |
| 4 | No HTTPS proxy, route allow-list or rate limiting | **1** | Task 21 |
| 5 | No per-container AWS credential isolation | **1** | Section 4.2, Task 19 |
| 6 | Images are not readable from a private bucket | **1** | Presigned URLs, section 2.4, Task 19. Upload validation is done |
| 7 | Unexplained staged E2E failures and MySQL container stop | **2** | Causes unknown. Capture container state, events, OOM flags and host metrics from the first run |
| 8 | Nine services never verified starting or running together | **2** | |
| 9 | Credential file reload by the SDK; hop limit behaviour | **2** | |
| 10 | Outbox late delivery and retries (FAILED rows retried every 15 min, up to 96 times) | **2**, then **3** | Exercise a Kafka outage; delivery is at-least-once, not exactly-once |
| 11 | Remote calls inside transactions | checkout fixed; **3** for seller, review and product writes; **4** to redesign | A timed-out write can leave two services disagreeing. Watch pool exhaustion |
| 12 | Stuck orders only logged; DLQ has no alert | **3** | Add log and topic-depth alarms during monitoring work; automated handling is **4** |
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

| Task | Work | Depends on | Done when |
|---|---|---|---|
| 15 | **Pre-deployment fixes** (local): HTTP timeouts, Kafka volume, production Compose overlay, upload validation | — | done; see README |
| 16 | **CI**: unit and integration tests, packaged-JAR smoke, static and secret checks on Kafka 3.9.1 | 15 | done for `85e5544`; a release needs its own green run |
| 17 | **AWS foundation**: budget, IAM, OIDC, ECR | owner approval | a workflow gets a role with no stored keys; other refs are refused |
| 18 | **Image publishing** (section 10.1): build on ARM64, push, record a digest manifest per release | 16, 17 | nine digests recorded |
| 19 | **S3 and secrets**: bucket, policies, parameters, image role | 17 | policy denies access outside `products/`; presigned reads work |
| 20 | **Network and EC2**: security group, IMDSv2, SSM, volume, teardown safeguard | 17, 19 | SSM works, no port 22, containers cannot reach metadata, schedule tested |
| 21 | **HTTPS routing**: proxy, certificate, allow-list, limits | 20 | allowed routes answer; internal, actuator and unknown paths return 404 |
| 22 | **Deploy automation and rollback** | 18, 20, 21 | health-gated deploy and one rehearsed rollback |
| 23 | **Full-stack validation and monitoring**: E2E, recovery, restart, reboot, logs, alarms | 22 | repeated clean runs; failures diagnosed from captured evidence |
| 24 | **Cost verification, teardown, evidence** | 23 | resources removed, billing checked a few days later, sanitized evidence in README |

OIDC trust policy: require `aud = sts.amazonaws.com` and a `sub` restricted to this repository and a protected environment or branch.
[Check the actual subject format](https://docs.github.com/actions/deployment/security-hardening-your-deployments/configuring-openid-connect-in-amazon-web-services),
since newer repositories may include immutable owner and repository IDs.

**Evidence to keep** (sanitized: no account ID, ARNs, public IP, tokens or secrets): commit and digest manifest, CI run, health status of all
services, a confirmed order trace across the saga, the blocked-path checks, the rollback rehearsal, cost report and teardown confirmation.

### 10.1 Publishing only verified commits (design for Task 18, not implemented)

The temporary AWS release is made from `deployment/aws-marketplace`, **without merging into `main` first**:

1. Validate the deployment branch: a push run on it ends with **CI passed**.
2. Deploy one commit that the owner has explicitly authorized and that CI has verified.
3. Collect the deployment evidence.
4. Tear down the temporary infrastructure.
5. Final documentation and review.
6. Merge into `main` only after a separate owner approval.

How `release.yml` would enforce step 2:

1. It is triggered by pushing a tag `aws-release/<n>` to the authorized commit. A tag push uses the workflow file of the tagged
   commit, so it works while the file exists only on the deployment branch. `workflow_dispatch` would not:
   [GitHub offers it only for workflow files on the default branch](https://docs.github.com/actions/how-tos/manage-workflow-runs/manually-run-a-workflow).
2. A first job with `permissions: actions: read, contents: read` stops unless the tagged `github.sha` is on
   `deployment/aws-marketplace` and `ci.yml` has a successful run for exactly that SHA with event `push` on that branch.
   A green pull-request run is not enough: it tested a merge commit.
3. The publish job alone gets `id-token: write`, inside an `aws-release` environment that requires the owner's review and
   admits only `aws-release/*` tags. The AWS trust policy accepts only that environment's `sub`.
4. It checks out that SHA, builds the nine images on `ubuntu-24.04-arm` without restoring caches written by pull requests,
   and pushes them to ECR with immutable tags equal to the SHA.
5. It reads the digest ECR returns for each push and writes a manifest `{commit, CI run, service: repository@sha256}`.
   Deployment uses only digests from such a manifest.

Creating the environment, its reviewer and its tag rule are repository settings for the owner, to be done in Task 17 or 18.

Images are built after the tests, from the same commit, not from the tested JARs: the Dockerfile rebuilds them.
Task 18 should run `check_artifacts.py` against the JARs inside the images, or build the images from the verified JARs.

Branch protection requiring **CI passed** is a repository setting for the owner; this task did not change it.

## 11. Rollback

**First release:** there is no earlier AWS release. Rollback means terminate and redeploy, or fix forward.

**Later releases:**
1. Each release is a manifest of nine image digests plus the Compose file and commit.
2. Before a release with migrations, stop writers and take an EBS snapshot or logical dump.
3. Roll forward in dependency order, cart before or with order.
4. On a failed health gate or smoke test, redeploy the previous manifest, order before cart.
5. **Do not revert migrations.** Current ones add tables, indexes and one defaulted column, so older code can ignore them.
   Older order-service code does not enforce idempotency and has no outbox relay: check for unpublished outbox rows and in-flight orders first.
6. Flyway's tolerance of a newer schema under older code, and old consumers reading newer events, must be rehearsed (class 2).
7. Restoring a snapshot loses later writes and can leave MySQL and Kafka inconsistent. Restore both together and only as a last resort.

Keep the last three releases in ECR.

## 12. Security considerations

- No SSH, no long-lived AWS keys, MFA on the human account.
- Separate publish, deploy, instance and image roles with resource-scoped policies. SSM command permission is effectively root on the instance: restrict it to the tagged instance and a protected GitHub environment.
- Encrypted EBS volume; S3 Block Public Access stays on.
- Public self-registration and GraphQL introspection are open. No query depth or complexity limit was identified. Short demo windows and proxy rate limits reduce exposure.
- Use synthetic data only.

## 13. Known limitations

Single instance and single point of failure; single Kafka broker with replication factor 1; one replica per service; simulated payments;
at-least-once delivery; manual recovery for stuck orders and dead letters; not production ready.

## 14. Teardown checklist

- [ ] Save sanitized evidence and any data worth keeping.
- [ ] Terminate the instance; confirm the volume is deleted.
- [ ] Release Elastic IPs.
- [ ] Delete snapshots and orphan volumes.
- [ ] Delete the schedule, alarms and log groups.
- [ ] Remove DNS records and, if unused, the hosted zone.
- [ ] Empty and delete the bucket if not kept.
- [ ] Delete parameters, or keep them deliberately.
- [ ] Apply ECR lifecycle or delete repositories.
- [ ] Disable the deploy workflow; keep or delete roles.
- [ ] Check Cost Explorer after 24–72 hours and again at month end.

## 15. Decisions for the owner

1. Approve AWS spending, a budget limit and the length of each demo window.
2. `t4g.xlarge` (recommended), or `t4g.large` to save about half with little margin.
3. Private bucket with presigned URLs (proposed, needs the changes in section 2.4).
4. Which domain to use, or an IP certificate.
5. Temporary instance per window (recommended) or keep data between windows.
6. Confirm region `us-east-1`; the code currently defaults to `us-east-2`.
7. Public demo with open registration, or access limited by source IP.
