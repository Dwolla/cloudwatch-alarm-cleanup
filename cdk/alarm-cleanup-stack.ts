import * as path from "path";
import * as cdk from "aws-cdk-lib";
import {
  aws_cloudwatch as cloudwatch,
  aws_cloudwatch_actions as cloudwatchActions,
  aws_ec2 as ec2,
  aws_events as events,
  aws_events_targets as targets,
  aws_iam as iam,
  aws_lambda as lambda,
  aws_logs as logs,
  aws_s3 as s3,
  aws_sns as sns,
} from "aws-cdk-lib";
import { Construct } from "constructs";
import { Deployment } from "./deployments";

const defaultAssetPath = path.join(
  __dirname,
  "../app/target/universal/cloudwatch-alarm-cleanup.zip",
);

// Names the Serverless-made production stack already has; the takeover keeps them so nothing is replaced.
const liveFunctionName = "cloudwatch-alarm-cleanup-production-RemoveCloudWatchAlarms";
const liveRuleName = "cloudwatch-alarm-cleanup-ead34d401f84c0a03a5a1c415c14d1c4-rule-1";
const liveDescription = "Lambda to remove CloudWatch Alarms when an EC2 instance is terminated";

export interface AlarmCleanupStackProps extends cdk.StackProps {
  deployment: Deployment;
  /** Zip built by `sbt app/Universal/packageBin`. */
  assetPath?: string;
}

