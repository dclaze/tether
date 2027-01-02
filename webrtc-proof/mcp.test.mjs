import { test } from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter, once } from 'node:events';
import { spawn } from 'node:child_process';
import { PassThrough } from 'node:stream';
import { chmod, mkdtemp, rm, symlink, unlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { AgentPeerBridge } from './mcp-peer.mjs';
import { createServer } from './mcp.mjs';

class FakeChild extends EventEmitter {
  constructor() {
    super();
    this.stdin = new PassThrough();
    this.stdout = new PassThrough();
    this.exitCode = null;
  }
  send(event) { this.stdout.write(`${JSON.stringify(event)}\n`); }
  kill() { this.exitCode = 0; this.emit('close', 0); }
}

async function waitFor(predicate) {
  for (let attempt = 0; attempt < 100; attempt++) {
    if (predicate()) return;
    await new Promise(resolve => setTimeout(resolve, 10));
  }
  assert.fail('Timed out waiting for fixture');
}

test('private invitation is snapshotted before return and survives immediate unlink', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-invitation-race-'));
  const invitation = JSON.stringify({ origin: 'https://fixture.invalid', id: 'a'.repeat(22), inviteToken: 'b'.repeat(43), key: 'c'.repeat(43), expiresAt: Date.now()+90000 });
  const path = join(directory, 'invitation');
  await writeFile(path, invitation, { mode: 0o600 });
  const fixture = `import { createReadStream } from 'node:fs';
    await new Promise(resolve => setTimeout(resolve, 250));
    const chunks = [];
    for await (const chunk of createReadStream(null, { fd: 3 })) chunks.push(chunk);
    const invite = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (invite.id !== 'aaaaaaaaaaaaaaaaaaaaaa') process.exit(2);
    process.stdout.write(JSON.stringify({type:'stage', stage:'awaiting-owner-approval'}) + '\\n');
    setTimeout(() => {}, 10000);`;
  let launch;
  const bridge = new AgentPeerBridge({ start: (cmd, args, options) => {
    launch = { args, env: options.env };
    return spawn(process.execPath, ['--input-type=module', '-e', fixture], options);
  } });
  t.after(async () => { await bridge.close(); await rm(directory, { recursive: true, force: true }); });
  assert.equal(bridge.connect({ inviteFile: path }).state, 'joining');
  await unlink(path);
  await waitFor(() => bridge.status().stage === 'awaiting-owner-approval');
  assert.ok(!JSON.stringify(launch).includes(invitation));
  assert.ok(!JSON.stringify(launch.args).includes(path));
  assert.ok(!JSON.stringify(bridge.status()).includes('bbbbbbbb'));
});

test('private invitation rejects unsafe modes, symlinks and malformed content before launch', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-invitation-privacy-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const path = join(directory, 'invite');
  const raw = JSON.stringify({ origin: 'https://fixture.invalid', id: 'a'.repeat(22), inviteToken: 'b'.repeat(43), key: 'c'.repeat(43), expiresAt: Date.now()+90000 });
  await writeFile(path, raw, { mode: 0o600 });
  const bridge = new AgentPeerBridge({ start: () => assert.fail('Must reject before helper launch') });
  await chmod(path, 0o644);
  assert.throws(() => bridge.connect({ inviteFile: path }));
  await chmod(path, 0o600);
  const link = join(directory, 'link');
  await symlink(path, link);
  assert.throws(() => bridge.connect({ inviteFile: link }));
  await writeFile(path, 'invalid');
  assert.throws(() => bridge.connect({ inviteFile: path }));
  await writeFile(path, 'x'.repeat(4097));
  assert.throws(() => bridge.connect({ inviteFile: path }));
});

