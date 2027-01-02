import assert from 'node:assert/strict';
import { parseInvite } from './agent-invitation.mjs';
import { execFile, spawn } from 'node:child_process';
import { mkdtemp, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const exec = promisify(execFile);
const adb = process.env.ADB || `${process.env.HOME}/Library/Android/sdk/platform-tools/adb`;
const serial = process.env.ANDROID_SERIAL || 'emulator-5554';
const application = 'chat.dclaze.tether.browser.jolt2.sharetest';
const certificate = fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url));
const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

async function waitFor(check, timeout = 60000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const result = await check();
    if (result) return result;
    await sleep(250);
  }
  throw new Error('Android MCP fixture timed out');
}

async function privateFile(name) {
  try {
    // exec-out can report exit 0 even when cat writes an ENOENT diagnostic.
    await exec(adb, ['-s', serial, 'shell', 'run-as', application, 'test', '-f', `files/${name}`], { timeout: 3000 });
    return await exec(adb, ['-s', serial, 'exec-out', 'run-as', application, 'cat', `files/${name}`], { timeout: 3000, maxBuffer: 4096 });
  } catch { return null; }
}

async function main() {
  const directory = await mkdtemp(join(tmpdir(), 'tether-android-mcp-'));
  let consoleProcess;
  try {
    const copied = await waitFor(async () => {
      const result = await privateFile('mcp-fixture-invitation.json');
      if (!result) return null;
      try { parseInvite(result.stdout); return result.stdout; } catch { return null; }
    });
    const invitation = join(directory, 'invite.json');
    await writeFile(invitation, copied, { mode: 0o600 });
    consoleProcess = spawn(process.execPath, [fileURLToPath(new URL('./mcp-console.mjs', import.meta.url))], { stdio: ['pipe', 'pipe', 'pipe'], env: {
      ...process.env, ...(!process.env.TETHER_HOSTED_FIXTURE ? { NODE_EXTRA_CA_CERTS: certificate } : {}), NODE_OPTIONS: '--dns-result-order=ipv4first', CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
    } });
    const events = [];
    createInterface({ input: consoleProcess.stdout }).on('line', line => events.push(JSON.parse(line)));
    await waitFor(() => events.find(event => event.type === 'ready'));
    let sequence = 0;
    const call = async (type, args = {}) => {
      const id = `request-${++sequence}`;
      consoleProcess.stdin.write(`${JSON.stringify({ id, type, arguments: args })}\n`);
      const result = await waitFor(() => events.find(event => event.id === id));
      if (!result.ok) throw new Error(result.error);
      return result;
    };
    const stun = process.env.TETHER_TEST_STUN;
    assert.equal((await call('connect', { inviteFile: invitation, ...(stun ? { stun } : {}) })).data.state, 'joining');
    const status = await waitFor(async () => {
      const result = (await call('status')).data;
      if (result.state === 'closed') throw new Error(`MCP peer disconnected during pairing: ${result.lastFailureStage || 'unknown-stage'} / ${result.lastFailureReason || 'unknown-reason'}`);
      return result.state === 'connected' ? result : null;
    });
    if (process.env.TETHER_TEST_DIAGNOSTICS === 'true') {
      assert.ok(status.pairingDiagnostics?.includes('ready'), 'Expected opt-in lifecycle diagnostics through the authenticated peer');
      assert.ok(status.pairingDiagnostics.every(event => !event.includes('://')), 'Diagnostics must not contain URLs');
      const trace = (await call('trace')).data.events;
      assert.ok(trace.some(event => event.source === 'phone' && event.event === 'ready'), 'Phone lifecycle must reach the trace');
      assert.ok(trace.some(event => event.source === 'broker' && event.event === 'approval-observed'), 'Broker approval must reach the trace');
      assert.ok(trace.some(event => event.source === 'agent' && event.event === 'channel-open'), 'Connected channel must reach the trace');
      assert.ok(!JSON.stringify(trace).includes(copied), 'Trace must never expose the invitation');
      process.stdout.write('Opt-in bounded pairing diagnostics reached MCP status.\n');
    }
    assert.equal(status.path, 'direct'); process.stdout.write('Direct authenticated fixture connected.\n');
    await waitFor(() => privateFile('mcp-fixture-ready'));
    if (process.env.TETHER_TEST_TRACE_ONLY === '1') {
      assert.equal((await call('jolt_message', { text: 'Trace fixture' })).data.allowed, true);
      const trace = (await call('trace')).data.events;
      assert.ok(trace.some(event => event.event === 'action-sent'));
      assert.ok(trace.some(event => event.event === 'action-allowed'));
      await waitFor(() => privateFile('mcp-fixture-trace-ack'));
      await call('disconnect');
      await call('stop');
      process.stdout.write('Trace verified across phone, broker, agent and rendered Jolt action.\n');
      return;
    }
    assert.equal((await call('show_jolt')).data.allowed, false, 'Restore must default off');
    assert.equal((await call('jolt_message', { text: 'MCP Jolt fixture' })).data.allowed, true);
    await waitFor(async () => (await call('events')).data.events.some(event => event.text === 'My fixture reply'));
    process.stdout.write('Jolt message and reply received.\n');
    await waitFor(() => privateFile('mcp-fixture-jolt-ready'));
    const dismissed = await waitFor(async () => { const status = (await call('jolt_status')).data; return status.allowed ? status : null; });
    assert.equal(dismissed.floating, false, 'Fixture owner dismissed the overlay');
    assert.equal(dismissed.canRestore, true, `Owner enabled restore (permission=${dismissed.overlayPermission}, setting=${dismissed.restoreEnabled})`);
    assert.equal((await call('show_jolt')).data.allowed, true, 'Owner-enabled overlay restore failed');
    await waitFor(async () => (await call('jolt_status')).data.floating);
    assert.equal((await call('jolt_message', { text: 'MCP floating fixture' })).data.allowed, true);
    await waitFor(() => privateFile('mcp-fixture-bubble-ready'));
    process.stdout.write('Actual floating message appeared and was dismissed.\n');
    assert.equal((await call('jolt_react')).data.allowed, true);
    const sound = await call('jolt_sound'); assert.equal(typeof sound.data.allowed, 'boolean');
    process.stdout.write('Owner-enabled floating Jolt restored.\n');
    const canvas = await call('view_canvas'); assert.equal(canvas.data.allowed, true); assert.ok((await readFile(canvas.imagePath)).length > 100);
    const view = await call('view');
    assert.equal(view.data?.allowed, true, 'MCP screenshot was not approved');
    assert.ok((await readFile(view.imagePath)).length > 100);
    assert.equal((await stat(view.imagePath)).mode & 0o077, 0);
    const tap = await call('tap', { frame: view.data.frame, x: 0.5, y: 0.5 });
    assert.equal(tap.data?.allowed, true, 'MCP tap was not approved');
    const nextView = await call('view');
    assert.equal(nextView.data?.allowed, true, 'Second MCP screenshot was not approved');
    const scroll = await call('scroll', { frame: nextView.data.frame, direction: 'down' });
    assert.equal(scroll.data?.allowed, true, 'MCP scroll was not approved');
    const navigation = await call('navigate', { url: 'https://fixture.invalid/next' });
    assert.equal(navigation.data?.allowed, true, 'MCP navigation was not approved');
    // A navigation receipt only confirms dispatch. Wait for the fixture page
    // to load before taking a frame and tapping its input.
    await waitFor(() => privateFile('mcp-fixture-navigation-ready'));
    const fieldView = await call('view');
    assert.equal(fieldView.data?.allowed, true, 'Text-field screenshot was not approved');
    const fieldTap = await call('tap', { frame: fieldView.data.frame, x: 0.5, y: 0.5 });
    assert.equal(fieldTap.data?.allowed, true, 'Text-field tap was not approved');
    await waitFor(() => privateFile('mcp-fixture-field-ready'));
    const focusedView = await call('view');
    assert.equal(focusedView.data?.allowed, true, 'Focused-field screenshot was not approved');
    const typing = await call('type_text', { frame: focusedView.data.frame, text: 'hello tether' });
    assert.equal(typing.data?.allowed, true, 'MCP text entry was not approved');
    const backspaceView = await call('view');
    assert.equal(backspaceView.data?.allowed, true, 'Backspace screenshot was not approved');
    const backspace = await call('key', { frame: backspaceView.data.frame, key: 'Backspace' });
    assert.equal(backspace.data?.allowed, true, 'MCP Backspace was not approved');
    const enterView = await call('view');
    assert.equal(enterView.data?.allowed, true, 'Enter screenshot was not approved');
    const enter = await call('key', { frame: enterView.data.frame, key: 'Enter' });
    assert.equal(enter.data?.allowed, true, 'MCP Enter was not approved');
    const presentation = await call('present_openui', { source: 'root = Card([text])\ntext = TextContent("MCP fixture")' });
    assert.equal(presentation.data?.allowed, true, 'MCP OpenUI was not approved');
    process.stdout.write('Browser controls and OpenUI dispatched.\n');
    await waitFor(() => privateFile('mcp-fixture-card-ready'));
    assert.equal((await call('view_canvas')).data.allowed, true);
    assert.equal((await call('present_decision', { title: 'Choose fixture', options: ['Option A', 'Option B'] })).data.allowed, true);
    assert.equal((await call('jolt_message', { text: 'Review the options carefully.' })).data.allowed, true);
    await waitFor(async () => (await call('events')).data.events.some(event => event.text === 'Option B'));
    process.stdout.write('Decision choice returned to connected agent.\n');
    await waitFor(() => privateFile('mcp-fixture-complete'));
    assert.equal((await call('close_openui')).data.allowed, true);
    assert.equal((await call('show_home')).data.allowed, true);
    await call('disconnect');
    await call('stop');
    await waitFor(() => consoleProcess.exitCode !== null, 5000);
    await assert.rejects(stat(view.imagePath), { code: 'ENOENT' });
    await exec(adb, ['-s', serial, 'shell', 'run-as', application, 'touch', 'files/mcp-fixture-done']);
    process.stdout.write('Android MCP fixture passed: session grant, Jolt message/reply/restore, canvas, browser actions, OpenUI and decision choice.\n');
  } finally {
    if (consoleProcess && consoleProcess.exitCode === null) consoleProcess.kill();
    await rm(directory, { recursive: true, force: true });
  }
}

main().catch(error => {
  const location = error.stack?.match(/mcp-android-e2e\.mjs:\d+:\d+/)?.[0];
  process.stderr.write(`${error.message}\n${location ? `Fixture location: ${location}\n` : ''}`);
  process.exitCode = 1;
});
