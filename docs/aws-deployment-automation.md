# Deployment, rollback and rehearsal (Task 22A)

> **Historical design record.** Written before the 2026-12-30 demonstration; statements below that something has not run describe that earlier time. What actually ran is in [aws-demo-evidence.md](aws-demo-evidence.md). All AWS resources it created were removed afterwards.

How a release gets onto the instance, how it is replaced and taken back, and how all of it is rehearsed on GitHub first.
Infrastructure: [aws-ec2-infrastructure.md](aws-ec2-infrastructure.md). Entry point:
[aws-https-proxy.md](aws-https-proxy.md).

## 1. Pieces

| File | Runs on | Role |
|---|---|---|
| `scripts/deploy/deploy.py` | your machine | checks source and manifest, sends one command over Systems Manager, saves the report |
| `scripts/deploy/host.py` | instance, root | credentials, secrets, certificate, registry login, marker, state, restore after a failure |
| `scripts/deploy/stack.py` | instance **and** rehearsal | pull, ordered start, readiness, image identity, API check, data fingerprint |
| `scripts/deploy/demo.py` | your machine (and rehearsal) | synthetic business data through HTTPS, and its re-verification |
| `scripts/rehearsal/`, `.github/workflows/rehearsal.yml` | GitHub ARM64 runner | the whole sequence without AWS |
| `deploy/aws/releases/aws-release-2.json` | | Release 2's published manifest (digests only) |

## 2. How the files reach the instance

The instance fetches **one commit** of the public repository over HTTPS into `/opt/marketplace/app` and checks that
`HEAD` is that hash. `deploy.py` takes the hash from your checkout and refuses uncommitted changes or a commit that is
not on `origin/deployment/aws-marketplace`. It cannot check CI for you: look at the run first. No S3 bundle, new IAM
permission or credential is needed.

The command carries the commit and the manifest (digests; no account ID, address or secret). On the instance the manifest
is validated again: nine images by digest, the infrastructure digests this checkout pins, never Release 1. Release 2
must be the published commit, and every release's tag must point at its manifest's commit. Images are pulled by digest
from ECR; nginx and Certbot by digest from Docker Hub. Nothing is built on the instance.

**AWS permissions used** (all already in the drafted policies): your `marketplace-provision` profile needs
`ec2:DescribeInstances`, `ec2:DescribeSecurityGroups`, `ssm:SendCommand`, `ssm:GetCommandInvocation`; the instance role
reads the parameters, pulls the nine repositories and assumes the image role.

Provision from the same checkout: the host's deadline guard is copied into the instance by `provision.py`, and an older
guard would accept any file as the health marker.

## 3. What a deployment does

1. Refuse if too late, by the limits in the table below (all from the original launch time).
2. Renew the image credentials (systemd timer), read the secrets into tmpfs, create a private CA if there is no
   certificate, log in to ECR with a configuration that is deleted afterwards.
3. Pull **every** image before touching anything running.
4. Start in groups, each healthy before the next: MySQL, Redis, Kafka; topic creation (must exit 0); auth, inventory,
   payment, notification; seller, catalog; cart, review, order; nginx.
5. Verify images, API and (for a replacement) data; require 30 s without a health change or restart.

Every command has a timeout, a repeat is harmless, and one deployment runs at a time. If your terminal is interrupted the
command keeps running on the instance: `deploy.py status` shows what happened.

### Time limits

| Limit (minutes after launch) | What it bounds | Enforced by |
|---|---|---|
| 40 | a first deployment has finished (none starts after 38); health must be validated before 45 | `host.py` |
| 70 | no `deploy` or `rollback` replacement starts after this; `deploy.py` does not even send the command | `host.py`, `deploy.py` |
| 80 | no certificate issuance starts after this | `certificate.py` |
| 85 | a replacement has finished, at most 15 minutes after it started | `host.py` |
| 93 | putting the previous release back has finished, including its diagnostics | `host.py` |
| 93.5 | Systems Manager kills the host command; `deploy.py` stops waiting 15 s later and releases the run's lock | `deploy.py` |
| 95 | manual teardown | you |

