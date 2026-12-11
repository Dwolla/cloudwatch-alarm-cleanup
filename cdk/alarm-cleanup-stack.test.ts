import * as fs from "fs";
import * as os from "os";
import * as path from "path";
import { spawnSync } from "child_process";
import { App } from "aws-cdk-lib";
import { Annotations, Match, Template } from "aws-cdk-lib/assertions";
import { AlarmCleanupStack } from "./alarm-cleanup-stack";
import { Deployment, e2e, production, stackEnvironment } from "./deployments";

const standInZip = (): string => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "alarm-cleanup-test-"));
  const zip = path.join(dir, "cloudwatch-alarm-cleanup.zip");
  fs.writeFileSync(zip, "not a real zip; only the asset hash matters here");
  return zip;
};

const synth = (deployment: Deployment): Template => {
  const app = new App();
  const stack = new AlarmCleanupStack(app, deployment.stackName, {
    deployment,
    assetPath: standInZip(),
  });
  return Template.fromStack(stack);
};

const policyStatements = (template: Template): any[] =>
  Object.values(template.findResources("AWS::IAM::Role")).flatMap((r: any) =>
    r.Properties.Policies.flatMap((p: any) => p.PolicyDocument.Statement),
  );

const topicArn = (name: string) => ({
  "Fn::Join": [
    "",
    [
      "arn:",
      { Ref: "AWS::Partition" },
      ":sns:",
      { Ref: "AWS::Region" },
      ":",
      { Ref: "AWS::AccountId" },
      `:${name}`,
    ],
  ],
});

