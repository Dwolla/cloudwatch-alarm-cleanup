# CloudWatch Alarm Cleanup

[![Dwolla/cloudwatch-alarm-cleanup CI](https://github.com/Dwolla/cloudwatch-alarm-cleanup/actions/workflows/ci.yml/badge.svg)](https://github.com/Dwolla/cloudwatch-alarm-cleanup/actions/workflows/ci.yml)
[![license](https://img.shields.io/github/license/Dwolla/cloudwatch-alarm-cleanup.svg?style=flat-square)](LICENSE.txt)

An [AWS Lambda](https://aws.amazon.com/lambda/) function that removes the CloudWatch alarms left behind by EC2 instances that no longer exist. It is written in Scala 3 for the Java 25 runtime with [feral](https://github.com/typelevel/feral), [Smithy4s](https://disneystreaming.github.io/smithy4s/), and [otel4s](https://typelevel.org/otel4s/), and it is deployed with the AWS CDK.

## What it does

The function considers every metric alarm that has an `InstanceId` dimension. It runs for two kinds of event, and logs and fails on any other event.

- **Termination.** An EventBridge rule sends the Auto Scaling `EC2 Instance Terminate Successful` event. The function deletes every alarm whose `InstanceId` dimension names the terminated instance.
- **Hourly sweep.** An EventBridge schedule sends a `Scheduled Event` once an hour. The function looks up the instances behind the alarms and deletes the alarms of instances that EC2 does not report or reports as terminated. This catches alarms that a termination event missed, and alarms for instances that were not in an Auto Scaling group. A sweep leaves alone:
  - alarms in AWS service namespaces,
  - alarms whose `InstanceId` is not an EC2 instance ID,
  - alarms whose configuration changed less than `SWEEP_MIN_ALARM_AGE` ago, and
  - alarms of instances that still exist, including stopped ones.

### Why each alarm is set to OK first

For each alarm, the function sets the state to `OK` and only then deletes it, in batches of at most 100 (the `DeleteAlarms` limit). Setting an alarm to `OK` runs its OK actions, so whatever its ALARM action opened (an incident or a notification, say) is resolved rather than left open after the alarm disappears. A failure on one alarm or batch is reported and does not stop the rest; each finished batch is progress that survives a timeout.

### Configuration

| Environment variable | Meaning |
| --- | --- |
| `AWS_REGION` | Region of the CloudWatch and EC2 clients (set by Lambda). |
| `SWEEP_MIN_ALARM_AGE` | ISO-8601 duration, for example `PT1H`. A sweep skips alarms whose configuration changed more recently. |

A missing or malformed variable fails the function at start, naming every fault at once. AWS calls that are throttled are retried with jittered exponential backoff (`RetryPolicy`: up to 8 attempts, a 200 ms base, and a 5 s cap).

### Telemetry

Traces, metrics, and logs go through otel4s. The metrics are:

| Metric | Meaning |
| --- | --- |
| `alarm_cleanup.alarms.removed` | Alarms resolved and deleted. |
| `alarm_cleanup.alarms.failed` | Alarms that could not be resolved or deleted. |
| `alarm_cleanup.sweep.orphaned_instances` | Instances a sweep found gone. |
| `alarm_cleanup.aws.throttle_retries` | AWS calls retried after throttling. |

The first three carry an `alarm_cleanup.trigger` attribute; the last carries the AWS operation as `rpc.method`.

The CDK stack currently sets the OTel traces, metrics, and logs exporters to `none`, so none of this is exported until an OTLP endpoint and exporters are configured for the function. The function's ordinary JSON logs still go to CloudWatch Logs.

The stack also creates two alarms that do not depend on the OTel export. `ErrorsAlarm` watches the Lambda `Errors` metric. `NoSweepAlarm` watches `SweepsCompleted`, a metric derived by a log metric filter from the `sweep completed` log line, and fires when no sweep completes in three hours.

## Layout

- `core/` is the pure logic: the trigger types and event recognition, the alarm and instance models, and the selection rules.
- `app/` is the Lambda: the handler, settings, the cleanup, the Smithy4s AWS clients, and telemetry.
- `cdk/` is the TypeScript CDK app.
- `scripts/` holds the canonical check and the end-to-end test.

## Build and test

You need Java 25, sbt, and the Node version pinned in `.nvmrc` (use `nvm use`).

```
scripts/check
```

`scripts/check` is the canonical check. It checks formatting (`scalafmtCheckAll`), runs every Scala test, builds the Lambda zip (`app/Universal/packageBin`, which produces `app/target/universal/cloudwatch-alarm-cleanup.zip`), then runs `npm ci`, `npm test`, and `npx tsc --noEmit` in `cdk/`. It prints `OK: all checks passed` on success and writes full logs to `target/check-logs`. CI (`.github/workflows/ci.yml`) runs the same steps.

## End-to-end test

`scripts/end-to-end` deploys a throwaway `e2e` stack to a real AWS account and proves three behaviors: the sweep removes the alarm of an instance that never existed, a real Auto Scaling termination removes the alarm of the terminated instance, and the sweep leaves the alarm of a stopped instance alone. In the first two, it also asserts that the alarm's history shows a state update to `OK`. It then tears everything down and fails if anything is left.

Run it only in a sandbox account. The deployed function sweeps every alarm in the account, so the script refuses to run if any alarm with an `InstanceId` dimension already exists. Pass your own AWS profile, a VPC, and subnets (the subnets must route to a NAT gateway, because the function reaches AWS over HTTPS):

```
scripts/end-to-end --profile <aws profile> --vpc-id <vpc> --subnet-ids <subnet,subnet,...>
```

Add `--check` to run only the read-only prerequisite checks and a local `cdk synth`. You need the AWS CLI v2, `jq`, Node, sbt, and credentials for the sandbox account. A run costs well under $1. It takes about 35 minutes, most of it teardown: AWS needs about 20 minutes to release a VPC-attached function's network interfaces before the stack's security group can be deleted. The header of the script documents each step.

## Deploy

The CDK app takes a `deployment` context value.

- `production` is the long-lived stack. It adopts the stack that the previous Serverless version created (pinned logical IDs and names, and the old deployment bucket retained), runs the hourly sweep, and notifies a topic when its own alarms fire.
- `e2e` is the throwaway stack for the end-to-end test. It needs `-c vpcId=<vpc> -c subnetIds=<subnet,subnet,...>`, runs no schedule, and uses `SWEEP_MIN_ALARM_AGE=PT0S`.

Build the zip first (`scripts/check` does), then:

```
cd cdk
npm ci
npx cdk diff -c deployment=production
npx cdk deploy -c deployment=production
```

Review the diff before deploying. Production is deployed by the `deployProd` stage of `.dwollaci.yml`, which runs `npm ci`, `npm run build`, `npm test`, and `cdk deploy -c deployment=production` on the Node version from `.nvmrc`.