test('temporary diagnostics outlive room expiry briefly, reject arbitrary data, and expire', async t => {
  let child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, diagnosticRetention: 200 });
  t.after(() => bridge.child && bridge.fail(bridge.child));
  bridge.connect();
  const expiresAt = Date.now()+100;
  child.send({type:'pairing-diagnostics', events:['ready','background'], expiresAt});
  await waitFor(() => bridge.status().pairingDiagnostics?.length === 2);
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready','background']);
  bridge.status().pairingDiagnostics.push('private');
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready','background']);
  child.send({type:'pairing-diagnostics', events:['private URL'], expiresAt});
  child.send({type:'pairing-diagnostics', events:Array(17).fill('ready'), expiresAt});
  child.send({type:'pairing-diagnostics', events:['failed'], expiresAt:Date.now()+120000});
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready','background']);
  await new Promise(resolve => setTimeout(resolve, 120));
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready','background']);
  child.send({type:'pairing-diagnostics', events:['failed'], expiresAt});
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready','background']);
  await waitFor(() => bridge.status().pairingDiagnostics === undefined);
});

test('connection trace captures phone and agent phases without content and expires after closure', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-trace-'));
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, diagnosticRetention: 150 });
  t.after(async () => { if (bridge.child) bridge.fail(bridge.child); await rm(directory, { recursive: true, force: true }); });
  bridge.connect();
  child.send({ type: 'stage', stage: 'awaiting-owner-approval' });
  child.send({ type: 'pairing-diagnostics', events: ['pending', 'approval-selected', 'approval-ack'], expiresAt: Date.now() + 5000 });
  child.send({ type: 'approval-observed' });
  await waitFor(() => bridge.status().state === 'waiting-for-offer');
  child.send({ type: 'open', path: 'direct' });
  await waitFor(() => bridge.status().state === 'connected');
  const request = bridge.request('jolt_message', { text: 'private payload' });
  const [wire] = await once(child.stdin, 'data');
  const id = JSON.parse(JSON.parse(wire.toString()).text).id;
  const responseFile = join(directory, 'response');
  await writeFile(responseFile, JSON.stringify({ type: 'result', id, allowed: true, data: { text: 'private response' } }), { mode: 0o600 });
  child.send({ type: 'message', path: responseFile });
  assert.equal((await request).allowed, true);
  const trace = bridge.connectionTrace();
  assert.ok(trace.events.some(entry => entry.source === 'phone' && entry.event === 'approval-ack'));
  assert.ok(trace.events.some(entry => entry.source === 'broker' && entry.event === 'approval-observed'));
  assert.ok(trace.events.some(entry => entry.event === 'channel-open'));
  assert.ok(trace.events.some(entry => entry.event === 'action-allowed'));
  assert.ok(!JSON.stringify(trace).includes('private'));
  assert.ok(trace.events.every(entry => Number.isSafeInteger(entry.elapsedMs) && entry.elapsedMs >= 0));
  trace.events[0].event = 'tampered';
  assert.notEqual(bridge.connectionTrace().events[0].event, 'tampered');
  bridge.fail(child);
  await waitFor(() => bridge.connectionTrace().events.length === 0);
});

test('a new connection resets old diagnostics and old events cannot corrupt it', async t => {
  let child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, diagnosticRetention: 160 });
  t.after(() => bridge.child && bridge.fail(bridge.child));
  bridge.connect();
  const old = child;
  child.send({type:'pairing-diagnostics', events:['background'], expiresAt:Date.now()+80});
  await waitFor(() => bridge.status().pairingDiagnostics?.length === 1);
  bridge.fail(child);
  child = new FakeChild();
  bridge.connect();
  assert.equal(bridge.status().pairingDiagnostics, undefined);
  child.send({type:'pairing-diagnostics', events:['ready'], expiresAt:Date.now()+400});
  await waitFor(() => bridge.status().pairingDiagnostics?.[0] === 'ready');
  await bridge.receive(JSON.stringify({type:'pairing-diagnostics', events:['failed'], expiresAt:Date.now()+120000}), old);
  await new Promise(resolve => setTimeout(resolve, 270));
  assert.deepEqual(bridge.status().pairingDiagnostics, ['ready']);
});

test('established channel loss retains only a fixed category until the next join', async t => {
  let child;
  const bridge = new AgentPeerBridge({ start: () => (child = new FakeChild()) });
  t.after(() => bridge.child && bridge.fail(bridge.child));
  bridge.connect();
  child.send({type:'open',path:'direct'});
  await waitFor(() => bridge.status().state === 'connected');
  child.send({type:'closed',reason:'private detail'});
  await waitFor(() => bridge.status().state === 'closed');
  assert.equal(bridge.status().lastFailureStage, 'connected');
  assert.equal(bridge.status().lastFailureReason, 'channel-closed');
  assert.equal(bridge.connect().lastFailureReason, undefined);
});

