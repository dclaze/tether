import { spawn } from 'node:child_process';
import { chmod, mkdir, readFile, rmdir, unlink, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { randomUUID } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import {
  callTether, maximumCommand, maximumResponse, privateDirectory, privateSocket,
  serviceAvailable, serviceDirectory, serviceRoot
} from './durable-client.mjs';
import { pairFileStatus, readPair, verifyPairDirectory } from './pair-store.mjs';
import { withCallerSession } from './caller-session.mjs';

const script = fileURLToPath(import.meta.url);
const consoleScript = fileURLToPath(new URL('./mcp-console.mjs', import.meta.url));
const failed = error => ({ ok: false, error });
const emit = result => process.stdout.write(JSON.stringify(result) + '\n');

function parseCommand(raw) {
  const command = JSON.parse(raw);
  if (!command || typeof command !== 'object' || Array.isArray(command) || typeof command.type !== 'string') {
    throw new Error('Invalid command');
  }
  return command;
}

async function readCommand(stream) {
  const chunks = [];
  let size = 0;
  for await (const chunk of stream) {
    size += chunk.length;
    if (size > maximumCommand) throw new Error('Command too large');
    chunks.push(chunk);
  }
  return parseCommand(Buffer.concat(chunks).toString('utf8'));
}

function readSocketCommand(socket) {
  return new Promise((resolve, reject) => {
    let raw = '', bytes = 0;
    function finish(error, command) {
      socket.off('data', receive);
      socket.off('close', closed);
      if (error) reject(error);
      else resolve(command);
    }
    function closed() { finish(new Error('Client disconnected')); }
    function receive(chunk) {
      raw += chunk;
      if ((bytes += Buffer.byteLength(chunk)) > maximumCommand) return finish(new Error('Command too large'));
      const newline = raw.indexOf('\n');
      if (newline === -1) return;
      try {
        if (raw.slice(newline + 1).trim()) throw new Error('Only one command per call');
        finish(null, parseCommand(raw.slice(0, newline)));
      } catch (error) { finish(error); }
    }
    socket.setEncoding('utf8');
    socket.on('data', receive);
    socket.once('close', closed);
  });
}

async function serve(directory, { autoPairCommand, foreground = false } = {}) {
  await privateDirectory(directory);
  process.umask(0o077);
  const socketPath = join(directory, 'agent.sock');
  const child = spawn(process.execPath, [consoleScript], { stdio: ['pipe', 'pipe', 'ignore'] });
  const lines = createInterface({ input: child.stdout });
  const connections = new Set();
  let ready = false, stopping = false, pending = null, screenPath;
  let childEnded = false;
  const ended = new Promise(resolve => {
    child.once('close', () => { childEnded = true; resolve(); });
  });
  child.on('error', () => void unexpectedShutdown());
  child.stdin.on('error', () => void unexpectedShutdown());

  const respond = (socket, result) => {
    if (socket && !socket.destroyed) socket.end(JSON.stringify(result) + '\n');
  };

  const server = createServer(socket => {
    if (connections.size >= 16 || stopping) return socket.destroy();
    connections.add(socket);
    socket.setTimeout(5000, () => socket.destroy());
    socket.on('error', () => socket.destroy());
    socket.on('close', () => connections.delete(socket));
    void receive(socket);
  });

  async function receive(socket) {
    let command;
    try { command = await readSocketCommand(socket); }
    catch { respond(socket, failed('Invalid command')); return; }
    socket.setTimeout(0);
    if (socket.destroyed) return;
    const id = typeof command.id === 'string' && /^[A-Za-z0-9._-]{1,80}$/.test(command.id) ? command.id : undefined;
    if (command.type === 'stop') {
      await shutdown(socket, id);
      return;
    }
    if (stopping || pending) {
      respond(socket, { id, ...failed('Tether is busy; check status before retrying') });
      return;
    }
    const internalId = randomUUID();
    pending = { socket, id, internalId };
    child.stdin.write(JSON.stringify({ ...command, id: internalId }) + '\n');
  }

  function unexpectedShutdown() {
    if (foreground && !stopping) process.exitCode = 1;
    return shutdown();
  }

  async function shutdown(requester, id) {
    if (stopping) {
      if (requester) respond(requester, { id, ...failed('Tether is stopping') });
      return;
    }
    stopping = true;
    // Closing the MCP console closes its existing peer; keep no invitation or
    // access token in the daemon and never silently pair again.
    if (!childEnded) child.kill('SIGTERM');
    const timer = setTimeout(() => child.kill('SIGKILL'), 10000);
    await ended;
    clearTimeout(timer);
    lines.close();
    if (pending) {
      respond(pending.socket, { id: pending.id, ...failed('Connection ended; action outcome may be unknown') });
      pending = null;
    }
    if (screenPath) await unlink(screenPath).catch(() => {});
    if (requester) respond(requester, { id, ok: true, state: 'stopped' });
    for (const socket of connections) if (socket !== requester && !socket.writableEnded) socket.destroy();
    await new Promise(resolve => server.close(resolve));
    await unlink(socketPath).catch(() => {});
    await unlink(join(directory, 'service.json')).catch(() => {});
    await rmdir(directory).catch(() => {});
  }

  // Keep the existing console as the sole MCP client. It handles schemas,
  // validation, owner approval, WebRTC and all error sanitization.
  lines.on('line', line => {
    if (line.length > maximumResponse) return void shutdown();
    let result;
    try { result = JSON.parse(line); }
    catch { return void shutdown(); }
    if (result.type === 'ready') {
      if (ready || stopping) return;
      ready = true;
      if (autoPairCommand) {
        const internalId = randomUUID();
        pending = { socket: null, internalId };
        child.stdin.write(JSON.stringify({ id: internalId, ...autoPairCommand }) + '\n');
      }
      server.listen(socketPath, async () => {
        try {
          await chmod(socketPath, 0o600);
          if (process.connected) process.send({ ok: true, socketPath }, () => process.disconnect());
        } catch { void shutdown(); }
      });
      return;
    }
    if (!pending || result.id !== pending.internalId) return;
    const current = pending;
    if (typeof result.imagePath === 'string') screenPath = result.imagePath;
    if (result.data?.state === 'closed' && screenPath) {
      void unlink(screenPath).catch(() => {});
      screenPath = undefined;
    }
    respond(current.socket, { ...result, id: current.id });
    pending = null;
  });
  server.on('error', () => void unexpectedShutdown());
  child.once('close', () => void unexpectedShutdown());
  process.once('disconnect', () => {
    if (!ready) void shutdown();
  });
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => void shutdown());
}