- Each limit is a wall-clock alarm around the whole stage, so a hung pull, login, readiness wait, request, retry loop or
  diagnostic is cut off too. Host preparation counts against the same budget as the deployment.
- A restore gets at most 7 minutes, less if minute 93 is nearer (60 s are kept for its diagnostics). With less than 2
  minutes left it is not attempted and the report says `restoreFailed`: tear down.
- A replacement that starts at minute 70 and fails at minute 85 still has its full 7 minutes: ended by 92, diagnostics by 93.
- A command cut off outright (Systems Manager, a reboot) leaves the state `deploying`; a new `deploy` or `rollback` before
  minute 70 repairs it.
- `deploy.py` holds the lock that `teardown.py` needs. Do not start `status` just before minute 95; it can hold it for 2 minutes.
- None of this has run on EC2. It is unit-tested with stubbed stages and shortened limits.

The older limits (replacement start 88, restore to 97) were not real bounds: preparation and diagnostics were not counted.

### The health marker

`/var/lib/marketplace/healthy` is written only when **all** of these held, in the first successful deployment of a launch:

- MySQL, Redis, Kafka, all nine services and nginx are healthy by their own health checks (not merely running), topic
  creation exited 0, nothing was OOM-killed or looping;
- the twelve application and data containers run exactly the manifest's digests;
- through nginx, with the certificate verified: all seven public routes answer GraphQL, the catalog reads its database,
  `/inventory`, `/payment` and actuator paths are 404, and `platformRelease` is the release's commit (Release 2 has no
  such field);
- 30 s later all are still healthy with no new restart;
- less than 45 minutes have passed since launch.

It names the launch time; the deadline guard ignores a marker that names any other launch, so a leftover file validates
nothing. It only answers the 45-minute question. **It cannot move the 110-minute power-off or the 115-minute schedule.**
A failed first deployment leaves no marker, so the instance ends at minute 45; container states and redacted logs are in
the command output, which `deploy.py` saves on your machine before that.

**The marker is not proof that checkout works.** It does not register anyone, place an order or touch Kafka events or S3.
That is `demo.py create` (and, before AWS, the rehearsal).

### Reboot and replacement

A reboot keeps the deadline and the marker. `/run` is emptied, so `systemd-tmpfiles` recreates the credential directory
and the timer renews the file; Docker restarts the containers without Compose's ordering. **Not tested**; run
`deploy.py deploy` with the current manifest afterwards. A replacement does not rewrite the marker.

## 4. The demonstration

```sh
M2=deploy/aws/releases/aws-release-2.json
M3=~/release-3.json          # gh release download aws-release/3 -p release-manifest.json -O ~/release-3.json
P="--profile marketplace-provision --account-id N --run-id R"
python3 scripts/deploy/deploy.py deploy $P --manifest $M2 --apply
python3 scripts/deploy/certificate.py $P --staging --apply && python3 scripts/deploy/certificate.py $P --apply
python3 scripts/deploy/demo.py create --ip IP --state ~/demo-state.json
python3 scripts/deploy/deploy.py deploy $P --manifest $M3 --apply
python3 scripts/deploy/demo.py verify --ip IP --state ~/demo-state.json
python3 scripts/deploy/demo.py order  --ip IP --state ~/demo-state.json
python3 scripts/deploy/deploy.py rollback $P --apply
python3 scripts/deploy/demo.py verify --ip IP --state ~/demo-state.json
python3 scripts/deploy/demo.py order  --ip IP --state ~/demo-state.json
```

With the private-CA fallback add `--cafile ca.pem` to `demo.py`.

### What keeps the data

- Volumes `mysql_data` and `kafka_data` belong to the Compose project and are never removed by any of these scripts, so
  all nine schemas, Flyway histories, orders, payments, inventory, image keys, users, idempotency records, outbox rows,
  Kafka records and committed offsets stay.
- **No migration is reversed.** Releases are swapped only while `*/db/migration/*` is identical between the two commits.
  `deploy.py` refuses otherwise, and so does the host, which fetches both release commits and compares them before it
  changes anything (your local record of earlier releases can be lost). Releases 2 and 3 have the same migrations.