test('closure failure metadata is retained briefly and does not leak arbitrary values', async t => {
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, diagnosticRetention: 200 });
  t.after(() => bridge.child && bridge.fail(bridge.child));
  bridge.connect();
  child.send({type:'stage', stage:'awaiting-owner-approval'});
  child.send({type:'failed', reason:'private URL', extra:'private invitation'});
  await waitFor(() => bridge.status().state === 'closed');
  assert.equal(bridge.status().lastFailureStage, 'awaiting-owner-approval');
  assert.equal(bridge.status().lastFailureReason, 'helper-failed');
  assert.ok(!JSON.stringify(bridge.status()).includes('private'));
  await waitFor(() => bridge.status().lastFailureReason === undefined);
});

test('phone closure categories are bounded, attributable and retained without arbitrary content', async t => {
  for (const reason of ['phone-denied', 'phone-cancelled', 'phone-expired', 'phone-error', 'phone-ended']) {
    const child = new FakeChild();
    const bridge = new AgentPeerBridge({ start: () => child });
    bridge.connect();
    child.send({type:'stage', stage:'awaiting-owner-approval'});
    child.send({type:'failed', reason, extra:'private text'});
    await waitFor(() => bridge.status().state === 'closed');
    assert.equal(bridge.status().lastFailureReason, reason);
    assert.ok(!JSON.stringify(bridge.status()).includes('private'));
  }
});

test('MCP exposes only implemented phone actions and preserves approval', async t => {
  const calls = [];
  const peer = {
    state: 'closed',
    status() { return { state: this.state, path: null }; },
    connectionTrace() { return { events: [] }; },
    connect(input) { calls.push({ type: 'connect', input }); this.state = 'joining'; return this.status(); },
    async createLink(input) { assert.equal(input.stun,'stun:stun.l.google.com:19302'); return { state: 'awaiting-owner-approval', link: 'https://fixture.invalid/connect#invite=synthetic', expiresAt: Date.now()+120000 }; },
    async request(type, input) {
      calls.push({ type, input });
      if (type === 'view') return { allowed: true, data: { frame: '3596b27b-6744-4e64-9e47-6ba608daea76', image: 'data:image/jpeg;base64,YWJj' } };
      return { allowed: false };
    },
    takeEvents() { return [{ type: 'suggestion', text: 'Review' }]; },
    async close() { this.state = 'closed'; }
  };
  const { server, close } = createServer(peer);
  const client = new Client({ name: 'fixture', version: '1' });
  const [left, right] = InMemoryTransport.createLinkedPair();
  await server.connect(left); await client.connect(right);
  t.after(async () => { await close(); await client.close(); await server.close(); });
  assert.deepEqual((await client.listTools()).tools.map(tool => tool.name).sort(), ['tether_close_openui', 'tether_connect', 'tether_connect_link', 'tether_connect_persistent', 'tether_disconnect', 'tether_events', 'tether_jolt_message', 'tether_jolt_react', 'tether_jolt_sound', 'tether_jolt_status', 'tether_key', 'tether_navigate', 'tether_present_decision', 'tether_present_openui', 'tether_render', 'tether_request_update', 'tether_resume_persistent', 'tether_revoke_persistent', 'tether_scroll', 'tether_show_home', 'tether_show_jolt', 'tether_status', 'tether_tap', 'tether_trace', 'tether_type_text', 'tether_update_status', 'tether_view', 'tether_view_canvas']);
  assert.equal((await client.callTool({ name: 'tether_connect', arguments: {} })).structuredContent.state, 'joining');
  assert.equal(calls[0].input.stun, 'stun:stun.l.google.com:19302');
  const link = await client.callTool({ name: 'tether_connect_link', arguments: {} });
  assert.match(link.structuredContent.link, /^https:\/\/fixture.invalid\/connect#invite=/);
  const view = await client.callTool({ name: 'tether_view', arguments: {} });
  assert.equal(view.structuredContent.frame, '3596b27b-6744-4e64-9e47-6ba608daea76');
  assert.deepEqual(view.content[1], { type: 'image', mimeType: 'image/jpeg', data: 'YWJj' });
  const tap = await client.callTool({ name: 'tether_tap', arguments: { frame: view.structuredContent.frame, x: 0.5, y: 0.5 } });
  assert.equal(tap.structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_tap', arguments: { frame: view.structuredContent.frame, x: 1, y: 0.5 } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_scroll', arguments: { frame: view.structuredContent.frame, direction: 'down' } })).structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_navigate', arguments: { url: 'http://example.com' } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_navigate', arguments: { url: 'https://user:pass@example.com' } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_navigate', arguments: { url: 'https://example.com/' } })).structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_type_text', arguments: { frame: view.structuredContent.frame, text: 'hello' } })).structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_type_text', arguments: { frame: view.structuredContent.frame, text: 'hello\nsubmit' } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_type_text', arguments: { frame: view.structuredContent.frame, text: 'hello\u202e' } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_key', arguments: { frame: view.structuredContent.frame, key: 'Enter' } })).structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_key', arguments: { frame: view.structuredContent.frame, key: 'Tab' } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_events', arguments: {} })).structuredContent.events[0].text, 'Review');
  assert.equal((await client.callTool({ name: 'tether_request_update', arguments: {} })).structuredContent.allowed, false);
  assert.equal((await client.callTool({ name: 'tether_update_status', arguments: {} })).structuredContent.state, 'unavailable');
  assert.equal((await client.callTool({name:'tether_render', arguments:{format:'html',source:'<h1>Hi</h1>'}})).structuredContent.allowed, false);
  assert.equal((await client.callTool({name:'tether_render', arguments:{format:'patch',source:'{}'}})).isError,true);
  assert.equal((await client.callTool({name:'tether_render', arguments:{format:'exe',source:'x'}})).isError,true);
  assert.deepEqual(calls.map(call => call.type), ['connect', 'view', 'tap', 'scroll', 'navigate', 'type_text', 'key', 'request_update', 'update_status', 'render']);
});

