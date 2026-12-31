# EC2 host, network and automatic termination (Task 20)

> **Historical design record.** Written before the 2026-12-30 demonstration; statements below that something has not run describe that earlier time. What actually ran is in [aws-demo-evidence.md](aws-demo-evidence.md). All AWS resources it created were removed afterwards.

Region `us-east-2`.

| Label | Means |
|---|---|
| **implemented** | code or policy is in this repository |
| **tested** | offline tests with a stand-in AWS (`python3 scripts/deploy/test_deploy.py`) |
| **live** | observed read-only in the account on 2026-12-29 |
| **proposed** | design only |

## 1. What is already in Ohio (live)

| Item | Found |
|---|---|
| Default VPC | `172.31.0.0/16`, no IPv6 |
| Subnets | one default public subnet in each of `us-east-2a`, `2b`, `2c`; public IPv4 assigned at launch; 4091 free addresses each |
| Routing | one main route table: local, and `0.0.0.0/0` to an internet gateway |
| Network ACL | default, allows everything (not changed; the security group is the filter) |
| Security groups | only `default` (not used, not changed) |
| Instances, volumes, interfaces, Elastic IPs, NAT gateways, endpoints, key pairs, load balancers, schedules | none |
| `t4g.xlarge` (4 vCPU, 16 GiB, arm64) | offered in all three zones |
| Quota | 16 vCPUs of standard on-demand instances, 0 in use |
| EBS encryption by default | **off**, so encryption is requested explicitly |
| Systems Manager | no managed instance; default host management not configured |
| IAM | no instance profile; the only project role is `marketplace-gha-publish` |

**Never touched:** the S3 bucket and its objects outside `deployment/products/`, the default VPC, subnets, gateway, route
table, ACL and security group, account budgets, existing IAM users (including the Marketplace one), and anything without
this run's tags.

## 2. Design

```mermaid
flowchart TB
  owner([Owner: provision.py, MarketplaceProvision]) -->|RunInstances, CreateSchedule, SendCommand| aws
  user([Demo client, one /32]) -->|443| sg
  subgraph aws["us-east-2, default VPC"]
    sched[EventBridge Scheduler: one-time schedule] -->|minute 115: TerminateInstances| ec2
    sg{{temporary security group}} --> ec2
    subgraph ec2["t4g.xlarge, Ubuntu 24.04 arm64, 50 GiB encrypted gp3, public IPv4, no key pair"]
      guard[host timer: powers off at 110, or at 45 if unhealthy]
      stack[Docker Compose: proxy + nine services + MySQL, Kafka, Redis]
      ssm[SSM agent]
    end
  end
  ec2 -->|443 out| ecr[(ECR)]
  ec2 -->|443 out| apis[SSM, STS, S3, certificate authority]
```

| Setting (implemented, tested) | Value |
|---|---|
| Image | `ami-068ce966b6b27ec3a`, `ubuntu-noble-24.04-arm64-server-20261218`, Canonical |
| Type and credits | `t4g.xlarge`, `unlimited` |
| Root volume | 50 GiB gp3, encrypted (`aws/ebs`), delete on termination |
| Network | default subnet, public IPv4, no Elastic IP |
| Metadata | IMDSv2 required, hop limit 1, plus a `DOCKER-USER` drop rule on the host |
| Shutdown behaviour | terminate |
| Access | SSM only; no key pair, no port 22 |
| Tags | `Project=marketplace-temp`, `RunId`, `Name` on instance, volume, interface and security group |

### Image choice

| Candidate (all arm64, IMDSv2) | Docker and Compose | SSM agent / AWS CLI | Verdict |
|---|---|---|---|
| **Ubuntu 24.04** | both from the Ubuntu archive (`docker.io` 29.1.3, `docker-compose-v2` 2.40.3; the overlay needs 2.24) | agent preinstalled; CLI from the `aws-cli` snap | **chosen**: no hand-downloaded binary, same OS as the CI runners |
| Amazon Linux 2023 | Docker packaged; **no Compose plugin** in its repositories | both preinstalled | needs a binary from GitHub |
| Ubuntu 26.04 | not checked | not checked | image published the day of the check |
| ECS-optimized AL2023 | as AL2023 | as AL2023, plus an ECS agent | nothing gained |

The package versions are from packages.ubuntu.com; the installation on this image is **not yet run**. Packages come from
the Ubuntu snapshot service at `20261229T000000Z`. The `aws-cli` snap is not pinned.

