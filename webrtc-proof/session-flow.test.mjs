import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:net';
import { request } from 'node:https';
import { spawn } from 'node:child_process';
import { createDecipheriv, randomBytes } from 'node:crypto';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const fixture = fileURLToPath(new URL('./android-fixture/rendezvous-server.mjs', import.meta.url));
const certificate = fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url));
const daemon = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(check, timeout = 15000) {
  for (const end = Date.now() + timeout; Date.now() < end; await pause(100)) {
    const value = await check();
    if (value) return value;
  }
  throw new Error('Fixture timed out');
}
function command(args, env, input) {
  const child = spawn(process.execPath, [daemon, ...args], { env, stdio: ['pipe', 'pipe', 'pipe'] });
  let stdout = '', stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  child.stdin.end(input === undefined ? '' : JSON.stringify(input));
  return new Promise((resolve, reject) => {
    child.on('error', reject);
    child.on('close', code => {
      if (code !== 0) reject(new Error(`Fixture command failed (${code}): ${stderr}`));
      else { try { resolve(JSON.parse(stdout)); } catch (error) { reject(error); } }
    });
  });
}

test('the calling Codex session reaches the owner as encrypted metadata', { timeout: 30000 }, async t => {
  const reserved = createServer();
  await new Promise(resolve => reserved.listen(0, '127.0.0.1', resolve));
  const port = reserved.address().port;
  await new Promise(resolve => reserved.close(resolve));
  const service = spawn(process.execPath, [fixture], { env: { ...process.env, TETHER_FIXTURE_PORT: String(port) }, stdio: ['ignore', 'pipe', 'ignore'] });
  t.after(() => service.kill());
  let ready = false, exited = false;
  service.stdout.on('data', chunk => { if (chunk.toString().includes('fixture ready')) ready = true; });
  service.on('exit', () => { exited = true; });
  await waitFor(() => { if (exited) throw new Error('Fixture service failed'); return ready; });
  const ca = await readFile(certificate);
  const api = (path, method = 'GET', token, body) => new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const req = request({ hostname: 'localhost', family: 4, port, path: `/teststage${path}`, method, ca,
      headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(payload ? { 'Content-Type': 'application/json' } : {}) } }, res => {
      let data = ''; res.on('data', chunk => { data += chunk; });
      res.on('end', () => res.statusCode < 300 ? resolve(JSON.parse(data)) : reject(new Error(`Fixture returned ${res.statusCode}`)));
    });
    req.on('error', reject); req.end(payload);
  });
  const room = await api('/v1/rooms', 'POST', null, {});
  const key = randomBytes(32).toString('base64url');
  const directory = await mkdtemp(join(tmpdir(), 'tether-session-flow-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const invitation = join(directory, 'invitation.json');
  await writeFile(invitation, JSON.stringify({ origin: `https://localhost:${port}/teststage`, id: room.id, inviteToken: room.inviteToken, key, expiresAt: room.expiresAt }), { mode: 0o600 });
  const daemonEnv = { ...process.env, NODE_EXTRA_CA_CERTS: certificate, NODE_OPTIONS: '--dns-result-order=ipv4first', CODEX_THREAD_ID: '11111111-1111-1111-1111-111111111111' };
  const callerId = '01a294d0-dca4-71a1-8a8a-5c70447cd158';
  const callerEnv = { ...daemonEnv, CODEX_THREAD_ID: callerId };
  const name = `fixture-${randomBytes(4).toString('hex')}`;
  const started = await command(['start', name], daemonEnv);
  assert.equal(started.ok, true);
  t.after(() => command(['call', name], callerEnv, { type: 'stop' }).catch(() => {}));
  const connected = await command(['call', name], callerEnv, { type: 'connect', arguments: { inviteFile: invitation, stun: '', harness: { name: 'Codex' } } });
  assert.equal(connected.data.state, 'joining');
  const pending = await waitFor(async () => {
    const state = await api(`/v1/rooms/${room.id}/state?after=0`, 'GET', room.hostToken);
    return state.joined && state.harness ? state : null;
  });
  assert.equal(pending.approved, false);
  assert.ok(!JSON.stringify(pending.harness).includes(callerId));
  const encrypted = Buffer.from(pending.harness.ciphertext, 'base64url');
  const decipher = createDecipheriv('aes-256-gcm', Buffer.from(key, 'base64url'), Buffer.from(pending.harness.iv, 'base64url'));
  decipher.setAAD(Buffer.from(JSON.stringify(['tether-rendezvous-v1', room.id, room.expiresAt, 'harness'])));
  decipher.setAuthTag(encrypted.subarray(-16));
  const profile = JSON.parse(Buffer.concat([decipher.update(encrypted.subarray(0, -16)), decipher.final()]));
  assert.equal(profile.name, 'Codex');
  assert.equal(profile.sessionId, callerId);
});
