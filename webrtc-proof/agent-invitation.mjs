// Match the prompt copied by Android's AgentRendezvous. Only the
// invitation data is parsed. The explanatory prompt grants no permissions.
export const invitationPrompt = 'Please connect to my Tether using the private invitation below. Use tether_connect with the JSON alone in a private file (mode 0600). MCP setup if needed: https://github.com/dclaze/tether/blob/main/webrtc-proof/ANDROID-INTEGRATION.md . Wait for my approval in Tether before taking actions. Keep this invitation private.';
const legacyPrompt = 'Please connect to my Tether using the private invitation below. Use tether_connect with a private file (mode 0600) containing this text, or the local clipboard if available. Wait for my approval in Tether before taking actions. Keep this invitation private.';

export function parseInvite(raw) {
  if (typeof raw !== 'string' || Buffer.byteLength(raw, 'utf8') > 4096) throw new Error('Invalid invitation');
  let payload = raw.replace(/\r\n/g, '\n').trim();
  for (const prompt of [invitationPrompt, legacyPrompt]) {
    const prefix = prompt + '\n\n';
    if (payload.startsWith(prefix)) { payload = payload.slice(prefix.length); break; }
  }
  let value;
  try { value = JSON.parse(payload); }
  catch { throw new Error('Invalid invitation'); }
  const now = Date.now();
  if (!value || typeof value !== 'object' || Array.isArray(value)
    || Object.keys(value).sort().join(',') !== 'expiresAt,id,inviteToken,key,origin'
    || typeof value.id !== 'string' || !/^[A-Za-z0-9_-]{22}$/.test(value.id)
    || typeof value.inviteToken !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(value.inviteToken)
    || typeof value.key !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(value.key)
    || typeof value.origin !== 'string'
    || !Number.isSafeInteger(value.expiresAt) || value.expiresAt <= now || value.expiresAt > now + 605000) {
    throw new Error('Invalid invitation');
  }
  let origin;
  try { origin = new URL(value.origin); }
  catch { throw new Error('Invalid endpoint'); }
  if (origin.protocol !== 'https:' || origin.username || origin.password || origin.search || origin.hash || !/^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(origin.pathname)) throw new Error('Invalid endpoint');
  value.origin = origin.toString().replace(/\/$/, '');
  return value;
}