test('MCP connection accepts bounded harness metadata without passing bytes in process arguments', async t => {
  const launches = [];
  const bridge = new AgentPeerBridge({ start: (_command, args, options) => {
    const child = new FakeChild();
    launches.push({ args, env: options.env });
    child.stdin.on('data', raw => { if (JSON.parse(raw.toString()).type === 'stop') child.kill(); });
    return child;
  }});
  const { server, close } = createServer(bridge);
  const client = new Client({ name: 'fixture', version: '1' });
  const [left, right] = InMemoryTransport.createLinkedPair();
  await server.connect(left); await client.connect(right);
  t.after(async () => { await close(); await client.close(); await server.close(); });
  assert.equal((await client.callTool({ name: 'tether_connect', arguments: { harness: { avatarPng: 'https://example.test/avatar.png' } } })).isError, true);
  assert.equal((await client.callTool({ name: 'tether_connect', arguments: { harness: { sessionUrl: 'https://evil.test/?token=secret' } } })).isError, true);
  assert.equal(launches.length, 0);
  const avatarPng = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jM9sAAAAASUVORK5CYII=';
  const sessionUrl = 'codex://threads/01a294d0-dca4-71a1-8a8a-5c70447cd158';
  const result = await client.callTool({ name: 'tether_connect', arguments: { harness: { name: 'Current harness', avatarPng, sessionUrl } } });
  assert.equal(result.structuredContent.state, 'joining');
  assert.equal(launches.length, 1);
  assert.equal(launches[0].env.TETHER_HARNESS_NAME, 'Current harness');
  assert.equal(launches[0].env.TETHER_HARNESS_AVATAR_PNG, avatarPng);
  assert.equal(launches[0].env.TETHER_HARNESS_SESSION_URL, sessionUrl);
  assert.equal(launches[0].env.TETHER_HARNESS_AVATAR_FILE, undefined);
  assert.ok(!launches[0].args.join(' ').includes(avatarPng));
  assert.ok(!launches[0].args.join(' ').includes(sessionUrl));
  assert.ok(!JSON.stringify(result).includes(avatarPng));
});

