import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { readPair, pairFileStatus, markRevocationPending, pairRequest, revokeStoredPair } from './pair-store.mjs';
import { callTether, startTether, serviceAvailable, serviceDirectory } from './durable-client.mjs';

const exec = promisify(execFile);
const serial = process.env.ANDROID_SERIAL;
const apk = process.env.TETHER_TEST_APK;
const expectedHash = process.env.TETHER_TEST_APK_SHA256;
const expectedSigner = process.env.TETHER_TEST_SIGNER_SHA256;
const origin = process.env.TETHER_TEST_SIGNALING_ORIGIN;
const adb = process.env.ADB || `${process.env.HOME}/Library/Android/sdk/platform-tools/adb`;
const app = 'chat.dclaze.tether.browser.jolt2';
const receiver = 'org.tether.test.clipboard';
const service = `device-${process.pid}`;
const harnessName = 'Synthetic E2E agent';
const avatarPng = 'iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAa0lEQVR4nO3WsQ3AIAxEUU+ROVgyo6VnIyIGcHK2RchJV7jE/4kG7DivsXNMAAEEoAeM3r4HzKg3SwFP4SwEBkTiEQQHIBNHEQK8AipxBPH/GxCggkD28gCiCHQn12voYSrn+X9EAghAD7gBpT72422gOvEAAAAASUVORK5CYII=';
const pause = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
const screenshotDirectory = process.env.TETHER_TEST_EVIDENCE;
const display = `${app}/chat.dclaze.tether.browser.MainActivity`;
const backgroundAlert = process.env.TETHER_TEST_BACKGROUND_ALERT || '';
const fullJourney = process.env.TETHER_TEST_FULL_JOURNEY === '1';
const nearExpiry = process.env.TETHER_TEST_NEAR_EXPIRY || '';
const clockAhead = Number(process.env.TETHER_TEST_CLOCK_AHEAD_SECONDS || '0');
let originalAutoTime;
let clockTouched = false;
const uiPath = `/data/local/tmp/tether-${process.pid}.xml`;
let stage = 'preflight';
let started = false;
let deviceTouched = false;
let initialReverse;
let serviceAttempted = false;
let pairFile;
let pair;
let env;
let directory;

async function device(...args) {
  return (await exec(adb, ['-s', serial, ...args], { timeout: 20000, maxBuffer: 4 * 1024 * 1024 })).stdout;
}

async function waitFor(label, check, timeout = 45000) {
  const until = Date.now() + timeout;
  while (Date.now() < until) {
    const result = await check();
    if (result) return result;
    await pause(350);
  }
  throw new Error(`Timed out: ${label}`);
}

function decode(value) {
  return value.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
}

