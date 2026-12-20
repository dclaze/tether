import test from 'node:test';
import assert from 'node:assert/strict';
import { checkClaims } from './check-oidc.mjs';

test('OIDC preflight requires the expected immutable repository, environment and audience', () => {
  const sub = 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production';
  assert.doesNotThrow(() => checkClaims({ sub, aud: 'sts.amazonaws.com' }));
  assert.throws(() => checkClaims({ sub: 'repo:dclaze/tether:environment:tether-signaling-production', aud: 'sts.amazonaws.com' }));
  assert.throws(() => checkClaims({ sub, aud: 'unexpected' }));
});
