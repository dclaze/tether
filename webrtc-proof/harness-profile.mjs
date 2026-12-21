import { constants } from 'node:fs';
import { open } from 'node:fs/promises';

const maxAvatarBytes = 6144;
export async function readHarnessProfile(env = process.env) {
  // Only explicitly configured presentation metadata is sent. Never read host names,
  // account identity, environment dumps, URLs, or arbitrary image references.
  const name = typeof env.TETHER_HARNESS_NAME === 'string' && /^[\p{L}\p{N} ._'-]{1,40}$/u.test(env.TETHER_HARNESS_NAME.trim())
    ? env.TETHER_HARNESS_NAME.trim() : null;
  let avatar;
  if (env.TETHER_HARNESS_AVATAR_FILE) {
    try {
      const file = await open(env.TETHER_HARNESS_AVATAR_FILE, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      try {
        const stat = await file.stat();
        if (stat.isFile() && stat.size > 0 && stat.size <= maxAvatarBytes) {
          const buffer = Buffer.alloc(maxAvatarBytes + 1);
          const { bytesRead } = await file.read(buffer, 0, buffer.length, 0);
          const bytes = buffer.subarray(0, bytesRead);
          if (bytesRead <= maxAvatarBytes && bytes.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])) &&
              bytes.length >= 24 && bytes.readUInt32BE(16) > 0 && bytes.readUInt32BE(16) <= 128 &&
              bytes.readUInt32BE(20) > 0 && bytes.readUInt32BE(20) <= 128) avatar = bytes.toString('base64');
        }
      } finally { await file.close(); }
    } catch { /* An unavailable or invalid image uses the receiver's fallback. */ }
  }
  return name || avatar ? { name: name || 'Agent', ...(avatar ? { avatar } : {}) } : null;
}

export async function sealHarnessProfile(secret, session, expires, profile) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const key = await crypto.subtle.importKey('raw', Buffer.from(secret, 'base64url'), 'AES-GCM', false, ['encrypt']);
  const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv,
    additionalData: new TextEncoder().encode(JSON.stringify(['tether-rendezvous-v1', session, expires, 'harness'])) },
    key, new TextEncoder().encode(JSON.stringify(profile)));
  return { iv: Buffer.from(iv).toString('base64url'), ciphertext: Buffer.from(ciphertext).toString('base64url') };
}
