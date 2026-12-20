import assert from 'node:assert/strict';
import { spawn, execFile } from 'node:child_process';
import { mkdtemp, chmod, rm } from 'node:fs/promises';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { join } from 'node:path';

const exec = promisify(execFile);
const adb = process.env.ADB || `${process.env.HOME}/Library/Android/sdk/platform-tools/adb`;
const serial = process.env.ANDROID_SERIAL || 'emulator-5554';
const app = 'chat.dclaze.tether.browser.jolt2.sharetest';
const machine = process.env.TETHER_TEST_MACHINE_SCRIPT || fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
const certificate = fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url));
const env = {
  ...process.env,
  TETHER_SIGNALING_ORIGIN: 'https://localhost:28765/teststage',
  NODE_EXTRA_CA_CERTS: certificate,
  NODE_OPTIONS: '--dns-result-order=ipv4first',
  TETHER_PAIR_ENROLLMENT_ID: 'mini',
  TETHER_PAIR_ENROLLMENT_KEY: 'A'.repeat(43),
  CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
};
const directory = await mkdtemp('/tmp/tether-pair-test-');
await chmod(directory, 0o700);
const pairFile = join(directory, 'pair.json');
let socket;

async function waitFor(check, timeout = 60_000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (await check()) return;
    await new Promise(resolve => setTimeout(resolve, 400));
  }
  throw new Error('Android pairing fixture timed out');
}

async function exists(name) {
  try { await exec(adb, ['-s', serial, 'shell', 'run-as', app, 'test', '-f', `files/${name}`]); return true; }
  catch { return false; }
}

const touch = name => exec(adb, ['-s', serial, 'shell', 'run-as', app, 'touch', `files/${name}`]);

async function start() {
  const result = JSON.parse((await exec(process.execPath, [machine, 'start'], { env, timeout: 20_000 })).stdout);
  assert.equal(result.ok, true, 'Machine service starts');
  socket = result.socketPath;
}

async function call(type, args = {}) {
  const child = spawn(process.execPath, [machine, 'call', socket], { env, stdio: ['pipe', 'pipe', 'ignore'] });
  let output = '';
  child.stdout.setEncoding('utf8');
  child.stdout.on('data', data => { output += data; });
  const result = new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', code => code === 0 ? resolve(JSON.parse(output)) : reject(new Error('Machine call failed')));
  });
  child.stdin.end(JSON.stringify({ type, arguments: args }));
  return result;
}

async function privateLink(link) {
  const child = spawn(adb, ['-s', serial, 'shell', 'run-as', app, 'sh', '-c',
    '"umask 077; cat > files/pairing-link.tmp && mv files/pairing-link.tmp files/pairing-link"'], { stdio: ['pipe', 'ignore', 'ignore'] });
  const result = new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', code => code === 0 ? resolve() : reject(new Error('Private link write failed')));
  });
  child.stdin.end(link);
  return result;
}

const state = async () => (await call('status')).data?.state;

try {
  await start();
  await waitFor(() => exists('pairing-ready'));
  const created = await call('connect_persistent', { pairFile });
  assert.equal(created.ok, true, 'Machine created persistent link');
  assert.equal(typeof created.data.link, 'string');
  await privateLink(created.data.link);
  await waitFor(() => exists('pairing-connected'));
  await waitFor(async () => await state() === 'connected');
  await waitFor(() => exists('pairing-background'));
  assert.equal((await call('jolt_message', { text: 'Persistent background attention' })).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('view_canvas')).data?.allowed, false);

  // Discard the process and its live WebRTC transport; only the owner-approved credential survives.
  assert.equal((await call('stop')).ok, true);
  socket = undefined;
  await start();
  assert.equal((await call('resume_persistent', { pairFile })).ok, true);
  await waitFor(async () => await state() === 'connected', 120_000);
  assert.equal((await call('jolt_message', { text: 'Reconnected background attention' })).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('view_canvas')).data?.allowed, false);
  await touch('pairing-reconnected');
  await waitFor(() => exists('pairing-revoked'));
  await waitFor(async () => await state() === 'closed', 60_000);
  await touch('pairing-verified');
  process.stdout.write('Android durable pairing: explicit grant, offscreen scope, process restart, reconnect, and owner revoke passed.\n');
} finally {
  if (socket) await call('stop').catch(() => {});
  await rm(directory, { recursive: true, force: true });
}