export class AlarmCleanupStack extends cdk.Stack {
  constructor(scope: Construct, id: string, props: AlarmCleanupStackProps) {
    const { deployment, assetPath, ...stackProps } = props;
    super(scope, id, {
      ...stackProps,
      stackName: deployment.stackName,
      ...(deployment.takeover
        ? { description: liveDescription, tags: { STAGE: "production" } }
        : {}),
    });
    const takeover = deployment.takeover;

    const vpc =
      deployment.network.kind === "imports"
        ? ec2.Vpc.fromVpcAttributes(this, "Vpc", {
            vpcId: cdk.Fn.importValue("AdminVpcId"),
            // Only the VPC id reaches the template; the subnets below are imported by id.
            availabilityZones: ["unused"],
          })
        : ec2.Vpc.fromVpcAttributes(this, "Vpc", {
            vpcId: deployment.network.vpcId,
            availabilityZones: ["unused"],
          });
    const subnetIds =
      deployment.network.kind === "imports"
        ? cdk.Fn.split(",", cdk.Fn.importValue("AdminVpcInternalSubnets"), 3)
        : deployment.network.subnetIds;
    const subnets = subnetIds.map((subnetId, i) => {
      const subnet = ec2.Subnet.fromSubnetId(this, `Subnet${i}`, subnetId);
      cdk.Annotations.of(subnet).acknowledgeWarning(
        "@aws-cdk/aws-ec2:noSubnetRouteTableId",
        "The stack only places the function in these subnets and never reads their route tables",
      );
      return subnet;
    });

    const securityGroup = new ec2.SecurityGroup(this, "SecurityGroup", {
      vpc,
      description: "CloudWatch alarm cleanup: outbound HTTPS only",
      allowAllOutbound: false,
    });
    securityGroup.addEgressRule(
      ec2.Peer.anyIpv4(),
      ec2.Port.tcp(443),
      "HTTPS to the CloudWatch, EC2, and telemetry endpoints",
    );

    const logGroup = new logs.LogGroup(this, "LogGroup", {
      ...(takeover ? { logGroupName: `/aws/lambda/${liveFunctionName}` } : {}),
      retention: logs.RetentionDays.ONE_MONTH,
      // The e2e stack is throwaway; production's log group is the live one and keeps CDK's default (retain).
      ...(takeover ? {} : { removalPolicy: cdk.RemovalPolicy.DESTROY }),
    });

    // The inline policy covers the alarm and instance calls and this stack's log group only; the managed policy gives the
    // network interface access a VPC-attached function needs.
    const role = new iam.Role(this, "Role", {
      assumedBy: new iam.ServicePrincipal("lambda.amazonaws.com"),
      path: "/",
      managedPolicies: [
        iam.ManagedPolicy.fromAwsManagedPolicyName("service-role/AWSLambdaVPCAccessExecutionRole"),
      ],
      inlinePolicies: {
        lambda: new iam.PolicyDocument({
          statements: [
            new iam.PolicyStatement({
              actions: [
                "cloudwatch:DescribeAlarms",
                "cloudwatch:SetAlarmState",
                "cloudwatch:DeleteAlarms",
                "ec2:DescribeInstances",
              ],
              resources: ["*"],
            }),
            new iam.PolicyStatement({
              actions: ["logs:CreateLogStream", "logs:PutLogEvents"],
              resources: [logGroup.logGroupArn],
            }),
          ],
        }),
      },
    });

    const fn = new lambda.Function(this, "Function", {
      ...(takeover ? { functionName: liveFunctionName } : {}),
      runtime: lambda.Runtime.JAVA_25,
      handler: "com.dwolla.alarmcleanup.Handler",
      code: lambda.Code.fromAsset(assetPath ?? defaultAssetPath),
      memorySize: 1024,
      timeout: cdk.Duration.minutes(2),
      // Two runs at once would race to delete the same alarms.
      reservedConcurrentExecutions: 1,
      maxEventAge: cdk.Duration.hours(6),
      retryAttempts: 2,
      role,
      logGroup,
      // MDC fields (alarm_name, instance_id) appear only in the JSON format.
      loggingFormat: lambda.LoggingFormat.JSON,
      applicationLogLevelV2: lambda.ApplicationLogLevel.INFO,
      systemLogLevelV2: lambda.SystemLogLevel.INFO,
      vpc,
      vpcSubnets: { subnets },
      securityGroups: [securityGroup],
      environment: {
        SWEEP_MIN_ALARM_AGE: deployment.sweepMinAlarmAge,
        // otel4s's IOLocal context storage throws at startup without fiber context tracking.
        JAVA_TOOL_OPTIONS: "-Dcats.effect.trackFiberContext=true",
        OTEL_TRACES_EXPORTER: "none",
        OTEL_METRICS_EXPORTER: "none",
        OTEL_LOGS_EXPORTER: "none",
      },
    });

    const terminationRule = new events.Rule(this, "InstanceTerminated", {
      ...(takeover ? { ruleName: liveRuleName } : {}),
      eventPattern: {
        source: ["aws.autoscaling"],
        detailType: ["EC2 Instance Terminate Successful"],
      },
      targets: [new targets.LambdaFunction(fn)],
    });

    if (deployment.hourlySweep) {
      new events.Rule(this, "HourlySweep", {
        schedule: events.Schedule.rate(cdk.Duration.hours(1)),
        targets: [new targets.LambdaFunction(fn)],
      });
    }

    new logs.MetricFilter(this, "SweepsCompletedFilter", {
      logGroup,
      filterPattern: logs.FilterPattern.literal('{ $.message = "sweep completed" }'),
      metricNamespace: "CloudWatchAlarmCleanup",
      metricName: "SweepsCompleted",
      metricValue: "1",
    });

    // Missing data leaves the state alone, so a failure repeated every hour notifies once, when the state changes.
    const errorsAlarm = new cloudwatch.Alarm(this, "ErrorsAlarm", {
      metric: fn.metricErrors({ period: cdk.Duration.minutes(5), statistic: "Sum" }),
      threshold: 1,
      evaluationPeriods: 1,
      comparisonOperator: cloudwatch.ComparisonOperator.GREATER_THAN_OR_EQUAL_TO_THRESHOLD,
      treatMissingData: cloudwatch.TreatMissingData.IGNORE,
      alarmDescription: "CloudWatch alarm cleanup Lambda reported an error",
    });

    // A stopped schedule produces no errors, only silence; no completed sweep in three hours is itself an alarm.
    const noSweepAlarm = new cloudwatch.Alarm(this, "NoSweepAlarm", {
      metric: new cloudwatch.Metric({
        namespace: "CloudWatchAlarmCleanup",
        metricName: "SweepsCompleted",
        period: cdk.Duration.hours(3),
        statistic: "Sum",
      }),
      threshold: 1,
      evaluationPeriods: 1,
      comparisonOperator: cloudwatch.ComparisonOperator.LESS_THAN_THRESHOLD,
      treatMissingData: cloudwatch.TreatMissingData.BREACHING,
      alarmDescription: "CloudWatch alarm cleanup has not completed a sweep in three hours",
    });

    if (deployment.alarmTopicName !== undefined) {
      const topic = sns.Topic.fromTopicArn(
        this,
        "AlarmTopic",
        `arn:${this.partition}:sns:${this.region}:${this.account}:${deployment.alarmTopicName}`,
      );
      errorsAlarm.addAlarmAction(new cloudwatchActions.SnsAction(topic));
      noSweepAlarm.addAlarmAction(new cloudwatchActions.SnsAction(topic));
    }

    if (takeover) {
      this.pinLiveResources(fn, role, logGroup, terminationRule);
    }
  }