- Before and after a replacement the host fingerprints every table (row count and `CHECKSUM TABLE`) and every committed
  offset. Outbox tables are compared by row count and the columns the relay never rewrites, so publishing an event is not
  a difference. The report has `unchanged`, the names of whatever differs, and `lost`: a table or offset gone, fewer rows,
  or an offset moved back. `deploy.py` exits with an error when anything is in `lost`, although the release is running;
  a buyer's checkout during the switch empties a cart and would be listed too, so keep the demo idle while switching.
  `compared: false` means the data could not be read before the switch. The rehearsal requires `unchanged`.
- Redis holds only rebuildable entries and runs without persistence. Both releases use the same cache format.
- Both releases use the same checkout of the scripts, Compose files, nginx configuration, secrets and JWT key, so only
  application images change and tokens stay valid.
- A failed replacement, including a refused connection or an unreadable answer while checking it, puts the previous
  release back automatically and says so; if that also fails the report has
  `restoreFailed`, and running `deploy` with the old manifest repairs it (only before minute 70).
- Release 1 is never deployed.

`rollback` returns to the release before the current one. After it, going forward again is a `deploy`.

## 5. Release 3

| Change | Detail |
|---|---|
| Layer sharing | the OS upgrade and user creation now come before anything naming the service or commit (`test_release.py` enforces the order; same base digests, snapshot and version floors) |
| `platformRelease` | anonymous catalog query returning the image's build commit, or `unknown`; set by the release build from the commit the gate verified, and checked by image inspection. **Image digests remain the deployment identity** |
| Authentication limit | auth-service runs one root field per request: aliased or repeated `login`/`register` are refused before execution (`OperationLimitConfig`). Depth is not limited (no cycles in this schema); other services have no operation limit |

The limit leaves one account operation per HTTP request, so nginx's 30 per minute (burst 20) now bounds attempts from one
address. It does nothing against many addresses or for any other service, and fixes no dependency finding.

**Measuring the layer change** on the next release build: the log prints `built <service> in N s` for each of the nine
(the first builds the shared layers; the other eight should reuse them), and `layers: {...}` with unique layers, unique
compressed bytes (what a host downloads) and the per-image sum. The rehearsal prints the same figures for Release 2's
archives, which is the baseline. Nothing was rebuilt on the development machine, so **no saving is claimed yet**.

## 6. Full-stack rehearsal on GitHub

`rehearsal.yml` runs when a tag `aws-rehearsal/<n>` is pushed; a tag runs its own commit's workflow, so `main` is not
involved. It has no AWS credential and no write permission. Order: Release 2 published → push this code → CI green →
tag `aws-release/3` → approve publishing → tag `aws-rehearsal/1`.

1. Download Release 2's and Release 3's original build archives, require the manifests' digests, load them into a
   throwaway registry unchanged.
2. Deploy Release 2 with `stack.py`; write and accept the health marker; all nine services, MySQL, Kafka, Redis, nginx.
3. The end-to-end checkout through nginx with a temporary CA (seller onboarding, buyers, product and inventory, cart,
   order to CONFIRMED, payment and inventory evidence, Kafka events, notifications, dashboard, review, and refusal of
   anonymous requests and of a buyer writing to the catalog), then `demo.py`'s data with an image upload, then recovery
   scenarios F1–F9 (F9: stock gone at reservation time).
4. Upgrade to Release 3: digests, `platformRelease`, unchanged data fingerprint, the auth limit, everything re-read,
   a new order.
5. Roll back to Release 2: the same checks, including the order made on Release 3.
6. Upgrade again with an injected failure after the upgrade is verified: the real `host.operate` must put Release 2
   back with nothing lost. Peak memory, CPU, disk and restarts are recorded per phase.
7. Remove the project. A separate job scans MySQL, Redis, Kafka, nginx and Certbot with a checksummed Grype.

