import { App, Stack, CfnOutput, CfnParameter, BootstraplessSynthesizer, Duration, RemovalPolicy, SecretValue, Aws } from 'aws-cdk-lib';
import { aws_apigatewayv2 as apigateway, aws_dynamodb as dynamodb,
  aws_events as events, aws_events_targets as targets, aws_iam as iam, aws_lambda as lambda,
  aws_logs as logs, aws_secretsmanager as secrets } from 'aws-cdk-lib';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildSync } from 'esbuild';
import { buildViewerShell } from './viewer-shell.mjs';

const directory = dirname(fileURLToPath(import.meta.url));
const resourceName = 'tether-signaling';
const runtimeRoleName = 'TetherSignalingLambdaRole';
const executionRoleName = 'TetherSignalingExecutionRole';
const githubRoleName = 'TetherSignalingGitHubRole';

function roleArn(stack, name) {
  return `arn:${stack.partition}:iam::${stack.account}:role/${name}`;
}

function resourceArns(stack) {
  return {
    table: `arn:${stack.partition}:dynamodb:${stack.region}:${stack.account}:table/${resourceName}`,
    pairSecret: `arn:${stack.partition}:secretsmanager:${stack.region}:${stack.account}:secret:${resourceName}-pair-enrollments-??????`,
    secret: `arn:${stack.partition}:secretsmanager:${stack.region}:${stack.account}:secret:${resourceName}-rate-key-??????`,
    logs: `arn:${stack.partition}:logs:${stack.region}:${stack.account}:log-group:/aws/lambda/${resourceName}`,
    service: `arn:${stack.partition}:lambda:${stack.region}:${stack.account}:function:${resourceName}`,
    rule: `arn:${stack.partition}:events:${stack.region}:${stack.account}:rule/${resourceName}-cleanup`
  };
}

function permit(role, actions, resources, conditions) {
  role.addToPolicy(new iam.PolicyStatement({ actions, resources, conditions }));
}

