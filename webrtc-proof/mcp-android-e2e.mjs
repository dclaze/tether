import assert from 'node:assert/strict';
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
      try { JSON.parse(result.stdout); return result.stdout; } catch { return null; }
    });
    const invitation = join(directory, 'invite.json');
    await writeFile(invitation, copied, { mode: 0o600 });
    consoleProcess = spawn(process.execPath, [fileURLToPath(new URL('./mcp-console.mjs', import.meta.url))], { stdio: ['pipe', 'pipe', 'pipe'], env: {
      ...process.env, NODE_EXTRA_CA_CERTS: certificate, NODE_OPTIONS: '--dns-result-order=ipv4first', CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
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
    assert.equal(status.path, 'direct');
    await waitFor(() => privateFile('mcp-fixture-ready'));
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
    const fieldView = await call('view');
    assert.equal(fieldView.data?.allowed, true, 'Text-field screenshot was not approved');
    const fieldTap = await call('tap', { frame: fieldView.data.frame, x: 0.5, y: 0.5 });
    assert.equal(fieldTap.data?.allowed, true, 'Text-field tap was not approved');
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
    await waitFor(() => privateFile('mcp-fixture-complete'));
    await call('disconnect');
    await call('stop');
    await waitFor(() => consoleProcess.exitCode !== null, 5000);
    await assert.rejects(stat(view.imagePath), { code: 'ENOENT' });
    process.stdout.write('Android MCP fixture passed: direct view, tap, scroll, navigation, text entry, keys and OpenUI.\n');
  } finally {
    if (consoleProcess && consoleProcess.exitCode === null) consoleProcess.kill();
    await rm(directory, { recursive: true, force: true });
  }
}

main().catch(error => { process.stderr.write(`${error.message}\n`); process.exitCode = 1; });
