import test from 'node:test';
import assert from 'node:assert/strict';
import { chmod, mkdtemp, readFile, rm, stat, symlink } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { randomBytes } from 'node:crypto';
import { readPair, removePair, storePair } from './pair-store.mjs';

test('persistent pairing credentials require exclusive owner-private files', async context => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-pair-store-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const path = join(directory, 'pair.json');
  const alias = join(directory, 'alias.json');
  const record = {
    origin: 'https://fixture.invalid/stage',
    pairId: randomBytes(16).toString('base64url'),
    machineToken: randomBytes(32).toString('base64url'),
    pairKey: randomBytes(32).toString('base64url')
  };
  await storePair(path, record);
  assert.deepEqual(await readPair(path), record);
  assert.equal((await stat(path)).mode & 0o777, 0o600);
  await assert.rejects(storePair(path, record), /EEXIST/);
  assert.deepEqual(JSON.parse(await readFile(path, 'utf8')), record);
  await symlink(path, alias);
  await assert.rejects(readPair(alias));
  await chmod(path, 0o644);
  await assert.rejects(readPair(path), /Private pairing credential/);
  await chmod(path, 0o600);
  await chmod(directory, 0o755);
  await assert.rejects(readPair(path), /Private pairing directory/);
  await chmod(directory, 0o700);
  await removePair(path);
  await assert.rejects(readPair(path), /ENOENT/);
});

test('machine enrollment emits only public key material', async context => {
  const { generateEnrollmentKey, readEnrollmentSeed } = await import('./enrollment-key.mjs');
  const { derivePairEnrollmentPublicKey, makePairEnrollmentProof } = await import('./pair-crypto.mjs');
  const directory = await mkdtemp(join(tmpdir(), 'tether-enrollment-key-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const path = join(directory, 'machine.key');
  const enrollment = await generateEnrollmentKey('0-fixture', path);
  const seed = await readEnrollmentSeed(path);
  assert.deepEqual(enrollment, { enrollmentId: '0-fixture', publicKey: derivePairEnrollmentPublicKey(seed) });
  assert.equal((await stat(path)).mode & 0o777, 0o600);
  assert.equal(JSON.stringify(enrollment).includes(seed), false);
  assert.match(await makePairEnrollmentProof(seed, enrollment.enrollmentId, randomBytes(16).toString('base64url'), randomBytes(32).toString('base64url')), /^[A-Za-z0-9_-]{86}$/);
  await assert.rejects(generateEnrollmentKey('0-fixture', path), /EEXIST/);
  await chmod(path, 0o644);
  await assert.rejects(readEnrollmentSeed(path), /Owner-private enrollment key/);
});
