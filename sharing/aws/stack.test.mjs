import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { App } from 'aws-cdk-lib';
import { Match, Template } from 'aws-cdk-lib/assertions';
import { buildStacks } from './app.mjs';

test('CDK isolates signaling, limits throughput, schedules cleanup and scopes GitHub trust', async () => {
  const { stack, access } = buildStacks(new App());
  const template = Template.fromStack(stack);
  template.resourceCountIs('AWS::DynamoDB::Table', 1);
  template.resourceCountIs('AWS::ApiGatewayV2::Route', 1);
  template.hasResourceProperties('AWS::DynamoDB::Table', {
    BillingMode: 'PAY_PER_REQUEST', TimeToLiveSpecification: { AttributeName: 'ttl', Enabled: true },
    OnDemandThroughput: { MaxReadRequestUnits: 20, MaxWriteRequestUnits: 10 }
  });
  template.hasResourceProperties('AWS::ApiGatewayV2::Stage', { DefaultRouteSettings: { ThrottlingBurstLimit: 5, ThrottlingRateLimit: 2 } });
  template.hasResourceProperties('AWS::Events::Rule', { ScheduleExpression: 'rate(1 minute)', State: 'ENABLED' });
  template.hasResourceProperties('AWS::Lambda::Function', { Runtime: 'nodejs24.x', ReservedConcurrentExecutions: 2,
    Environment: { Variables: Match.objectLike({ TETHER_TABLE: Match.anyValue(), TETHER_RATE_KEY: Match.anyValue() }) } });
  template.hasResourceProperties('AWS::Logs::LogGroup', { RetentionInDays: 1 });
  const identity = Template.fromStack(access);
  identity.hasResourceProperties('AWS::IAM::Role', { AssumeRolePolicyDocument: { Statement: Match.arrayWith([
    Match.objectLike({ Action: 'sts:AssumeRoleWithWebIdentity', Condition: { StringEquals: {
      'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
      'token.actions.githubusercontent.com:sub': 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production'
    } } })
  ]) } });
  const policies = JSON.stringify(identity.findResources('AWS::IAM::Policy'));
  identity.hasResourceProperties('AWS::IAM::Role', { RoleName: 'TetherSignalingGitHubRole',
    AssumeRolePolicyDocument: { Statement: Match.arrayWith([Match.objectLike({
      Effect: 'Deny', Action: 'sts:AssumeRoleWithWebIdentity'
    })]) } });
  identity.hasResourceProperties('AWS::IAM::Role', { RoleName: 'TetherSignalingGitHubRoleV2',
    AssumeRolePolicyDocument: { Statement: Match.arrayWith([Match.objectLike({
      Effect: 'Allow', Action: 'sts:AssumeRoleWithWebIdentity', Condition: { StringEquals: {
        'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
        'token.actions.githubusercontent.com:sub': 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production-v2'
      } }
    })]) } });
  identity.resourceCountIs('AWS::ApiGatewayV2::Api', 1);
  assert.match(policies, /"Effect":"Deny","Resource":"\*"/);
  assert.match(policies, /TetherSignaling\/\*/);
  assert.doesNotMatch(policies, /cdk-hnb659fds|cdk-tethersig|AdministratorAccess/);
  template.resourceCountIs('AWS::IAM::Role', 0);
  template.resourceCountIs('AWS::IAM::Policy', 0);
  template.hasResourceProperties('AWS::Lambda::Function', { Code: { ZipFile: Match.anyValue() } });
  const [lambda] = Object.values(template.findResources('AWS::Lambda::Function'));
  const module = { exports: {} };
  new Function('require', 'module', 'exports', lambda.Properties.Code.ZipFile)(createRequire(import.meta.url), module, module.exports);
  const response = await module.exports.handler({ version: '2.0', rawPath: '/viewer', rawQueryString: '', requestContext: { http: { sourceIp: '203.0.113.1', method: 'GET' }, domainName: 'local.test' } });
  assert.equal(response.statusCode, 200);
  assert.match(response.body, /Join a shared session/);
  assert.match(response.headers['Content-Security-Policy'], /default-src 'none'/);
  assert.match(lambda.Properties.Code.ZipFile, /assetlinks\.json/);
  assert.match(lambda.Properties.Code.ZipFile, /Connect to Tether/);
  assert.match(lambda.Properties.Code.ZipFile, /Tether agent guide/);
  assert.ok(Buffer.byteLength(JSON.stringify(template.toJSON())) < 51_200, 'CloudFormation inline template limit');
});