| Stand-in | What it therefore does not show |
|---|---|
| S3 double (`s3_double.py`, **SIMULATED**) | IAM, bucket policy, the prefix restriction, signature and expiry checks, real S3 behaviour |
| synthetic credentials file and random secrets | the instance role, role assumption, Parameter Store, tmpfs |
| temporary CA on 127.0.0.1 | Let's Encrypt, port 80, the public address, the `/32` rule |
| local registry | ECR authentication and permissions |
| `deploy.py` | not run (unit tests only): Systems Manager, lock, evidence |
| `host.py` | only the replace-and-restore path, with host preparation, registry login and paths replaced; not boot, systemd or real deadlines |

## 7. Keeping Release 2's images past 2027-01-05

GitHub deletes the original archives on **2027-01-05 07:28 UTC**.

- **Preferred:** after this code is pushed, push a tag `aws-preserve/1`. `preserve-release.yml` requires the artifact
  of the publishing run (ID and checksum pinned in `scripts/release/preserve.py`), checks the nine digests, uploads the
  same files with 90-day retention and checks the uploaded copy again; the rehearsal falls back to that copy. The copy is
  downloadable by any signed-in GitHub user, like the original.
- **Without that, on your machine** (about 2.1 GB; check `df -h` first): see [the proxy document](aws-https-proxy.md),
  section 9.
- **If the artifacts are already gone:** ECR still has the images. With the read-only profile,
  `aws ecr get-login-password --profile ev-readonly` piped to `skopeo login`, then
  `skopeo copy --preserve-digests` each `repository@digest` to an `oci-archive`. Not tried, and it cannot feed the GitHub
  rehearsal without giving GitHub AWS access, so do the first option.

**Release 3** (originals expire **2027-01-05 09:34 UTC**): `preserve-release.yml` now preserves Release 3 the same way,
into `release-3-images-preserved`, pinned in `preserve.py` to commit `2d8fb12` and to the publishing run's artifact; push
`aws-preserve/2`. The rehearsal falls back to that copy too. Release 2's copy (`aws-preserve/1`) is not touched.

A rebuild of the same commit is a different image and is never Release 2 or 3.

## 8. Evidence, saved off the instance as you go

| Evidence | Where it comes from |
|---|---|
| Manifests, digests, CI and release run IDs | the two manifest files and the GitHub releases |
| Startup timings, memory, disk, images, API check, data comparison | every `deploy.py` report, saved under `~/Desktop/marketplace-evidence/live/<run>/` |
| HTTPS | `certificate.py` output (redirect it to the same folder) |
| Checkout, upgrade and rollback behaviour | `demo.py` output (same) |
| Recovery scenarios | the rehearsal's `rehearsal-evidence` artifact; they are not run on AWS |
| Termination and cleanup | `teardown.py window` and `verify` output (same) |

`deploy.py` replaces account numbers and addresses before saving. The other outputs print neither credentials nor tokens;
`certificate.py` can show the address, so read files before publishing. Keep `demo-state.json` out of evidence: it holds
the synthetic passwords.

## 9. Security coverage

| Scanned | Not scanned |
|---|---|
| nine application images (ECR basic scan: OS packages); JARs (Grype, locally, 19 matches **unaccepted**) | the Ubuntu host's packages and `docker.io` |
| with the rehearsal: MySQL, Redis, Kafka, nginx, Certbot (Grype) | the rehearsal-only registry and Python images |

The infrastructure scan has not run. Its findings will need your decision; the job reports and accepts nothing.

## 10. Remaining gaps and risks

- The instance could run unprotected only if its boot script never runs and your machine dies before the schedule exists
  ([proxy document](aws-https-proxy.md), section 10). Unchanged.
- If your machine dies while a certificate is being issued, port 80 stays open until the security group is changed or
  deleted. Only challenge files are served there; `deploy.py` refuses to run while it is open;
  `certificate.py --close` removes it. Termination does not delete the group; teardown does.
- Unverified on AWS: Compose and Docker versions from the Ubuntu snapshot, the snap AWS CLI under systemd and Systems
  Manager, fetching from GitHub, ECR pulls, timings against the 40-minute budget.
