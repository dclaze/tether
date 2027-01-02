import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { Readable } from 'node:stream';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync } from 'node:fs';
import worker, { createRendezvous } from './rendezvous.mjs';
import { createSignalKey, sealSignal, openSignal } from './rendezvous-crypto.mjs';
import { sealPairOffer, openPairOffer, makePairEnrollmentProof, derivePairEnrollmentPublicKey } from '../webrtc-proof/pair-crypto.mjs';

const enrollmentId = '0-test-machine';
const enrollmentKey = createSignalKey();

test('peer alone can read a bounded sanitized close receipt after the original deadline', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const path = `/v1/rooms/${room.id}`;
  const peer = (await f.send(path + '/join', 'POST', room.inviteToken, {})).body.peerToken;
  assert.equal((await f.send(path + '/close', 'POST', peer, {reason:'denied'})).status, 403);
  assert.equal((await f.send(path + '/close', 'POST', room.hostToken, {reason:'private'})).status, 400);
  assert.equal((await f.send(path + '/close', 'POST', room.hostToken, {reason:'denied', extra:'private'})).status, 400);
  f.advance(119000);
  assert.equal((await f.send(path + '/close', 'POST', room.hostToken, {reason:'denied'})).status, 200);
  assert.equal((await f.send(path + '/state', 'GET', room.hostToken)).status, 403);
  assert.equal((await f.send(path + '/approve', 'POST', peer, {})).status, 403);
  const receipt = await f.send(path + '/state', 'GET', peer);
  assert.deepEqual(receipt.body, {joined:true, approved:false, expiresAt:room.expiresAt, messages:[], closeReason:'denied'});
  const proof = await makePairEnrollmentProof(enrollmentKey, enrollmentId, room.id, peer);
  assert.equal((await f.send('/v1/pairs', 'POST', peer, {roomId:room.id, enrollmentId, proof})).status, 404);
  const record = JSON.parse(f.db.prepare('SELECT state FROM rendezvous_rooms WHERE id = ?').get(room.id).state);
  assert.deepEqual(Object.keys(record).sort(), ['closed','deadline','limits','peer']);
  assert.equal(record.closed, 'denied');
  f.advance(2000);
  assert.equal((await f.send(path + '/state', 'GET', peer)).body.closeReason, 'denied');
  f.advance(120001);
  assert.equal((await f.send(path + '/state', 'GET', peer)).status, 404);
});

test('close without a joined peer deletes the room instead of retaining a receipt', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const path = `/v1/rooms/${room.id}`;
  assert.equal((await f.send(path + '/close', 'POST', room.hostToken, {reason:'cancelled'})).status, 200);
  assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM rendezvous_rooms').get().count, 0);
});

test('an approved room cannot be relabeled as denied or cancelled', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const path = `/v1/rooms/${room.id}`;
  const peer = (await f.send(path + '/join', 'POST', room.inviteToken, {})).body.peerToken;
  assert.equal((await f.send(path + '/approve', 'POST', room.hostToken, {})).status, 200);
  assert.equal((await f.send(path + '/close', 'POST', room.hostToken, {reason:'denied'})).status, 409);
  assert.equal((await f.send(path + '/state', 'GET', peer)).body.approved, true);
  assert.equal((await f.send(path, 'DELETE', room.hostToken)).status, 200);
});

test('temporary room diagnostics are host-only, allowlisted, bounded, and visible only to the joined peer', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const path = `/v1/rooms/${room.id}`;
  const event = { event: 'ready' };
  assert.equal((await f.send(path + '/diagnostics', 'POST', room.inviteToken, event)).status, 403);
  assert.equal((await f.send(path + '/diagnostics', 'POST', room.hostToken, {event:'ready', text:'private'})).status, 400);
  assert.equal((await f.send(path + '/diagnostics', 'POST', room.hostToken, {event:'private'})).status, 400);
  assert.equal((await f.send(path + '/diagnostics', 'POST', room.hostToken, event)).status, 200);
  const peer = (await f.send(path + '/join', 'POST', room.inviteToken, {})).body.peerToken;
  assert.equal((await f.send(path + '/diagnostics', 'POST', peer, event)).status, 403);
  assert.deepEqual((await f.send(path + '/state', 'GET', room.hostToken)).body.diagnostics, undefined);
  assert.deepEqual((await f.send(path + '/state', 'GET', peer)).body.diagnostics, ['ready']);
  assert.equal((await f.send(path + '/approve', 'POST', room.hostToken, {})).status, 200);
  assert.equal((await f.send(path + '/diagnostics', 'POST', room.hostToken, {event:'approval-ack'})).status, 200);
  assert.deepEqual((await f.send(path + '/state', 'GET', peer)).body.diagnostics, ['ready', 'approval-ack']);
  for (let i=0; i<19; i++) { f.advance(1000); await f.send(path + '/diagnostics', 'POST', room.hostToken, {event:'background'}); }
  assert.equal((await f.send(path + '/state', 'GET', peer)).body.diagnostics.length, 16);
  f.advance(120001);
  assert.equal((await f.send(path + '/state', 'GET', peer)).status, 404);
});

