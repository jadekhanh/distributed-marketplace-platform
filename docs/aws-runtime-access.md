# AWS runtime access: S3, credentials, secrets, roles

> **Historical design record.** Written before the 2026-12-30 demonstration; statements below that something has not run describe that earlier time. What actually ran is in [aws-demo-evidence.md](aws-demo-evidence.md). All AWS resources it created were removed afterwards.

Preparation for the two-hour demonstration deployment (Task 19B). Region `us-east-2`. `ACCOUNT_ID` is a placeholder in every policy file.

## 1. Existing bucket

`jade-and-plushies-gang-marketplace` was inspected read-only on 2026-12-29. What the design relies on:

| Setting | State | Consequence |
|---|---|---|
| Public Access Block (bucket) | all four on; no bucket policy | objects are private; presigned URLs still work. **No bucket change is needed** |
| Object Ownership | bucket owner enforced (ACLs off) | uploads send no ACL; no ACL permission is needed |
| Default encryption | SSE-S3 (AES256); SSE-C blocked | no KMS permission is needed |
| Versioning | **enabled** | removing a demonstration object needs its versions deleted, or it stays stored |
| Lifecycle, CORS | none | images load through `<img>`, which needs no CORS; a browser script reading image bytes would |
| `deployment/` | empty, no versions or delete markers | everything that appears there is this project's |

## 2. Roles

```mermaid
flowchart LR
  subgraph EC2["EC2 host (instance profile: marketplace-instance)"]
    timer["systemd timer, root"] -->|sts:AssumeRole| img["role marketplace-catalog-images"]
    timer -->|writes| file[["/run/marketplace/aws/credentials (tmpfs)"]]
    file -->|read-only mount| catalog["catalog-service container"]
    others["other containers"]
  end
  catalog -->|PutObject, presigned GET| s3[("S3 deployment/products/")]
  others -.->|IMDS blocked| imds["169.254.169.254"]
```

| Role or set | Files in `deploy/aws/iam/` | Allows |
|---|---|---|
| `marketplace-instance` (EC2) | `instance-role.trust.json`, `instance-role.permissions.json` | pull the nine ECR repositories; read `/marketplace/*` parameters; assume the image role; SSM agent |
| `marketplace-catalog-images` | `catalog-images-role.trust.json`, `catalog-images-role.permissions.json` | `s3:PutObject`, `s3:GetObject` on `deployment/products/*`. Nothing else |
| permission set `MarketplaceSecrets` (owner) | `secrets-provisioner.permissions.json` | create and delete `/marketplace/*` parameters, with overwriting denied; list parameter names. Cannot read values |

- **Do not attach `AmazonSSMManagedInstanceCore`.** Its current version (v2) allows `ssm:GetParameter` and `ssm:GetParameters`
  on `*`, so the host could read every parameter in the account. The instance policy lists the agent's actions without them.
- `ecr:GetAuthorizationToken`, the agent actions and `ssm:DescribeParameters` do not support a narrower resource.
- The GitHub publishing role is separate and unchanged.
- The overwrite deny uses the `ssm:Overwrite` condition key. It was added after the simulation below and is
  **unverified**: check it with step 4 of the owner steps.
- SecureString parameters use the AWS managed key `aws/ssm`, whose key policy permits use through Parameter Store, so no
  `kms` statement is added. **Unverified until the first real read.**

Checked on 2026-12-29, before the overwrite deny was added: IAM Access Analyzer reports no finding for the five documents; the policy simulator allows the two
object actions inside the prefix and denies them outside it, denies delete, ACL, version reads and listing, and denies
the instance role any S3 action and parameters outside `/marketplace/`.

## 3. Credential delivery

**Chosen: the host renews a credentials file.** Every 15 minutes `scripts/deploy/refresh_credentials.py`
(units in `deploy/aws/systemd/`) assumes the image role for one hour and renames a new file over
`/run/marketplace/aws/credentials` (mode 400, UID 10001, in a directory owned by root that the container's group can
only read). `docker-compose.aws.yml` mounts that directory read-only into
catalog-service only and sets `AWS_SHARED_CREDENTIALS_FILE`.