## 3. Network exposure

**Default (`--access tunnel`): no inbound rule at all** ([proxy, section 12](aws-https-proxy.md)). The table and notes
below are for `--access public`, which has to be asked for.

| Port | From the internet | Notes |
|---|---|---|
| 443 | the owner's approved `/32` only | the only rule created at launch (tested) |
| 80 | **closed**; open to everyone only while a certificate is issued | `certificate.py`, Task 21 ([proxy](aws-https-proxy.md)) |
| 22 | closed | SSM Session Manager and Run Command |
| 8080–8088, 3306, 9092, 6379 | closed | the production overlay publishes no port |
| Out: 443, 80 | to anywhere | everything else outbound is removed |

- **Certificate (implemented, never issued):** Let's Encrypt issues IP-address certificates only with HTTP-01 or TLS-ALPN-01, from addresses it
  does not publish. `certificate.py` opens port 80 to `0.0.0.0/0`, issues, and closes it again. Rehearse against staging.
- **Outbound:** 443 for ECR (and its S3 layer downloads), SSM, STS, S3, the snapshot service, the snap store and the
  certificate authority; 80 for the Ubuntu mirrors. DNS and time use link-local services that security groups do not filter.
- The owner's address is given with `--allow-cidr`; no script looks it up.

## 4. Termination

All times are minutes after `LaunchTime` as EC2 reports it. Stop and start are never used.

| Minute | What happens | By |
|---|---|---|
| 0 | launch; schedule created next, before anything slow | `provision.py` |
| 45 | power off if `/var/lib/marketplace/healthy` is absent | host timer |
| 95 | save evidence, then `teardown.py window --apply` | owner |
| ~109 | `shutdown -P +108` set at first boot, as a second host path | cloud-init |
| 110 | power off | host timer |
| 115 | `TerminateInstances` | EventBridge Scheduler |
| 120 | `teardown.py verify` must report nothing left | owner |

**Host timer.** `marketplace-deadline.timer` runs `deadline.py` every minute. The launch time is read once from instance
metadata and written to `/var/lib/marketplace/deadline.json`, never rewritten, so a reboot cannot move a deadline and an
overdue host powers off within a minute. Unreadable metadata or record counts as expired.

**Schedule.** `at(launch + 115 min)` in UTC, flexible window off, up to 20 retries for an hour, deleted after completion,
its own role. It needs no host, laptop, GitHub or SSO session. There is no dead-letter queue, so a failed delivery is only
visible in CloudWatch metrics.

Only a verified first deployment creates the `healthy` marker ([conditions](aws-deployment-automation.md)); it names the launch,
and without it the instance ends at minute 45.

### Failure modes

| Failure | Outcome | State |
|---|---|---|
| Laptop dies between launch and schedule | host: guard installed first at boot; powers off at 45 | tested (order), not live |
| Schedule refused, or differs from the request | `provision.py` terminates the instance | tested |
| Answer to the launch request lost | instance found by client token and terminated | tested |
| Interrupted, terminal closed | abort path terminates | tested for interrupt |
| User data fails at any step | `trap` powers off, which terminates | not run on a host |
| Host timer not armed, or SSM never online | `provision.py` terminates after about 10 minutes | tested |
| Reboot | deadlines unchanged | tested |
| Shutdown behaviour, encryption, credits or volume not as requested | terminate | tested |
| Retry, or two terminals | same client token; other runs refused; record locked | tested |
| Termination itself fails | printed: terminate in the console now | tested |
| **Instance never runs user data and the laptop dies before the schedule** | **no automatic termination** | residual risk |
| **Host compromised or timer disabled, and the schedule missing or failed** | **no automatic termination** | residual risk |

**This is not a spending cap.** A forgotten instance costs about USD 0.24 an hour, so it passes the USD 5 budget in under
a day. Keep the EC2 console open and check at minute 120.

## 5. Permissions