export function buildStacks(app) {
  // The one-time owner stack deliberately owns the API identity and all IAM.
  // GitHub can deploy only the signaling stack through a limited CFN service role.
  const access = new Stack(app, 'TetherSignalingGitHubAccess', { synthesizer: new BootstraplessSynthesizer() });
  const arns = resourceArns(access);
  const api = new apigateway.CfnApi(access, 'Api', { name: resourceName, protocolType: 'HTTP' });
  const runtime = new iam.Role(access, 'RuntimeRole', { roleName: runtimeRoleName,
    assumedBy: new iam.ServicePrincipal('lambda.amazonaws.com') });
  permit(runtime, ['dynamodb:GetItem', 'dynamodb:PutItem', 'dynamodb:UpdateItem', 'dynamodb:DeleteItem', 'dynamodb:Scan'], [arns.table]);
  permit(runtime, ['logs:CreateLogStream', 'logs:PutLogEvents'], [arns.logs + ':log-stream:*']);

  const execution = new iam.Role(access, 'ExecutionRole', { roleName: executionRoleName,
    assumedBy: new iam.ServicePrincipal('cloudformation.amazonaws.com') });
  permit(execution, ['iam:PassRole'], [runtime.roleArn], { StringEquals: { 'iam:PassedToService': 'lambda.amazonaws.com' } });
  permit(execution, ['iam:GetRole'], [runtime.roleArn]);
  permit(execution, ['dynamodb:CreateTable', 'dynamodb:DescribeTable', 'dynamodb:UpdateTable', 'dynamodb:DeleteTable',
    'dynamodb:DescribeTimeToLive', 'dynamodb:UpdateTimeToLive', 'dynamodb:ListTagsOfResource', 'dynamodb:TagResource', 'dynamodb:UntagResource'], [arns.table]);
  permit(execution, ['secretsmanager:CreateSecret', 'secretsmanager:UpdateSecret', 'secretsmanager:DescribeSecret',
    'secretsmanager:GetSecretValue', 'secretsmanager:DeleteSecret', 'secretsmanager:TagResource', 'secretsmanager:UntagResource'], [arns.secret, arns.pairSecret]);
  permit(execution, ['secretsmanager:GetRandomPassword'], ['*']);
  permit(execution, ['logs:CreateLogGroup', 'logs:DeleteLogGroup', 'logs:PutRetentionPolicy', 'logs:DeleteRetentionPolicy',
    'logs:TagResource', 'logs:UntagResource', 'logs:ListTagsForResource', 'logs:TagLogGroup', 'logs:UntagLogGroup', 'logs:ListTagsLogGroup'], [arns.logs, arns.logs + ':*']);
  permit(execution, ['logs:DescribeLogGroups'], ['*']);
  permit(execution, ['lambda:CreateFunction', 'lambda:GetFunction', 'lambda:GetFunctionConfiguration', 'lambda:UpdateFunctionCode',
    'lambda:UpdateFunctionConfiguration', 'lambda:DeleteFunction', 'lambda:PutFunctionConcurrency', 'lambda:DeleteFunctionConcurrency',
    'lambda:GetFunctionConcurrency', 'lambda:AddPermission', 'lambda:RemovePermission', 'lambda:GetPolicy',
    'lambda:TagResource', 'lambda:UntagResource', 'lambda:ListTags'], [arns.service, arns.service + ':*']);
  permit(execution, ['events:PutRule', 'events:DescribeRule', 'events:DeleteRule', 'events:PutTargets',
    'events:RemoveTargets', 'events:ListTargetsByRule', 'events:TagResource', 'events:UntagResource', 'events:ListTagsForResource'], [arns.rule]);
  const apiArn = `arn:${access.partition}:apigateway:${access.region}::/apis/${api.ref}`;
  permit(execution, ['apigateway:GET', 'apigateway:POST', 'apigateway:PATCH', 'apigateway:PUT', 'apigateway:DELETE', 'apigateway:TagResource', 'apigateway:UntagResource'], [apiArn, apiArn + '/*']);

  const provider = `arn:${access.partition}:iam::${access.account}:oidc-provider/token.actions.githubusercontent.com`;
  const github = new iam.Role(access, 'GitHubRole', {
    roleName: githubRoleName,
    assumedBy: new iam.FederatedPrincipal(provider, { StringEquals: {
      'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
      'token.actions.githubusercontent.com:sub': 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production'
    } }, 'sts:AssumeRoleWithWebIdentity')
  });
  // Retire the old deployment identity while its orphaned run is nonterminal.
  // Deny federation and all permissions, including already-issued role sessions.
  github.assumeRolePolicy.addStatements(new iam.PolicyStatement({
    effect: iam.Effect.DENY,
    principals: [new iam.FederatedPrincipal(provider)],
    actions: ['sts:AssumeRoleWithWebIdentity']
  }));
  github.addToPolicy(new iam.PolicyStatement({
    effect: iam.Effect.DENY, actions: ['*'], resources: ['*']
  }));
  const githubV2 = new iam.Role(access, 'GitHubRoleV2', {
    roleName: 'TetherSignalingGitHubRoleV2',
    assumedBy: new iam.FederatedPrincipal(provider, { StringEquals: {
      'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
      'token.actions.githubusercontent.com:sub': 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production-v2'
    } }, 'sts:AssumeRoleWithWebIdentity')
  });
  const stackArn = `arn:${access.partition}:cloudformation:${access.region}:${access.account}:stack/TetherSignaling/*`;
  permit(githubV2, ['cloudformation:CreateChangeSet', 'cloudformation:ExecuteChangeSet', 'cloudformation:DeleteChangeSet',
    'cloudformation:DescribeChangeSet', 'cloudformation:DescribeStacks', 'cloudformation:DescribeStackEvents', 'cloudformation:GetTemplateSummary'], [stackArn]);
  permit(githubV2, ['iam:PassRole'], [execution.roleArn], { StringEquals: { 'iam:PassedToService': 'cloudformation.amazonaws.com' } });
  new CfnOutput(access, 'GitHubDeployRoleArnV2', { value: githubV2.roleArn });
  new CfnOutput(access, 'GitHubDeployRoleArn', { value: github.roleArn });
  new CfnOutput(access, 'ExecutionRoleArn', { value: execution.roleArn });
  new CfnOutput(access, 'ApiId', { value: api.ref });

  const stack = new Stack(app, 'TetherSignaling', { synthesizer: new BootstraplessSynthesizer() });
  const apiId = new CfnParameter(stack, 'ApiId', { type: 'String' });
  const table = new dynamodb.Table(stack, 'Rendezvous', {
    tableName: resourceName, partitionKey: { name: 'pk', type: dynamodb.AttributeType.STRING },
    billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
    timeToLiveAttribute: 'ttl', removalPolicy: RemovalPolicy.DESTROY
  });
  table.node.defaultChild.onDemandThroughput = { maxReadRequestUnits: 20, maxWriteRequestUnits: 10 };
  const rateKey = new secrets.Secret(stack, 'RateKey', { secretName: resourceName + '-rate-key',
    generateSecretString: { passwordLength: 48, excludePunctuation: true } });
  // Starts empty and is populated by the owner through Secrets Manager.
  // Each authorized machine receives its own unique enrollment key privately.
  const pairEnrollments = new secrets.Secret(stack, 'PairEnrollments', { secretName: resourceName + '-pair-enrollments',
    secretStringValue: SecretValue.unsafePlainText('{}') });
  const logGroup = new logs.LogGroup(stack, 'FunctionLogs', { logGroupName: '/aws/lambda/' + resourceName,
    retention: logs.RetentionDays.ONE_DAY, removalPolicy: RemovalPolicy.DESTROY });
  // AWS Lambda Node.js includes SDK v3. Inline the protocol, adapter and
  // one-response viewer shell without separate assets or account bootstrap.
  const code = buildSync({ entryPoints: [join(directory, 'lambda.mjs')], bundle: true, write: false,
    platform: 'node', format: 'cjs', target: 'node24', minify: true, external: ['@aws-sdk/client-dynamodb'],
    define: { TETHER_VIEWER_SHELL: JSON.stringify(buildViewerShell()) } }).outputFiles[0].text;
  const service = new lambda.Function(stack, 'SignalService', {
    functionName: resourceName, role: iam.Role.fromRoleArn(stack, 'ImportedRuntimeRole', roleArn(stack, runtimeRoleName), { mutable: false }),
    runtime: lambda.Runtime.NODEJS_24_X, handler: 'index.handler', code: lambda.Code.fromInline(code), logGroup,
    timeout: Duration.seconds(60), memorySize: 256, reservedConcurrentExecutions: 2,
    environment: { TETHER_TABLE: table.tableName, TETHER_RATE_KEY: rateKey.secretValue.unsafeUnwrap(), TETHER_PAIR_ENROLLMENTS: pairEnrollments.secretValue.unsafeUnwrap() }
  });
  const integration = new apigateway.CfnIntegration(stack, 'Proxy', { apiId: apiId.valueAsString,
    integrationType: 'AWS_PROXY', integrationUri: service.functionArn, payloadFormatVersion: '2.0' });
  const route = new apigateway.CfnRoute(stack, 'DefaultRoute', { apiId: apiId.valueAsString,
    routeKey: '$default', target: 'integrations/' + integration.ref });
  const stage = new apigateway.CfnStage(stack, 'DefaultStage', { apiId: apiId.valueAsString, stageName: '$default',
    autoDeploy: true, defaultRouteSettings: { throttlingBurstLimit: 5, throttlingRateLimit: 2 } });
  stage.addDependency(route);
  service.addPermission('ApiPermission', { principal: new iam.ServicePrincipal('apigateway.amazonaws.com'),
    sourceArn: `arn:${stack.partition}:execute-api:${stack.region}:${stack.account}:${apiId.valueAsString}/*/*` });
  const cleanup = new events.Rule(stack, 'Cleanup', { ruleName: resourceName + '-cleanup', schedule: events.Schedule.rate(Duration.minutes(1)) });
  cleanup.addTarget(new targets.LambdaFunction(service, { retryAttempts: 2, maxEventAge: Duration.minutes(2) }));
  new CfnOutput(stack, 'ApiOrigin', { value: `https://${apiId.valueAsString}.execute-api.${stack.region}.${Aws.URL_SUFFIX}` });
  return { access, stack };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) buildStacks(new App());
