import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync } from 'node:fs';
import { createD1Store } from './d1.mjs';
import { createSharingHandler } from './core.mjs';

test('D1 SQL storage: concurrent admission, CAS, frame preservation, cleanup', async t => {
  const db = new DatabaseSync(':memory:');
  db.exec(readFileSync(new URL('schema.sql', import.meta.url), 'utf8'));
  t.after(() => db.close());
  const adapter = {
    prepare(sql) {
      const statement = db.prepare(sql);
      return { bind: (...values) => ({
        first: async () => statement.get(...values),
        run: async () => ({ meta: { changes: Number(statement.run(...values).changes) } })
      }) };
    }
  };
  const store = createD1Store(adapter);
  let now = Date.now();
  const handle = createSharingHandler({ store, maxSessions: 1, clock: () => now });
  async function send(path, method = 'GET', auth, body) {
    const response = await handle(new Request('https://local.test' + path, {
      method, headers: { ...(auth ? { Authorization: 'Bearer ' + auth } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
      ...(body ? { body: JSON.stringify(body) } : {})
    }));
    return { status: response.status, body: await response.json() };
  }
  const created = await Promise.all([
    send('/v1/sessions', 'POST', null, { name: 'Host A' }),
    send('/v1/sessions', 'POST', null, { name: 'Host B' })
  ]);
  assert.deepEqual(created.map(entry => entry.status).sort(), [201, 503]);
  const { id, hostToken, viewerToken } = created.find(entry => entry.status === 201).body;
  const path = '/v1/sessions/' + id;
  const png = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+nmFEAAAAASUVORK5CYII=';
  const results = await Promise.all([
    send(path + '/join', 'POST', viewerToken, { name: 'A' }),
    send(path + '/join', 'POST', viewerToken, { name: 'B' }),
    send(path + '/frame', 'POST', hostToken, { image: png, width: 1, height: 1 })
  ]);
  assert.deepEqual(results.map(entry => entry.status), [201, 201, 200]);
  const state = await send(path + '/state', 'GET', hostToken);
  assert.equal(state.body.participants.length, 2);
  assert.equal(state.body.frame.image, png);
  const { participantToken, participantId } = results[0].body;
  await send(path + '/request-control', 'POST', participantToken, {});
  await send(path + '/control', 'POST', hostToken, { participantId, allowed: true });
  const after = await send(path + '/state', 'GET', hostToken);
  assert.equal(after.body.frame.image, png);
  assert.equal(after.body.participants.find(member => member.id === participantId).allowed, true);
  now += 20_001;
  await store.cleanup(now);
  assert.equal(db.prepare('SELECT count(*) AS count FROM shared_sessions').get().count, 0);
  assert.equal((await send(path + '/state', 'GET', hostToken)).status, 404);
});
