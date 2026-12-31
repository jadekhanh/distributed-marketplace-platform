# AWS demonstration evidence

A sanitized summary of the one live deployment. Account and resource identifiers, raw logs and credentials are not included.

**2026-12-30, `us-east-2`, source commit `5f17a58`.** One `t4g.xlarge` (ARM64), reached only through a Session Manager tunnel: no inbound rules, no SSH key, synthetic data only. Termination was requested 17 minutes after launch. Nothing is running now.

Everything here describes commit `5f17a58`. Changes made afterwards have been verified locally and in CI, **not** on AWS.

## Live timeline (UTC)

| Time | Event |
|---|---|
| 19:30:32 | Launch; termination schedule verified within the first minute |
| 19:35:58 | Release 2 healthy |
| 19:36 | Tunnel, private-CA HTTPS, checkout, S3 upload |
| 19:37–19:38 | Host checks, presigned retrieval, credential rotation |
| 19:38–19:39 | Payment-service outage and recovery |
| 19:42:30 | Upgrade to Release 3 finished |
| 19:46:13 | Rollback to Release 2 finished |
| 19:47:36 | Terminate requested |
| 19:48:13 | Teardown complete |

## Live results (all passed)

- Release 2 deployed from ECR by pinned digest.
- HTTPS over the tunnel verified with the run's certificate authority and failed without it.
- Checkout confirmed through the saga.
- Real S3 upload; a presigned read worked and an unsigned read was refused.
- Credentials rotated without a restart; instance metadata was blocked from every container and only catalog-service held S3 credentials.
- With payment-service stopped an order stayed `PROCESSING`; after restart it was `CONFIRMED`, and replaying the idempotency key returned the same order.
- Upgrade to Release 3 and rollback to Release 2: 37 tables and 18 consumer offsets unchanged, all 4 orders verified.
- Teardown: instance terminated; no volume, network interface, security group, schedule, Elastic IP or demo object left. The pre-existing S3 objects matched the baseline.

The later permanent cleanup removed the parameters, ECR repositories and images, deployment roles and permission sets, and was checked with a read-only role. The estimated cost for the whole project was under USD 0.15 (an estimate, not a billing statement).

## Rehearsal on a CI runner (ARM64, S3 simulated)

The same commit passed:

- 28 of 28 checkout checks, including duplicate requests, independent database evidence and authorization refusals.
- Nine failure scenarios: broker outage, service killed with an unpublished event, cancellation while payment was down, declined payment, cancellation after confirmation, duplicate delivery, missing inventory record, insufficient stock, and a final invariant check.
- A forced upgrade failure, after which the previous release was restored automatically in 227 s.

CI for that commit ran 514 tests (391 Surefire, 123 Failsafe) with no failures, errors or skips.

## CloudWatch

EC2 basic monitoring gives one point per five minutes, so each graph has **four points**. The lines between them are drawn by the console and are not measurements. The first period includes boot, package installation and image pulls; the 19:40 period overlaps the upgrade. These show resource use during a short functional run; **they are not a load test**.

![CPU utilization](images/cloudwatch-cpu-utilization.png)

![Network traffic](images/cloudwatch-network-traffic.png)

![Disk I/O](images/cloudwatch-disk-io.png)

## Limits of this evidence

- One live recovery scenario, run with a one-off script that is not in the repository. The other failure scenarios and the automatic restore were shown only in the rehearsal.
- The rollback was commanded by hand; it was not triggered automatically on AWS.
- Both termination timers were armed, but neither fired: teardown was run by hand.
- One host: no high availability, and no behaviour under load.
- Security findings, including 7 critical and 5 high matches in Java libraries and further findings in the Kafka, Redis, MySQL and nginx images, were accepted only for this private demonstration.
- The release manifests in `deploy/aws/releases/` name images that have since been deleted.
