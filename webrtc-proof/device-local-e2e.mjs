import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createConnection } from 'node:net';
import { promisify } from 'node:util';
import { join } from 'node:path';
import { callTether, serviceAvailable, serviceDirectory } from './durable-client.mjs';
import { fileURLToPath } from 'node:url';
const exec = promisify(execFile);
const adb = process.env.ADB || `${process.env.HOME}/Library/Android/sdk/platform-tools/adb`;
const serial = process.env.ANDROID_SERIAL;
const app = 'chat.dclaze.tether.browser.jolt2.sharetest';
const testRunner = `${app}.test/android.test.InstrumentationTestRunner`;
const traceOnly = process.env.TETHER_TEST_TRACE_ONLY === '1';
const sdkOnly = traceOnly || process.env.TETHER_TEST_SDK_ONLY === '1';
const path = name => fileURLToPath(new URL(name, import.meta.url));
const children = new Set();
let reversed = false;
let installed = false;
let pairingService;
let stage = 'preflight';
const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
const safeFailure = value => value.replace(/https?:\/\/\S+/g, '[url]').replace(/[A-Za-z0-9_\/-]{22,}/g, '[redacted]').slice(-1000);
const env = { ...process.env, ADB: adb, ANDROID_SERIAL: serial };
for (const key of Object.keys(env)) if (/^TETHER_(SIGNALING_ORIGIN|PAIR_ENROLLMENT|HOSTED_FIXTURE|TEST_MACHINE_SCRIPT)/.test(key)) delete env[key];

async function device(...args) {
  return (await exec(adb, ['-s', serial, ...args], { timeout: 20000 })).stdout;
}

async function resetFixtureApp() {
  await device('shell', 'pm', 'clear', app);
  await device('shell', 'pm', 'grant', app, 'android.permission.POST_NOTIFICATIONS');
  // Android may preserve app-op grants across pm clear on the disposable AVD.
  // Start each fixture without overlay permission; instrumented owner
  // choices explicitly grant it when the scenario needs it.
  await device('shell', 'appops', 'set', app, 'SYSTEM_ALERT_WINDOW', 'ignore');
}

function child(command, args) {
  const proc = spawn(command, args, { env, stdio: ['ignore', 'pipe', 'pipe'] });
  children.add(proc);
  let output = '';
  let errorOutput = '';
  proc.stdout.on('data', chunk => { output += chunk; });
  proc.stderr.on('data', chunk => { errorOutput += chunk; });
  const done = new Promise((resolve, reject) => {
    proc.once('error', reject);
    proc.once('close', code => { children.delete(proc); resolve({ code, output, errorOutput }); });
  });
  // Capture outputs in memory; fixtures may hold private invitations during a failure.
  return { proc, done, output: () => output };
}

function portInUse() {
  return new Promise(resolve => {
    const socket = createConnection(28765, '127.0.0.1');
    socket.once('connect', () => { socket.destroy(); resolve(true); });
    socket.once('error', () => resolve(false));
  });
}

