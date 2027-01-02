import { spawn } from 'node:child_process';
import { lstat } from 'node:fs/promises';
import { createConnection } from 'node:net';
import { basename, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

export const maximumCommand = 4 * 1024 * 1024 + 4096;
export const maximumResponse = 256 * 1024;
export const serviceRoot = `/tmp/tether-agent-${process.getuid()}`;
const serviceScript = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));

export function serviceDirectory(name = 'default') {
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,23}$/.test(name)) throw new Error('Invalid Tether service name');
  return join(serviceRoot, name);
}

export async function privateDirectory(directory) {
  const info = await lstat(directory);
  if (!info.isDirectory() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0) {
    throw new Error('Private socket directory required');
  }
}

export async function privateSocket(path) {
  await privateDirectory(dirname(path));
  const info = await lstat(path);
  if (!info.isSocket() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0) {
    throw new Error('Private local socket required');
  }
}

export async function serviceAvailable(path) {
  try { await privateSocket(path); }
  catch { return false; }
  return new Promise(resolve => {
    const socket = createConnection({ path });
    socket.setTimeout(1000, () => socket.destroy());
    socket.once('connect', () => { resolve(true); socket.destroy(); });
    socket.once('error', () => resolve(false));
    socket.once('close', () => resolve(false));
  });
}

export async function callTether(nameOrSocket = 'default', command) {
  const socketPath = nameOrSocket.startsWith('/') ? nameOrSocket : join(serviceDirectory(nameOrSocket), 'agent.sock');
  if (basename(socketPath) !== 'agent.sock') throw new Error('Private socket required');
  await privateSocket(socketPath);
  const raw = JSON.stringify(command) + '\n';
  if (Buffer.byteLength(raw) > maximumCommand) throw new Error('Command too large');
  const socket = createConnection({ path: socketPath });
  socket.setTimeout(90000, () => socket.destroy(new Error('Tether request timed out; verify state before retrying')));
  socket.on('error', () => {});
  socket.write(raw);
  const chunks = [];
  let size = 0;
  try {
    for await (const chunk of socket) {
      size += chunk.length;
      if (size > maximumResponse) throw new Error('Response too large');
      chunks.push(chunk);
    }
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } finally { socket.destroy(); }
}

export async function startTether(name = 'default', { env = process.env } = {}) {
  serviceDirectory(name);
  const child = spawn(process.execPath, [serviceScript, 'start', name], { env, stdio: ['ignore', 'pipe', 'ignore'] });
  let raw = '';
  child.stdout.on('data', chunk => { raw += chunk; });
  return new Promise((resolve, reject) => {
    child.once('error', () => reject(new Error('Unable to start Tether')));
    child.once('close', () => {
      try { resolve(JSON.parse(raw)); }
      catch { reject(new Error('Unable to start Tether')); }
    });
  });
}
