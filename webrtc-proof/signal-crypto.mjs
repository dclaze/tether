const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: true });
const encode = bytes => Buffer.from(bytes).toString('base64url');
const decode = value => {
  if (typeof value !== 'string' || !/^[A-Za-z0-9_-]+$/.test(value)) throw new Error('Invalid signal encoding');
  return new Uint8Array(Buffer.from(value, 'base64url'));
};
const context = (session, expires, type) => encoder.encode(JSON.stringify(['tether-rendezvous-v1', session, expires, type]));
const validate = value => {
  if (!value || value.version !== 1 || !/^[A-Za-z0-9_-]{22}$/.test(value.session) || !Number.isSafeInteger(value.expires) || value.expires <= Date.now() || !['offer', 'answer'].includes(value.type) || typeof value.sdp !== 'string' || !value.sdp.startsWith('v=0') || encoder.encode(value.sdp).length > 12000 || Object.keys(value).sort().join(',') !== 'expires,sdp,session,type,version') throw new Error('Invalid signal');
};
const keyFrom = async secret => {
  const raw = decode(secret);
  if (raw.length !== 32) throw new Error('Invalid key');
  return crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt', 'decrypt']);
};
export async function sealSignal(secret, value) {
  validate(value);
  const plaintext = encoder.encode(JSON.stringify(value));
  if (plaintext.length > 12384) throw new Error('Signal too large');
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: context(value.session, value.expires, value.type) }, await keyFrom(secret), plaintext);
  return { type: value.type, iv: encode(iv), ciphertext: encode(ciphertext) };
}
export async function openSignal(secret, { session, expires, type, iv, ciphertext }) {
  const nonce = decode(iv), encrypted = decode(ciphertext);
  if (nonce.length !== 12 || encrypted.length < 16 || encrypted.length > 12400) throw new Error('Invalid signal');
  const result = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce, additionalData: context(session, expires, type) }, await keyFrom(secret), encrypted);
  const value = JSON.parse(decoder.decode(result));
  validate(value);
  if (value.session !== session || value.expires !== expires || value.type !== type) throw new Error('Mismatched signal');
  return value;
}