function instrument(method) {
  return child(adb, ['-s', serial, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class', `chat.dclaze.tether.browser.${method}`, testRunner]);
}

async function passed(test, count) {
  const result = await test.done;
  if (result.code !== 0) console.error(`Instrumentation exited ${result.code}: ${safeFailure(result.errorOutput)}`);
  assert.equal(result.code, 0, 'Instrumentation process failed');
  if (!new RegExp(`OK \\(${count} tests?\\)`).test(result.output)) {
    const location = result.output.match(/AgentConnectionEndToEndTest\.java:\d+/)?.[0];
    if (location) console.error(`Instrumented assertion location: ${location}`);
    const summary = result.output.split('\n').filter(line => /(?:AssertionFailedError|AssertionError|Exception|FAILURES!!!|INSTRUMENTATION_FAILED)/.test(line)).slice(0, 5);
    for (const line of summary) console.error(line.slice(0, 400));
  }
  assert.match(result.output, new RegExp(`OK \\(${count} tests?\\)`), 'Instrumentation assertion failed');
}

async function run() {
  assert.match(serial || '', /^emulator-\d+$/, 'Select an isolated emulator explicitly');
  assert.equal((await device('shell', 'getprop', 'ro.kernel.qemu')).trim(), '1');
  assert.equal(await portInUse(), false, 'Fixture port 28765 is busy');
  assert.ok(!(await device('reverse', '--list')).includes('tcp:28765'), 'Fixture reverse port is busy');
  await device('install', '-r', process.env.TETHER_FIXTURE_APK || path('../android/app/build/outputs/apk/debug/app-debug.apk'));
  installed = true;
  await device('install', '-r', process.env.TETHER_FIXTURE_TEST_APK || path('../android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'));
  await resetFixtureApp();
  await device('reverse', 'tcp:28765', 'tcp:28765');
  reversed = true;
  if (!sdkOnly) {
    stage = 'connected Jolt rendering';
    await passed(instrument('HarnessConnectionViewTest'), 3);
    console.log('PASS connected Jolt animation and rendered harness profile/path');
  }
  stage = 'local TLS copy, background return and full agent SDK';
  const broker = child(process.execPath, [path('./android-fixture/rendezvous-server.mjs')]);
  for (let count = 0; count < 50 && !broker.output().includes('fixture ready'); count++) await sleep(100);
  assert.ok(broker.output().includes('fixture ready'), 'Local TLS broker failed to start');
  if (!sdkOnly) {
    await resetFixtureApp();
    stage = 'copied invitation background return';
    await passed(instrument('AgentConnectionEndToEndTest#testCopiedInvitationSurvivesHome'), 1);
    await resetFixtureApp();
    stage = 'copied invitation activity destruction';
    await passed(instrument('AgentConnectionEndToEndTest#testCopiedInvitationSurvivesActivityDestruction'), 1);
    await resetFixtureApp();
    stage = 'background cancellation receipt';
    await passed(instrument('AgentConnectionEndToEndTest#testBackClosesWithReceipt'), 1);
    console.log('PASS synthetic Back cancellation receipt and denied host/invitation access');
  }
  await resetFixtureApp();
  stage = 'direct agent SDK';
  if (traceOnly) {
    await device('shell', 'run-as', app, 'mkdir', '-p', 'files');
    await device('shell', 'run-as', app, 'touch', 'files/mcp-fixture-trace-mode');
  }
  const phone = instrument('AgentConnectionEndToEndTest#testExternalMcpControlsBrowser');
  const machine = child(process.execPath, [path('./mcp-android-e2e.mjs')]);
  await Promise.all([passed(phone, 1), machine.done.then(result => {
    if (result.code !== 0) console.error(`Agent fixture: ${safeFailure(result.errorOutput)}`);
    assert.equal(result.code, 0, 'Agent SDK failed');
  })]);
  broker.proc.kill();
  await broker.done;
  console.log(traceOnly
    ? 'PASS phone-to-broker-to-agent trace and rendered Jolt message'
    : 'PASS copied invitation, lifecycle, direct SDK, Jolt message/reply, browser control and decision');
  if (!sdkOnly) {
    stage = 'local durable pairing/reconnect/revocation';
    await resetFixtureApp();
    const pairedPhone = instrument('AgentPairingTest#testPersistentPairing');
    const pairedMachine = child(process.execPath, [path('./mcp-android-pairing-e2e.mjs')]);
    pairingService = `pairing-${pairedMachine.proc.pid}`;
    await Promise.all([passed(pairedPhone, 1), pairedMachine.done.then(result => assert.equal(result.code, 0, 'Durable SDK failed'))]);
    console.log('PASS persistent grant, Jolt and helper recovery, service restart, offline revoke retry and confirmation');
  }
}

const timeout = setTimeout(() => {
  console.error(`FAIL: local device fixture timed out during ${stage}`);
  for (const proc of children) proc.kill();
  process.exitCode = 1;
}, 9 * 60 * 1000);
try { await run(); }
catch (error) { console.error(`FAIL during ${stage}: ${error.name}`); process.exitCode = 1; }
finally {
  clearTimeout(timeout);
  for (const proc of children) proc.kill();
  async function cleanup(label, action) {
    try { await action(); }
    catch { console.error(`FAIL: local ${label} cleanup unconfirmed`); process.exitCode = 1; }
  }
  if (pairingService) await cleanup('machine', async () => {
    const socket = join(serviceDirectory(pairingService), 'agent.sock');
    if (await serviceAvailable(socket)) assert.equal((await callTether(pairingService, { type: 'stop' })).ok, true);
    for (let attempt = 0; attempt < 25 && await serviceAvailable(socket); attempt++) await sleep(200);
    assert.equal(await serviceAvailable(socket), false);
  });
  if (installed) await cleanup('emulator', async () => {
    assert.equal((await device('shell', 'pm', 'clear', app)).trim(), 'Success');
    assert.equal((await device('shell', 'pidof', app).catch(() => '')).trim(), '');
  });
  if (reversed) await cleanup('reverse tunnel', async () => {
    await device('reverse', '--remove', 'tcp:28765');
    assert.ok(!(await device('reverse', '--list')).includes('tcp:28765'));
  });
  if (!process.exitCode) console.log('PASS local machine, emulator and reverse tunnel cleanup');
}
