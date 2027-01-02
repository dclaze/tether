import test from 'node:test';
import assert from 'node:assert/strict';
import { withCallerSession } from './caller-session.mjs';

test('only the requesting Codex client supplies its own session ID', () => {
  const first = '01a294d0-dca4-71a1-8a8a-5c70447cd158';
  const second = '01a294d0-dca4-71a1-8a8a-5c70447cd159';
  const env = { CODEX_THREAD_ID: first };
  for (const type of ['connect', 'connect_link', 'connect_persistent', 'resume_persistent']) {
    const command = { type, arguments: { harness: { name: 'Codex' } } };
    assert.deepEqual(withCallerSession(command, env).arguments.harness, { name: 'Codex', sessionId: first });
    assert.deepEqual(command.arguments.harness, { name: 'Codex' });
    assert.equal(withCallerSession(command, { CODEX_THREAD_ID: second }).arguments.harness.sessionId, second);
  }
  const status = { type: 'status' };
  assert.equal(withCallerSession(status, env), status);
  const missing = { type: 'connect' };
  assert.equal(withCallerSession(missing, {}), missing);
  assert.equal(withCallerSession(missing, { CODEX_THREAD_ID: 'bad' }), missing);
  const explicit = { type: 'connect', arguments: { harness: { sessionId: second } } };
  assert.equal(withCallerSession(explicit, env), explicit);
  const url = { type: 'connect', arguments: { harness: { sessionUrl: `codex://threads/${second}` } } };
  assert.equal(withCallerSession(url, env), url);
  const malformed = { type: 'connect', arguments: { harness: [] } };
  assert.equal(withCallerSession(malformed, env), malformed);
});

test('durable CLI sends its session to a shared service per request', async t => {
  const { mkdtemp, chmod, rm } = await import('node:fs/promises');
  const { tmpdir } = await import('node:os');
  const { join } = await import('node:path');
  const { createServer } = await import('node:net');
  const { spawn } = await import('node:child_process');
  const { fileURLToPath } = await import('node:url');
  const directory = await mkdtemp(join(tmpdir(), 'tether-session-caller-'));
  const socket = join(directory, 'agent.sock');
  const captured = [];
  const server = createServer(connection => {
    let input = '';
    connection.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      captured.push(JSON.parse(input));
      connection.end('{"ok":true}\n');
    });
  });
  await new Promise(resolve => server.listen(socket, resolve));
  await chmod(socket, 0o600);
  t.after(async () => { await new Promise(resolve => server.close(resolve)); await rm(directory, { recursive: true, force: true }); });
  const cli = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
  for (const id of ['01a294d0-dca4-71a1-8a8a-5c70447cd158', '01a294d0-dca4-71a1-8a8a-5c70447cd159']) {
    const child = spawn(process.execPath, [cli, 'call', socket], { env: { ...process.env, CODEX_THREAD_ID: id }, stdio: ['pipe', 'pipe', 'pipe'] });
    let output = '', errors = '';
    child.stdout.on('data', chunk => { output += chunk; });
    child.stderr.on('data', chunk => { errors += chunk; });
    child.stdin.end(JSON.stringify({ type: 'connect', arguments: { harness: { name: 'Codex' } } }));
    const code = await new Promise(resolve => child.on('close', resolve));
    assert.equal(code, 0, errors);
    assert.equal(JSON.parse(output).ok, true);
  }
  assert.deepEqual(captured.map(command => command.arguments.harness.sessionId), [
    '01a294d0-dca4-71a1-8a8a-5c70447cd158', '01a294d0-dca4-71a1-8a8a-5c70447cd159'
  ]);
});
