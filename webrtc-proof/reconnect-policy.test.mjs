import assert from 'node:assert/strict';
import test from 'node:test';
import { pairTransportAuthorized, reconnectDelay, roomPollInterval } from './reconnect-policy.mjs';

test('a stale approved lease gates transport even when broker polling has not returned', () => {
  const lease = { ready: true, approved: true, checkedAt: 12000 };
  assert.equal(pairTransportAuthorized(lease, 56999), true);
  assert.equal(pairTransportAuthorized(lease, 57000), false);
  assert.equal(pairTransportAuthorized(lease, 100000), false);
  assert.equal(pairTransportAuthorized({ ...lease, ready: false }, 12001), false);
  assert.equal(pairTransportAuthorized({ ...lease, approved: false }, 100000), true);
});

test('bounded exponential offline backoff and slower room polling reset after connection', () => {
  assert.deepEqual([0, 1, 2, 3, 4, 5, 6, 100].map(reconnectDelay), [15000, 15000, 30000, 60000, 120000, 240000, 300000, 300000]);
  assert.deepEqual([0, 1, 2, 3, 0].map(roomPollInterval), [5000, 5000, 15000, 15000, 5000]);
});