| Principal | Files in `deploy/aws/iam/` | Can | Cannot |
|---|---|---|---|
| `marketplace-instance` | `instance-role.*` | pull the nine `marketplace/*-service` repositories, read `/marketplace/*`, assume the image role, run the SSM agent | push or delete images, any S3 action |
| `marketplace-catalog-images` | `catalog-images-role.*` | put and get under `deployment/products/` | anything else |
| `marketplace-scheduler` | `scheduler-role.*` | terminate instances tagged `Project=marketplace-temp` | anything else |
| `MarketplaceProvision` (owner) | `provisioner.permissions.json` | launch `t4g.xlarge` from the one image with IMDSv2, hop 1, encrypted gp3 ≤50 GiB; its security group; its schedule; Run Command on tagged instances; pass the two roles; terminate tagged instances | create IAM resources, other regions, spot |
| `MarketplaceTeardown` (owner) | `teardown.permissions.json` | terminate and delete tagged resources, delete schedules in the group, delete object versions under the prefix | launch, ECR, IAM, the bucket itself |
| `MarketplaceSecrets` (owner) | `secrets-provisioner.permissions.json` | create and delete parameters | read values, overwrite |

**Not enforceable in IAM**, so checked by the script after launch: CPU credit mode, shutdown behaviour, delete on
termination, instance count, and security group ports and addresses.

**Escalation to be aware of:** `MarketplaceProvision` can pass the instance role and run commands on the instance, so it can
read every parameter and assume the image role. Treat it as the deployment's administrator, and remove it afterwards.

Checked (live): IAM Access Analyzer reports no finding for the nine documents; 25 policy simulations gave the expected
allow or deny. The simulator does not test a whole `RunInstances` request, and these condition keys remain
**unverified**: `ec2:CreateAction`, `ssm:resourceTag`, and the group-scoped `aws:SourceArn` in the scheduler trust.

## 6. Commands

```sh
python3 scripts/deploy/provision.py plan                       # offline; prints a run ID
python3 scripts/deploy/provision.py check --profile P --account-id N
python3 scripts/deploy/provision.py apply --profile marketplace-provision --account-id N \
        --run-id R --apply                                     # creates resources; opens nothing
python3 scripts/deploy/teardown.py window --profile marketplace-teardown --account-id N --run-id R [--apply]
python3 scripts/deploy/teardown.py verify --profile P --account-id N --run-id R
python3 scripts/deploy/teardown.py final                       # prints the end-of-project checklist
```

Without `--apply`, `apply` and `window` change nothing. The default profile and credential environment variables are
refused. Each run's resource IDs and deadlines are kept in `~/.marketplace-runs/<run>.json`: no account ID, address or secret.
ECR images and parameters are not touched by `window`; parameters go with `provision_parameters.py delete`.

**After a partial failure:** run `teardown.py verify`, then `window --apply`; both can be repeated. A security group can
need a second attempt just after termination. A run that terminated cannot be resumed: `plan` a new one. If the chosen
zone has no capacity, start a new run with `--az us-east-2b`.

## 7. Owner steps later, in order

Do the steps in [runtime access](aws-runtime-access.md) section 5 first (two roles, `MarketplaceSecrets`). Replace
`ACCOUNT_ID` and, in the provisioner policy, `VPC_ID` (the default VPC) in what you paste.

1. IAM, Roles, Create role, custom trust `scheduler-role.trust.json`: `marketplace-scheduler`, inline
   `scheduler-role.permissions.json`, tag `Project=marketplace-temp`.
2. EventBridge, Scheduler, Schedule groups: create `marketplace-temp`.
3. IAM Identity Center: permission sets `MarketplaceProvision` (`provisioner.permissions.json`) and `MarketplaceTeardown`
   (`teardown.permissions.json`), assigned to your user; `aws configure sso` for `marketplace-provision` and
   `marketplace-teardown`.
4. `provision.py check` with the new profile: it must report all preconditions met.
5. Before any real window: a passing full-stack rehearsal ([automation](aws-deployment-automation.md), section 6).

If the machine running `apply` is lost, use the console procedure in [the proxy document](aws-https-proxy.md), section 10.

## 8. Cost of one window

| Item | USD |
|---|---|
| `t4g.xlarge`, 2 h at 0.1344 | 0.27 |
| CPU surplus credits, worst case | 0.19 |
| 50 GiB gp3 and public IPv4, 2 h | 0.02 |
| Data out under 1 GB | up to 0.09 |
| Scheduler, Run Command, standard parameters | about 0 |
| **One window** | **about 0.6** |
| ECR, two releases, per month until deleted | 0.29 to 0.39 |

Prices are those in the deployment plan, not re-checked; tax excluded. Several aborted attempts still fit USD 5.

## 9. Release 3

The Dockerfile layer change and the `platformRelease` query are implemented (not released):
[deployment automation](aws-deployment-automation.md), section 5.
