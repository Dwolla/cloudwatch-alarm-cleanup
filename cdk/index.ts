import { App } from "aws-cdk-lib";
import { AlarmCleanupStack } from "./alarm-cleanup-stack";
import { deploymentFromContext, stackEnvironment } from "./deployments";

const app = new App();
const deployment = deploymentFromContext(app);

// The construct id is the stack name, so `cdk deploy cloudwatch-alarm-cleanup-production` selects it by either.
new AlarmCleanupStack(app, deployment.stackName, {
  deployment,
  env: stackEnvironment(deployment, process.env),
});
