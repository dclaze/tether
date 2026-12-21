import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { chmod, stat } from 'node:fs/promises';
import test from 'node:test';
import { callTether, startTether } from './durable-client.mjs';

test('named durable agent is reusable across callers and rejects public socket permissions', { timeout: 25000 }, async context => {
  const name = `fixture-${randomBytes(4).toString('hex')}`;
  context.after(() => callTether(name, { type: 'stop' }).catch(() => {}));
  const [first, second] = await Promise.all([startTether(name), startTether(name)]);
  assert.equal(first.ok, true);
  assert.equal(second.ok, true);
  assert.equal(first.socketPath, second.socketPath);
  const status = await callTether(name, { type: 'status' });
  assert.equal(status.data.state, 'closed');
  assert.equal((await stat(first.socketPath)).mode & 0o777, 0o600);
  try {
    await chmod(first.socketPath, 0o666);
    await assert.rejects(callTether(name, { type: 'status' }), /Private local socket/);
  } finally { await chmod(first.socketPath, 0o600); }
  const denied = await callTether(name, { type: 'view' });
  assert.equal(denied.ok, false);
  assert.match(denied.error, /not connected/);
  const stopped = await callTether(name, { type: 'stop' });
  assert.equal(stopped.state, 'stopped');
  await assert.rejects(callTether(name, { type: 'status' }), /ENOENT/);
});

test('login-service configuration persists paths and public identifiers, not key material', async context => {
  const { mkdtemp, rm, writeFile } = await import('node:fs/promises');
  const { join } = await import('node:path');
  const { tmpdir } = await import('node:os');
  const { makeLaunchAgent } = await import('./launchd-service.mjs');
  const { generateEnrollmentKey, readEnrollmentSeed } = await import('./enrollment-key.mjs');
  const directory = await mkdtemp(join(tmpdir(), 'tether-login-config-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const seedPath = join(directory, 'machine.key');
  const pairPath = join(directory, 'pair.json');
  const { enrollmentId } = await generateEnrollmentKey('0-fixture', seedPath);
  const avatarPath = join(directory, 'avatar & fixture.png');
  const imageMarker = 'DISTINCT-AVATAR-FILE-CONTENT';
  await writeFile(avatarPath, imageMarker);
  const { label, plist } = await makeLaunchAgent('fixture', pairPath, {
    TETHER_PAIR_ENROLLMENT_ID: enrollmentId, TETHER_PAIR_ENROLLMENT_KEY_FILE: seedPath,
    TETHER_HARNESS_NAME: 'Fixture Agent', TETHER_HARNESS_AVATAR_FILE: avatarPath,
    TETHER_HARNESS_AVATAR_PNG: 'INLINE-IMAGE-MUST-NOT-PERSIST', PRIVATE_SECRET: 'SECRET-MUST-NOT-PERSIST'
  });
  assert.equal(label, 'org.tether.agent.fixture');
  assert.ok(plist.includes(pairPath));
  assert.ok(plist.includes(seedPath));
  assert.ok(plist.includes('<key>RunAtLoad</key><true/>'));
  assert.ok(!plist.includes(await readEnrollmentSeed(seedPath)));
  assert.ok(plist.includes('<key>TETHER_HARNESS_NAME</key><string>Fixture Agent</string>'));
  assert.ok(plist.includes('<key>TETHER_HARNESS_AVATAR_FILE</key>'));
  assert.ok(plist.includes('avatar &amp; fixture.png'));
  assert.ok(!plist.includes(imageMarker));
  assert.ok(!plist.includes('INLINE-IMAGE-MUST-NOT-PERSIST'));
  assert.ok(!plist.includes('SECRET-MUST-NOT-PERSIST'));
  const invalid = await makeLaunchAgent('fixture', pairPath, { TETHER_HARNESS_NAME: 'unsafe\u202e', TETHER_HARNESS_AVATAR_FILE: 'https://example.test/avatar.png' });
  assert.ok(!invalid.plist.includes('TETHER_HARNESS_NAME'));
  assert.ok(!invalid.plist.includes('TETHER_HARNESS_AVATAR_FILE'));
  const path = join(directory, 'fixture.plist');
  await writeFile(path, plist, { mode: 0o600 });
  if (process.platform === 'darwin') {
    const { execFile } = await import('node:child_process');
    const { promisify } = await import('node:util');
    await promisify(execFile)('/usr/bin/plutil', ['-lint', path]);
  }
});

test('foreground login service can be stopped without installing a LaunchAgent', { timeout: 25000 }, async context => {
  const { mkdtemp, rm } = await import('node:fs/promises');
  const { tmpdir } = await import('node:os');
  const { join } = await import('node:path');
  const { spawn } = await import('node:child_process');
  const { fileURLToPath } = await import('node:url');
  const { once } = await import('node:events');
  const directory = await mkdtemp(join(tmpdir(), 'tether-login-fixture-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const name = `fixture-${randomBytes(4).toString('hex')}`;
  const daemon = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
  const child = spawn(process.execPath, [daemon, 'launchd', name, join(directory, 'pair.json')], { stdio: 'ignore' });
  const exited = once(child, 'close');
  context.after(() => child.kill('SIGTERM'));
  let result;
  for (let attempt = 0; attempt < 100; attempt++) {
    try { result = await callTether(name, { type: 'status' }); break; }
    catch { await new Promise(resolve => setTimeout(resolve, 30)); }
  }
  assert.equal(result?.data.state, 'closed');
  assert.equal((await callTether(name, { type: 'stop' })).ok, true);
  assert.deepEqual(await exited, [0, null]);
});

test('foreground login restarts with offline revocation pending rather than resuming control', { timeout: 25000 }, async context => {
  const { mkdtemp, rm } = await import('node:fs/promises');
  const { tmpdir } = await import('node:os');
  const { join } = await import('node:path');
  const { spawn } = await import('node:child_process');
  const { fileURLToPath } = await import('node:url');
  const { once } = await import('node:events');
  const { markRevocationPending, pairFileStatus, storePair } = await import('./pair-store.mjs');
  const directory = await mkdtemp(join(tmpdir(), 'tether-login-revoke-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const pairFile = join(directory, 'pair.json');
  const name = `fixture-${randomBytes(4).toString('hex')}`;
  const daemon = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
  await storePair(pairFile, {
    origin: 'https://127.0.0.1:1',
    pairId: randomBytes(16).toString('base64url'),
    machineToken: randomBytes(32).toString('base64url'),
    pairKey: randomBytes(32).toString('base64url')
  });
  await markRevocationPending(pairFile);
  for (let restart = 0; restart < 2; restart++) {
    const child = spawn(process.execPath, [daemon, 'launchd', name, pairFile], { stdio: 'ignore' });
    const exited = once(child, 'close');
    context.after(() => child.kill('SIGTERM'));
    let status;
    for (let attempt = 0; attempt < 200; attempt++) {
      const result = await callTether(name, { type: 'status' }).catch(() => null);
      if (result?.ok) {
        status = result.data.state;
        assert.notEqual(status, 'joining');
        assert.notEqual(status, 'connected');
        if (status === 'revocation-pending') break;
      }
      await new Promise(resolve => setTimeout(resolve, 30));
    }
    assert.equal(status, 'revocation-pending');
    assert.equal(await pairFileStatus(pairFile), 'revocation-pending');
    assert.equal((await callTether(name, { type: 'stop' })).ok, true);
    assert.deepEqual(await exited, [0, null]);
  }
});