describe("production", () => {
  const template = synth(production);

  test("keeps the live logical IDs and names", () => {
    const functionName = "cloudwatch-alarm-cleanup-production-RemoveCloudWatchAlarms";
    expect(template.toJSON().Resources.RemoveCloudWatchAlarmsLambdaFunction.Properties.FunctionName).toBe(
      functionName,
    );
    expect(template.toJSON().Resources.IamRoleLambdaExecution.Properties).toMatchObject({
      Path: "/",
      RoleName: {
        "Fn::Join": ["-", ["cloudwatch-alarm-cleanup", "production", { Ref: "AWS::Region" }, "lambdaRole"]],
      },
    });
    expect(template.toJSON().Resources.IamRoleLambdaExecution.Properties.Policies).toHaveLength(1);
    expect(template.toJSON().Resources.IamRoleLambdaExecution.Properties.Policies[0].PolicyName).toEqual({
      "Fn::Join": ["-", ["cloudwatch-alarm-cleanup", "production", "lambda"]],
    });
    expect(template.toJSON().Resources.RemoveCloudWatchAlarmsLogGroup.Properties.LogGroupName).toBe(
      `/aws/lambda/${functionName}`,
    );
    expect(
      template.toJSON().Resources.CloudwatchalarmcleanupproductionRemoveCloudWatchAlarmsrule1EventBridgeRule
        .Properties.Name,
    ).toBe("cloudwatch-alarm-cleanup-ead34d401f84c0a03a5a1c415c14d1c4-rule-1");
    template.hasResourceProperties("AWS::Lambda::Function", {
      Role: { "Fn::GetAtt": ["IamRoleLambdaExecution", "Arn"] },
    });
  });

  test("runs java25 with 1024 MB, 120 s, reserved concurrency 1", () => {
    template.hasResourceProperties("AWS::Lambda::Function", {
      Runtime: "java25",
      Handler: "com.dwolla.alarmcleanup.Handler",
      MemorySize: 1024,
      Timeout: 120,
      ReservedConcurrentExecutions: 1,
      LoggingConfig: Match.objectLike({ LogFormat: "JSON", ApplicationLogLevel: "INFO" }),
    });
    expect(JSON.stringify(template.toJSON().Resources.RemoveCloudWatchAlarmsLambdaFunction)).not.toContain(
      "TracingConfig",
    );
  });

  test("keeps events for 6 hours and retries twice", () => {
    template.hasResourceProperties("AWS::Lambda::EventInvokeConfig", {
      MaximumEventAgeInSeconds: 21600,
      MaximumRetryAttempts: 2,
    });
  });

  test("grants exactly the four AWS actions plus logs and VPC access", () => {
    const statements = policyStatements(template);
    expect(statements).toHaveLength(2);
    expect(statements[0]).toEqual({
      Effect: "Allow",
      Action: [
        "cloudwatch:DescribeAlarms",
        "cloudwatch:SetAlarmState",
        "cloudwatch:DeleteAlarms",
        "ec2:DescribeInstances",
      ],
      Resource: "*",
    });
    expect(statements[1]).toEqual({
      Effect: "Allow",
      Action: ["logs:CreateLogStream", "logs:PutLogEvents"],
      Resource: { "Fn::GetAtt": ["RemoveCloudWatchAlarmsLogGroup", "Arn"] },
    });
    expect(JSON.stringify(template.toJSON())).not.toContain("xray:");
    const [role] = Object.values(template.findResources("AWS::IAM::Role")) as any[];
    expect(JSON.stringify(role.Properties.ManagedPolicyArns)).toContain(
      "service-role/AWSLambdaVPCAccessExecutionRole",
    );
    expect(role.Properties.ManagedPolicyArns).toHaveLength(1);
  });

  test("keeps logs 30 days", () => {
    template.hasResourceProperties("AWS::Logs::LogGroup", { RetentionInDays: 30 });
  });

  test("retains its log group when the stack is deleted", () => {
    const [logGroup] = Object.values(template.findResources("AWS::Logs::LogGroup"));
    expect(logGroup.DeletionPolicy).toBe("Retain");
  });

  test("places the function in the imported Admin subnets", () => {
    const subnets = [0, 1, 2].map((i) => ({
      "Fn::Select": [i, { "Fn::Split": [",", { "Fn::ImportValue": "AdminVpcInternalSubnets" }] }],
    }));
    template.hasResourceProperties("AWS::Lambda::Function", { VpcConfig: { SubnetIds: subnets } });
    template.hasResourceProperties("AWS::EC2::SecurityGroup", {
      VpcId: { "Fn::ImportValue": "AdminVpcId" },
    });
  });

  test("allows only outbound 443", () => {
    template.hasResourceProperties("AWS::EC2::SecurityGroup", {
      SecurityGroupEgress: [Match.objectLike({ IpProtocol: "tcp", FromPort: 443, ToPort: 443, CidrIp: "0.0.0.0/0" })],
    });
  });

  test("matches the termination event and runs hourly", () => {
    template.hasResourceProperties("AWS::Events::Rule", {
      EventPattern: {
        source: ["aws.autoscaling"],
        "detail-type": ["EC2 Instance Terminate Successful"],
      },
      Targets: [Match.objectLike({ Arn: { "Fn::GetAtt": ["RemoveCloudWatchAlarmsLambdaFunction", "Arn"] } })],
    });
    template.hasResourceProperties("AWS::Events::Rule", { ScheduleExpression: "rate(1 hour)" });
  });

  test('counts "sweep completed" log lines', () => {
    template.hasResourceProperties("AWS::Logs::MetricFilter", {
      FilterPattern: '{ $.message = "sweep completed" }',
      LogGroupName: { Ref: "RemoveCloudWatchAlarmsLogGroup" },
      MetricTransformations: [
        { MetricNamespace: "CloudWatchAlarmCleanup", MetricName: "SweepsCompleted", MetricValue: "1" },
      ],
    });
  });

  test("alarms on errors and on no sweep in 3 hours, notifying the alarm topic", () => {
    const alarmTopic = topicArn("cloudwatch-alarm-to-slack-topic-prod");
    template.hasResourceProperties("AWS::CloudWatch::Alarm", {
      Namespace: "AWS/Lambda",
      MetricName: "Errors",
      Statistic: "Sum",
      Period: 300,
      Threshold: 1,
      EvaluationPeriods: 1,
      ComparisonOperator: "GreaterThanOrEqualToThreshold",
      TreatMissingData: "ignore",
      AlarmActions: [alarmTopic],
    });
    template.hasResourceProperties("AWS::CloudWatch::Alarm", {
      Namespace: "CloudWatchAlarmCleanup",
      MetricName: "SweepsCompleted",
      Statistic: "Sum",
      Period: 10800,
      Threshold: 1,
      EvaluationPeriods: 1,
      ComparisonOperator: "LessThanThreshold",
      TreatMissingData: "breaching",
      AlarmActions: [alarmTopic],
    });
  });

  test("retains the Serverless bucket and its policy", () => {
    const resources = template.toJSON().Resources;
    expect(resources.ServerlessDeploymentBucket).toMatchObject({
      Type: "AWS::S3::Bucket",
      DeletionPolicy: "Retain",
      UpdateReplacePolicy: "Retain",
      Properties: {
        BucketEncryption: {
          ServerSideEncryptionConfiguration: [{ ServerSideEncryptionByDefault: { SSEAlgorithm: "AES256" } }],
        },
      },
    });
    const bucketArn = (suffix: string[]) => ({
      "Fn::Join": ["", ["arn:", { Ref: "AWS::Partition" }, ":s3:::", { Ref: "ServerlessDeploymentBucket" }, ...suffix]],
    });
    expect(resources.ServerlessDeploymentBucketPolicy).toMatchObject({
      Type: "AWS::S3::BucketPolicy",
      DeletionPolicy: "Retain",
      UpdateReplacePolicy: "Retain",
      Properties: {
        Bucket: { Ref: "ServerlessDeploymentBucket" },
        PolicyDocument: {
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
      },
    });
  });

  test("sets STAGE=production and the live description", () => {
    const app = new App();
    const stack = new AlarmCleanupStack(app, "cloudwatch-alarm-cleanup-production", {
      deployment: production,
      assetPath: standInZip(),
    });
    expect(stack.stackName).toBe("cloudwatch-alarm-cleanup-production");
    expect(stack.tags.tagValues()).toEqual({ STAGE: "production" });
    expect(Template.fromStack(stack).toJSON().Description).toBe(
      "Lambda to remove CloudWatch Alarms when an EC2 instance is terminated",
    );
  });

  test("has no outputs", () => {
    expect(template.toJSON().Outputs).toBeUndefined();
  });

  test("sets no OTLP exporter", () => {
    template.hasResourceProperties("AWS::Lambda::Function", {
      Environment: {
        Variables: {
          SWEEP_MIN_ALARM_AGE: "PT1H",
          JAVA_TOOL_OPTIONS: "-Dcats.effect.trackFiberContext=true",
          OTEL_TRACES_EXPORTER: "none",
          OTEL_METRICS_EXPORTER: "none",
          OTEL_LOGS_EXPORTER: "none",
        },
      },
    });
    expect(JSON.stringify(template.toJSON())).not.toContain("OTEL_EXPORTER_OTLP");
  });
});

describe("e2e", () => {
  const subnetIds = ["subnet-aaaa1111", "subnet-bbbb2222"];
  const template = synth(e2e("vpc-0123abcd", subnetIds));

  test("synthesizes without warnings", () => {
    const app = new App();
    const stack = new AlarmCleanupStack(app, "warnings-check", {
      deployment: e2e("vpc-0123abcd", subnetIds),
      assetPath: standInZip(),
    });
    Annotations.fromStack(stack).hasNoWarning("*", Match.anyValue());
  });

  test("uses the given VPC and subnets", () => {
    template.hasResourceProperties("AWS::Lambda::Function", { VpcConfig: { SubnetIds: subnetIds } });
    template.hasResourceProperties("AWS::EC2::SecurityGroup", { VpcId: "vpc-0123abcd" });
  });

  test("has no hourly schedule", () => {
    template.resourcePropertiesCountIs("AWS::Events::Rule", { ScheduleExpression: Match.anyValue() }, 0);
    template.resourceCountIs("AWS::Events::Rule", 1);
  });

  test("alarms notify nothing", () => {
    template.resourceCountIs("AWS::CloudWatch::Alarm", 2);
    expect(JSON.stringify(template.findResources("AWS::CloudWatch::Alarm"))).not.toContain("AlarmActions");
  });

  test("takes no logical IDs from production and has no Serverless bucket", () => {
    const ids = Object.keys(template.toJSON().Resources);
    for (const live of [
      "RemoveCloudWatchAlarmsLambdaFunction",
      "IamRoleLambdaExecution",
      "RemoveCloudWatchAlarmsLogGroup",
      "CloudwatchalarmcleanupproductionRemoveCloudWatchAlarmsrule1EventBridgeRule",
    ]) {
      expect(ids).not.toContain(live);
    }
    template.resourceCountIs("AWS::S3::Bucket", 0);
    template.resourceCountIs("AWS::S3::BucketPolicy", 0);
    const json = JSON.stringify(template.toJSON());
    expect(json).not.toContain("cloudwatch-alarm-cleanup-production");
    expect(json).not.toContain("AdminVpc");
  });

  test("deletes its log group with the stack", () => {
    template.hasResource("AWS::Logs::LogGroup", { DeletionPolicy: "Delete", UpdateReplacePolicy: "Delete" });
  });

  test("sets SWEEP_MIN_ALARM_AGE to PT0S", () => {
    template.hasResourceProperties("AWS::Lambda::Function", {
      Environment: { Variables: Match.objectLike({ SWEEP_MIN_ALARM_AGE: "PT0S" }) },
    });
  });
});

describe("stackEnvironment", () => {
  const environment = { CDK_DEFAULT_ACCOUNT: "123456789012", CDK_DEFAULT_REGION: "eu-west-1" };

  test("pins production to its region and takes the account from the environment", () => {
    expect(stackEnvironment(production, environment)).toEqual({ account: "123456789012", region: "us-west-2" });
  });

  test("takes the e2e deployment's account and region from the environment", () => {
    expect(stackEnvironment(e2e("vpc-0123abcd", ["subnet-a"]), environment)).toEqual({
      account: "123456789012",
      region: "eu-west-1",
    });
  });
});

describe("index.ts", () => {
  const runIndex = (context: Record<string, string>) =>
    spawnSync(process.execPath, [require.resolve("ts-node/dist/bin.js"), "--prefer-ts-exts", "index.ts"], {
      cwd: __dirname,
      encoding: "utf8",
      env: {
        ...process.env,
        CDK_CONTEXT_JSON: JSON.stringify(context),
        CDK_OUTDIR: fs.mkdtempSync(path.join(os.tmpdir(), "alarm-cleanup-index-")),
      },
    });

  test("fails synth naming deployment when it is missing or unknown", () => {
    const contexts: Record<string, string>[] = [{}, { deployment: "staging" }];
    for (const context of contexts) {
      const result = runIndex(context);
      expect(result.status).not.toBe(0);
      expect(result.stderr).toMatch(/"deployment"/);
    }
  });

  test("fails synth naming vpcId for e2e without it", () => {
    const result = runIndex({ deployment: "e2e", subnetIds: "subnet-a,subnet-b" });
    expect(result.status).not.toBe(0);
    expect(result.stderr).toMatch(/"vpcId"/);
  });
});