async function createPrivateDirectory(path) {
  try { await mkdir(path, { mode: 0o700 }); return true; }
  catch (error) {
    if (error.code !== 'EEXIST') throw error;
    await privateDirectory(path);
    return false;
  }
}

async function reclaimStale(directory) {
  // One starter may inspect a dead process registration at a time. Never
  // remove a socket based only on ECONNREFUSED or on a missing registration.
  const claim = join(serviceRoot, `.recovery-${directory.split('/').at(-1)}`);
  if (!await createPrivateDirectory(claim)) return false;
  try {
    const socketPath = join(directory, 'agent.sock');
    if (await serviceAvailable(socketPath)) return false;
    let pid;
    try { ({ pid } = JSON.parse(await readFile(join(directory, 'service.json'), 'utf8'))); }
    catch { return false; }
    if (!Number.isSafeInteger(pid) || pid < 2) return false;
    try { process.kill(pid, 0); return false; }
    catch (error) { if (error.code !== 'ESRCH') return false; }
    await unlink(socketPath).catch(error => { if (error.code !== 'ENOENT') throw error; });
    await unlink(join(directory, 'service.json'));
    await rmdir(directory);
    return true;
  } finally { await rmdir(claim).catch(() => {}); }
}

async function acquireDirectory(name) {
  await createPrivateDirectory(serviceRoot);
  const directory = serviceDirectory(name);
  const socketPath = join(directory, 'agent.sock');
  // Atomic directory creation provides one service per explicit name.
  let owner = await createPrivateDirectory(directory);
  if (!owner) {
    const deadline = Date.now() + 15000;
    while (Date.now() < deadline) {
      if (await serviceAvailable(socketPath)) return { directory, socketPath, owner: false };
      if (await reclaimStale(directory)) {
        owner = await createPrivateDirectory(directory);
        if (owner) break;
      }
      // A graceful stop can remove the directory between our probes.
      try { await privateDirectory(directory); }
      catch (error) {
        if (error.code !== 'ENOENT') throw error;
        owner = await createPrivateDirectory(directory);
        if (owner) break;
      }
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    if (!owner) throw new Error('Existing service startup or recovery did not complete');
  }
  return { directory, socketPath, owner: true };
}

async function start(name = 'default') {
  const { directory, socketPath, owner } = await acquireDirectory(name);
  if (!owner) return emit({ ok: true, socketPath, service: name });
  const child = spawn(process.execPath, [script, 'serve', directory], {
    detached: true, stdio: ['ignore', 'ignore', 'ignore', 'ipc']
  });
  const readiness = new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('Service startup timed out')), 15000);
    child.once('message', result => { clearTimeout(timeout); resolve(result); });
    child.once('error', error => { clearTimeout(timeout); reject(error); });
    child.once('exit', () => { clearTimeout(timeout); reject(new Error('Service stopped during startup')); });
  });
  try {
    await writeFile(join(directory, 'service.json'), JSON.stringify({ pid: child.pid }), { mode: 0o600, flag: 'wx' });
    const result = await readiness;
    await privateSocket(result.socketPath);
    emit({ ...result, service: name });
    child.unref();
    child.channel?.unref();
  } catch {
    child.kill('SIGTERM');
    await readiness.catch(() => {});
    emit(failed('Unable to start durable Tether agent'));
    process.exitCode = 1;
  }
}

async function launchdService(name, pairFile) {
  await verifyPairDirectory(pairFile);
  let autoPairCommand;
  const state = await pairFileStatus(pairFile);
  if (state === 'present') {
    await readPair(pairFile);
    autoPairCommand = { type: 'resume_persistent', arguments: { pairFile } };
  } else if (state === 'revocation-pending') {
    autoPairCommand = { type: 'revoke_persistent', arguments: { pairFile } };
  }
  const { directory, owner } = await acquireDirectory(name);
  if (!owner) return;
  await writeFile(join(directory, 'service.json'), JSON.stringify({ pid: process.pid }), { mode: 0o600, flag: 'wx' });
  await serve(directory, { autoPairCommand, foreground: true });
}

try {
  const [mode, path, pairFile] = process.argv.slice(2);
  if (mode === 'start') await start(path);
  else if (mode === 'call') emit(await callTether(path || 'default', withCallerSession(await readCommand(process.stdin))));
  else if (mode === 'serve' && path && process.connected) await serve(path);
  else if (mode === 'launchd' && path && pairFile) await launchdService(path, pairFile);
  else throw new Error('Expected start or call');
} catch {
  emit(failed('Durable Tether operation failed; check service status before retrying'));
  process.exitCode = 1;
}
