import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { request } from 'node:https';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { randomBytes } from 'node:crypto';
import { mkdtemp, readFile, rm, unlink, writeFile, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { openSignal, sealSignal } from './signal-crypto.mjs';
import { invitationPrompt } from './agent-invitation.mjs';

const fixture = fileURLToPath(new URL('./android-fixture/rendezvous-server.mjs', import.meta.url));
const certificate = fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url));
const androidScript = new URL('../android/app/src/main/assets/agent-peer/peer.js', import.meta.url);
const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

async function waitFor(check, timeout = 15000, interval = 100) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const result = await check();
    if (result) return result;
    await sleep(interval);
  }
  throw new Error('Loopback fixture timed out');
}

const durable = process.env.TETHER_TEST_DURABLE === '1';
test(`${durable ? 'Durable daemon' : 'stdio MCP'} controls a WebRTC peer through locally approved fixture signaling`, { timeout: 45000 }, async context => {
  const ca = await readFile(certificate);
  const service = spawn(process.execPath, [fixture], { stdio: ['ignore', 'pipe', 'pipe'] });
  let ready = false, exited = false;
  service.stdout.on('data', data => { if (data.toString().includes('fixture ready')) ready = true; });
  service.on('exit', () => { exited = true; });
  context.after(() => service.kill());
  await waitFor(() => { if (exited) throw new Error('Fixture service could not start'); return ready; });
  const api = (path, method = 'GET', token, body) => new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const incoming = request({ hostname: 'localhost', family: 4, port: 28765, path: `/teststage${path}`, method, ca,
      headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(payload ? { 'Content-Type': 'application/json' } : {}) } }, response => {
      let data = ''; response.on('data', chunk => { data += chunk; });
      response.on('end', () => response.statusCode < 300 ? resolve(JSON.parse(data)) : reject(new Error(`Fixture returned ${response.statusCode}`)));
    });
    incoming.on('error', reject); incoming.end(payload);
  });
  const room = await api('/v1/rooms', 'POST', null, {});
  const key = randomBytes(32).toString('base64url');
  const directory = await mkdtemp(join(tmpdir(), 'tether-mcp-loopback-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const invitation = join(directory, 'invite.json');
  const json = JSON.stringify({ origin: 'https://localhost:28765/teststage', id: room.id, inviteToken: room.inviteToken, key, expiresAt: room.expiresAt });
  await writeFile(invitation, durable ? json : invitationPrompt + '\n\n' + json, { mode: 0o600 });
  const server = createServer(async (incoming, outgoing) => {
    if (incoming.url === '/android.js') return outgoing.end(await readFile(androidScript));
    outgoing.end('<html><script src="/android.js"></script></html>');
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  context.after(() => new Promise(resolve => server.close(resolve)));
  const browser = await chromium.launch({ headless: true, executablePath: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' });
  context.after(() => browser.close());
  const page = await browser.newPage();
  const events = [];
  await page.exposeFunction('recordAgentEvent', raw => events.push(JSON.parse(raw)));
  await page.addInitScript(() => { window.agentNative = { postMessage: raw => window.recordAgentEvent(raw) }; });
  await page.goto(`http://127.0.0.1:${server.address().port}`);
  await page.evaluate(({ id, expires }) => window.tetherAgent.create(id, expires, null), { id: room.id, expires: room.expiresAt });
  const offer = await waitFor(() => events.find(event => event.type === 'offer'));
  const env = {
    ...process.env, NODE_EXTRA_CA_CERTS: certificate, NODE_OPTIONS: '--dns-result-order=ipv4first', CHROMIUM_PATH: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
  };
  let call, terminateCaller;
  if (durable) {
    const daemon = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
    function launch(args, command) {
      const child = spawn(process.execPath, [daemon, ...args], { env, stdio: ['pipe', 'pipe', 'ignore'] });
      let raw = '';
      child.stdout.on('data', chunk => { raw += chunk; });
      child.stdin.end(command ? JSON.stringify(command) : '');
      return { child, result: once(child, 'close').then(([code]) => {
        if (code === null) return null;
        assert.equal(code, 0);
        return JSON.parse(raw);
      }) };
    }
    const { socketPath } = await launch(['start', `fixture-${randomBytes(4).toString('hex')}`]).result;
    assert.equal((await stat(socketPath)).mode & 0o777, 0o600);
    assert.equal((await stat(socketPath.substring(0, socketPath.lastIndexOf('/')))).mode & 0o777, 0o700);
    const command = (type, args) => launch(['call', socketPath], { type, arguments: args });
    context.after(async () => { await command('stop').result.catch(() => {}); });
    call = async (name, args = {}) => {
      const result = await command(name.replace(/^tether_/, ''), args).result;
      assert.equal(result.ok, true);
      const content = result.imagePath ? [{ type: 'text' }, { type: 'image', data: (await readFile(result.imagePath)).toString('base64') }] : [];
      return { structuredContent: result.data, content };
    };
    terminateCaller = async () => {
      const pending = command('view');
      const operation = await waitFor(() => events.filter(event => event.type === 'request').map(event => JSON.parse(event.data)).find(event => event.type === 'view'));
      pending.child.kill('SIGKILL');
      await pending.result;
      await page.evaluate(message => window.tetherAgent.send(JSON.stringify(message)), { type: 'result', id: operation.id, allowed: false });
      await waitFor(async () => {
        const result = await command('status').result;
        return result.ok && result.data.state === 'connected';
      });
      assert.equal(events.filter(event => event.type === 'request').length, 1);
      events.splice(0);
    };
  } else {
    const client = new Client({ name: 'loopback-fixture', version: '1' });
    const transport = new StdioClientTransport({ command: process.execPath, args: [fileURLToPath(new URL('./mcp.mjs', import.meta.url))], env });
    await client.connect(transport);
    context.after(() => client.close());
    call = (name, args = {}) => client.callTool({ name, arguments: args });
  }
  assert.equal((await call('tether_connect', { inviteFile: invitation, stun: '' })).structuredContent.state, 'joining');
  // Caller may immediately remove its private file after the SDK returns.
  await unlink(invitation);
  await waitFor(async () => (await call('tether_status')).structuredContent.state === 'awaiting-owner-approval');
  await api(`/v1/rooms/${room.id}/approve`, 'POST', room.hostToken, {});
  await api(`/v1/rooms/${room.id}/messages`, 'POST', room.hostToken, await sealSignal(key, offer));
  const answer = await waitFor(async () => {
    const state = await api(`/v1/rooms/${room.id}/state?after=1`, 'GET', room.hostToken);
    return state.messages.find(message => message.type === 'answer');
  }, 15000, 1000);
  const decoded = await openSignal(key, { session: room.id, expires: room.expiresAt, ...answer });
  await page.evaluate(value => window.tetherAgent.applyAnswer(value), decoded);
  await waitFor(async () => (await call('tether_status')).structuredContent.state === 'connected');
  if (terminateCaller) await terminateCaller();
  const result = call('tether_view');
  const operation = await waitFor(() => events.filter(event => event.type === 'request').map(event => JSON.parse(event.data)).find(event => event.type === 'view'));
  await page.evaluate(message => window.tetherAgent.send(JSON.stringify(message)), { type: 'result', id: operation.id, allowed: true, data: { frame: '3596b27b-6744-4e64-9e47-6ba608daea76', image: 'data:image/jpeg;base64,YWJj' } });
  const view = await result;
  assert.equal(view.structuredContent.allowed, true);
  assert.equal(view.content[1].data, 'YWJj');
  assert.equal((await call('tether_disconnect')).structuredContent.state, 'closed');
});