test('peer bridge correlates replies, bounds concurrency and closes', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-mcp-test-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, responseTimeout: 2000 });
  t.after(() => bridge.fail(child));
  assert.equal(bridge.connect().state, 'joining');
  child.send({ type: 'open', path: 'direct' });
  child.send({ type: 'answer-sent' });
  await waitFor(() => bridge.status().state === 'connected');
  await bridge.processing;
  assert.deepEqual(bridge.status(), { state: 'connected', path: 'direct' });
  const written = once(child.stdin, 'data');
  const response = bridge.request('view');
  await assert.rejects(bridge.request('tap'), /Another action/);
  const command = JSON.parse((await written)[0].toString());
  const request = JSON.parse(command.text);
  assert.equal(request.type, 'view');
  const resultFile = join(directory, 'result.json');
  await writeFile(resultFile, JSON.stringify({ type: 'result', id: request.id, allowed: false }), { mode: 0o600 });
  child.send({ type: 'message', path: resultFile });
  assert.equal((await response).allowed, false);
  const suggestionFile = join(directory, 'suggestion.json');
  await writeFile(suggestionFile, JSON.stringify({ type: 'suggestion', text: 'What next?' }), { mode: 0o600 });
  child.send({ type: 'message', path: suggestionFile });
  await waitFor(() => bridge.events.length === 1);
  assert.deepEqual(bridge.takeEvents(), [{ type: 'suggestion', text: 'What next?' }]);
  const choiceFile = join(directory, 'viewer-choice.json');
  await writeFile(choiceFile, JSON.stringify({ type: 'viewer_choice', source: 'guest', nameSelfReported: true, participantId: 'A'.repeat(22), name: 'Guest', option: 'Option B' }), { mode: 0o600 });
  child.send({ type: 'message', path: choiceFile });
  await waitFor(() => bridge.events.length === 1);
  assert.deepEqual(bridge.takeEvents(), [{ type: 'viewer_choice', source: 'guest', nameSelfReported: true, participantId: 'A'.repeat(22), name: 'Guest', option: 'Option B' }]);
  const closing = bridge.close();
  child.kill();
  await closing;
  assert.equal(bridge.status().state, 'closed');
});

test('an unanswered request expires without repeating the action', async t => {
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, responseTimeout: 50 });
  t.after(() => bridge.fail(child));
  bridge.connect();
  child.send({ type: 'open', path: 'direct' });
  await waitFor(() => bridge.status().state === 'connected');
  let commands = 0;
  child.stdin.on('data', () => { commands++; });
  await assert.rejects(bridge.request('view'), /outcome may be unknown/);
  await new Promise(resolve => setTimeout(resolve, 80));
  assert.equal(commands, 1);
});

test('a claimed invitation retains safe closure diagnostics after approval never arrives', async t => {
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child });
  t.after(() => bridge.close());
  bridge.connect();
  child.send({ type: 'stage', stage: 'awaiting-owner-approval' });
  child.send({ type: 'awaiting-owner-approval' });
  await waitFor(() => bridge.status().state === 'awaiting-owner-approval');
  child.send({ type: 'failed', reason: 'signaling-http', httpStatus: 404, message: 'private invitation excluded' });
  await waitFor(() => bridge.status().state === 'closed');
  assert.deepEqual(bridge.status(), {
    state: 'closed', path: null, lastFailureStage: 'awaiting-owner-approval',
    lastFailureReason: 'signaling-http', lastFailureHttpStatus: 404
  });
});

