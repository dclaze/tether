import assert from 'node:assert/strict';
import { spawn, execFile } from 'node:child_process';
import { mkdtemp, chmod, rm, writeFile, unlink } from 'node:fs/promises';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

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
  TETHER_PAIR_ENROLLMENT_ID: '0-mini',
  CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
};
const directory = await mkdtemp('/tmp/tether-pair-test-');
await chmod(directory, 0o700);
const pairFile = join(directory, 'pair.json');
const seedFile = join(directory, 'enrollment.key');
const revokeBlock = join(directory, 'block-delete');
const serviceName = 'pairing-' + process.pid;
env.TETHER_PAIR_ENROLLMENT_KEY_FILE = seedFile;
let socket, fixture;

async function startFixture() {
  const generated = await exec(process.execPath, [join(dirname(machine), 'enrollment-key.mjs'), 'generate', '0-mini', seedFile], { env });
  fixture = spawn(process.execPath, [join(dirname(machine), 'android-fixture/rendezvous-server.mjs')], {
    env: { ...env, TETHER_FIXTURE_PAIR_ENROLLMENT: generated.stdout.trim(), TETHER_FIXTURE_REVOKE_BLOCK_FILE: revokeBlock }, stdio: ['ignore', 'pipe', 'pipe']
  });
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('TLS pairing fixture did not start')), 10_000);
    fixture.stderr.resume();
    fixture.stdout.on('data', chunk => {
      if (chunk.toString().includes('fixture ready')) { clearTimeout(timer); resolve(); }
    });
    fixture.once('error', error => { clearTimeout(timer); reject(error); });
    fixture.once('exit', () => { clearTimeout(timer); reject(new Error('TLS pairing fixture exited')); });
  });
}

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
  const result = JSON.parse((await exec(process.execPath, [machine, 'start', serviceName], { env, timeout: 20_000 })).stdout);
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
  await startFixture();
  await start();
  await waitFor(() => exists('pairing-ready'));
  const created = await call('connect_persistent', { pairFile });
  assert.equal(created.ok, true, 'Machine created persistent link');
  assert.equal(typeof created.data.link, 'string');
  await privateLink(created.data.link);
  await waitFor(() => exists('pairing-connected'));
  await waitFor(async () => await state() === 'connected');
  await waitFor(() => exists('pairing-background'));
  assert.equal((await call('show_jolt')).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('jolt_message', { text: 'Persistent background attention' })).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('view_canvas')).data?.allowed, false);

  // Kill only the isolated Jolt process. The paired Android foreground service
  // must rebind and establish a new peer without a fresh approval.
  const joltPid = (await exec(adb, ['-s', serial, 'shell', 'pidof', app + ':jolt'])).stdout.trim();
  assert.match(joltPid, /^\d+$/);
  await exec(adb, ['-s', serial, 'shell', 'run-as', app, 'kill', '-9', joltPid]);
  await waitFor(async () => await state() !== 'connected', 60_000);
  await waitFor(async () => await state() === 'connected', 120_000);
  assert.equal((await call('show_jolt')).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('view_canvas')).data?.allowed, false);

  // Kill the exact assistant helper for this test pair. The named machine
  // service must recover it without a new connection link or owner approval.
  const processes = (await exec('ps', ['-axo', 'pid,command'])).stdout.split('\n');
  const helper = processes.filter(line => line.includes(join(dirname(machine), 'agent-join.mjs')) && line.includes(pairFile));
  assert.equal(helper.length, 1, 'Exactly one helper owns this fixture pair');
  process.kill(Number(helper[0].trim().split(/\s+/, 1)[0]), 'SIGKILL');
  await waitFor(async () => await state() !== 'connected', 60_000);
  await waitFor(async () => await state() === 'connected', 120_000);
  assert.equal((await call('show_jolt')).data?.allowed, true);

  // Discard the process and its live WebRTC transport; only the owner-approved credential survives.
  assert.equal((await call('stop')).ok, true);
  socket = undefined;
  await start();
  assert.equal((await call('resume_persistent', { pairFile })).ok, true);
  await waitFor(async () => await state() === 'connected', 120_000);
  assert.equal((await call('jolt_message', { text: 'Reconnected background attention' })).data?.allowed, true);
  await new Promise(resolve => setTimeout(resolve, 900));
  assert.equal((await call('view_canvas')).data?.allowed, false);
  // Remove the emulator's localhost broker route before the phone revokes.
  // Machine-side state is still reachable, and the phone must retain a tombstone.
  await writeFile(revokeBlock, 'blocked', { mode: 0o600 });
  await exec(adb, ['-s', serial, 'reverse', '--remove', 'tcp:28765']);
  await touch('pairing-reconnected');
  await waitFor(() => exists('pairing-revoked'));
  await exec(adb, ['-s', serial, 'shell', 'cmd', 'jobscheduler', 'run', '-f', app, '9431']);
  await new Promise(resolve => setTimeout(resolve, 3000));
  await touch('pairing-retry-offline');
  await waitFor(() => exists('pairing-offline-verified'));
  await exec(adb, ['-s', serial, 'reverse', 'tcp:28765', 'tcp:28765']);
  await unlink(revokeBlock);
  await exec(adb, ['-s', serial, 'shell', 'cmd', 'jobscheduler', 'run', '-f', app, '9431']).catch(error => { if (error.code !== 23) throw error; });
  await waitFor(async () => await state() === 'closed', 90_000);
  await touch('pairing-verified');
  process.stdout.write('Android durable pairing: explicit grant, offscreen scope, Jolt/helper/service recovery, offline revoke retry and server confirmation passed.\n');
} finally {
  await exec(adb, ['-s', serial, 'reverse', 'tcp:28765', 'tcp:28765']).catch(() => {});
  if (socket) await call('stop').catch(() => {});
  if (fixture) fixture.kill('SIGTERM');
  await rm(directory, { recursive: true, force: true });
}
