import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, symlink, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { readHarnessProfile } from './harness-profile.mjs';

test('harness reads only configured bounded local PNG and safe label', async t => {
  const root = await mkdtemp(join(tmpdir(), 'tether-profile-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const avatar = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jM9sAAAAASUVORK5CYII=';
  const file = join(root, 'avatar.png');
  await writeFile(file, Buffer.from(avatar, 'base64'));
  assert.deepEqual(await readHarnessProfile({}), null);
  assert.deepEqual(await readHarnessProfile({ TETHER_HARNESS_NAME: 'Agent fixture', TETHER_HARNESS_AVATAR_FILE: file }), { name: 'Agent fixture', avatar });
  assert.equal(await readHarnessProfile({ TETHER_HARNESS_NAME: 'unsafe\u202e' }), null);
  const link = join(root, 'link.png');
  await symlink(file, link);
  assert.deepEqual(await readHarnessProfile({ TETHER_HARNESS_NAME: 'Fixture', TETHER_HARNESS_AVATAR_FILE: link }), { name: 'Fixture' });
  await writeFile(file, Buffer.alloc(6145));
  assert.equal(await readHarnessProfile({ TETHER_HARNESS_AVATAR_FILE: file }), null);
});
