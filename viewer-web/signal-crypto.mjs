const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: true });
const encode = bytes => btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
const decode = value => {
  if (typeof value !== 'string' || !/^[A-Za-z0-9_-]+$/.test(value)) throw new Error('Invalid base64url');
  const raw = atob(value.replaceAll('-', '+').replaceAll('_', '/') + '='.repeat((4 - value.length % 4) % 4));
  return Uint8Array.from(raw, character => character.charCodeAt(0));
};
const context = (session, expires, type) => encoder.encode(JSON.stringify(['tether-rendezvous-v1', session, expires, type]));
function validContext(session, expires, type) {
  return /^[A-Za-z0-9_-]{22}$/.test(session) && Number.isSafeInteger(expires) && expires > Date.now() && ['offer', 'answer'].includes(type);
}
async function keyFrom(secret) {
  const raw = decode(secret);
  if (raw.length !== 32) throw new Error('Invalid signaling key');
  return crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt', 'decrypt']);
}

export function createSignalKey() {
  return encode(crypto.getRandomValues(new Uint8Array(32)));
}

export async function sealSignal(secret, envelope) {
  if (!envelope || envelope.version !== 1 || !validContext(envelope.session, envelope.expires, envelope.type) ||
      typeof envelope.sdp !== 'string' || !envelope.sdp.length || encoder.encode(envelope.sdp).length > 12_000 ||
      Object.keys(envelope).sort().join(',') !== 'expires,sdp,session,type,version') throw new Error('Invalid signaling envelope');
  const plaintext = encoder.encode(JSON.stringify(envelope));
  if (plaintext.length > 12_384) throw new Error('Signaling envelope too large');
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const encrypted = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: context(envelope.session, envelope.expires, envelope.type) },
    await keyFrom(secret), plaintext);
  return { type: envelope.type, iv: encode(iv), ciphertext: encode(new Uint8Array(encrypted)) };
}

export async function openSignal(secret, { session, expires, type, iv, ciphertext }) {
  if (!validContext(session, expires, type)) throw new Error('Invalid signaling context');
  const nonce = decode(iv);
  const encrypted = decode(ciphertext);
  if (nonce.length !== 12 || encrypted.length < 16 || encrypted.length > 12_400) throw new Error('Invalid encrypted signal');
  const plaintext = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce, additionalData: context(session, expires, type) }, await keyFrom(secret), encrypted);
  const envelope = JSON.parse(decoder.decode(plaintext));
  if (!envelope || envelope.version !== 1 || envelope.session !== session || envelope.expires !== expires || envelope.type !== type ||
      typeof envelope.sdp !== 'string' || !envelope.sdp.length || encoder.encode(envelope.sdp).length > 12_000 ||
      Object.keys(envelope).sort().join(',') !== 'expires,sdp,session,type,version') throw new Error('Invalid signaling envelope');
  return envelope;
}
