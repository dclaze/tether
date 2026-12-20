import test from 'node:test';
import assert from 'node:assert/strict';
import { createSharingServer } from './server.mjs';

const png = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+nmFEAAAAASUVORK5CYII=';
test('shared browser: real HTTP roles, frames, peer presence, tap grants, expiry, stop', async t => {
  let now = Date.now();
  const server = createSharingServer({ clock: () => now });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }));
  const origin = `http://127.0.0.1:${server.address().port}`;
  async function request(path, { method = 'GET', token, data, expected = 200 } = {}) {
    const response = await fetch(origin + path, {
      method, headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}), ...(data ? { 'Content-Type': 'application/json' } : {}) },
      ...(data ? { body: JSON.stringify(data) } : {})
    });
    assert.equal(response.status, expected, path);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    return response.json();
  }
  const created = await request('/v1/sessions', { method: 'POST', data: { name: 'Host' }, expected: 201 });
  const base = '/v1/sessions/' + created.id;
  const invitation = new URL(created.viewerUrl);
  assert.equal(invitation.origin, origin);
  assert.equal(invitation.pathname, '/viewer/' + created.id);
  assert.equal(new URLSearchParams(invitation.hash.slice(1)).get('token'), created.viewerToken);
  const page = await fetch(origin + invitation.pathname);
  assert.equal(page.status, 200);
  assert.match(await page.text(), /Join a shared browser/);
  const host = created.hostToken;
  const invite = created.viewerToken;
  await request(base + '/state', { token: invite, expected: 403 });
  const alice = await request(base + '/join', { method: 'POST', token: invite, data: { name: 'Alice' }, expected: 201 });
  const bob = await request(base + '/join', { method: 'POST', token: invite, data: { name: 'Bob' }, expected: 201 });
  assert.notEqual(alice.participantToken, bob.participantToken);
  const aliceToken = alice.participantToken;
  const bobToken = bob.participantToken;
  const frame = { image: png, width: 1, height: 1 };
  await request(base + '/frame', { method: 'POST', token: aliceToken, data: frame, expected: 403 });
  assert.equal((await request(base + '/frame', { method: 'POST', token: host, data: frame })).sequence, 1);
  await request(base + '/frame', { method: 'POST', token: host, data: frame, expected: 429 });
  let state = await request(base + '/state?after=0', { token: aliceToken });
  assert.equal(state.frame.image, png);
  assert.equal(state.participants.length, 2);
  assert.equal(state.participants[0].allowed, false);
  assert.notEqual(state.participants[0].color, state.participants[1].color);
  const tap = { x: .25, y: .65, action: 'tap', frameSequence: 1 };
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: tap });
  state = await request(base + '/state?after=0', { token: host });
  assert.equal(state.events[0].allowed, false);
  assert.equal(state.events[0].participantId, alice.participantId);
  assert.deepEqual(state.participants[0].pointer, { x: .25, y: .65 });
  await request(base + '/control', { method: 'POST', token: aliceToken, data: { participantId: alice.participantId, allowed: true }, expected: 403 });
  await request(base + '/request-control', { method: 'POST', token: aliceToken, data: {} });
  state = await request(base + '/state?after=1', { token: host });
  assert.equal(state.participants[0].requested, true);
  assert.equal(state.participants[1].allowed, false);
  await request(base + '/control', { method: 'POST', token: host, data: { participantId: alice.participantId, allowed: true } });
  now += 300;
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: tap });
  await request(base + '/pointer', { token: bobToken, method: 'POST', data: tap });
  state = await request(base + '/state?after=1', { token: host });
  assert.equal(state.events.length, 2);
  assert.equal(state.events[0].allowed, true);
  assert.equal(state.events[1].allowed, false);
  assert.equal(state.events[0].frameSequence, 1);
  assert.equal(state.participants[0].allowed, true);
  assert.equal(state.participants[0].requested, false);
  const view = await request(base + '/state?after=1', { token: bobToken });
  assert.ok(view.events.every(event => event.allowed === false));
  await request(base + '/control', { method: 'POST', token: host, data: { participantId: alice.participantId, allowed: false } });
  state = await request(base + '/state?after=1', { token: host });
  assert.ok(state.events.every(event => event.allowed === false));
  now += 300;
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: { ...tap, x: 2 }, expected: 400 });
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: tap });
  state = await request(base + '/state?after=3', { token: host });
  assert.equal(state.events[0].allowed, false);
  const textAction = { ...tap, action: 'type', text: 'Local typed text' };
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: textAction, expected: 403 });
  await request(base + '/control', { method: 'POST', token: host, data: { participantId: alice.participantId, allowed: true } });
  now += 300;
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: textAction });
  now += 300;
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: { ...tap, action: 'scroll', deltaX: 0, deltaY: 200 } });
  now += 300;
  await request(base + '/pointer', { token: aliceToken, method: 'POST', data: { ...tap, action: 'key', key: 'Backspace' } });
  state = await request(base + '/state?after=4', { token: host });
  assert.deepEqual(state.events.map(event => event.action), ['type', 'scroll', 'key']);
  assert.equal(state.events[0].text, 'Local typed text');
  assert.equal(state.events[1].deltaY, 200);
  assert.equal(state.events[2].key, 'Backspace');
  assert.ok(state.events.every(event => event.allowed));
  for (const token of [aliceToken, bobToken]) {
    const viewer = await request(base + '/state?after=4', { token });
    assert.deepEqual(viewer.events, []);
    assert.ok(!JSON.stringify(viewer).includes('Local typed text'));
  }
  await request(base + '/control', { method: 'POST', token: host, data: { participantId: alice.participantId, allowed: false } });
  assert.deepEqual((await request(base + '/state?after=4', { token: host })).events, []);
  await request(base, { method: 'DELETE', token: aliceToken, expected: 403 });
  await request(base, { method: 'DELETE', token: host });
  await request(base + '/state', { token: aliceToken, expected: 404 });
  await request(base + '/join', { method: 'POST', token: invite, data: { name: 'Late' }, expected: 404 });

  const expired = await request('/v1/sessions', { method: 'POST', data: { name: 'Host' }, expected: 201 });
  now += 20_001;
  await request('/v1/sessions/' + expired.id + '/state', { token: expired.hostToken, expected: 404 });
});