async function nodes() {
  try {
    await device('shell', 'uiautomator', 'dump', uiPath);
    const xml = await device('exec-out', 'cat', uiPath);
    return [...xml.matchAll(/<node\s[^>]+>/g)].map(([tag]) => {
      const fields = Object.fromEntries([...tag.matchAll(/([\w-]+)="([^"]*)"/g)].map(([, key, value]) => [key, decode(value)]));
      return { text: fields.text, description: fields['content-desc'], bounds: fields.bounds, enabled: fields.enabled === 'true' };
    });
  } finally { await device('shell', 'rm', '-f', uiPath).catch(() => {}); }
}

async function visible(label, timeout = 35000) {
  const match = typeof label === 'string' ? text => text.toLowerCase() === label.toLowerCase() : text => label.test(text);
  return waitFor(String(label), async () => {
    // UiAutomator can lose its accessibility session while Android replaces a
    // dead application process. A bounded retry observes the actual new view.
    const snapshot = await nodes().catch(() => []);
    return snapshot.find(node => node.enabled && [node.text, node.description].some(text => text && match(text)));
  }, timeout);
}

async function tap(label) {
  const { bounds } = await visible(label);
  const [x1, y1, x2, y2] = bounds.match(/\d+/g).map(Number);
  await device('shell', 'input', 'tap', String(Math.round((x1 + x2) / 2)), String(Math.round((y1 + y2) / 2)));
}

async function evidence(name) {
  if (!screenshotDirectory) return;
  const { stdout } = await exec(adb, ['-s', serial, 'exec-out', 'screencap', '-p'], { encoding: 'buffer', maxBuffer: 8 * 1024 * 1024 });
  await writeFile(join(screenshotDirectory, `${name}.png`), stdout, { mode: 0o600 });
}

async function otherAppInForeground() {
  return /topResumedActivity=ActivityRecord\{[^\n]*com\.android\.chrome/.test(await device('shell', 'dumpsys', 'activity', 'activities'));
}

async function rawScreen() {
  const { stdout: pixels } = await exec(adb, ['-s', serial, 'exec-out', 'screencap'], { encoding: 'buffer', maxBuffer: 16 * 1024 * 1024 });
  const width = pixels.readUInt32LE(0), height = pixels.readUInt32LE(4);
  const header = pixels.length - width * height * 4;
  assert.ok([12, 16].includes(header) && pixels.readUInt32LE(8) === 1, 'Unsupported emulator screenshot format');
  return { pixels, width, height, header };
}

function sample(screen, x, y) {
  assert.ok(x >= 0 && x < screen.width && y >= 0 && y < screen.height, 'Mascot outside screenshot');
  return screen.pixels.subarray(screen.header + (y * screen.width + x) * 4, screen.header + (y * screen.width + x) * 4 + 3);
}

async function mascotRegion(bounds) {
  const [left, top, right] = bounds.match(/\d+/g).map(Number);
  const density = Number((await device('shell', 'wm', 'density')).trim().match(/\d+$/)[0]) / 160;
  return { joltX: Math.round(left + (right - left) * .2), avatarX: Math.round(left + (right - left) * .8), y: Math.round(top + 39 * density), radius: Math.round(21 * density) };
}

function mascotChanged(before, after, region) {
  let changed = 0;
  const { joltX, y, radius } = region;
  for (let row = y - radius; row < y + radius; row++) {
    for (let column = joltX - radius; column < joltX + radius; column++) {
      const first = sample(before, column, row), next = sample(after, column, row);
      if (first.some((value, channel) => Math.abs(value - next[channel]) > 12)) changed++;
    }
  }
  return changed > radius * radius * .08;
}

async function verifyRenderedReaction(bounds) {
  const region = await mascotRegion(bounds);
  // The connected pulse and wake animation should have settled first. Only the
  // actual Jolt region is compared, excluding the clock and topology line.
  await pause(1800);
  const before = await rawScreen();
  const avatar = sample(before, region.avatarX, region.y);
  assert.ok(avatar[0] > 230 && avatar[1] > 175 && avatar[1] < 235 && avatar[2] < 80, 'Supplied yellow/blue avatar not rendered');
  assert.equal((await call('jolt_react')).allowed, true);
  await pause(180);
  const after = await rawScreen();
  assert.ok(mascotChanged(before, after, region), 'Visible connected Jolt did not animate');
  await evidence('07-react');
}

async function call(type, args = {}) {
  const response = await callTether(service, { type, arguments: args });
  assert.equal(response.ok, true, `SDK action failed: ${type}`);
  return response.data;
}

const state = async () => (await call('status')).state;

function copiedInvitation(raw) {
  // Preview 21 uses raw JSON; later previews include onboarding prose around a single JSON object.
  const text = raw.trim();
  const json = text.startsWith('{') ? text : text.match(/\{[^{}]+\}/)?.[0];
  assert.ok(json, 'Copied invitation missing');
  const invite = JSON.parse(json);
  assert.equal(invite.origin, origin, 'Unexpected signaling origin');
  assert.ok(invite.expiresAt > Date.now(), 'Copied invitation expired');
  return invite;
}

async function run() {
  assert.match(serial || '', /^emulator-\d+$/, 'Explicit isolated emulator serial required');
  if (fullJourney) {
    assert.equal(backgroundAlert, 'overlay', 'Full journey requires the background Jolt overlay');
    assert.equal(process.env.TETHER_TEST_COLD_PROCESS, '1', 'Full journey requires process death during invitation');
    assert.equal(process.env.TETHER_TEST_DIAGNOSTICS, '1', 'Full journey requires temporary connection diagnostics');
    assert.ok(process.env.TETHER_TEST_PERSISTENT_ENROLLMENT_ID && process.env.TETHER_TEST_PERSISTENT_KEY_FILE, 'Full journey requires an isolated persistent enrollment');
    assert.notEqual(process.env.TETHER_TEST_PERSISTENT_ONLY, '1', 'Full journey must test the copied invitation');
    assert.notEqual(process.env.TETHER_TEST_COLD_PROCESS_EXPIRY_ONLY, '1', 'Full journey must test the copied invitation');
  }
  assert.equal(await device('shell', 'getprop', 'ro.kernel.qemu').then(s => s.trim()), '1', 'Refusing non-emulator device');
  initialReverse = await device('reverse', '--list');
  assert.ok(apk && /^[a-f0-9]{64}$/.test(expectedHash || ''), 'Exact APK path and SHA-256 required');
  assert.equal(createHash('sha256').update(await readFile(apk)).digest('hex'), expectedHash, 'APK checksum mismatch');
  assert.match(expectedSigner || '', /^[a-f0-9]{64}$/, 'Exact signer SHA-256 required');
  const buildTools = process.env.ANDROID_BUILD_TOOLS || `${process.env.ANDROID_HOME || `${process.env.HOME}/Library/Android/sdk`}/build-tools/35.0.0`;
  const signature = await exec(join(buildTools, 'apksigner'), ['verify', '--print-certs', apk]);
  assert.ok(signature.stdout.includes(`Signer #1 certificate SHA-256 digest: ${expectedSigner}`), 'APK signer mismatch');
  assert.ok(origin?.startsWith('https://') && process.env.TETHER_TEST_HOSTED === '1', 'Hosted synthetic test requires explicit opt-in and origin');
  stage = 'build private clipboard receiver';
  directory = await mkdtemp('/tmp/tether-device-e2e-');
  if (screenshotDirectory) await mkdir(screenshotDirectory, { recursive: true, mode: 0o700 });
  const fixture = fileURLToPath(new URL('./device-fixture/build.sh', import.meta.url));
  await exec(fixture, [directory], { timeout: 60000 });
  stage = 'install isolated APKs and reset emulator';
  deviceTouched = true;
  await device('uninstall', receiver).catch(() => {});
  await device('install', join(directory, 'receiver.apk'));
  await device('install', '-r', apk);
  await device('shell', 'pm', 'clear', app);
  if (backgroundAlert) {
    assert.ok(['overlay', 'notification', 'jolt-killed', 'disabled'].includes(backgroundAlert));
    await device('shell', 'pm', backgroundAlert === 'disabled' ? 'revoke' : 'grant', app, 'android.permission.POST_NOTIFICATIONS');
    await device('shell', 'appops', 'set', app, 'SYSTEM_ALERT_WINDOW', ['notification', 'disabled'].includes(backgroundAlert) ? 'deny' : 'allow');
  }
  await device('shell', 'am', 'start', '-W', '-n', display);
  // An already-granted overlay permission suppresses the first-use prompt.
  if (await visible('Later', 3500).catch(() => null)) await tap('Later');
  await visible('+ Add agent');
  await evidence('01-home');
  stage = 'start isolated machine service';
  env = { ...process.env, TETHER_SIGNALING_ORIGIN: origin, CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' };
  delete env.TETHER_PAIR_ENROLLMENT_ID;
  delete env.TETHER_PAIR_ENROLLMENT_KEY_FILE;
  const enrollment = process.env.TETHER_TEST_PERSISTENT_ENROLLMENT_ID;
  const seed = process.env.TETHER_TEST_PERSISTENT_KEY_FILE;
  if (enrollment || seed) {
    assert.ok(enrollment && seed && /^15-smoke-[0-9]+$/.test(enrollment), 'An isolated pre-enrolled test identity is required');
    env.TETHER_PAIR_ENROLLMENT_ID = enrollment;
    env.TETHER_PAIR_ENROLLMENT_KEY_FILE = seed;
  }
  serviceAttempted = true;
  const result = await startTether(service, { env });
  assert.equal(result.ok, true, 'Isolated named service failed to start');
  started = true;
  if (process.env.TETHER_TEST_PERSISTENT_ONLY === '1') {
    assert.ok(enrollment, 'Persistent test enrollment required');
    await persistent();
    return;
  }
  if (process.env.TETHER_TEST_COLD_PROCESS_EXPIRY_ONLY === '1') {
    await expireCopiedInvitation();
    return;
  }
  stage = 'copy invitation and return';
  await tap('+ Add agent');
  await visible('Copy invitation');
  await evidence('02-invite-ready');
  await tap('Copy invitation');
  if (backgroundAlert === 'disabled') {
    await tap(/Don.t allow/);
    await visible(/Invitation copied\. Open Tether to review requests/);
    await evidence('03-alerts-disabled');
  }
  await visible('Waiting for agent');
  await evidence('03-waiting');
  stage = 'open private clipboard receiver';
  await device('shell', 'am', 'start', '-n', `${receiver}/.ClipboardReceiver`);
  stage = 'read private clipboard';
  const raw = await waitFor('private clipboard read', async () => {
    try { await device('shell', 'run-as', receiver, 'test', '-f', 'files/invitation'); return await device('exec-out', 'run-as', receiver, 'cat', 'files/invitation'); } catch { return false; }
  }, 10000);
  stage = 'validate private invitation';
  const invite = copiedInvitation(raw);
  if (nearExpiry) assert.ok(invite.expiresAt - Date.now() < 180000, 'Near-expiry test requires an isolated short-lived fixture');
  await device('shell', 'run-as', receiver, 'rm', 'files/invitation');
  const coldProcess = process.env.TETHER_TEST_COLD_PROCESS === '1';
  await visible('Tether isolated clipboard receiver');
  if (backgroundAlert) {
    await device('shell', 'am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-d', 'https://example.com/', '-p', 'com.android.chrome');
    await waitFor('Chrome foreground', otherAppInForeground, 15000);
  }
  if (backgroundAlert === 'jolt-killed') {
    stage = 'kill prepared Jolt while keeping the phone waiting service';
    const joltPid = (await device('shell', 'pidof', `${app}:jolt`)).trim();
    assert.match(joltPid, /^\d+$/, 'Prepared Jolt was not running');
    await device('shell', 'run-as', app, 'kill', '-9', joltPid);
    await waitFor('prepared Jolt process stopped', async () => !(await device('shell', 'pidof', `${app}:jolt`).catch(() => '')).trim(), 10000);
  }
  if (backgroundAlert === 'overlay' && process.env.TETHER_TEST_DISMISS_PENDING === '1') {
    stage = 'dismiss prepared Jolt before a request arrives';
    await waitFor('prepared Jolt foreground service', async () => /^\d+$/.test((await device('shell', 'pidof', `${app}:jolt`).catch(() => '')).trim()), 10000);
    await device('shell', 'run-as', app, 'am', 'startservice', '--user', '0', '-n', `${app}/chat.dclaze.tether.browser.JoltService`, '-a', 'chat.dclaze.tether.browser.STOP_JOLT');
  }
  const oldPid = (await device('shell', 'pidof', app)).trim();
  if (coldProcess) {
    stage = 'kill background synthetic Tether process';
    assert.match(oldPid, /^\d+$/, 'Expected one synthetic Tether process before process-death test');
    // An emulator app UID can signal only its own debuggable test APK. Unlike
    // force-stop, SIGKILL exercises lost process memory without marking the app stopped.
    await device('shell', 'run-as', app, 'kill', '-9', oldPid);
    if (backgroundAlert) {
      await waitFor('pending foreground service restarted in a new process', async () => {
        const next = (await device('shell', 'pidof', app).catch(() => '')).trim();
        return /^\d+$/.test(next) && next !== oldPid;
      }, 30000);
    } else {
      await waitFor('cached Tether process killed', async () => !(await device('shell', 'pidof', app).catch(() => '')).trim(), 10000);
    }
  }
  const inviteFile = join(directory, 'invite.json');
  await writeFile(inviteFile, raw, { mode: 0o600 });
  stage = 'assistant claims invitation while Tether is away';
  await call('connect', { inviteFile, harness: { name: harnessName, avatarPng } });
  await waitFor('machine claimed invitation', async () => await state() === 'awaiting-owner-approval');
  if (process.env.TETHER_TEST_DIAGNOSTICS === '1') {
    const status = await waitFor('temporary pairing diagnostic codes', async () => {
      const current = await call('status');
      return current.pairingDiagnostics?.includes('ready') && current.pairingDiagnostics?.includes('copied') ? current : null;
    });
    assert.ok(status.pairingDiagnostics.every(code => ['ready', 'copied', 'foreground', 'background', 'pending', 'connecting', 'failed', 'stopped'].includes(code)));
    console.log(`PASS hosted phone pairing diagnostic codes observed: ${status.pairingDiagnostics.join(', ')}`);
  }
  assert.notEqual(await state(), 'connected', 'Assistant connected while Tether was absent');
  if (backgroundAlert) {
    await waitFor('background phone observed pending request', async () => {
      const status = await call('status');
      return status.pairingDiagnostics?.includes('pending');
    }, 30000);
  }
  if (nearExpiry) {
    assert.ok(['foreground', 'back'].includes(nearExpiry), 'Unknown near-expiry scenario');
    assert.ok(clockAhead === 0 || (clockAhead === 6 && nearExpiry === 'foreground'), 'Unsupported test clock offset');
    if (clockAhead) {
      stage = 'advance isolated emulator clock';
      originalAutoTime = (await device('shell', 'settings', 'get', 'global', 'auto_time')).trim();
      assert.ok(['0', '1'].includes(originalAutoTime), 'Unknown emulator auto time setting');
      clockTouched = true;
      await device('shell', 'settings', 'put', 'global', 'auto_time', '0');
      await device('shell', 'su', '0', 'date', '-s', `@${Math.floor(Date.now() / 1000) + clockAhead}`);
      const phoneTime = Number((await device('shell', 'date', '+%s')).trim());
      const hostTime = Math.floor(Date.now() / 1000);
      assert.ok(phoneTime - hostTime >= 4 && phoneTime - hostTime <= 7, 'Emulator clock offset not established');
      console.log(`PASS isolated emulator clock advanced (phone=${phoneTime}, host=${hostTime}, ahead=${phoneTime - hostTime}s)`);
    }
    stage = 'wait for near-expiry foreground return';
    if (nearExpiry !== 'back') await pause(Math.max(0, invite.expiresAt - Date.now() - 20000));
    assert.ok(invite.expiresAt - Date.now() > 10000, 'Insufficient time for foreground review');
    await device('shell', 'am', 'start', '-W', '-n', display);
  } else if (backgroundAlert === 'overlay') {
    stage = 'Jolt appears over the other app and opens approval on tap';
    assert.ok(await otherAppInForeground(), 'The other app must remain foreground before the alert');
    let result;
    try {
      result = await waitFor('background Jolt approval bubble', async () => {
        await evidence('04-background-jolt');
        const observed = await device('shell', 'am', 'instrument', '-w', '-r', '-e', 'expected', '"Review connection request?"', `${receiver}/.WindowProbe`).catch(() => '');
        return observed.includes('visible=true') && observed.includes('INSTRUMENTATION_CODE: -1') ? observed : null;
      }, 20000);
    } finally { await evidence('04-background-jolt-final'); }
    assert.ok(result.includes('visible=true') && result.includes('INSTRUMENTATION_CODE: -1'), 'Jolt approval bubble not visible over other app');
    assert.ok(await otherAppInForeground(), 'Jolt must appear without bringing Tether to the foreground');
    const bounds = result.match(/bounds=(\d+),(\d+),(\d+),(\d+)/);
    assert.ok(bounds, 'Jolt bubble bounds missing');
    await device('shell', 'input', 'tap', String(Math.round((Number(bounds[1]) + Number(bounds[3])) / 2)), String(Math.round((Number(bounds[2]) + Number(bounds[4])) / 2)));
  } else if (backgroundAlert === 'notification' || backgroundAlert === 'jolt-killed') {
    stage = 'notification fallback opens approval on tap';
    assert.ok(await otherAppInForeground(), 'The other app must remain foreground before the notification');
    await device('shell', 'cmd', 'statusbar', 'expand-notifications');
    await visible('Assistant request');
    await evidence('04-background-notification');
    await tap('Assistant request');
  } else if (backgroundAlert === 'disabled') {
    stage = 'disabled permissions leave request pending until manual review';
    assert.ok(await otherAppInForeground());
    assert.equal((await device('shell', 'pidof', `${app}:jolt`).catch(() => '')).trim(), '', 'Jolt started without overlay permission');
    assert.notEqual(await state(), 'connected', 'Disabled alerts must not approve an invitation');
    await evidence('04-no-alert-permissions');
    await device('shell', 'am', 'start', '-W', '-n', display);
  } else {
    stage = 'cold or warm return for explicit owner approval';
    await device('shell', 'am', 'start', '-W', '-n', display);
  }
  if (coldProcess) {
    await waitFor('new Tether process after cold start', async () => {
      const newPid = (await device('shell', 'pidof', app).catch(() => '')).trim();
      return /^\d+$/.test(newPid) && newPid !== oldPid;
    }, 10000);
  }
  stage = 'explicit owner consent';
  await visible('Approve assistant?');
  await visible(new RegExp(harnessName));
  assert.notEqual(await state(), 'connected', 'Assistant connected before approval');
  await evidence('05-consent');
  if (nearExpiry) {
    if (nearExpiry === 'back') {
      stage = 'back cancels pending approval';
      await device('shell', 'input', 'keyevent', '4');
      await waitFor('machine observes canceled approval', async () => await state() === 'closed', 15000);
      await visible(/Connection closed|Invitation expired/);
      console.log('PASS synthetic back dismisses pending approval and closes session before the deadline');
    } else {
      if (clockAhead) {
        stage = 'phone clock skew preserves pending approval';
        await pause(Math.max(0, invite.expiresAt - Date.now() - 4000));
        assert.ok(Date.now() < invite.expiresAt - 1500, 'Near-deadline observation ran too late');
        assert.equal(await state(), 'awaiting-owner-approval', 'Skewed phone closed an unexpired broker room');
        await visible('Approve assistant?', 1500);
        console.log('PASS skewed phone keeps approval pending after its local clock passes broker expiry');
        stage = 'broker expires unapproved skewed invitation';
        await waitFor('broker closes expired room', async () => await state() === 'closed', 30000);
        assert.ok(Date.now() >= invite.expiresAt - 1000, 'Room closed before broker deadline');
        await visible(/Invitation expired|Connection closed/, 15000);
        console.log('PASS broker closes unapproved skewed invitation at its deadline');
      } else {
        stage = 'foreground remains pending near deadline';
        await pause(Math.max(0, invite.expiresAt - Date.now() - 6500));
        assert.ok(Date.now() < invite.expiresAt - 3500, 'Near-deadline observation ran too late');
        assert.equal(await state(), 'awaiting-owner-approval', 'Foreground review unexpectedly closed before the deadline');
        await visible('Approve assistant?', 2000);
        console.log('PASS synthetic foreground keeps approval pending approximately six seconds before the broker deadline');
        stage = 'unapproved invitation expires after foreground return';
        await waitFor('unapproved invitation closes at deadline', async () => await state() === 'closed', 30000);
        await visible(/Invitation expired/, 15000);
        console.log('PASS unapproved near-expiry invitation closes and displays expired state');
      }
    }
    return;
  }
  await tap('Grant session'); await tap('Connect');
  stage = 'connect after explicit approval';
  await waitFor('machine connected', async () => await state() === 'connected', 60000);
  const status = await call('status');
  assert.ok(['direct', 'relay', 'unknown'].includes(status.path), 'Missing negotiated path');
  const topology = await visible(new RegExp(`Jolt\\. ${harnessName}.*Connected`));
  await evidence('06-connected');
  console.log(`PASS hosted copy, claim while Tether was away, ${coldProcess ? 'cold process' : 'warm'} return, explicit emulator consent, identity and path=${status.path}`);
  stage = 'Jolt reaction and message';
  await verifyRenderedReaction(topology.bounds);
  const message = 'Synthetic E2E Jolt message';
  assert.equal((await call('jolt_message', { text: message })).allowed, true);
  await visible(`Jolt · ${message}`);
  await evidence('08-message');
  stage = 'decision and actual owner suggestion';
  const title = 'Synthetic E2E decision';
  assert.equal((await call('present_decision', { title, options: ['Accept test choice', 'Decline test choice'] })).allowed, true);
  await visible('Accept test choice');
  await evidence('09-decision');
  await tap('Accept test choice');
  await waitFor('decision response', async () => (await call('events')).events.some(event => event.text === 'Accept test choice'));
  console.log('PASS rendered Jolt reaction, visible supplied avatar and Jolt message, visible device decision and authenticated emulator owner suggestion');
  stage = 'disconnect and revoke';
  await call('show_home');
  await tap(/✓ Connected/);
  await tap('Disconnect');
  await waitFor('machine closed', async () => await state() === 'closed', 45000);
  await visible('+ Add agent');
  await evidence('10-disconnected');
  let allowed = false;
  try { allowed = (await call('jolt_message', { text: 'Forbidden after revoke' })).allowed; } catch {}
  assert.notEqual(allowed, true, 'Access remained after disconnect');
  console.log('PASS emulator owner disconnect and machine access denied');
  if (process.env.TETHER_TEST_COLD_PROCESS_EXPIRY === '1') await expireCopiedInvitation();
  if (enrollment) {
    // Start a fresh named service process for the second distinct approval.
    await stopMachine();
    assert.equal((await startTether(service, { env })).ok, true);
    started = true;
    await persistent();
  }
}

async function expireCopiedInvitation() {
  stage = 'copy second invitation for cold expiry';
  await tap('+ Add agent');
  await tap('Copy invitation');
  await visible('Waiting for agent');
  stage = 'switch to private clipboard receiver for expiry';
  await device('shell', 'am', 'start', '-n', `${receiver}/.ClipboardReceiver`);
  stage = 'read private expiry invitation';
  const raw = await waitFor('private clipboard read', async () => {
    try { await device('shell', 'run-as', receiver, 'test', '-f', 'files/invitation'); return await device('exec-out', 'run-as', receiver, 'cat', 'files/invitation'); } catch { return false; }
  }, 10000);
  stage = 'validate original expiry invitation deadline';
  const deadline = copiedInvitation(raw).expiresAt;
  stage = 'kill isolated Tether process for expiry';
  await device('shell', 'run-as', receiver, 'rm', 'files/invitation');
  await visible('Tether isolated clipboard receiver');
  const pid = (await device('shell', 'pidof', app).catch(() => '')).trim();
  assert.match(pid, /^\d+$/);
  await device('shell', 'run-as', app, 'kill', '-9', pid);
  if (backgroundAlert) {
    await waitFor('second waiting service restarted in a new process', async () => {
      const next = (await device('shell', 'pidof', app).catch(() => '')).trim();
      return /^\d+$/.test(next) && next !== pid;
    }, 30000);
  } else {
    await waitFor('second Tether process gone', async () => !(await device('shell', 'pidof', app).catch(() => '')).trim(), 10000);
  }
  stage = 'original broker invitation deadline elapses';
  await pause(Math.max(0, deadline - Date.now()) + 500);
  if (backgroundAlert) {
    await waitFor('expired foreground watcher removed', async () =>
      !(await device('shell', 'dumpsys', 'activity', 'services', app)).includes('PendingAgentRequestService'), 15000);
    const notifications = await device('shell', 'dumpsys', 'notification');
    assert.ok(!notifications.includes('Assistant request') && !notifications.includes('Waiting for your assistant'), 'Expired invitation notification remains');
  }
  await device('shell', 'am', 'start', '-n', display);
  stage = 'expired invitation cannot restore';
  await visible('Invitation expired. Add agent to try again.');
  await visible('+ Add agent');
  assert.equal(await state(), 'closed');
  await evidence('16-cold-expired');
  console.log('PASS cold-start invitation expiry at original broker deadline; no authorization restored');
}

async function openPrivateLink(link) {
  assert.ok(link.startsWith(`${origin}/connect#`) && /^https:\/\/[a-zA-Z0-9./_#=\-]+$/.test(link));
  // Keep the capability off the host command line and suppress Android's intent echo.
  const child = spawn(adb, ['-s', serial, 'shell'], { stdio: ['pipe', 'ignore', 'ignore'] });
  const done = new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', code => code === 0 ? resolve() : reject(new Error('Private App Link dispatch failed')));
  });
  child.stdin.end(`am start -a android.intent.action.VIEW -d '${link}' -p ${app} >/dev/null\nexit\n`);
  await done;
}

async function scrollConsent() {
  const size = (await device('shell', 'wm', 'size')).match(/(\d+)x(\d+)/);
  assert.ok(size, 'Emulator screen size missing');
  const width = Number(size[1]), height = Number(size[2]);
  await device('shell', 'input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * .76)), String(Math.round(width / 2)), String(Math.round(height * .28)), '400');
}

async function consentTap(label) {
  if (!await visible(label, 3000).catch(() => null)) await scrollConsent();
  await tap(label);
}

async function verifyFloatingMessage(message) {
  // The floating Jolt window does not take focus from the Android launcher.
  // Inspect all interactive windows via the networkless fixture instrumentation.
  const result = await device('shell', 'am', 'instrument', '-w', '-r', '-e', 'expected', `"${message}"`, `${receiver}/.WindowProbe`);
  assert.ok(result.includes('visible=true') && result.includes('INSTRUMENTATION_CODE: -1'), 'Floating message not visible');
}

async function persistent() {
  stage = 'persistent setup';
  // Grant only platform prerequisites on this isolated emulator. The app's owner
  // setting and durable scope must still go through its explicit consent UI.
  await device('shell', 'appops', 'set', app, 'SYSTEM_ALERT_WINDOW', 'allow');
  await device('shell', 'pm', 'grant', app, 'android.permission.POST_NOTIFICATIONS');
  pairFile = join(directory, 'pair.json');
  stage = 'persistent machine creates private approval link';
  const created = await call('connect_persistent', { pairFile, harness: { name: harnessName, avatarPng } });
  stage = 'persistent private credential verification';
  pair = await readPair(pairFile);
  assert.equal(pair.origin, origin);
  stage = 'persistent link opens owner review';
  await openPrivateLink(created.link);
  await visible('Approve assistant?');
  stage = 'persistent background Jolt permission';
  await consentTap('Grant session');
  await consentTap('Set up background Jolt');
  await tap('Allow restore');
  await visible('Approve assistant?');
  stage = 'persistent owner opt-in';
  await consentTap('Grant session');
  await consentTap('Keep this pairing until I revoke it');
  await evidence('11-persistent-consent');
  stage = 'persistent preapproval consent boundary';
  assert.notEqual(await state(), 'connected', 'Persistent connection opened before consent');
  stage = 'persistent owner grants session';
  await consentTap('Connect');
  stage = 'persistent connection after grant';
  await waitFor('persistent connection', async () => await state() === 'connected', 90000);
  await evidence('12-persistent-connected');
  stage = 'background access and restart';
  await device('shell', 'input', 'keyevent', '3');
  assert.equal((await call('show_jolt')).allowed, true);
  assert.equal((await call('jolt_message', { text: 'Synthetic persistent Jolt message' })).allowed, true);
  await verifyFloatingMessage("Synthetic persistent Jolt message");
  await evidence('13-background-jolt');
  assert.equal((await call('view_canvas')).allowed, false);
  if (fullJourney) {
    stage = 'phone process death and persistent recovery';
    const phonePid = (await device('shell', 'pidof', app)).trim();
    assert.match(phonePid, /^\d+$/, 'Expected one approved Tether process');
    await device('shell', 'run-as', app, 'kill', '-9', phonePid);
    await waitFor('phone service restarted after process death', async () => {
      const next = (await device('shell', 'pidof', app).catch(() => '')).trim();
      return /^\d+$/.test(next) && next !== phonePid;
    }, 60000);
    await waitFor('machine observes phone disconnection', async () => await state() !== 'connected', 90000);
    await waitFor('persisted phone reconnect without approval', async () => await state() === 'connected', 120000);
    assert.equal((await call('jolt_message', { text: 'Synthetic phone recovery message' })).allowed, true);
    await waitFor('recovered floating Jolt message', async () => {
      try { await verifyFloatingMessage('Synthetic phone recovery message'); return true; }
      catch { return false; }
    }, 30000);
    await evidence('13-phone-recovered');
    console.log('PASS approved phone process death, persistent reconnection and floating Jolt message');
  }
  stage = 'machine restart and persistent recovery';
  await stopMachine();
  assert.equal((await startTether(service, { env })).ok, true);
  started = true;
  await call('resume_persistent', { pairFile, harness: { name: harnessName, avatarPng } });
  await waitFor('reconnected without new approval', async () => await state() === 'connected', 120000);
  assert.equal((await call('jolt_message', { text: 'Synthetic restarted SDK message' })).allowed, true);
  await verifyFloatingMessage("Synthetic restarted SDK message");
  assert.equal((await call('view_canvas')).allowed, false);
  await device('shell', 'am', 'start', '-n', display);
  await visible(/✓ Connected/);
  await evidence('14-restarted-connected');
  console.log('PASS persistent explicit approval, background Jolt, offscreen canvas denied and restarted machine reconnect');
  stage = 'persistent owner revoke';
  await tap(/✓ Connected/);
  await tap('Disconnect');
  await waitFor('persistent machine closed', async () => await state() === 'closed', 90000);
  await visible('+ Add agent');
  await evidence('15-persistent-revoked');
  assert.equal(await pairRequest(pair, '/state'), null, 'Persistent server grant still exists');
  assert.equal(await pairFileStatus(pairFile), 'missing', 'Machine credential not removed');
  pair = undefined;
  console.log('PASS persistent owner revoke, server rejects old credential and local credential removed');
}

const socketPath = join(serviceDirectory(service), 'agent.sock');

async function stopMachine() {
  if (await serviceAvailable(socketPath)) {
    const stopped = await callTether(service, { type: 'stop' });
    assert.equal(stopped.ok, true, 'Machine stop failed');
  }
  await waitFor('isolated machine service stopped', async () => !await serviceAvailable(socketPath), 15000);
  started = false;
}

async function cleanupDevice() {
  await device('shell', 'am', 'start', '-n', display).catch(() => {});
  const cancel = await visible('Cancel invitation', 3000).catch(() => null);
  if (cancel) await tap('Cancel invitation').catch(() => {});
  const reset = await checkedCleanup('Tether reset', async () => {
    assert.equal((await device('shell', 'pm', 'clear', app)).trim(), 'Success', 'Tether data reset failed');
    await device('shell', 'appops', 'reset', app);
    assert.equal((await device('shell', 'pidof', app).catch(() => '')).trim(), '', 'Tether process still running');
  });
  const removed = await checkedCleanup('clipboard receiver', async () => {
    await device('shell', 'rm', '-f', uiPath);
    const receiverPath = await device('shell', 'pm', 'path', receiver).catch(() => '');
    if (receiverPath) assert.equal((await device('uninstall', receiver)).trim(), 'Success', 'Clipboard receiver uninstall failed');
    assert.equal((await device('shell', 'pm', 'path', receiver).catch(() => '')).trim(), '', 'Clipboard receiver retained');
  });
  const reverse = await checkedCleanup('adb reverse', async () => {
    assert.equal(await device('reverse', '--list'), initialReverse, 'Unexpected adb reverse change');
  });
  assert.ok(reset && removed && reverse, 'Emulator cleanup failed');
}

async function cleanupPair() {
  if (!pairFile) return;
  // The helper can write the file before returning its private link. Recheck the
  // file/tombstone independently of in-memory state, after the helper stops.
  const status = await pairFileStatus(pairFile);
  let record = pair;
  if (status !== 'missing') record = await markRevocationPending(pairFile);
  if (!record) return;
  try {
    if (status !== 'missing') await revokeStoredPair(pairFile);
    if (await pairRequest(record, '/state') !== null) {
      // Retain a revocation-only credential if the unexpected server grant survives.
      await writeFile(`${pairFile}.revoking`, JSON.stringify({ origin: record.origin, pairId: record.pairId, machineToken: record.machineToken }), { mode: 0o600, flag: 'wx' }).catch(() => {});
      await revokeStoredPair(pairFile);
      assert.equal(await pairRequest(record, '/state'), null, 'Persistent grant remains');
    }
    assert.equal(await pairFileStatus(pairFile), 'missing');
    pair = undefined;
  } catch (error) {
    if (await pairFileStatus(pairFile).catch(() => 'revocation-pending') === 'missing') {
      await writeFile(`${pairFile}.revoking`, JSON.stringify({ origin: record.origin, pairId: record.pairId, machineToken: record.machineToken }), { mode: 0o600, flag: 'wx' });
    }
    throw error;
  }
}

async function checkedCleanup(label, action) {
  try { await action(); return true; }
  catch { console.error(`FAIL: ${label} cleanup unconfirmed`); process.exitCode = 1; return false; }
}

try { await run(); }
catch (error) {
  const safeCode = error.code === 'ERR_ASSERTION' ? 'assertion' :
    error.message.startsWith('Timed out:') ? 'timeout' : 'error';
  console.error(`FAIL during ${stage} (${safeCode})`);
  if (started) {
    try {
      const status = await call('status');
      const knownStates = ['closed', 'connecting', 'connected', 'awaiting-owner-approval', 'reconnecting', 'invitation-expired'];
      const knownCodes = ['ready', 'copied', 'foreground', 'background', 'pending', 'connecting', 'failed', 'stopped'];
      const safeState = knownStates.includes(status.state) ? status.state : 'other';
      const codes = Array.isArray(status.pairingDiagnostics) ? status.pairingDiagnostics.filter(code => knownCodes.includes(code)) : [];
      const knownStages = ['starting-helper', 'starting-browser', 'creating-room', 'opening-local-page', 'joining-room', 'enrolling-pair', 'storing-pair', 'awaiting-owner-approval', 'negotiating-webrtc'];
      const knownReasons = ['invitation-timeout', 'helper-failed', 'invitation-expired', 'signaling-http'];
      const stage = knownStages.includes(status.stage) ? status.stage : 'none';
      const failureStage = knownStages.includes(status.lastFailureStage) ? status.lastFailureStage : 'none';
      const reason = knownReasons.includes(status.lastFailureReason) ? status.lastFailureReason : 'none';
      const http = Number.isInteger(status.lastFailureHttpStatus) && status.lastFailureHttpStatus >= 400 && status.lastFailureHttpStatus <= 599 ? status.lastFailureHttpStatus : 'none';
      console.error(`Last machine state: ${safeState}; stage: ${stage}; failure stage: ${failureStage}; reason: ${reason}; HTTP: ${http}; pairing events: ${codes.join(', ') || 'none'}`);
    } catch { console.error('Last machine state unavailable'); }
  }
  process.exitCode = 1;
}
finally {
  if (clockTouched) await checkedCleanup('emulator clock', async () => {
    await device('shell', 'su', '0', 'date', '-s', `@${Math.floor(Date.now() / 1000)}`);
    await device('shell', 'settings', 'put', 'global', 'auto_time', originalAutoTime);
    const phoneTime = Number((await device('shell', 'date', '+%s')).trim());
    const hostTime = Math.floor(Date.now() / 1000);
    assert.ok(Math.abs(phoneTime - hostTime) <= 2, 'Emulator clock restoration not confirmed');
    assert.equal((await device('shell', 'settings', 'get', 'global', 'auto_time')).trim(), originalAutoTime);
    console.log(`PASS emulator clock restored (phone=${phoneTime}, host=${hostTime}, auto_time=${originalAutoTime})`);
  });
  const stopped = !serviceAttempted || await checkedCleanup('machine service', async () => {
    if (started) await call('disconnect').catch(() => {});
    await stopMachine();
  });
  const revoked = stopped && await checkedCleanup('persistent pair', cleanupPair);
  const reset = !deviceTouched || await checkedCleanup('emulator', cleanupDevice);
  if (directory) {
    if (revoked) await checkedCleanup('private files', () => rm(directory, { recursive: true, force: true }));
    else {
      // Preserve only the revocation credential for an operator to retry; remove
      // the already consumed direct invite and disposable receiver build files.
      await rm(join(directory, 'invite.json'), { force: true }).catch(() => {});
      console.error(`Private revocation material retained in ${directory}`);
    }
  }
  if (stopped && revoked && reset && !process.exitCode) console.log('PASS machine, private credential, receiver and emulator cleanup');
}
