import { App, Stack, CfnOutput, DefaultStackSynthesizer, BootstraplessSynthesizer, Duration, RemovalPolicy } from 'aws-cdk-lib';
import { aws_apigatewayv2 as apigateway, aws_apigatewayv2_integrations as integrations, aws_dynamodb as dynamodb,
  aws_events as events, aws_events_targets as targets, aws_iam as iam, aws_lambda as lambda,
  aws_logs as logs, aws_secretsmanager as secrets } from 'aws-cdk-lib';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildSync } from 'esbuild';

const directory = dirname(fileURLToPath(import.meta.url));
const sharing = resolve(directory, '..');
export const qualifier = 'tethersig';

export function buildStacks(app) {
  const access = new Stack(app, 'TetherSignalingGitHubAccess', { synthesizer: new BootstraplessSynthesizer() });
  const provider = `arn:${access.partition}:iam::${access.account}:oidc-provider/token.actions.githubusercontent.com`;
  const github = new iam.Role(access, 'GitHubRole', {
    assumedBy: new iam.FederatedPrincipal(provider, { StringEquals: {
      'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
      'token.actions.githubusercontent.com:sub': 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production'
    } }, 'sts:AssumeRoleWithWebIdentity')
  });
  github.addToPolicy(new iam.PolicyStatement({ actions: ['sts:AssumeRole'], resources: ['deploy', 'file-publishing', 'lookup'].map(kind =>
    `arn:${access.partition}:iam::${access.account}:role/cdk-${qualifier}-${kind}-role-${access.account}-${access.region}`) }));
  github.addToPolicy(new iam.PolicyStatement({ actions: ['ssm:GetParameter'], resources: [
    `arn:${access.partition}:ssm:${access.region}:${access.account}:parameter/cdk-bootstrap/${qualifier}/version`
  ] }));
  new CfnOutput(access, 'GitHubDeployRoleArn', { value: github.roleArn });

  const stack = new Stack(app, 'TetherSignaling', { synthesizer: new DefaultStackSynthesizer({ qualifier }) });
  const table = new dynamodb.Table(stack, 'Rendezvous', {
    partitionKey: { name: 'pk', type: dynamodb.AttributeType.STRING },
    billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
    timeToLiveAttribute: 'ttl', removalPolicy: RemovalPolicy.DESTROY
  });
  const tableResource = table.node.defaultChild;
  tableResource.onDemandThroughput = { maxReadRequestUnits: 20, maxWriteRequestUnits: 10 };
  const rateKey = new secrets.Secret(stack, 'RateKey', { generateSecretString: { passwordLength: 48, excludePunctuation: true } });
  const logGroup = new logs.LogGroup(stack, 'FunctionLogs', { retention: logs.RetentionDays.ONE_DAY, removalPolicy: RemovalPolicy.DESTROY });
  const code = lambda.Code.fromAsset(sharing, {
    exclude: ['aws/node_modules/**', 'aws/cdk.out/**'],
    bundling: {
      image: lambda.Runtime.NODEJS_24_X.bundlingImage,
      local: { tryBundle(output) {
        buildSync({ entryPoints: [join(directory, 'lambda.mjs')], outfile: join(output, 'index.cjs'), bundle: true,
          platform: 'node', format: 'cjs', target: 'node24', logLevel: 'silent' });
        return true;
      } }
    }
  });
  const service = new lambda.Function(stack, 'SignalService', {
    runtime: lambda.Runtime.NODEJS_24_X, handler: 'index.handler', code, logGroup,
    timeout: Duration.seconds(60), memorySize: 256, reservedConcurrentExecutions: 2,
    environment: { TETHER_TABLE: table.tableName, TETHER_RATE_KEY: rateKey.secretValue.unsafeUnwrap() }
  });
  service.addToRolePolicy(new iam.PolicyStatement({ actions: ['dynamodb:GetItem', 'dynamodb:PutItem', 'dynamodb:UpdateItem',
    'dynamodb:DeleteItem', 'dynamodb:Scan'], resources: [table.tableArn] }));
  const api = new apigateway.HttpApi(stack, 'Api', { defaultIntegration: new integrations.HttpLambdaIntegration('Proxy', service) });
  api.defaultStage.node.defaultChild.defaultRouteSettings = { throttlingBurstLimit: 5, throttlingRateLimit: 2 };
  const cleanup = new events.Rule(stack, 'Cleanup', { schedule: events.Schedule.rate(Duration.minutes(1)) });
  cleanup.addTarget(new targets.LambdaFunction(service, { retryAttempts: 2, maxEventAge: Duration.minutes(2) }));
  new CfnOutput(stack, 'ApiOrigin', { value: api.apiEndpoint });
  return { access, stack };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) buildStacks(new App());
