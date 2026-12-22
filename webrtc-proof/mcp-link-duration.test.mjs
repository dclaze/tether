import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { AgentPeerBridge } from './mcp-peer.mjs';

test('machine-created private link receives a ten-minute pending room', { timeout: 30000 }, async t => {
  const fixture = fileURLToPath(new URL('./android-fixture/rendezvous-server.mjs', import.meta.url));
  const ca = fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url));
  const server = spawn(process.execPath, [fixture], { stdio: ['ignore', 'pipe', 'ignore'] });
  t.after(() => server.kill());
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Fixture start timed out')), 10000);
    server.once('exit', () => { clearTimeout(timer); reject(new Error('Fixture exited')); });
    server.stdout.on('data', data => { if (data.toString().includes('fixture ready')) { clearTimeout(timer); resolve(); } });
  });
  const settings = { TETHER_SIGNALING_ORIGIN: 'https://localhost:28765/teststage', NODE_EXTRA_CA_CERTS: ca,
    NODE_OPTIONS: '--dns-result-order=ipv4first', CHROMIUM_PATH: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' };
  const previous = Object.fromEntries(Object.keys(settings).map(key => [key, process.env[key]]));
  Object.assign(process.env, settings);
  const bridge = new AgentPeerBridge();
  t.after(async () => {
    await bridge.close();
    for (const [key, value] of Object.entries(previous)) value === undefined ? delete process.env[key] : process.env[key] = value;
  });
  const before = Date.now();
  const created = await bridge.createLink({ stun: '' });
  assert.equal(created.state, 'awaiting-owner-approval');
  assert.ok(created.expiresAt >= before + 595000 && created.expiresAt <= Date.now() + 605000);
  assert.equal(bridge.status().state, 'awaiting-owner-approval');
});