test('closure diagnostics reject arbitrary helper values and reset when a new connection begins', async t => {
  const bridge = new AgentPeerBridge({ start: () => new FakeChild() });
  t.after(() => bridge.close());
  bridge.connect();
  bridge.child.send({ type: 'stage', stage: 'awaiting-owner-approval' });
  bridge.child.send({ type: 'failed', reason: 'private', httpStatus: 'private', stage: 'private' });
  await waitFor(() => bridge.status().state === 'closed');
  assert.equal(bridge.status().lastFailureReason, 'helper-failed');
  assert.equal(bridge.status().lastFailureStage, 'awaiting-owner-approval');
  assert.ok(!JSON.stringify(bridge.status()).includes('private'));
  assert.equal(bridge.connect().lastFailureReason, undefined);
  bridge.child.send({ type: 'stage', stage: 'awaiting-owner-approval' });
  bridge.child.send({ type: 'failed', reason: 'invitation-expired' });
  await waitFor(() => bridge.status().state === 'closed');
  assert.equal(bridge.status().lastFailureReason, 'invitation-expired');
  assert.equal(bridge.status().lastFailureHttpStatus, undefined);
});

test('persistent invitation closure preserves the initial attempt failure through recovery', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-failure-recovery-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const child = new FakeChild();
  const bridge = new AgentPeerBridge({ start: () => child, recoveryBase: 10 });
  t.after(() => bridge.close());
  const invitation = bridge.createLink({ pairFile: join(directory, 'pair.json') });
  child.send({ type: 'invitation', link: 'https://fixture.invalid/connect#invite=AAAA', expiresAt: Date.now() + 10000 });
  await invitation;
  child.send({ type: 'stage', stage: 'awaiting-owner-approval' });
  child.send({ type: 'attempt-failed', reason: 'invitation-expired' });
  child.send({ type: 'reconnecting' });
  await waitFor(() => bridge.status().state === 'reconnecting');
  child.send({ type: 'closed' });
  await waitFor(() => bridge.status().state === 'closed');
  assert.equal(bridge.status().lastFailureStage, 'awaiting-owner-approval');
  assert.equal(bridge.status().lastFailureReason, 'invitation-expired');
});