function fixture(start = 1_800_000_000_000, maxRooms = 2, configured = true) {
  const db = new DatabaseSync(':memory:');
  db.exec(readFileSync(new URL('rendezvous-schema.sql', import.meta.url), 'utf8'));
  if (configured) db.prepare('INSERT INTO rendezvous_enrollments (slot, id, public_key) VALUES (?, ?, ?)').run(0, enrollmentId, derivePairEnrollmentPublicKey(enrollmentKey));
  const binding = { prepare(sql) {
    const statement = db.prepare(sql);
    return { first: async () => statement.get(), bind: (...values) => ({ first: async () => statement.get(...values),
      run: async () => ({ meta: { changes: Number(statement.run(...values).changes) } }) }) };
  } };
  let now = start;
  db.prepare('INSERT INTO rendezvous_maintenance (id, completed_at) VALUES (?, ?)').run('cleanup', now);
  const handle = createRendezvous({ db: binding, rateKey: 'r'.repeat(43), clock: () => now, maxRooms });
  const send = async (path, method = 'GET', token, data, ip = '203.0.113.1') => {
    const result = await handle(new Request('https://signal.test' + path, { method, headers: {
      'CF-Connecting-IP': ip, ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(data !== undefined ? { 'Content-Type': 'application/json' } : {})
    }, ...(data !== undefined ? { body: JSON.stringify(data) } : {}) }));
    return { status: result.status, body: await result.json() };
  };
  return { db, send, handle, advance: millis => { now += millis; } };
}

test('extended invitation remains pending for ten minutes with bounded polling and explicit approval', async t => {
  const start = 1_800_000_000_000;
  const f = fixture(start);
  t.after(() => f.db.close());
  assert.equal((await f.send('/v1/rooms', 'POST', null, { lifetimeSeconds: 601 })).status, 400);
  const created = await f.send('/v1/rooms', 'POST', null, { lifetimeSeconds: 600 });
  assert.equal(created.status, 201);
  assert.equal(created.body.expiresAt, start + 600_000);
  const { id, hostToken, inviteToken } = created.body;
  const path = `/v1/rooms/${id}`;
  const peer = (await f.send(`${path}/join`, 'POST', inviteToken, {})).body.peerToken;
  for (let i = 0; i < 299; i++) {
    f.advance(2000);
    assert.equal((await f.send(`${path}/state`, 'GET', hostToken)).status, 200);
    const state = await f.send(`${path}/state`, 'GET', peer);
    assert.equal(state.status, 200);
    assert.equal(state.body.approved, false);
  }
  assert.equal((await f.send(`${path}/approve`, 'POST', hostToken, {})).status, 200);
  assert.equal((await f.send(`${path}/state`, 'GET', peer)).body.approved, true);
  f.advance(2001);
  assert.equal((await f.send(`${path}/state`, 'GET', peer)).status, 404);
});

test('extended pending pairing permits late explicit approval and a ten-minute reconnect offer', async t => {
  const start = Date.now() - 599_000;
  const f = fixture(start);
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, { lifetimeSeconds: 600 })).body;
  const { peerToken } = (await f.send(`/v1/rooms/${room.id}/join`, 'POST', room.inviteToken, {})).body;
  const proof = await makePairEnrollmentProof(enrollmentKey, enrollmentId, room.id, peerToken);
  const created = await f.send('/v1/pairs', 'POST', peerToken, { roomId: room.id, enrollmentId, proof });
  assert.equal(created.status, 201);
  assert.equal(created.body.expiresAt, room.expiresAt);
  const { pairId, phoneToken, machineToken } = created.body;
  const path = `/v1/pairs/${pairId}`;
  f.advance(599_000);
  assert.deepEqual((await f.send(`${path}/state`, 'GET', machineToken)).body, { approved: false, offer: null });
  assert.equal((await f.send(`${path}/approve`, 'POST', phoneToken, {})).status, 200);
  f.db.prepare('UPDATE rendezvous_maintenance SET completed_at = ? WHERE id = ?').run(start + 599_000, 'cleanup');
  const next = (await f.send('/v1/rooms', 'POST', null, { lifetimeSeconds: 600 })).body;
  await f.send(`/v1/rooms/${next.id}/join`, 'POST', next.inviteToken, {});
  const payload = { role: 'agent-host', origin: 'https://signal.test', id: next.id, expiresAt: next.expiresAt, hostToken: next.hostToken, key: createSignalKey() };
  const offer = await sealPairOffer(createSignalKey(), pairId, payload);
  assert.equal((await f.send(`${path}/offer`, 'POST', machineToken, offer)).status, 200);
  assert.equal((await f.send(path, 'DELETE', phoneToken)).status, 200);
  assert.equal((await f.send(`${path}/state`, 'GET', machineToken)).status, 404);
});

