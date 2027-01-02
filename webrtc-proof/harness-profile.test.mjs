import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, symlink, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { readHarnessProfile, harnessEnvironment, harnessSessionUrl } from './harness-profile.mjs';

test('session return links are explicit, bounded and scoped to conversation identifiers', async () => {
  const id = '01a294d0-dca4-71a1-8a8a-5c70447cd158';
  const url = `codex://threads/${id}`;
  assert.equal(harnessSessionUrl(url), url);
  assert.equal(harnessSessionUrl(`https://chatgpt.com/c/${id}`), `https://chatgpt.com/c/${id}`);
  for (const unsafe of [`CODEX://threads/${id}`, `https://CHATGPT.com/c/${id}`, `${url}?token=secret`, `${url}#secret`, `https://chatgpt.com.evil.test/c/${id}`, `https://evil.test/c/${id}`, `intent://threads/${id}`, 'file:///tmp/secret']) {
    assert.equal(harnessSessionUrl(unsafe), null);
    assert.throws(() => harnessEnvironment({ sessionUrl: unsafe }), /Invalid harness profile/);
  }
  assert.deepEqual(await readHarnessProfile(harnessEnvironment({ sessionUrl: url }, {})), { name: 'Agent', sessionUrl: url });
  assert.equal(harnessEnvironment({ name: 'Different session' }, { TETHER_HARNESS_SESSION_URL: url }).TETHER_HARNESS_SESSION_URL, undefined);
});

test('harness reads only configured bounded local PNG and safe label', async t => {
  const root = await mkdtemp(join(tmpdir(), 'tether-profile-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const avatar = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jM9sAAAAASUVORK5CYII=';
  const file = join(root, 'avatar.png');
  await writeFile(file, Buffer.from(avatar, 'base64'));
  assert.deepEqual(await readHarnessProfile({}), null);
  const defaults = { TETHER_HARNESS_NAME: 'Machine default', TETHER_HARNESS_AVATAR_FILE: file };
  const override = harnessEnvironment({ name: 'Current harness', avatarPng: avatar }, defaults);
  assert.deepEqual(await readHarnessProfile(override), { name: 'Current harness', avatar });
  assert.equal(override.TETHER_HARNESS_AVATAR_FILE, undefined);
  assert.equal(defaults.TETHER_HARNESS_AVATAR_FILE, file);
  assert.deepEqual(await readHarnessProfile(harnessEnvironment({ name: 'One session' }, defaults)), { name: 'One session' });
  assert.throws(() => harnessEnvironment({ avatarPng: 'https://example.test/avatar.png' }, defaults), /Invalid harness profile/);
  assert.throws(() => harnessEnvironment({ avatarPng: 'A'.repeat(8200) }, defaults), /Invalid harness profile/);
  assert.deepEqual(await readHarnessProfile({ TETHER_HARNESS_NAME: 'Agent fixture', TETHER_HARNESS_AVATAR_FILE: file }), { name: 'Agent fixture', avatar });
  assert.equal(await readHarnessProfile({ TETHER_HARNESS_NAME: 'unsafe\u202e' }), null);
  const link = join(root, 'link.png');
  await symlink(file, link);
  assert.deepEqual(await readHarnessProfile({ TETHER_HARNESS_NAME: 'Fixture', TETHER_HARNESS_AVATAR_FILE: link }), { name: 'Fixture' });
  await writeFile(file, Buffer.alloc(6145));
  assert.equal(await readHarnessProfile({ TETHER_HARNESS_AVATAR_FILE: file }), null);
});


test('requesting session ID is explicit, scoped to each request and bounded', async () => {
  const id = '01a294d0-dca4-71a1-8a8a-5c70447cd158';
  const url = `codex://threads/${id}`;
  assert.deepEqual(await readHarnessProfile(harnessEnvironment({ name: 'Codex', sessionId: id }, {})), { name: 'Codex', sessionId: id });
  assert.equal(harnessEnvironment({ name: 'Next' }, { TETHER_HARNESS_SESSION_ID: id }).TETHER_HARNESS_SESSION_ID, undefined);
  const configured = { TETHER_HARNESS_NAME: 'Codex', TETHER_HARNESS_AVATAR_FILE: '/private/avatar.png', TETHER_HARNESS_SESSION_URL: url };
  const sessionOnly = harnessEnvironment({ sessionId: id }, configured);
  assert.equal(sessionOnly.TETHER_HARNESS_NAME, 'Codex');
  assert.equal(sessionOnly.TETHER_HARNESS_AVATAR_FILE, '/private/avatar.png');
  assert.equal(sessionOnly.TETHER_HARNESS_SESSION_URL, undefined);
  assert.equal(sessionOnly.TETHER_HARNESS_SESSION_ID, id);
  assert.throws(() => harnessEnvironment({ sessionId: 'not-an-id' }), /Invalid harness profile/);
  assert.throws(() => harnessEnvironment({ sessionId: '11111111-1111-1111-1111-111111111111', sessionUrl: url }), /Invalid harness profile/);
});
