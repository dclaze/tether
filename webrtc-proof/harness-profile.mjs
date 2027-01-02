import { constants } from 'node:fs';
import { open } from 'node:fs/promises';

const maxAvatarBytes = 6144;
export const harnessDisplayName = value => typeof value === 'string' && /^[\p{L}\p{N} ._'-]{1,40}$/u.test(value.trim()) ? value.trim() : null;
// Only explicit conversation identifiers are accepted; no query, fragment,
// credentials, arbitrary domains or local file paths can be sent to a phone.
export const harnessSessionUrl = value => typeof value === 'string' && /^(?:codex:\/\/threads\/|https:\/\/chatgpt\.com\/c\/)[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/.test(value) ? value : null;

export const harnessSessionId = value => typeof value === 'string' && /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/.test(value) ? value : null;

function pngAvatar(bytes) {
  return bytes.length >= 24 && bytes.length <= maxAvatarBytes &&
    bytes.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])) &&
    bytes.readUInt32BE(16) > 0 && bytes.readUInt32BE(16) <= 128 &&
    bytes.readUInt32BE(20) > 0 && bytes.readUInt32BE(20) <= 128 ? bytes.toString('base64') : null;
}

export function harnessAvatarPng(value) {
  if (typeof value !== 'string' || value.length > 8192 || !/^[A-Za-z0-9+/]+={0,2}$/.test(value)) return null;
  const pixels = Buffer.from(value, 'base64');
  if (pixels.toString('base64') !== value) return null;
  return pngAvatar(pixels);
}

// A caller-provided profile replaces the machine default for this helper only.
export function harnessEnvironment(harness, env = process.env) {
  if (harness === undefined) return env;
  if (!harness || typeof harness !== 'object' || Array.isArray(harness) || Object.keys(harness).some(key => !['name', 'avatarPng', 'sessionUrl', 'sessionId'].includes(key))) throw new Error('Invalid harness profile');
  const name = harnessDisplayName(harness.name), avatar = harnessAvatarPng(harness.avatarPng), sessionUrl = harnessSessionUrl(harness.sessionUrl), sessionId = harnessSessionId(harness.sessionId);
  if ((harness.name !== undefined && !name) || (harness.avatarPng !== undefined && !avatar) || (harness.sessionUrl !== undefined && !sessionUrl) || (harness.sessionId !== undefined && !sessionId) || (sessionId && sessionUrl && !sessionUrl.toLowerCase().endsWith(sessionId.toLowerCase())) || (!name && !avatar && !sessionUrl && !sessionId)) throw new Error('Invalid harness profile');
  const result = { ...env };
  // Session metadata alone does not replace the configured assistant identity.
  // Explicit name or avatar still replaces all machine identity defaults.
  if (harness.name !== undefined || harness.avatarPng !== undefined) {
    delete result.TETHER_HARNESS_NAME;
    delete result.TETHER_HARNESS_AVATAR_FILE;
    delete result.TETHER_HARNESS_AVATAR_PNG;
  }
  delete result.TETHER_HARNESS_SESSION_URL;
  delete result.TETHER_HARNESS_SESSION_ID;
  if (name) result.TETHER_HARNESS_NAME = name;
  if (avatar) result.TETHER_HARNESS_AVATAR_PNG = avatar;
  if (sessionUrl) result.TETHER_HARNESS_SESSION_URL = sessionUrl;
  if (sessionId) result.TETHER_HARNESS_SESSION_ID = sessionId;
  return result;
}

export async function readHarnessProfile(env = process.env) {
  // Only explicitly configured presentation metadata is sent. Never read host names,
  // account identity, environment dumps, or arbitrary image references.
  const name = harnessDisplayName(env.TETHER_HARNESS_NAME);
  const sessionUrl = harnessSessionUrl(env.TETHER_HARNESS_SESSION_URL);
  const suppliedId = harnessSessionId(env.TETHER_HARNESS_SESSION_ID);
  const sessionId = suppliedId && (!sessionUrl || sessionUrl.toLowerCase().endsWith(suppliedId.toLowerCase())) ? suppliedId : null;
  let avatar = harnessAvatarPng(env.TETHER_HARNESS_AVATAR_PNG);
  if (!avatar && env.TETHER_HARNESS_AVATAR_FILE) {
    try {
      const file = await open(env.TETHER_HARNESS_AVATAR_FILE, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      try {
        const stat = await file.stat();
        if (stat.isFile() && stat.size > 0 && stat.size <= maxAvatarBytes) {
          const buffer = Buffer.alloc(maxAvatarBytes + 1);
          const { bytesRead } = await file.read(buffer, 0, buffer.length, 0);
          avatar = pngAvatar(buffer.subarray(0, bytesRead));
        }
      } finally { await file.close(); }
    } catch { /* An unavailable or invalid image uses the receiver's fallback. */ }
  }
  return name || avatar || sessionUrl || sessionId ? { name: name || 'Agent', ...(avatar ? { avatar } : {}), ...(sessionUrl ? { sessionUrl } : {}), ...(sessionId ? { sessionId } : {}) } : null;
}

export async function sealHarnessProfile(secret, session, expires, profile) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const key = await crypto.subtle.importKey('raw', Buffer.from(secret, 'base64url'), 'AES-GCM', false, ['encrypt']);
  const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv,
    additionalData: new TextEncoder().encode(JSON.stringify(['tether-rendezvous-v1', session, expires, 'harness'])) },
    key, new TextEncoder().encode(JSON.stringify(profile)));
  return { iv: Buffer.from(iv).toString('base64url'), ciphertext: Buffer.from(ciphertext).toString('base64url') };
}