test('one-use join, explicit approval and encrypted peer negotiation', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const created = await f.send('/v1/rooms', 'POST', null, {});
  assert.equal(created.status, 201);
  const { id, hostToken, inviteToken, expiresAt } = created.body;
  const path = `/v1/rooms/${id}`;
  const joined = await Promise.all([f.send(path + '/join', 'POST', inviteToken, {}), f.send(path + '/join', 'POST', inviteToken, {})]);
  assert.deepEqual(joined.map(entry => entry.status).sort(), [201, 403]);
  const peerToken = joined.find(entry => entry.status === 201).body.peerToken;
  const secret = createSignalKey();
  const envelope = { version: 1, type: 'offer', session: id, expires: expiresAt, sdp: 'synthetic SDP with private candidate' };
  const offer = await sealSignal(secret, envelope);
  assert.equal((await f.send(path + '/messages', 'POST', hostToken, offer)).status, 403);
  assert.equal((await f.send(path + '/approve', 'POST', peerToken, {})).status, 403);
  assert.equal((await f.send(path + '/state', 'GET', peerToken)).body.approved, false);
  assert.equal((await f.send(path + '/approve', 'POST', hostToken, {})).status, 200);
  assert.equal((await f.send(path + '/messages', 'POST', hostToken, offer)).status, 201);
  const state = await f.send(path + '/state?after=0', 'GET', peerToken);
  assert.equal(state.body.messages.length, 1);
  assert.deepEqual(await openSignal(secret, { session: id, expires: expiresAt, ...state.body.messages[0] }), envelope);
  assert.ok(!JSON.stringify(f.db.prepare('SELECT * FROM rendezvous_rooms').all()).includes('synthetic SDP'));
  assert.ok(!JSON.stringify(f.db.prepare('SELECT * FROM rendezvous_rooms').all()).includes(secret));
  const tampered = { session: id, expires: expiresAt + 1, ...state.body.messages[0] };
  await assert.rejects(openSignal(secret, tampered));
  const ciphertext = state.body.messages[0].ciphertext;
  const altered = { session: id, expires: expiresAt, ...state.body.messages[0], ciphertext: (ciphertext[0] === 'A' ? 'B' : 'A') + ciphertext.slice(1) };
  await assert.rejects(openSignal(secret, altered));
  assert.equal((await f.send(path + '/messages', 'POST', hostToken, offer)).status, 409);
  const answer = await sealSignal(secret, { version: 1, type: 'answer', session: id, expires: expiresAt, sdp: 'synthetic answer' });
  assert.equal((await f.send(path + '/messages', 'POST', peerToken, answer)).status, 201);
  const hostState = await f.send(path + '/state?after=0', 'GET', hostToken);
  assert.equal((await openSignal(secret, { session: id, expires: expiresAt, ...hostState.body.messages[0] })).sdp, 'synthetic answer');
  for (let attempt = 0; attempt < 3; attempt++) assert.equal((await f.send(path + '/state?after=0', 'GET', peerToken)).status, 200);
  assert.equal((await f.send(path + '/state?after=0', 'GET', peerToken)).status, 429);
  assert.deepEqual((await f.send(path + '/state?after=1', 'GET', peerToken)).body.messages, []);
  assert.equal((await f.send(path, 'DELETE', peerToken)).status, 403);
  assert.equal((await f.send(path, 'DELETE', hostToken)).status, 200);
  assert.equal((await f.send(path + '/state', 'GET', peerToken)).status, 404);
});

