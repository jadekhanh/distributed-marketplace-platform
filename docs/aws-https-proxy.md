# HTTPS entry point (Task 21)

> **Historical design record.** Written before the 2026-12-30 demonstration; statements below that something has not run describe that earlier time. What actually ran is in [aws-demo-evidence.md](aws-demo-evidence.md). All AWS resources it created were removed afterwards.

nginx in front of the Compose stack, a certificate for the instance's IP address, and what neither of them protects
against. Tested with stand-in upstreams; no public
certificate has been requested from any certificate authority.

| File | Role |
|---|---|
| `docker-compose.proxy.yml` | the proxy service and the `edge` network, applied after the production and AWS overlays |
| `deploy/aws/proxy/marketplace.conf.template` | the whole nginx configuration: routes, limits, headers, logging |
| `scripts/deploy/tls.py` | on the host, as root: private CA, Let's Encrypt issuance, verification, removal |
| `scripts/deploy/certificate.py` | on the owner's machine: opens port 80, runs `tls.py` over SSM, closes port 80 |
| `scripts/deploy/test_proxy.py`, `test_certificate.py` | tests (section 8) |

## 1. Why nginx

| | nginx | Caddy |
|---|---|---|
| Request rate limiting | built in (`limit_req`) | not found in its documentation; a plugin means building a custom binary |
| Certificates for an IP address | with Certbot, webroot method (Certbot's nginx plugin does not do IP addresses) | built-in ACME client; IP certificates from Let's Encrypt not tried |
| Image | `nginx/nginx-unprivileged` 1.30-alpine-slim (stable), maintained by nginx, arm64 | official arm64 image |

Rate limiting is required here, so nginx. The price is a second tool for certificates, which for a two-hour window is one
command and no renewal. The image is pinned by its multi-architecture digest and runs as UID 101 with a read-only root
filesystem, no capabilities, `no-new-privileges`, 128 MiB, 100 processes and 5 x 10 MB of logs. It holds no AWS
credential, database password or signing key and has no Docker socket. It is on the `edge` network with the seven public
services only, so it cannot reach MySQL, Kafka, Redis, inventory or payment.

## 2. Routes

Everything not listed is **404**, on both ports. Every listed route accepts **POST only** (405 otherwise). Paths are
matched exactly: no trailing slash, no other case. The path sent upstream is written in the configuration, and the
client's query string is dropped.

| External `https://IP` | Upstream | Body limit | Rate zone |
|---|---|---|---|
| `/auth/graphql` | `auth-service:8083/graphql` | 4 KiB | auth |
| `/catalog/graphql` | `catalog-service:8084/graphql` | 64 KiB | graphql |
| `/catalog/products/{id}/images` | `catalog-service:8084/products/{id}/images` | 6 MiB | upload |
| `/cart/graphql` | `cart-service:8085/graphql` | 64 KiB | graphql |
| `/order/graphql` | `order-service:8080/graphql` | 64 KiB | graphql |
| `/seller/graphql` | `seller-service:8086/graphql` | 64 KiB | graphql |
| `/review/graphql` | `review-service:8088/graphql` | 64 KiB | graphql |
| `/notification/graphql` | `notification-service:8087/graphql` | 64 KiB | graphql |

`id` is 1 to 18 digits. The upload limit matches the service's own (5 MB per file, 6 MB per multipart request).

### What each service has, and what is reachable

| Service | Exposed | Not exposed |
|---|---|---|
| auth | GraphQL | `/internal/users`, actuator |
| catalog | GraphQL, image upload (the only public REST endpoint) | `/internal/products`, actuator |
| cart | GraphQL | `/internal/carts`, actuator |
| order | GraphQL, including the payment queries | `/internal/orders`, `GET /health` (a greeting), actuator |
| seller | GraphQL | `/internal/sellers`, actuator |
| review | GraphQL | `/internal/**` (denied by the service too), actuator |
| notification | GraphQL | `/internal/notifications`, actuator |
| inventory | **nothing**: no route, not on the proxy's network | `/internal/inventory`, actuator |
| payment | **nothing**: no route, not on the proxy's network | `/internal/payments`, actuator |

GraphiQL is off by default and has no route. The production overlay now also turns **schema introspection off**;
clients use the schema files in the repository.

### Who may call what

The proxy cannot tell one GraphQL operation from another: a path allow-list is **not** authorization. Each service
decides per operation, from the JWT that the proxy passes through unchanged.

| Service | No token | Any signed-in user | Role required |
|---|---|---|---|
| auth | `register`, `login` (ADMIN cannot be self-registered) | `me` | |
| catalog | `categories`, `category`, `product`, `products`, `productsByCategory`, `productsBySeller`, `searchProducts` | | SELLER: `createProduct`, `updateProduct`, `deleteProduct`, image upload; ADMIN or SELLER: `createCategory`; ADMIN: `updateCategory`, `deleteCategory` |
| cart | | `getCart`, `getCartTotal`, `addToCart`, `updateCart`, `removeFromCart`, `removeAllFromCart` | |
| order | | `findById`, `findAllOrders`, `payment`, `paymentByOrder`, saved shipping addresses (four operations) | BUYER or SELLER: `placeOrder`, `cancelOrder`; SELLER: `sellerFulfillment`, `markOrderShipped`, `markOrderDelivered`; ADMIN: `failedPayments` |
| seller | `seller`, `sellers` | `createSellerProfile` | SELLER: `mySellerProfile`, `sellerDashboard`, `updateMySellerProfile`, `deleteMySellerProfile`; ADMIN: `deactivateSeller` |
| review | `review`, `reviewsByProduct` | `createReview`, `updateReview`, `deleteReview` | ADMIN: `moderateDeleteReview` |
| notification | | `findAllNotifications`, `findAllUnreadNotifications`, `markAsRead`, `markAllAsRead` | |

This table is read from the controllers and security configuration. Ownership checks ("only your own order") are the
services' job and were not re-audited here.

## 3. What the proxy does to a request

- **Request headers are an allow-list:** `Authorization`, `Content-Type`, `Accept`, `Origin`, plus
  `X-Forwarded-For` (the address that connected) and `X-Forwarded-Proto: https`, both written by the proxy. A caller's
  `X-Service-Authorization`, `Cookie`, `Forwarded` or `X-Forwarded-*` never arrives.
- **Origin:** removed when it is the proxy's own, otherwise passed on for the service to judge. The proxy adds no CORS
  header. Only order-service configures CORS, for localhost.
- **No retries** (`proxy_next_upstream off`). Connect 3 s; read and send 30 s: 504 when slow, 502 when absent. A 504 on
  a mutation does not say whether it happened: check before repeating it, and use the order idempotency key.
- **Recreated containers** are found again: upstream names are resolved at request time, cached 5 s.
- **Response headers:** `Cache-Control: no-store`, `nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`,
  `Content-Security-Policy: default-src 'none'`. No HSTS: browsers ignore it for an IP address.
- **Also:** TLS 1.2 and 1.3; 20 concurrent connections per address; 10 s for headers, 15 s between body reads.

## 4. Rate limits

Per client address. Over the limit: **429**. Each can be changed with a variable when Compose is started.

| Zone | Default rate, burst | Variables |
|---|---|---|
| auth (`register`, `login`, `me`) | 30/minute, 20 | `PROXY_AUTH_RATE`, `PROXY_AUTH_BURST` |
| graphql (all other GraphQL, shared) | 10/second, 50 | `PROXY_GRAPHQL_RATE`, `PROXY_GRAPHQL_BURST` |
| upload | 10/minute, 5 | `PROXY_UPLOAD_RATE`, `PROXY_UPLOAD_BURST` |

54 back-to-back requests (6 auth, 48 GraphQL) pass untouched. `scripts/validation/e2e_checkout.py` talks to the
containers directly, so the limits cannot slow it. The GitHub rehearsal runs the checkout through the proxy ([automation](aws-deployment-automation.md)); it has not run yet.

**What this does not do.** It counts HTTP requests, not operations:

- One request can carry many aliased fields or mutations (`a: login(...) b: login(...)`). The 4 KiB auth body bounds
  that to a few dozen logins per request,
  which at 30 requests a minute is still on the order of a thousand guesses a minute.
- No query depth or complexity limit exists in the services, and a small query can be expensive.
- `me` shares the auth zone, so a client that polls it is limited like a login.
- A limit per address does not restrain many addresses. The `/32` rule on port 443 is the real boundary.

Fixing these belongs in the applications (alias and complexity limits, per-account throttling). Not done.

## 5. Logging

One line per request: time, client address, method, a route label, status, bytes, duration. **No URI, query string,
header, body, referrer or user agent**, so passwords, tokens, cookies and presigned-URL query strings cannot reach it.
nginx's error messages quote the request line, so the error log is limited to fatal ones: an upstream failure shows only
as a 502 or 504 line, and the cause is found in the service's log. Application logs are outside the proxy's control.

## 6. Certificate

This section is public access only; the default tunnel access requests no certificate (section 12).

Let's Encrypt issues certificates for IP addresses in its `shortlived` profile only, valid 160 hours, validated by
HTTP-01 or TLS-ALPN-01. Certbot 5.4 or later can do this with the webroot method; `tls.py` pins 5.12.1 by digest.
The address appears in public certificate transparency logs.

On the host, `/etc/marketplace/tls` is `root:101`, mode 750, files 640. The ACME account and Certbot's copies are in
`/etc/marketplace/letsencrypt`, mode 700. The proxy mounts the first and the challenge webroot read-only.

Order during the window (`deploy.py deploy` does the host steps before issuance; the address is the instance's public IP):

```sh
python3 scripts/deploy/deploy.py deploy ... --apply       # creates the private CA and starts the stack
python3 scripts/deploy/certificate.py --profile marketplace-provision --account-id N --run-id R --staging --apply
python3 scripts/deploy/certificate.py --profile marketplace-provision --account-id N --run-id R --apply
curl https://IP/catalog/graphql -H 'Content-Type: application/json' -d '{"query":"{categories{name}}"}'
```

- Port 80 is open to `0.0.0.0/0` only inside `certificate.py`, which removes the rule after success, failure or Ctrl-C
  and confirms that only 443 from your address remains. It cannot do so if the machine loses power or network: then
  run `certificate.py ... --close --apply`, or delete the rule in the console. Behind it, port 80 serves only
  challenge files.
- Staging first: it proves the path and installs nothing. Production allows 5 failed validations per hour and 5
  identical certificates per 7 days. Do not retry in a loop.
- No renewal: the certificate outlives the window.
- **Removal:** termination deletes the encrypted volume, and the keys with it. `tls.py remove` deletes them earlier.
  The certificate is not revoked; it expires, and AWS may give the address to someone else, who does not have the key.

**Fallback if issuance fails:** keep the private CA. `tls.py private-ca` prints its certificate (public), valid two
days, restricted by name constraints to that one address; its signing key is discarded at once. Give it to the client
explicitly (`curl --cacert ca.pem`, or `ssl.create_default_context(cafile="ca.pem")`). Never switch verification off.
Get the certificate over SSM, not over the connection it is meant to authenticate.

## 7. Outstanding findings

The proxy does **not** fix any vulnerable dependency; the 19 matches in the
[deployment plan](aws-deployment-plan.md) section 12.1 stay unaccepted by the owner.

| Finding group | What the entry point changes |
|---|---|
| Spring Boot actuator matcher bypass | `/actuator` is not routed; paths with a trailing slash are 404 |
| Spring MVC/WebFlux view, SSE and functional endpoints | only GraphQL and one upload path are routed |
| `spring-beans`, Spring Security timing and others reachable through GraphQL | body and rate limits slow an attacker; the code path is the same |
| `kafka-clients` broker memory exhaustion | the broker is not on the proxy's network and publishes nothing |
| anything reachable through an allowed request | nothing |

With 443 limited to your own `/32`, the realistic attacker is someone at your address. Opening it to others changes
that assessment.

## 8. Tests

| Test | What is real | What is a stand-in |
|---|---|---|
| `test_proxy.py` (17) | the proxy service from `docker-compose.proxy.yml`, its configuration, TLS verification, Docker networks and DNS | the nine services (an echo server); the certificate authority (private CA) |
| `test_certificate.py` (9, run by `test_deploy.py`) | openssl, the Compose checks | AWS, Certbot, Docker |
| `check_aws_compose.py` | the merged four-file Compose model | image references and secret values |

```sh
python3 scripts/deploy/test_proxy.py     # needs Docker and openssl; about 45 s; removes only its own project
```

**Only a full-stack rehearsal can show:** that each real service answers through its route with a real token; that a
multipart upload reaches S3; that the services accept the forwarded headers; introspection being refused; the whole
checkout through the proxy within the limits. **Only AWS can show:** Let's Encrypt issuance and the port 80 rule over
SSM, against staging and then production.

## 9. Releases, rehearsal and rollback

The proxy is not part of a release manifest: its image and configuration come from the repository checkout on the host,
pinned in the Compose file. A rollback redeploys application images only; the proxy stays up and finds the new
containers by name. Deployment, rollback and the rehearsal are in [aws-deployment-automation.md](aws-deployment-automation.md).

### Keeping Release 2's exact images

GitHub deletes the `release-images` artifacts on **2027-01-05** (Release 1 05:23 UTC, Release 2 07:28 UTC). ECR keeps
both releases by digest until the final cleanup, and that is what the host pulls, so deployment does not depend on the
artifacts. For a copy that survives the cleanup, either:

```sh
# before expiry: the archives the release published, about 2.1 GB
gh run download 52471542897 -n release-images -D ~/Desktop/release-2-images
EXPECTED_IMAGES="$(python3 -c 'import json,sys; print(json.dumps({s["name"]: {"digest": s["digest"]} for s in json.load(open(sys.argv[1]))["services"]}))' release-2-manifest.json)" \
  python3 scripts/release/images.py verify ~/Desktop/release-2-images
```

or, any time before ECR is emptied, pull by the manifest's digests with a read-only profile, keeping them
(`skopeo copy --preserve-digests`). Neither was run here. **A rebuild from the same commit is a different image**: it
may be deployed as a new release, never presented as the verified Release 2.

## 10. If the termination safeguards are not armed

The remaining gap: the instance launches, its first-boot script never runs, **and** the owner's machine dies before the
schedule is created. Nothing then ends the instance. It needs two independent failures within about a minute.

| Possible mitigation | Verdict |
|---|---|
| CloudFormation creates instance and schedule together | closes it, but replaces the provisioning scripts and their tests |
| A standing schedule that runs an automation to terminate tagged instances older than 2 h | needs an automation document and another role |
| Auto Scaling scheduled action | rejected: the host powering itself off would start a replacement |
| **A phone alarm and a console check** | **recommended**: no new infrastructure or permission |

`provision.py apply` now says this before it launches: set an alarm for **2 hours**, and within 5 minutes of the launch
confirm that the schedule exists (EventBridge, Scheduler, Schedules, group `marketplace-temp`, region us-east-2).

### Emergency procedure (AWS console only)

Region **US East (Ohio) us-east-2**, signed in with your own administrator access.

1. EC2, Instances. Filter `tag:Project = marketplace-temp`. Select each, **Instance state, Terminate (delete)**. Do not
   just stop it. Wait for `terminated`.
2. EC2, Volumes: delete any with that tag. Elastic IPs: none should exist; release any you find with the tag.
3. EC2, Network interfaces, then Security groups: delete those with the tag (a group can need a few minutes).
4. EventBridge, Scheduler, group `marketplace-temp`: delete the run's schedule.
5. Systems Manager, Parameter Store: delete the project's parameters.
6. S3, the existing bucket: remove only object versions under `deployment/products/`. **Never the bucket or anything
   else in it.**
7. ECR: the images are billed monthly until deleted; keep them only if you still need a release.
8. Billing, Bills and Cost Explorer: check again a day or two later.

## 11. Cost

Nothing new in AWS: the proxy runs on the same instance, and the certificate and images are free. Data transfer is
unchanged. The estimate stays at about USD 0.6 per window plus ECR storage.

## 12. Private access through Session Manager (the default)

One owner, nothing inbound. Implemented and tested offline; **never run on AWS**.

| | `tunnel` (default) | `public` (only with `--access public`) |
|---|---|---|
| Inbound rules | none | 443 from one `/32`; 80 to everyone during issuance |
| Proxy listens on | the instance's loopback | all interfaces |
| Certificate | a private CA, for `127.0.0.1` only | Let's Encrypt for the public address (sections 3 and 6) |
| Client | `https://127.0.0.1:8443` with `--cacert` | the address |
| Public IPv4 | still needed, for outbound traffic only (no NAT or endpoints) | needed |

A missing access mode means `tunnel` everywhere; an unknown one is refused. Compose itself publishes on loopback unless
`PROXY_BIND` says otherwise. In tunnel mode `certificate.py` refuses the run and `tls.py issue` refuses on the host.

```sh
python3 scripts/deploy/live_checks.py snapshot --profile ev-readonly --file ~/.marketplace-runs/bucket.json --apply
python3 scripts/deploy/provision.py apply --profile marketplace-provision --account-id N --run-id R --apply
python3 scripts/deploy/deploy.py deploy ... --apply                 # reads the mode from the run record
python3 scripts/deploy/tunnel.py --profile marketplace-provision --account-id N --run-id R --apply   # keep open
python3 scripts/deploy/live_checks.py listener                      # loopback only
python3 scripts/deploy/demo.py create --ip 127.0.0.1 --port 8443 --cafile ~/.marketplace-runs/R-ca.pem --state FILE
python3 scripts/deploy/live_checks.py host --profile marketplace-provision --account-id N --run-id R --apply
python3 scripts/deploy/live_checks.py images --cafile ~/.marketplace-runs/R-ca.pem --demo-state FILE --apply
```

| Live check | What it shows |
|---|---|
| `host` | instance and image roles; pinned images, application ones from ECR; metadata answers the host and no container; credentials mounted read-only in `catalog-service` alone, mode 400; no root application process; only the proxy published, on loopback; network membership; health and restarts; certificate name and refusals; no secret or signed URL in a log |
| `host --rotate` | the credential file changes and `catalog-service` is not restarted |
| `images` | presigned retrieval works, the same object without its signature answers 403; with `--token-file`, run before and after `--rotate`, the application signs with the new credentials |
| `preserved` | every object recorded before the launch is unchanged |
| `overwrite` | **writes** a disposable parameter; needs `--authorized-write` and the owner's agreement |

- `tunnel.py` fetches the CA certificate over Run Command and forwards to port 443 of the instance itself
  (`AWS-StartPortForwardingSession`, never the remote-host document). The plugin listens on `localhost` only. It refuses
  a port already in use, stops the CLI and plugin together when it ends, and ends at the run's minute 95. After a drop,
  run it again. Check an order's state before repeating a request that was cut off.
- IAM limits the document and the instance, not the port number: the owner could forward any port that listens on the
  instance. `MarketplaceProvision` can already run root commands there.
- The certificate names `127.0.0.1`, so it does not by itself identify an instance. Trust comes from the CA having been
  generated on that host, its key discarded, and its certificate read through AWS. Do not add it to the keychain.
- Any process on the owner's machine can use the open tunnel. Port forwarding sessions are not logged by AWS.

**Rehearsed on GitHub** (`scripts/rehearsal/host_stage.py`): the real `host.prepare` and renewal units with a stand-in
`aws` command, then every `host` check above except the roles and the metadata service, against the real Release 2 and
Release 3 containers. Those two, ECR, IAM, Systems Manager and S3 are first tried on AWS.

**If a command hangs**, `teardown.py` does not wait for it: it warns that the run is busy and terminates anyway. Run
`teardown.py verify` afterwards. The console's terminate button needs none of these scripts.
