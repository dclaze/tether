import { constants } from 'node:fs';
import { lstat, open, rename, unlink } from 'node:fs/promises';
import { basename, dirname, isAbsolute } from 'node:path';

import { randomUUID } from 'node:crypto';

const token = /^[A-Za-z0-9_-]{43}$/;
const pairId = /^[A-Za-z0-9_-]{22}$/;

function validRecord(record, revocation = false) {
  const keys = record ? Object.keys(record).sort().join(',') : '';
  const full = keys === 'machineToken,origin,pairId,pairKey';
  const reduced = keys === 'machineToken,origin,pairId';
  if ((!full && !(revocation && reduced)) ||
      !pairId.test(record.pairId) || !token.test(record.machineToken) || (full && !token.test(record.pairKey))) {
    throw new Error('Invalid persistent pairing credential');
  }
  const origin = new URL(record.origin);
  if (origin.protocol !== 'https:' || origin.username || origin.password || origin.search || origin.hash ||
      !/^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(origin.pathname)) throw new Error('Invalid pairing origin');
  return { ...record, origin: origin.toString().replace(/\/$/, '') };
}

async function verifyPairPath(path) {
  await verifyPairDirectory(path);
  if (/\.revoking$/i.test(basename(path))) throw new Error('Reserved persistent revocation path');
}

export async function verifyPairDirectory(path) {
  if (typeof path !== 'string' || !isAbsolute(path)) throw new Error('Private pairing path required');
  const parent = await lstat(dirname(path));
  if (!parent.isDirectory() || parent.uid !== process.getuid() || (parent.mode & 0o077) !== 0) {
    throw new Error('Private pairing directory required');
  }
}

async function readRecord(path, revocation = false) {
  await verifyPairDirectory(path);
  const handle = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const metadata = await handle.stat();
    if (!metadata.isFile() || metadata.uid !== process.getuid() || (metadata.mode & 0o077) !== 0 || metadata.size > 4096) {
      throw new Error('Private pairing credential required');
    }
    return validRecord(JSON.parse(await handle.readFile('utf8')), revocation);
  } finally { await handle.close(); }
}

function revokingPath(path) { return `${path}.revoking`; }

async function exists(path) {
  try { await lstat(path); return true; }
  catch (error) { if (error.code === 'ENOENT') return false; throw error; }
}

async function syncDirectory(path) {
  const directory = await open(dirname(path), constants.O_RDONLY);
  try {
    await directory.sync();
  } catch (error) {
    // Some filesystems don't implement fsync on a directory. The rename still
    // gives an atomic process-crash boundary on those filesystems.
    if (!['EINVAL', 'ENOTSUP'].includes(error.code)) throw error;
  } finally { await directory.close(); }
}

export async function pairFileStatus(path) {
  await verifyPairPath(path);
  if (await exists(revokingPath(path))) {
    await readRecord(revokingPath(path), true);
    return 'revocation-pending';
  }
  return await exists(path) ? 'present' : 'missing';
}

export async function readPair(path) {
  if (await pairFileStatus(path) === 'revocation-pending') throw new Error('Persistent revocation pending');
  const record = await readRecord(path);
  if (await exists(revokingPath(path))) throw new Error('Persistent revocation pending');
  return record;
}

export async function markRevocationPending(path) {
  await verifyPairPath(path);
  const tombstone = revokingPath(path);
  if (await exists(tombstone)) return reduceTombstone(tombstone);
  // Validate the existing private file before moving its credential into the
  // revocation-only location. Never send a DELETE before this atomic rename.
  await readRecord(path);
  try { await rename(path, tombstone); }
  catch (error) {
    if (error.code !== 'ENOENT' || !await exists(tombstone)) throw error;
  }
  await syncDirectory(path);
  return reduceTombstone(tombstone);
}

async function reduceTombstone(path) {
  const stored = await readRecord(path, true);
  if (!Object.hasOwn(stored, 'pairKey')) return stored;
  // First move the original atomically out of the normal credential path,
  // then replace the revocation-only file without its encryption key. A
  // crash between those operations still leaves a reserved, non-resumable file.
  const { pairKey, ...record } = stored;
  const temporary = `${path}.${randomUUID()}.tmp`;
  let handle;
  try {
    handle = await open(temporary, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
    await handle.writeFile(JSON.stringify(record));
    await handle.sync();
    await handle.close();
    handle = undefined;
    await rename(temporary, path);
    await syncDirectory(path);
  } catch {
    // The original path was already atomically tombstoned and directory-synced.
    // Even if storage cannot strip its key now, send the revoke with the reduced
    // in-memory record instead of postponing confirmation solely for that rewrite.
  } finally {
    await handle?.close().catch(() => {});
    await unlink(temporary).catch(() => {});
  }
  return record;
}

export async function storePair(path, record) {
  await verifyPairPath(path);
  if (await exists(revokingPath(path))) throw new Error('Persistent revocation pending');
  const handle = await open(path, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
  try {
    await handle.writeFile(JSON.stringify(validRecord(record)));
    await handle.sync();
  } catch (error) {
    await unlink(path).catch(() => {});
    throw error;
  } finally { await handle.close(); }
}

export async function removePair(path) {
  await verifyPairPath(path);
  await unlink(path);
}

export function validatePairCreation(created, expiresAt) {
  if (!created || !pairId.test(created.pairId) || !token.test(created.machineToken) ||
      !token.test(created.phoneToken) || created.expiresAt !== expiresAt) {
    throw new Error('Invalid persistent pairing response');
  }
  return created;
}

export async function pairRequest(record, suffix = '', method = 'GET', body, signal) {
  const response = await fetch(`${record.origin}/v1/pairs/${record.pairId}${suffix}`, {
    method, redirect: 'error', signal: AbortSignal.any([AbortSignal.timeout(10000), ...(signal ? [signal] : [])]),
    headers: { Authorization: `Bearer ${record.machineToken}`, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {})
  });
  if (response.status === 404 || (response.status === 403 && method === 'GET')) return null;
  if (!response.ok || (method === 'DELETE' && response.status !== 200)) throw new Error('Pairing request failed');
  const raw = await response.text();
  if (raw.length > 20000) throw new Error('Pairing response too large');
  return JSON.parse(raw);
}

export async function revokeStoredPair(path) {
  const record = await markRevocationPending(path);
  const result = await pairRequest(record, '', 'DELETE');
  if (result !== null && result.ended !== true) throw new Error('Pairing revocation could not be confirmed');
  await unlink(revokingPath(path)).catch(error => { if (error.code !== 'ENOENT') throw error; });
  await syncDirectory(path);
}