test('expiry, room capacity, request validation and per-IP rate limiting', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const one = await f.send('/v1/rooms', 'POST', null, {});
  const two = await f.send('/v1/rooms', 'POST', null, {});
  assert.equal(one.status, 201);
  assert.equal(two.status, 201);
  assert.equal((await f.send('/v1/rooms', 'POST', null, {})).status, 503);
  assert.equal((await f.send(`/v1/rooms/${one.body.id}/join`, 'POST', 'x'.repeat(43), {})).status, 403);
  const rates = await Promise.all(Array.from({ length: 8 }, () => f.send('/v1/rooms', 'POST', null, {}, '203.0.113.9')));
  assert.ok(rates.some(entry => entry.status === 429));
  f.advance(120_001);
  assert.equal((await f.send(`/v1/rooms/${one.body.id}/state`, 'GET', one.body.hostToken)).status, 404);
  assert.equal((await f.send('/v1/rooms', 'POST', null, {})).status, 503);
  f.db.prepare('UPDATE rendezvous_maintenance SET completed_at = ? WHERE id = ?').run(1_800_000_120_001, 'cleanup');
  assert.equal((await f.send('/v1/rooms', 'POST', null, {})).status, 201);
});

test('HTTP signaling refuses unauthenticated traffic and never returns plaintext SDP', async t => {
  const f = fixture();
  t.after(() => f.db.close());
  const server = createServer(async (incoming, outgoing) => {
    const body = ['GET', 'HEAD'].includes(incoming.method) ? undefined : Readable.toWeb(incoming);
    const request = new Request(`http://127.0.0.1:${server.address().port}${incoming.url}`, {
      method: incoming.method, headers: incoming.headers, body, duplex: 'half'
    });
    const result = await f.handle(request);
    outgoing.writeHead(result.status, Object.fromEntries(result.headers));
    outgoing.end(Buffer.from(await result.arrayBuffer()));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }));
  const origin = `http://127.0.0.1:${server.address().port}`;
  const send = async (path, method, token, data) => {
    const response = await fetch(origin + path, { method, headers: { 'CF-Connecting-IP': '203.0.113.2',
      ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(data ? { 'Content-Type': 'application/json' } : {}) },
    ...(data ? { body: JSON.stringify(data) } : {}) });
    return { status: response.status, body: await response.json() };
  };
  const room = (await send('/v1/rooms', 'POST', null, {})).body;
  const base = `/v1/rooms/${room.id}`;
  assert.equal((await send(base + '/state', 'GET')).status, 401);
  const peer = (await send(base + '/join', 'POST', room.inviteToken, {})).body;
  assert.equal((await send(base + '/approve', 'POST', room.hostToken, {})).status, 200);
  const secret = createSignalKey();
  const envelope = { version: 1, type: 'offer', session: room.id, expires: room.expiresAt, sdp: 'private synthetic SDP' };
  assert.equal((await send(base + '/messages', 'POST', room.hostToken, await sealSignal(secret, envelope))).status, 201);
  const state = await send(base + '/state?after=0', 'GET', peer.peerToken);
  assert.ok(!JSON.stringify(state).includes(envelope.sdp));
  assert.deepEqual(await openSignal(secret, { session: room.id, expires: room.expiresAt, ...state.body.messages[0] }), envelope);
  assert.equal((await send(base, 'DELETE', room.hostToken)).status, 200);
});

test('scheduled cleanup physically deletes expired rooms and rate buckets only', async t => {
  const db = new DatabaseSync(':memory:');
  db.exec(readFileSync(new URL('rendezvous-schema.sql', import.meta.url), 'utf8'));
  t.after(() => db.close());
  const now = Date.now();
  const addRoom = db.prepare('INSERT INTO rendezvous_rooms (id, version, expires_at, state) VALUES (?, 0, ?, ?)');
  addRoom.run('expired', now - 1000, '{}');
  addRoom.run('active', now + 60_000, '{}');
  const addRate = db.prepare('INSERT INTO rendezvous_rates (bucket, expires_at, count) VALUES (?, ?, 1)');
  addRate.run('expired', now - 1000);
  addRate.run('active', now + 60_000);
  const DB = { prepare(sql) {
    const statement = db.prepare(sql);
    return { bind: (...values) => ({ run: async () => ({ meta: { changes: Number(statement.run(...values).changes) } }) }) };
  } };
  await worker.scheduled(null, { DB });
  assert.deepEqual(db.prepare('SELECT id FROM rendezvous_rooms').all().map(row => row.id), ['active']);
  assert.deepEqual(db.prepare('SELECT bucket FROM rendezvous_rates').all().map(row => row.bucket), ['active']);
  assert.ok(db.prepare("SELECT completed_at FROM rendezvous_maintenance WHERE id = 'cleanup'").get().completed_at >= now);
});

