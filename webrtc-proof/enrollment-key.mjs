import { constants } from 'node:fs';
import { open, unlink } from 'node:fs/promises';
import { randomBytes } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { derivePairEnrollmentPublicKey } from './pair-crypto.mjs';
import { verifyPairDirectory } from './pair-store.mjs';

export async function readEnrollmentSeed(path) {
  await verifyPairDirectory(path);
  const handle = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const info = await handle.stat();
    if (!info.isFile() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0 || info.size > 44) {
      throw new Error('Owner-private enrollment key file required');
    }
    const seed = (await handle.readFile('utf8')).trim();
    if (!/^[A-Za-z0-9_-]{43}$/.test(seed)) throw new Error('Invalid enrollment key format');
    return seed;
  } finally { await handle.close(); }
}

export async function generateEnrollmentKey(enrollmentId, path) {
  if (!/^(0|[1-9]|1[0-5])-[A-Za-z0-9_-]{1,48}$/.test(enrollmentId)) throw new Error('Invalid enrollment ID');
  await verifyPairDirectory(path);
  const seed = randomBytes(32).toString('base64url');
  const handle = await open(path, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
  try {
    await handle.writeFile(seed);
    await handle.sync();
  } catch (error) {
    await unlink(path).catch(() => {});
    throw error;
  } finally { await handle.close(); }
  return { enrollmentId, publicKey: derivePairEnrollmentPublicKey(seed) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [command, enrollmentId, path] = process.argv.slice(2);
    if (command !== 'generate') throw new Error('Expected generate');
    process.stdout.write(JSON.stringify(await generateEnrollmentKey(enrollmentId, path)) + '\n');
  } catch {
    process.stderr.write('Unable to generate owner-private enrollment key\n');
    process.exitCode = 1;
  }
}
