import test from 'node:test';
import assert from 'node:assert/strict';
import * as dynamo from '@aws-sdk/client-dynamodb';
import { createRendezvous } from '../rendezvous.mjs';
import { createSignalKey, openSignal, sealSignal } from '../rendezvous-crypto.mjs';
import { createDynamoD1 } from './dynamo-store.mjs';
import { createHandler } from './lambda.mjs';

const endpoint = process.env.TETHER_TEST_DYNAMODB_ENDPOINT;
test('DynamoDB Local enforces atomic joins, bounded rooms and physical cleanup', { skip: !endpoint, timeout: 30_000 }, async t => {
  const address = new URL(endpoint);
  if (address.protocol !== 'http:' || !['127.0.0.1', 'localhost'].includes(address.hostname)) throw new Error('Local DynamoDB endpoint required');
  const client = new dynamo.DynamoDBClient({ endpoint, region: 'us-east-1', credentials: { accessKeyId: 'local', secretAccessKey: 'local' } });
  const table = `tether-test-${crypto.randomUUID()}`;
  await client.send(new dynamo.CreateTableCommand({ TableName: table, BillingMode: 'PAY_PER_REQUEST',
    AttributeDefinitions: [{ AttributeName: 'pk', AttributeType: 'S' }], KeySchema: [{ AttributeName: 'pk', KeyType: 'HASH' }] }));
  t.after(async () => { await client.send(new dynamo.DeleteTableCommand({ TableName: table })); client.destroy(); });
  let now = Date.now();
  const DB = createDynamoD1({ client, commands: dynamo, table, clock: () => now });
  await DB.prepare("INSERT INTO rendezvous_maintenance (id, completed_at) VALUES ('cleanup', ?)").bind(now).run();
  const handle = createRendezvous({ db: DB, rateKey: 'r'.repeat(43), clock: () => now, maxRooms: 2 });
  const send = async (path, method = 'GET', token, body) => {
    const response = await handle(new Request(`https://signal.test${path}`, { method, headers: { 'CF-Connecting-IP': '203.0.113.3',
      ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {}) }));
    return { status: response.status, body: await response.json() };
  };
  const created = await Promise.all([send('/v1/rooms', 'POST', null, {}), send('/v1/rooms', 'POST', null, {})]);
  assert.deepEqual(created.map(value => value.status), [201, 201]);
  assert.equal((await send('/v1/rooms', 'POST', null, {})).status, 503);
  const room = created[0].body;
  const base = `/v1/rooms/${room.id}`;
  const joins = await Promise.all([send(`${base}/join`, 'POST', room.inviteToken, {}), send(`${base}/join`, 'POST', room.inviteToken, {})]);
  assert.deepEqual(joins.map(value => value.status).sort(), [201, 403]);
  const peer = joins.find(value => value.status === 201).body;
  const key = createSignalKey();
  const signal = { version: 1, type: 'offer', session: room.id, expires: room.expiresAt, sdp: 'synthetic SDP' };
  assert.equal((await send(`${base}/messages`, 'POST', room.hostToken, await sealSignal(key, signal))).status, 403);
  assert.equal((await send(`${base}/approve`, 'POST', room.hostToken, {})).status, 200);
  assert.equal((await send(`${base}/messages`, 'POST', room.hostToken, await sealSignal(key, signal))).status, 201);
  const state = await send(`${base}/state`, 'GET', peer.peerToken);
  assert.deepEqual(await openSignal(key, { session: room.id, expires: room.expiresAt, ...state.body.messages[0] }), signal);
  assert.equal((await send(base, 'DELETE', room.hostToken)).status, 200);
  now += 120_001;
  await DB.prepare('DELETE FROM rendezvous_rooms WHERE expires_at <= ?').bind(now).run();
  const remaining = await client.send(new dynamo.ScanCommand({ TableName: table }));
  assert.ok(remaining.Items.every(item => !['room#', 'route#'].some(prefix => item.pk.S.startsWith(prefix))));
});

test('API Gateway adapter trusts gateway source and runs scheduled cleanup', { skip: !endpoint, timeout: 30_000 }, async t => {
  const address = new URL(endpoint);
  if (address.protocol !== 'http:' || !['127.0.0.1', 'localhost'].includes(address.hostname)) throw new Error('Local DynamoDB endpoint required');
  const client = new dynamo.DynamoDBClient({ endpoint, region: 'us-east-1', credentials: { accessKeyId: 'local', secretAccessKey: 'local' } });
  const table = `tether-test-${crypto.randomUUID()}`;
  await client.send(new dynamo.CreateTableCommand({ TableName: table, BillingMode: 'PAY_PER_REQUEST',
    AttributeDefinitions: [{ AttributeName: 'pk', AttributeType: 'S' }], KeySchema: [{ AttributeName: 'pk', KeyType: 'HASH' }] }));
  t.after(async () => { await client.send(new dynamo.DeleteTableCommand({ TableName: table })); client.destroy(); });
  const DB = createDynamoD1({ client, commands: dynamo, table });
  const handler = createHandler({ DB, TETHER_RATE_KEY: 'r'.repeat(43) });
  const event = { version: '2.0', rawPath: '/v1/rooms', headers: { 'content-type': 'application/json', 'cf-connecting-ip': 'forged' },
    requestContext: { domainName: 'api.example.test', http: { method: 'POST', sourceIp: '203.0.113.4' } }, body: '{}' };
  assert.equal((await handler(event)).statusCode, 503);
  assert.deepEqual(await handler({ source: 'aws.events', 'detail-type': 'Scheduled Event' }), { cleaned: true });
  const created = await handler(event);
  assert.equal(created.statusCode, 201);
  assert.equal(created.headers['cache-control'], 'no-store');
  for (const key of ['room#expired', 'route#expired', 'rate#expired']) {
    await client.send(new dynamo.PutItemCommand({ TableName: table, Item: {
      pk: { S: key }, expires_at: { N: String(Date.now() - 1000) }
    } }));
  }
  assert.deepEqual(await handler({ source: 'aws.events', 'detail-type': 'Scheduled Event' }), { cleaned: true });
  const items = (await client.send(new dynamo.ScanCommand({ TableName: table }))).Items;
  assert.ok(items.every(item => !item.pk.S.endsWith('#expired')));
  assert.ok(items.some(item => item.pk.S.startsWith('room#')));
  assert.equal((await handler({ ...event, requestContext: { domainName: 'api.example.test', http: { method: 'POST' } } })).statusCode, 400);
});