test('persistent owner approval survives room expiry and handler restart, binds new offers and revokes both roles', async t => {
  const start = Date.now() - 120_001;
  const f = fixture(start);
  t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const { peerToken } = (await f.send(`/v1/rooms/${room.id}/join`, 'POST', room.inviteToken, {})).body;
  const enrollmentBody = { roomId: room.id, enrollmentId, proof: await makePairEnrollmentProof(enrollmentKey, enrollmentId, room.id, peerToken) };
  assert.equal((await f.send('/v1/pairs', 'POST', room.hostToken, enrollmentBody, '203.0.113.5')).status, 403);
  const invalidProof = await makePairEnrollmentProof(createSignalKey(), enrollmentId, room.id, peerToken);
  assert.equal((await f.send('/v1/pairs', 'POST', peerToken, { ...enrollmentBody, proof: invalidProof }, '203.0.113.5')).status, 403);
  const created = await f.send('/v1/pairs', 'POST', peerToken, enrollmentBody);
  assert.equal(created.status, 201);
  assert.equal((await f.send('/v1/pairs', 'POST', peerToken, enrollmentBody, '203.0.113.5')).status, 409);
  const { pairId, phoneToken, machineToken } = created.body;
  const path = `/v1/pairs/${pairId}`;
  assert.equal((await f.send(path + '/state')).status, 401);
  assert.equal((await f.send(path + '/state', 'GET', peerToken)).status, 403);
  assert.deepEqual((await f.send(path + '/state', 'GET', machineToken)).body, { approved: false, offer: null });
  assert.equal((await f.send(path + '/approve', 'POST', machineToken, {})).status, 403);
  assert.equal((await f.send(path + '/offer', 'POST', machineToken, {})).status, 403);
  assert.equal((await f.send(path + '/approve', 'POST', phoneToken, {})).status, 200);

  const initial = f.db.prepare('SELECT * FROM rendezvous_pairs').get();
  assert.equal(initial.expires_at, null);
  assert.ok(!initial.state.includes(phoneToken) && !initial.state.includes(machineToken));
  f.advance(120_001);
  f.db.prepare('UPDATE rendezvous_maintenance SET completed_at = ? WHERE id = ?').run(start + 120_001, 'cleanup');
  assert.equal((await f.send(`/v1/rooms/${room.id}/state`, 'GET', room.hostToken)).status, 404);
  const next = (await f.send('/v1/rooms', 'POST', null, {})).body;
  await f.send(`/v1/rooms/${next.id}/join`, 'POST', next.inviteToken, {});
  const pairKey = createSignalKey();
  const payload = { role: 'agent-host', origin: 'https://signal.test', id: next.id, expiresAt: next.expiresAt, hostToken: next.hostToken, key: createSignalKey() };
  const offer = await sealPairOffer(pairKey, pairId, payload);
  assert.deepEqual(await openPairOffer(pairKey, pairId, offer), payload);
  await assert.rejects(openPairOffer(pairKey, createSignalKey().slice(0, 22), offer));
  await assert.rejects(openPairOffer(pairKey, pairId, { ...offer, expiresAt: offer.expiresAt + 1 }));
  assert.equal((await f.send(path + '/offer', 'POST', phoneToken, offer)).status, 403);
  assert.equal((await f.send(path + '/offer', 'POST', machineToken, offer)).status, 200);
  const closedRoom = (await f.send('/v1/rooms', 'POST', null, {}, '203.0.113.7')).body;
  await f.send(`/v1/rooms/${closedRoom.id}/join`, 'POST', closedRoom.inviteToken, {}, '203.0.113.7');
  const closedOffer = await sealPairOffer(pairKey, pairId, { ...payload, id:closedRoom.id, expiresAt:closedRoom.expiresAt, hostToken:closedRoom.hostToken });
  await f.send(`/v1/rooms/${closedRoom.id}/close`, 'POST', closedRoom.hostToken, {reason:'cancelled'}, '203.0.113.7');
  assert.equal((await f.send(path + '/offer', 'POST', machineToken, closedOffer, '203.0.113.7')).status, 400);
  assert.deepEqual((await f.send(path + '/state', 'GET', phoneToken)).body, { approved: true, offer });
  const stored = f.db.prepare('SELECT * FROM rendezvous_pairs').get();
  for (const secret of [pairKey, next.hostToken, payload.key]) assert.ok(!stored.state.includes(secret));
  // Reconstruct the handler to simulate a service restart, preserving only the database.
  const restarted = createRendezvous({ db: { prepare(sql) {
    const statement = f.db.prepare(sql);
    return { bind: (...values) => ({ first: async () => statement.get(...values),
      run: async () => ({ meta: { changes: Number(statement.run(...values).changes) } }) }) };
  } }, rateKey: 'r'.repeat(43), clock: () => start + 120_001 });
  const response = await restarted(new Request('https://signal.test' + path + '/state', { headers: { 'CF-Connecting-IP': '203.0.113.2', Authorization: `Bearer ${phoneToken}` } }));
  assert.deepEqual(await response.json(), { approved: true, offer });
  f.advance(120_001);
  assert.deepEqual((await f.send(path + '/state', 'GET', machineToken)).body, { approved: true, offer: null });
  assert.equal((await f.send(path, 'DELETE', phoneToken)).status, 200);
  assert.equal((await f.send(path + '/state', 'GET', machineToken)).status, 404);
  assert.equal((await f.send(path + '/approve', 'POST', phoneToken, {})).status, 404);
  assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM rendezvous_pairs').get().count, 0);
});

