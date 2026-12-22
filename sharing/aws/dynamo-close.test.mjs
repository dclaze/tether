import test from 'node:test';
import assert from 'node:assert/strict';
import { createDynamoD1 } from './dynamo-store.mjs';

test('close receipt atomically replaces room state and extends the matching route', async () => {
  class GetItemCommand { constructor(input) { this.input = input; } }
  class TransactWriteItemsCommand { constructor(input) { this.input = input; } }
  let transaction;
  const client = { async send(command) {
    if (command instanceof TransactWriteItemsCommand) { transaction = command.input; return {}; }
    if (command.input.Key.pk.S === 'route#room') return { Item: { slot: { S:'room#01' } } };
    if (command.input.Key.pk.S === 'room#01') return { Item: { pk:{S:'room#01'}, id:{S:'room'} } };
    throw new Error('unexpected read');
  }};
  const db = createDynamoD1({ client, commands:{GetItemCommand, TransactWriteItemsCommand}, table:'synthetic', clock:() => 1000 });
  const state = JSON.stringify({ peer:'digest', closed:'denied', deadline:2000, limits:{} });
  const result = await db.prepare('UPDATE rendezvous_rooms SET state = ?, expires_at = ?, version = version + 1 WHERE id = ? AND version = ?')
    .bind(state, 121000, 'room', 3).run();
  assert.equal(result.meta.changes, 1);
  const [room, route] = transaction.TransactItems.map(item => item.Update);
  assert.equal(room.Key.pk.S, 'room#01');
  assert.equal(route.Key.pk.S, 'route#room');
  assert.equal(room.ExpressionAttributeValues[':state'].S, state);
  assert.equal(room.ExpressionAttributeValues[':expires'].N, '121000');
  assert.equal(route.ExpressionAttributeValues[':expires'].N, '121000');
  assert.match(room.ConditionExpression, /#version = :version/);
  assert.match(route.ConditionExpression, /slot = :slot/);
});
