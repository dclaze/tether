import { spawn } from 'node:child_process';
import { chmod, lstat, mkdtemp, rmdir, unlink } from 'node:fs/promises';
import { createServer, createConnection } from 'node:net';
import { basename, dirname, join } from 'node:path';
import { createInterface } from 'node:readline';
import { randomUUID } from 'node:crypto';
import { fileURLToPath } from 'node:url';

const script = fileURLToPath(import.meta.url);
const consoleScript = fileURLToPath(new URL('./mcp-console.mjs', import.meta.url));
const maximumCommand = 128 * 1024;
const maximumResponse = 256 * 1024;
const failed = error => ({ ok: false, error });
const emit = result => process.stdout.write(JSON.stringify(result) + '\n');

async function privateDirectory(directory) {
  const info = await lstat(directory);
  if (!info.isDirectory() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0) {
    throw new Error('Private socket directory required');
  }
}

async function privateSocket(path) {
  await privateDirectory(dirname(path));
  const info = await lstat(path);
  if (!info.isSocket() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0) {
    throw new Error('Private local socket required');
  }
}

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
    let raw = '';
    function finish(error, command) {
      socket.off('data', receive);
      socket.off('close', closed);
      if (error) reject(error);
      else resolve(command);
    }
    function closed() { finish(new Error('Client disconnected')); }
    function receive(chunk) {
      raw += chunk;
      if (Buffer.byteLength(raw) > maximumCommand) return finish(new Error('Command too large'));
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

async function serve(directory) {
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
  child.on('error', () => void shutdown());
  child.stdin.on('error', () => void shutdown());

  const respond = (socket, result) => {
    if (!socket.destroyed) socket.end(JSON.stringify(result) + '\n');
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
  server.on('error', () => void shutdown());
  child.once('close', () => void shutdown());
  process.once('disconnect', () => {
    if (!ready) void shutdown();
  });
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => void shutdown());
}

async function start() {
  // Use a short path: macOS Unix socket paths have a small fixed limit.
  const directory = await mkdtemp('/tmp/tether-agent-');
  await chmod(directory, 0o700);
  const child = spawn(process.execPath, [script, 'serve', directory], {
    detached: true, stdio: ['ignore', 'ignore', 'ignore', 'ipc']
  });
  try {
    const result = await new Promise((resolve, reject) => {
      const timeout = setTimeout(() => reject(new Error('Service startup timed out')), 15000);
      child.once('message', result => { clearTimeout(timeout); resolve(result); });
      child.once('error', error => { clearTimeout(timeout); reject(error); });
      child.once('exit', () => { clearTimeout(timeout); reject(new Error('Service stopped during startup')); });
    });
    await privateSocket(result.socketPath);
    emit(result);
    child.unref();
    child.channel?.unref();
  } catch {
    child.kill('SIGTERM');
    emit(failed('Unable to start durable Tether agent'));
    process.exitCode = 1;
  }
}

async function call(socketPath) {
  if (!socketPath || basename(socketPath) !== 'agent.sock') throw new Error('Private socket required');
  await privateSocket(socketPath);
  const command = await readCommand(process.stdin);
  const socket = createConnection({ path: socketPath });
  socket.on('error', () => {});
  socket.write(JSON.stringify(command) + '\n');
  const chunks = [];
  let size = 0;
  for await (const chunk of socket) {
    size += chunk.length;
    if (size > maximumResponse) throw new Error('Response too large');
    chunks.push(chunk);
  }
  emit(JSON.parse(Buffer.concat(chunks).toString('utf8')));
}

try {
  const [mode, path] = process.argv.slice(2);
  if (mode === 'start' && !path) await start();
  else if (mode === 'call' && path) await call(path);
  else if (mode === 'serve' && path && process.connected) await serve(path);
  else throw new Error('Expected start or call');
} catch {
  emit(failed('Durable Tether operation failed; check service status before retrying'));
  process.exitCode = 1;
}