test('persistent enrollment is disabled by default and designated machine capacity is four durable slots', async t => {
  const disabled = fixture(Date.now(), 8, false);
  const f = fixture(Date.now(), 8);
  t.after(() => { f.db.close(); disabled.db.close(); });
  async function newPair(fixture, ip) {
    const room = (await fixture.send('/v1/rooms', 'POST', null, {}, ip)).body;
    const { peerToken } = (await fixture.send(`/v1/rooms/${room.id}/join`, 'POST', room.inviteToken, {}, ip)).body;
    const proof = await makePairEnrollmentProof(enrollmentKey, enrollmentId, room.id, peerToken);
    return fixture.send('/v1/pairs', 'POST', peerToken, { roomId: room.id, enrollmentId, proof }, ip);
  }
  assert.equal((await newPair(disabled, '203.0.113.10')).status, 403);
  assert.equal((await disabled.send('/v1/rooms', 'POST', null, {})).status, 201);
  const approved = [];
  for (let index = 0; index < 4; index++) {
    const result = await newPair(f, `203.0.113.${10 + index}`);
    assert.equal(result.status, 201);
    const { pairId, phoneToken } = result.body;
    assert.match(pairId[0], /^[A-D]$/);
    approved.push(result.body);
    assert.equal((await f.send(`/v1/pairs/${pairId}/approve`, 'POST', phoneToken, {})).status, 200);
  }
  assert.equal((await newPair(f, '203.0.113.20')).status, 503);
  await f.send(`/v1/pairs/${approved[0].pairId}`, 'DELETE', approved[0].phoneToken);
  assert.equal((await newPair(f, '203.0.113.21')).status, 201);
});

test('harness preview is encrypted, host-only, bounded and removed on consent', async t => {
  const { sealHarnessProfile } = await import('../webrtc-proof/harness-profile.mjs');
  const f = fixture(Date.now()); t.after(() => f.db.close());
  const room = (await f.send('/v1/rooms', 'POST', null, {})).body;
  const base = `/v1/rooms/${room.id}`;
  const secret = createSignalKey();
  const profile = { name: 'Synthetic harness' };
  const harness = await sealHarnessProfile(secret, room.id, room.expiresAt, profile);
  assert.equal((await f.send(base + '/join', 'POST', room.inviteToken, { harness: { ...harness, ciphertext: 'a'.repeat(11501) } })).status, 400);
  const joined = await f.send(base + '/join', 'POST', room.inviteToken, { harness });
  assert.equal(joined.status, 201);
  const host = (await f.send(base + '/state', 'GET', room.hostToken)).body;
  assert.deepEqual(host.harness, harness);
  assert.equal(host.approved, false);
  assert.equal(JSON.stringify(host).includes(profile.name), false);
  assert.equal((await f.send(base + '/state', 'GET', joined.body.peerToken)).body.harness, undefined);
  assert.equal((await f.send(base + '/state', 'GET', room.inviteToken)).status, 403);
  assert.equal((await f.send(base + '/approve', 'POST', room.hostToken, {})).status, 200);
  assert.equal((await f.send(base + '/state', 'GET', room.hostToken)).body.harness, undefined);
});
