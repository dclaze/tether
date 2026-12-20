import assert from 'node:assert/strict';

const raw = process.env.TETHER_SIGNALING_ORIGIN || '';
const origin = new URL(raw);
assert.equal(origin.protocol, 'https:', 'Signaling must use HTTPS');
assert(!origin.username && !origin.password && !origin.search && !origin.hash, 'Signaling endpoint must not contain credentials, query, or fragment');
assert(origin.pathname.length <= 128 && /^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(origin.pathname), 'Invalid endpoint path');
assert(!raw.match(/\/(?:\.|\.\.)(?:\/|$)/), 'Invalid endpoint path segment');
const base = origin.toString().replace(/\/$/, '');
const request = (path, method, token, body) => fetch(base + path, {
  method, redirect: 'error', signal: AbortSignal.timeout(10_000), headers: {
    ...(token ? { Authorization: `Bearer ${token}` } : {}),
    ...(body === undefined ? {} : { 'Content-Type': 'application/json' })
  }, ...(body === undefined ? {} : { body: JSON.stringify(body) })
});
let room;
try {
  const result = await request('/v1/rooms', 'POST', undefined, {});
  assert.equal(result.status, 201, 'Public signaling must admit a native room creation');
  room = await result.json();
  assert(/^[A-Za-z0-9_-]{22}$/.test(room.id), 'Invalid room ID');
  assert(/^[A-Za-z0-9_-]{43}$/.test(room.hostToken), 'Invalid host capability');
  assert(/^[A-Za-z0-9_-]{43}$/.test(room.inviteToken), 'Invalid invitation capability');
  assert(Number.isSafeInteger(room.expiresAt) && room.expiresAt > Date.now() && room.expiresAt <= Date.now() + 125_000, 'Unexpected room expiry');
  const path = `/v1/rooms/${room.id}/state`;
  const state = await request(path, 'GET', room.hostToken);
  assert.equal(state.status, 200, 'Host capability must read room state');
  assert.equal((await state.json()).approved, false, 'Fresh room must await owner approval');
  const unauthorized = await request(path, 'GET');
  assert.equal(unauthorized.status, 401, 'Unauthenticated room state must be denied');
  console.log('HTTPS native room creation and capability checks passed.');
} finally {
  if (room && /^[A-Za-z0-9_-]{22}$/.test(room.id) && /^[A-Za-z0-9_-]{43}$/.test(room.hostToken)) {
    const deleted = await request(`/v1/rooms/${room.id}`, 'DELETE', room.hostToken);
    assert(deleted.ok, 'Probe room deletion failed');
  }
}
