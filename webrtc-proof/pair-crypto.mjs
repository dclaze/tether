import { createPrivateKey, createPublicKey, sign } from 'node:crypto';
const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: true });
const encode = value => Buffer.from(value).toString('base64url');
const keyPattern = /^[A-Za-z0-9_-]{43}$/;
const idPattern = /^[A-Za-z0-9_-]{22}$/;
const data = (pairId, id, expiresAt) => encoder.encode(JSON.stringify(['tether-pair-v1', pairId, id, expiresAt]));

async function keyFrom(secret) {
  if (typeof secret !== 'string' || !keyPattern.test(secret)) throw new Error('Invalid pair key');
  return crypto.subtle.importKey('raw', Buffer.from(secret, 'base64url'), 'AES-GCM', false, ['encrypt', 'decrypt']);
}

function validate(pairId, payload) {
  if (!idPattern.test(pairId) || !payload || Object.keys(payload).sort().join(',') !== 'expiresAt,hostToken,id,key,origin,role' ||
      payload.role !== 'agent-host' || !idPattern.test(payload.id) || !keyPattern.test(payload.hostToken) || !keyPattern.test(payload.key) ||
      !Number.isSafeInteger(payload.expiresAt) || payload.expiresAt <= Date.now() || payload.expiresAt > Date.now() + 125_000) throw new Error('Invalid pair invitation');
  const url = new URL(payload.origin);
  if (url.protocol !== 'https:' || url.username || url.password || url.search || url.hash ||
      !/^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(url.pathname)) throw new Error('Invalid endpoint');
}

export async function sealPairOffer(secret, pairId, payload) {
  validate(pairId, payload);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: data(pairId, payload.id, payload.expiresAt) },
    await keyFrom(secret), encoder.encode(JSON.stringify(payload)));
  return { id: payload.id, expiresAt: payload.expiresAt, iv: encode(iv), ciphertext: encode(ciphertext) };
}

export async function openPairOffer(secret, pairId, offer) {
  if (!offer || !idPattern.test(offer.id) || !/^[A-Za-z0-9_-]{16}$/.test(offer.iv) ||
      !/^[A-Za-z0-9_-]{22,2048}$/.test(offer.ciphertext) || !Number.isSafeInteger(offer.expiresAt)) throw new Error('Invalid pair offer');
  const plaintext = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: Buffer.from(offer.iv, 'base64url'),
    additionalData: data(pairId, offer.id, offer.expiresAt) }, await keyFrom(secret), Buffer.from(offer.ciphertext, 'base64url'));
  const payload = JSON.parse(decoder.decode(plaintext));
  validate(pairId, payload);
  if (payload.id !== offer.id || payload.expiresAt !== offer.expiresAt) throw new Error('Mismatched pair offer');
  return payload;
}

function enrollmentPrivateKey(seed) {
  if (typeof seed !== 'string' || !keyPattern.test(seed)) throw new Error('Invalid enrollment key');
  // PKCS#8 encoding for an Ed25519 32-byte private seed.
  const der = Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), Buffer.from(seed, 'base64url')]);
  return createPrivateKey({ key: der, format: 'der', type: 'pkcs8' });
}

export function derivePairEnrollmentPublicKey(seed) {
  return createPublicKey(enrollmentPrivateKey(seed)).export({ format: 'jwk' }).x;
}

export async function makePairEnrollmentProof(seed, enrollmentId, roomId, peerToken) {
  if (!/^(0|[1-9]|1[0-5])-[A-Za-z0-9_-]{1,48}$/.test(enrollmentId) ||
      !idPattern.test(roomId) || !keyPattern.test(peerToken)) throw new Error('Invalid enrollment credential');
  const message = encoder.encode(JSON.stringify(['tether-pair-enrollment-v1', enrollmentId, roomId, peerToken]));
  return encode(sign(null, message, enrollmentPrivateKey(seed)));
}