| Alternative | Why not |
|---|---|
| instance role for the containers (IMDS hop limit 2) | every container would get the same permissions |
| local credential endpoint (`AWS_CONTAINER_CREDENTIALS_FULL_URI`) | another long-running service to secure |
| IAM Roles Anywhere | needs a certificate authority |
| IAM user access key | long-lived; ruled out |

- **Reload without restart is verified** with the application's SDK (2.31.70) and `S3Config`: `CredentialRotationTest`
  replaces the file and the next signature uses the new credentials.
- **Renewal fails:** the previous file stays. With one-hour sessions renewed every 15 minutes, at least 45 minutes remain
  when renewals start failing. After expiry uploads answer 503 and image URLs are refused by S3; the rest of the
  catalog works. See `journalctl -u marketplace-aws-credentials`.
- **Verified on this machine** (Docker Desktop's Linux VM, the built catalog image): with the credential directory
  bind-mounted read-only and `refresh_credentials.py` run as root against a stand-in AWS CLI, the running application
  signed with each renewed credential without restarting; a failed renewal left the previous file in use; the file was
  mode 400 for UID 10001 in a root-owned directory; the application log held no credential or signed URL.
- **Needs the real instance:** the systemd timer, assume-role with the instance profile, the IMDS block, and S3
  accepting the signatures.
- **File missing:** catalog-service still starts; uploads answer 503.
- **URL lifetime:** 10 minutes, or less if the signing credentials expire first.
- One hour is the maximum, because the instance role assuming another role is role chaining.

### Blocking IMDS for containers (applied by the host's first-boot script, [infrastructure](aws-ec2-infrastructure.md))

1. Launch with IMDSv2 required, **hop limit 1**, IPv6 metadata endpoint off.
2. Second layer on the host: `iptables -I DOCKER-USER -d 169.254.169.254/32 -j DROP`.
3. `scripts/deploy/check_aws_compose.py` refuses host networking, privileged containers, added capabilities and the Docker
   socket in the Compose model, any of which would get around the block.

Root on the host can use the instance role and read every secret. This design separates containers, not a compromised host.

## 4. Secrets

25 `SecureString` parameters, standard tier. `scripts/deploy/parameters.py` is the list; a test requires it to match the
required secrets of `docker-compose.yml`.

| Parameter | Compose variable | Used by |
|---|---|---|
| `/marketplace/mysql/root-password` | `MYSQL_ROOT_PASSWORD` | MySQL only |
| `/marketplace/mysql/<service>/app-password` (9) | `MYSQL_<SERVICE>_APP_PASSWORD` | MySQL, that service |
| `/marketplace/mysql/<service>/migration-password` (9) | `MYSQL_<SERVICE>_MIGRATION_PASSWORD` | MySQL, that service |
| `/marketplace/jwt/signing-key` | `JWT_SECRET` | all nine services |
| `/marketplace/internal-auth/<caller>-service` (5: cart, catalog, order, review, seller) | `INTERNAL_AUTH_KEY_<CALLER>_SERVICE` | the caller and those it calls |

- **Not secrets:** region, bucket, image references, `KAFKA_CLUSTER_ID`. **No password exists** for Redis or Kafka;
  both rely on publishing no port. The seeded administrator row has no usable password.
- **Also secret, not in Parameter Store:** the HTTPS private key, created on the host by the proxy (Task 21).
- **Generation:** `provision_parameters.py create` makes each value in memory (`secrets.token_urlsafe(48)`), passes it to
  the CLI through a mode-600 temporary file, never prints it and never overwrites. That temporary file is on the owner's disk for the duration of one call.
  Leave the CLI's `cli_history` setting off, which is the default: it would record the request.
- **Delivery:** `render_env.py` writes `/run/marketplace/env/secrets.env` (mode 600 in a mode-700 directory; it refuses
  any place outside `/run`, which is held in memory), used as a Compose `--env-file`. No application change. Each container gets only the variables its Compose entry names: MySQL the 19
  database passwords, an application service its own two and at most five other secrets (the JWT key and
  internal keys), Redis and Kafka none. `check_aws_compose.py` checks this. Anyone with root or Docker access on the host can read the values
  (`docker inspect`).
- **Rotation:** none planned for a two-hour deployment. MySQL passwords apply only to an empty data directory
  (otherwise `ALTER USER`); a new JWT key signs out everyone; a new internal key needs caller and callees restarted.

## 5. Owner steps, in order

No step changes the bucket or an existing IAM resource. Replace `ACCOUNT_ID` in the text you paste.

1. IAM, Roles, Create role: trusted service EC2, name `marketplace-instance`, tag `Project=marketplace-temp`. Attach **no**
   managed policy. Then add `instance-role.permissions.json` as an inline policy.
2. IAM, Roles, Create role: custom trust policy `catalog-images-role.trust.json`, name `marketplace-catalog-images`, same tag,
   inline policy `catalog-images-role.permissions.json`. (Step 1 must be first: the trust names that role.)
3. IAM Identity Center: permission set `MarketplaceSecrets` with inline policy `secrets-provisioner.permissions.json`,
   assigned to your user. Then `aws configure sso --profile marketplace-secrets`.
4. `python3 scripts/deploy/provision_parameters.py create --profile marketplace-secrets` (lists names, calls nothing),
   then again with `--apply`. Then run it with `--apply` once more: every name must report `kept`.
5. Systems Manager, Parameter Store: check that 25 names exist under `/marketplace/`. Do not reveal values.

Steps 4 and 5 can wait until shortly before the launch.

## 6. Validation during the deployment

Synthetic images and accounts only. None of this has been run against AWS.

| # | Check | Expected |
|---|---|---|
| 1 | Seller A uploads a generated PNG to their product | 200; key under `deployment/products/<id>/`; `object_key` stored |
| 2 | Fetch the returned URL | 200, same bytes |
| 3 | Same URL without its query string | 403 |
| 4 | Seller B uploads to A's product; B puts A's object URL on their own product | 403; validation error |
| 5 | With `AWS_S3_PRESIGNED_URL_TTL=PT1M`, fetch after 70 seconds | 403, expired; a new product query works |
| 6 | Start the renewal unit again, upload and fetch, without restarting catalog | 200; the URL carries a different security token |
| 7 | From the host with the image role: put an object outside the prefix; delete inside it | `AccessDenied` |
| 8 | From another container: `curl -m 3 http://169.254.169.254/` | no answer |
| 9 | Stop MySQL during an upload | error; the log names the orphaned key, if the upload reached S3 |
| 10 | As `MarketplaceSecrets`: `aws ssm put-parameter --overwrite` on `/marketplace/jwt/signing-key` with a dummy value | `AccessDenied`. If it succeeds, the value is replaced: delete and recreate the parameters |

**Cleanup.** `deployment/` was empty, so: S3 console, the bucket, prefix `deployment/products/`, **Show versions**, delete
every version and delete marker there. Touch nothing else. Object versions outside `deployment/` must be as
they were before. The application cannot delete, and no lifecycle rule is added.

## 7. Teardown inventory

| Item | Action |
|---|---|
| 25 parameters under `/marketplace/` | `provision_parameters.py delete --profile marketplace-secrets --apply` |
| Object versions under `deployment/products/` | delete as above |
| Roles `marketplace-instance` (and its instance profile), `marketplace-catalog-images` | delete, after the instance is terminated |
| Permission set `MarketplaceSecrets`, its assignment and the local profile | remove |
| Bucket, its other objects and settings, `aws/ssm` key | **keep** |

## 8. Cost

Standard parameters, standard throughput and IAM have no charge. KMS requests for `aws/ssm` are billed per use
(published: USD 0.03 per 10,000, with a monthly free allowance); S3 requests and a few small images cost fractions of a
cent. Expected for everything here: under USD 0.01. EC2, storage and ECR are costed in the deployment plan.