test('persistent helper death resumes the same credential without replaying a pending action', async context => {
  const { randomBytes } = await import('node:crypto');
  const { storePair, pairFileStatus } = await import('./pair-store.mjs');
  const directory = await mkdtemp(join(tmpdir(), 'tether-helper-recovery-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const pairFile = join(directory, 'pair.json');
  await storePair(pairFile, {
    origin: 'https://fixture.invalid',
    pairId: randomBytes(16).toString('base64url'),
    machineToken: randomBytes(32).toString('base64url'),
    pairKey: randomBytes(32).toString('base64url')
  });
  const launches = [];
  const bridge = new AgentPeerBridge({
    recoveryBase: 10,
    start: (_command, args, options) => {
      const child = new FakeChild();
      launches.push({ child, args, profileName: options.env.TETHER_HARNESS_NAME, sent: [] });
      child.stdin.on('data', raw => {
        const command = JSON.parse(raw.toString());
        launches.find(item => item.child === child).sent.push(command);
        if (command.type === 'stop') child.kill();
      });
      return child;
    }
  });
  context.after(() => bridge.close());
  await bridge.resumePersistent({ pairFile, stun: '', harness: { name: 'Resume fixture' } });
  launches[0].child.send({ type: 'open', path: 'direct' });
  await waitFor(() => bridge.status().state === 'connected');
  const action = bridge.request('tap');
  const result = assert.rejects(action, /outcome may be unknown/);
  await waitFor(() => launches[0].sent.length === 1);
  launches[0].child.kill();
  await result;
  await waitFor(() => launches.length === 2);
  assert.equal(launches[1].args[1], '--resume-persistent');
  assert.equal(launches[1].args[2], pairFile);
  assert.equal(launches[0].profileName, 'Resume fixture');
  assert.equal(launches[1].profileName, 'Resume fixture');
  assert.deepEqual(launches[1].sent, []);
  launches[1].child.send({ type: 'open', path: 'direct' });
  await waitFor(() => bridge.status().state === 'connected');
  await bridge.close();
  await new Promise(resolve => setTimeout(resolve, 50));
  assert.equal(launches.length, 2);
  assert.equal(await pairFileStatus(pairFile), 'present');
});

test('revocation tombstone retries after a new peer instance starts, without launching a helper', async context => {
  const { randomBytes } = await import('node:crypto');
  const { pairFileStatus, storePair } = await import('./pair-store.mjs');
  const directory = await mkdtemp(join(tmpdir(), 'tether-revoke-restart-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const pairFile = join(directory, 'pair.json');
  await storePair(pairFile, {
    origin: 'https://fixture.invalid',
    pairId: randomBytes(16).toString('base64url'),
    machineToken: randomBytes(32).toString('base64url'),
    pairKey: randomBytes(32).toString('base64url')
  });
  let launches = 0, retries = 0;
  const before = new AgentPeerBridge({
    start: () => { launches++; return new FakeChild(); },
    revokePair: async () => { throw new Error('offline'); }
  });
  await assert.rejects(before.revokePersistent({ pairFile }), /revocation pending/);
  assert.equal(await pairFileStatus(pairFile), 'revocation-pending');
  assert.equal(before.status().state, 'revocation-pending');
  await before.close();
  const after = new AgentPeerBridge({
    revocationBase: 20,
    start: () => { launches++; return new FakeChild(); },
    revokePair: async () => {
      if (++retries === 1) throw new Error('offline');
      await rm(pairFile + '.revoking');
    }
  });
  context.after(() => after.close());
  await assert.rejects(after.resumePersistent({ pairFile: pairFile + '.revoking', stun: '' }), /Reserved persistent revocation path/);
  assert.equal((await after.resumePersistent({ pairFile, stun: '' })).state, 'revocation-pending');
  assert.equal(launches, 0);
  await waitFor(() => after.status().state === 'closed');
  assert.equal(await pairFileStatus(pairFile), 'missing');
  assert.equal(retries, 2);
  assert.equal(launches, 0);
});

test('timed-out invitation reaps a helper that ignores SIGTERM and clears missing pair state', async context => {
  const directory = await mkdtemp(join(tmpdir(), 'tether-timeout-recovery-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const pairFile = join(directory, 'pair.json');
  const child = new FakeChild();
  const signals = [];
  child.kill = (signal = 'SIGTERM') => {
    signals.push(signal);
    if (signal === 'SIGKILL') {
      child.signalCode = signal;
      child.emit('close', null, signal);
    }
  };
  const bridge = new AgentPeerBridge({
    start: () => child, invitationTimeout: 30, terminationGrace: 30, recoveryBase: 10
  });
  context.after(() => bridge.close());
  const invitation = bridge.createLink({ pairFile, stun: '' });
  child.send({ type: 'stage', stage: 'opening-local-page' });
  child.send({ type: 'stage', stage: 'untrusted-private-value' });
  await assert.rejects(invitation, /invitation timeout; stage: opening-local-page/);
  assert.equal(bridge.status().state, 'reconnecting');
  assert.throws(() => bridge.connect(), /Already connecting/);
  await waitFor(() => bridge.status().state === 'closed');
  assert.deepEqual(signals, ['SIGTERM', 'SIGKILL']);
  assert.equal(bridge.status().lastFailureStage, 'opening-local-page');
});

test('real unresponsive helper is reaped before the next connection can start', { timeout: 5000 }, async context => {
  const { spawn } = await import('node:child_process');
  const directory = await mkdtemp(join(tmpdir(), 'tether-real-timeout-'));
  context.after(() => rm(directory, { recursive: true, force: true }));
  let helper;
  let exited;
  const bridge = new AgentPeerBridge({
    invitationTimeout: 500, terminationGrace: 50, recoveryBase: 10,
    start: (executable, _args, options) => {
      helper = spawn(executable, ['-e', `
        process.on('SIGTERM', () => {});
        process.stdin.resume();
        process.stdout.write(JSON.stringify({type:'stage',stage:'opening-local-page'})+'\\n');
      `], options);
      exited = once(helper, 'close');
      return helper;
    }
  });
  context.after(() => { if (helper?.exitCode === null && !helper.signalCode) helper.kill('SIGKILL'); });
  await assert.rejects(bridge.createLink({ pairFile: join(directory, 'pair.json'), stun: '' }), /invitation timeout; stage: opening-local-page/);
  assert.deepEqual(await exited, [null, 'SIGKILL']);
  await waitFor(() => bridge.status().state === 'closed');
  await bridge.close();
});
