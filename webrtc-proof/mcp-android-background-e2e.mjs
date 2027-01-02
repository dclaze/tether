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
    return await exec(adb, ['-s', serial, 'shell', 'run-as', application, 'cat', `files/${name}`], { timeout: 3000, maxBuffer: 4096 });
  } catch { return null; }
}

async function main() {
  const directory = await mkdtemp(join(tmpdir(), 'tether-android-mcp-'));
  let consoleProcess;
  try {
    const copied = await waitFor(async () => {
      const result = await privateFile('background-invitation.json');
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
      if (result.state === 'closed') throw new Error('MCP peer disconnected during pairing');
      return result.state === 'connected' ? result : null;
    });
    assert.equal(status.path, 'direct'); process.stdout.write('Direct authenticated fixture connected.\n');
    await exec(adb, ['-s', serial, 'shell', 'run-as', application, 'touch', 'files/background-connected']);
    await waitFor(() => privateFile('background-ready'));
    if (process.env.TETHER_SESSION_RETURN === '1') {
      for (const action of ['view', 'view_canvas', 'show_jolt', 'update_status']) {
        assert.equal((await call(action)).data.allowed, false, action + ' must be denied while paused');
      }
      const signal = name => exec(adb, ['-s', serial, 'shell', 'run-as', application, 'touch', 'files/background-' + name]);
      await signal('acknowledged');
      await waitFor(() => privateFile('background-restored'), 160000);
      assert.equal((await call('view')).data.allowed, true);
      await signal('done');
      await waitFor(async () => (await call('status')).data.state === 'closed');
      process.stdout.write('Session paused, background denied, foreground view restored, owner stop verified.\n');
    } else if (process.env.TETHER_BACKGROUND_DISABLED === '1') {
      await waitFor(async () => (await call('status')).data.state === 'closed');
      await waitFor(() => privateFile('background-done'));
      process.stdout.write('Disabled background setting disconnects on Home.\n');
    } else {
      await sleep(1000);
      assert.equal((await call('view')).data.allowed, false, 'Background page view must be denied');
      assert.equal((await call('view_canvas')).data.allowed, false, 'Background canvas must be denied');
      await sleep(1000);
      assert.equal((await call('show_jolt')).data.allowed, true, 'Approved background Jolt restoration must succeed');
      await waitFor(() => privateFile('background-restored'));
      assert.equal((await call('jolt_message', { text: 'Background fixture attention' })).data.allowed, true, 'Background Jolt message must attach');
      assert.equal((await call('jolt_react')).data.allowed, true, 'Background Jolt reaction must be scheduled');
      assert.equal((await call('jolt_sound')).data.allowed, false, 'Muted background sound must be denied');
      await exec(adb, ['-s', serial, 'shell', 'run-as', application, 'touch', 'files/background-acknowledged']);
      await waitFor(() => privateFile('background-done'));
      await waitFor(async () => (await call('status')).data.state === 'closed');
      process.stdout.write('Home → drag dismiss → MCP restore + message + reaction, muted sound denied; owner stop disconnected.\n');
    }
    await call('stop');
  } finally {
    if (consoleProcess && consoleProcess.exitCode === null) consoleProcess.kill();
    await rm(directory, { recursive: true, force: true });
  }
}

main().catch(error => { process.stderr.write(`${error.message}\n`); process.exitCode = 1; });