  /** Gives the resources the Serverless stack already has their live logical IDs, names, and the bucket Serverless made. */
  private pinLiveResources(
    fn: lambda.Function,
    role: iam.Role,
    logGroup: logs.LogGroup,
    terminationRule: events.Rule,
  ): void {
    (fn.node.defaultChild as lambda.CfnFunction).overrideLogicalId("RemoveCloudWatchAlarmsLambdaFunction");
    (logGroup.node.defaultChild as logs.CfnLogGroup).overrideLogicalId("RemoveCloudWatchAlarmsLogGroup");
    (terminationRule.node.defaultChild as events.CfnRule).overrideLogicalId(
      "CloudwatchalarmcleanupproductionRemoveCloudWatchAlarmsrule1EventBridgeRule",
    );

    const cfnRole = role.node.defaultChild as iam.CfnRole;
    cfnRole.overrideLogicalId("IamRoleLambdaExecution");
    // Written as the live template has them: CDK would fold the literal parts of a Fn::Join into one string.
    cfnRole.addPropertyOverride("RoleName", {
      "Fn::Join": ["-", ["cloudwatch-alarm-cleanup", "production", { Ref: "AWS::Region" }, "lambdaRole"]],
    });
    cfnRole.addPropertyOverride("Policies.0.PolicyName", {
      "Fn::Join": ["-", ["cloudwatch-alarm-cleanup", "production", "lambda"]],
    });

    // Serverless keeps its deployment artifacts here; it stays, and is kept, so the takeover deletes nothing.
    const bucket = new s3.CfnBucket(this, "ServerlessDeploymentBucket", {
      bucketEncryption: {
        serverSideEncryptionConfiguration: [
          { serverSideEncryptionByDefault: { sseAlgorithm: "AES256" } },
        ],
      },
    });
    bucket.overrideLogicalId("ServerlessDeploymentBucket");
    bucket.cfnOptions.deletionPolicy = cdk.CfnDeletionPolicy.RETAIN;
    bucket.cfnOptions.updateReplacePolicy = cdk.CfnDeletionPolicy.RETAIN;

    const bucketArn = (suffix: string[]) =>
      cdk.Fn.join("", ["arn:", cdk.Aws.PARTITION, ":s3:::", bucket.ref, ...suffix]);
    const bucketPolicy = new s3.CfnBucketPolicy(this, "ServerlessDeploymentBucketPolicy", {
      bucket: bucket.ref,
      policyDocument: {
        Statement: [
          {
            Action: "s3:*",
            Effect: "Deny",
            Principal: "*",
            Resource: [bucketArn(["/*"]), bucketArn([])],
            Condition: { Bool: { "aws:SecureTransport": false } },
          },
        ],
      },
    });
    bucketPolicy.overrideLogicalId("ServerlessDeploymentBucketPolicy");
    bucketPolicy.cfnOptions.deletionPolicy = cdk.CfnDeletionPolicy.RETAIN;
    bucketPolicy.cfnOptions.updateReplacePolicy = cdk.CfnDeletionPolicy.RETAIN;
  }
}
