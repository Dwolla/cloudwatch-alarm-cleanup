import { App } from "aws-cdk-lib";

export interface Deployment {
  stackName: string;
  /** Absent: the region comes from the environment. */
  region?: string;
  /** Production adopts the Serverless-made stack in place: it pins logical IDs and names and keeps the Serverless bucket. */
  takeover: boolean;
  network: { kind: "imports" } | { kind: "ids"; vpcId: string; subnetIds: string[] };
  /** Absent: the alarms notify nothing. */
  alarmTopicName?: string;
  /** ISO-8601; becomes SWEEP_MIN_ALARM_AGE. */
  sweepMinAlarmAge: string;
  hourlySweep: boolean;
}

export const production: Deployment = {
  stackName: "cloudwatch-alarm-cleanup-production",
  region: "us-west-2",
  takeover: true,
  network: { kind: "imports" },
  alarmTopicName: "cloudwatch-alarm-to-slack-topic-prod",
  sweepMinAlarmAge: "PT1H",
  hourlySweep: true,
};

/** A throwaway stack for the end-to-end test, which invokes the sweep itself. */
export function e2e(vpcId: string, subnetIds: string[]): Deployment {
  return {
    stackName: "cloudwatch-alarm-cleanup-e2e",
    takeover: false,
    network: { kind: "ids", vpcId, subnetIds },
    sweepMinAlarmAge: "PT0S",
    hourlySweep: false,
  };
}

const requiredContext = (app: App, key: string): string => {
  const value = app.node.tryGetContext(key);
  if (typeof value !== "string" || value.length === 0) {
    throw new Error(`Missing required CDK context "${key}"; pass it with -c ${key}=...`);
  }
  return value;
};

/** Reads the `deployment` context key (and, for the e2e deployment, `vpcId` and `subnetIds`, the latter comma-separated). */
export function deploymentFromContext(app: App): Deployment {
  const name = app.node.tryGetContext("deployment");
  switch (name) {
    case "production":
      return production;
    case "e2e":
      return e2e(
        requiredContext(app, "vpcId"),
        requiredContext(app, "subnetIds")
          .split(",")
          .map((s) => s.trim())
          .filter((s) => s.length > 0),
      );
    default:
      throw new Error(
        `CDK context "deployment" must be "production" or "e2e", but was ${JSON.stringify(name)}; pass it with -c deployment=...`,
      );
  }
}

/** The account always comes from the environment; the region does too unless the deployment pins one. */
export const stackEnvironment = (
  deployment: Deployment,
  environment: NodeJS.ProcessEnv,
): { account?: string; region?: string } => ({
  account: environment.CDK_DEFAULT_ACCOUNT,
  region: deployment.region ?? environment.CDK_DEFAULT_REGION,
});
