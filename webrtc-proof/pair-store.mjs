import { constants } from 'node:fs';
import { lstat, open, rename, unlink } from 'node:fs/promises';
import { dirname, isAbsolute } from 'node:path';

const token = /^[A-Za-z0-9_-]{43}$/;
const pairId = /^[A-Za-z0-9_-]{22}$/;

function validRecord(record) {
  if (!record || Object.keys(record).sort().join(',') !== 'machineToken,origin,pairId,pairKey'
      || !pairId.test(record.pairId) || !token.test(record.machineToken) || !token.test(record.pairKey)) {
    throw new Error('Invalid persistent pairing credential');
  }
  const origin = new URL(record.origin);
  if (origin.protocol !== 'https:' || origin.username || origin.password || origin.search || origin.hash ||
      !/^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(origin.pathname)) throw new Error('Invalid pairing origin');
  return { ...record, origin: origin.toString().replace(/\/$/, '') };
}

export async function verifyPairDirectory(path) {
  if (typeof path !== 'string' || !isAbsolute(path)) throw new Error('Private pairing path required');
  const parent = await lstat(dirname(path));
  if (!parent.isDirectory() || parent.uid !== process.getuid() || (parent.mode & 0o077) !== 0) {
    throw new Error('Private pairing directory required');
  }
}

async function readRecord(path) {
  await verifyPairDirectory(path);
  const handle = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const metadata = await handle.stat();
    if (!metadata.isFile() || metadata.uid !== process.getuid() || (metadata.mode & 0o077) !== 0 || metadata.size > 4096) {
      throw new Error('Private pairing credential required');
    }
    return validRecord(JSON.parse(await handle.readFile('utf8')));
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
  await verifyPairDirectory(path);
  if (await exists(revokingPath(path))) {
    await readRecord(revokingPath(path));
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
  await verifyPairDirectory(path);
  const tombstone = revokingPath(path);
  if (await exists(tombstone)) return readRecord(tombstone);
  // Validate the existing private file before moving its credential into the
  // revocation-only location. Never send a DELETE before this atomic rename.
  await readRecord(path);
  try { await rename(path, tombstone); }
  catch (error) {
    if (error.code !== 'ENOENT' || !await exists(tombstone)) throw error;
  }
  await syncDirectory(path);
  return readRecord(tombstone);
}

export async function storePair(path, record) {
  await verifyPairDirectory(path);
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
  await verifyPairDirectory(path);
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
  if (!response.ok) throw new Error('Pairing request failed');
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
