import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readCloseReceipt } from './close-receipt.mjs';

test('accepts only fixed close receipts bound to the active room deadline', () => {
  const base = { joined:true, approved:false, expiresAt:12345, messages:[] };
  assert.equal(readCloseReceipt(base, 12345), null);
  for (const reason of ['denied', 'cancelled', 'expired', 'error', 'ended']) {
    assert.equal(readCloseReceipt({...base, closeReason:reason}, 12345), reason);
  }
  for (const bad of [
    {...base, closeReason:'private'}, {...base, closeReason:'denied', approved:true},
    {...base, closeReason:'denied', joined:false}, {...base, closeReason:'denied', expiresAt:12346},
    {...base, closeReason:'denied', messages:[{}]}
  ]) assert.throws(() => readCloseReceipt(bad, 12345), /Invalid close receipt/);
});
