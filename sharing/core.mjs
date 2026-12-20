const colors = ['#a78bfa', '#38bdf8', '#fb7185', '#4ade80', '#fbbf24', '#f472b6', '#22d3ee', '#a3e635'];
const random = length => {
  const bytes = crypto.getRandomValues(new Uint8Array(length));
  return btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
};
const digest = async value => Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(value))),
  byte => byte.toString(16).padStart(2, '0')).join('');
const reject = (status, message) => { throw Object.assign(new Error(message), { status }); };
const check = (condition, status = 400, message = 'Invalid request') => {
  if (!condition) reject(status, message);
};
const validName = value => typeof value === 'string' && value.trim().length > 0 && value.trim().length <= 48;
const privateActions = new Set(['scroll', 'type', 'key']);
const validDelta = value => typeof value === 'number' && Math.abs(value) <= 1000;
const validCoordinate = value => typeof value === 'number' && value >= 0 && value <= 1;
export const HOST_INACTIVITY_MS = 20_000;
const expired = (session, now) => session.expiresAt <= now || now - session.frameAt >= HOST_INACTIVITY_MS;
const validDimension = value => Number.isInteger(value) && value > 0 && value <= 4096;

export const headers = {
  'Cache-Control': 'no-store',
  'Referrer-Policy': 'no-referrer',
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Cross-Origin-Resource-Policy': 'same-origin',
  'Content-Security-Policy': "default-src 'none'; script-src 'self'; style-src 'self'; img-src data:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'"
};

async function jsonBody(request, limit = 4096) {
  check(request.headers.get('content-type')?.split(';')[0].trim() === 'application/json', 415, 'JSON required');
  check(Number(request.headers.get('content-length') || 0) <= limit, 413, 'Request too large');
  const reader = request.body?.getReader();
  let size = 0;
  const decoder = new TextDecoder();
  let raw = '';
  if (reader) {
    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        size += value.length;
        check(size <= limit, 413, 'Request too large');
        raw += decoder.decode(value, { stream: true });
      }
      raw += decoder.decode();
    } finally { await reader.cancel().catch(() => {}); }
  }
  let value;
  try { value = JSON.parse(raw); }
  catch { reject(400, 'Invalid JSON'); }
  check(value && typeof value === 'object' && !Array.isArray(value));
  return value;
}

function validateFrame({ image, width, height }) {
  check(validDimension(width) && validDimension(height) && width * height <= 8_000_000);
  check(typeof image === 'string' && image.length <= 1_500_000, 413, 'Frame too large');
  const match = /^data:image\/(jpeg|png);base64,([A-Za-z0-9+/]+={0,2})$/.exec(image);
  check(match && match[2].length % 4 === 0, 400, 'Expected JPEG or PNG data URI');
  let bytes;
  try { bytes = atob(match[2]); }
  catch { reject(400, 'Invalid image data'); }
  const png = bytes.startsWith('\x89PNG\r\n\x1a\n');
  const jpeg = bytes.startsWith('\xff\xd8') && bytes.endsWith('\xff\xd9');
  check(match[1] === 'png' ? png : jpeg, 400, 'Invalid image type');
}

// Storage adapter provides bounded session existence and atomic compare-and-swap.
// Separate frame column avoids writing the full image for presence-only updates.
export function createMemoryStore() {
  const sessions = new Map();
  return {
    async create(session, maxSessions, now) {
      for (const [id, row] of sessions) if (expired(row.session, now)) sessions.delete(id);
      if (sessions.size >= maxSessions) return false;
      sessions.set(session.id, { version: 0, session: structuredClone(session) });
      return true;
    },
    async get(id) {
      const row = sessions.get(id);
      return row && structuredClone(row);
    },
    async replace(id, version, session) {
      if (sessions.get(id)?.version !== version) return false;
      if (session === null) sessions.delete(id);
      else sessions.set(id, { version: version + 1, session: structuredClone(session) });
      return true;
    },
    async cleanup(now) {
      for (const [id, row] of sessions) if (expired(row.session, now)) sessions.delete(id);
    },
    clear() { sessions.clear(); }
  };
}

async function auth(request) {
  const match = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(request.headers.get('authorization') || '');
  check(match, 401, 'Session token required');
  return digest(match[1]);
}

export function createSharingHandler({ store, publicOrigin, ttlMs = 30 * 60 * 1000, clock = Date.now, maxSessions = 12 }) {
  const origin = publicOrigin ? new URL(publicOrigin).origin : null;
  const reply = (data, status = 200) => Response.json(data, { status, headers });
  const host = (key, session) => check(key === session.hostDigest, 403, 'Host only');
  function participant(key, session, now) {
    const member = session.participants.find(entry => entry.tokenDigest === key);
    check(member, 403, 'Participant token required');
    member.seenAt = now;
    return member;
  }

  return async function handle(request) {
    try {
      const url = new URL(request.url);
      const requestOrigin = origin || url.origin;
      if (request.headers.get('origin')) check(request.headers.get('origin') === requestOrigin, 403, 'Origin mismatch');
      const route = url.pathname;
      const method = request.method;
      if (method === 'POST' && route === '/v1/sessions') {
        const body = await jsonBody(request);
        check(validName(body.name), 400, 'Host name required');
        const id = random(16);
        const hostToken = random(32);
        const viewerToken = random(32);
        const expiresAt = clock() + ttlMs;
        const session = {
          id, name: body.name.trim(), hostDigest: await digest(hostToken), viewerDigest: await digest(viewerToken),
          expiresAt, participants: [], frame: null, frameAt: clock(), events: [], cursor: 0
        };
        check(await store.create(session, maxSessions, clock()), 503, 'Sharing capacity reached');
        return reply({ id, hostToken, viewerToken, viewerUrl: `${requestOrigin}/viewer/${id}#token=${viewerToken}`, expiresAt }, 201);
      }
      const match = /^\/v1\/sessions\/([A-Za-z0-9_-]{22})(?:\/([a-z-]+))?$/.exec(route);
      check(match, 404, 'Endpoint not found');
      const id = match[1];
      const action = match[2];
      const key = await auth(request);
      let body;
      if (method === 'POST' && action === 'frame') {
        body = await jsonBody(request, 1_510_000);
        validateFrame(body);
      } else if (method === 'POST' && action !== 'request-control') {
        body = await jsonBody(request);
      } else if (method === 'POST' && request.headers.get('content-type') && request.headers.get('content-length') !== '0') {
        await jsonBody(request);
      }
      const participantToken = action === 'join' ? random(32) : null;
      const participantId = action === 'join' ? random(16) : null;
      const participantDigest = participantToken && await digest(participantToken);
      // Every write is retried against current state; a revocation wins over a queued tap.
      for (let attempt = 0; attempt < 8; attempt++) {
        const row = await store.get(id);
        const now = clock();
        check(row, 404, 'Session ended');
        if (expired(row.session, now)) {
          if (await store.replace(id, row.version, null)) reject(404, 'Session ended');
          continue;
        }
        let { session } = row;
        const previousFrameSequence = session.frame?.sequence || 0;
        session.participants = session.participants.filter(member => now - member.seenAt <= 120_000);
        session.events = session.events.filter(event => now - event.sentAt <= 5_000);
        let result;
        let status = 200;
        let write = true;
        if (method === 'DELETE' && !action) {
          host(key, session);
          session = null;
          result = { ended: true };
        } else if (method === 'POST' && action === 'join') {
          check(key === session.viewerDigest, 403, 'Invitation required');
          check(validName(body.name), 400, 'Name required');
          check(session.participants.length < colors.length, 409, 'Session is full');
          const used = new Set(session.participants.map(entry => entry.color));
          session.participants.push({
            id: participantId, name: body.name.trim(), tokenDigest: participantDigest, color: colors.find(color => !used.has(color)),
            allowed: false, requested: false, pointer: null, seenAt: now, lastMove: 0, lastTap: 0
          });
          result = { participantId, participantToken };
          status = 201;
        } else if (method === 'POST' && action === 'frame') {
          host(key, session);
          check(!session.frame || now - session.frameAt >= 100, 429, 'Frame rate limited');
          const { image, width, height } = body;
          session.frame = { image, width, height, sequence: previousFrameSequence + 1 };
          session.frameAt = now;
          result = { sequence: session.frame.sequence };
        } else if (method === 'GET' && action === 'state') {
          const isHost = key === session.hostDigest;
          if (isHost) write = false;
          else {
            const member = session.participants.find(entry => entry.tokenDigest === key);
            check(member, 403, 'Participant token required');
            write = now - member.seenAt > 5_000;
            if (write) member.seenAt = now;
          }
          const after = Number(url.searchParams.get('after') ?? 0);
          check(Number.isSafeInteger(after) && after >= 0 && after <= session.cursor);
          const participants = session.participants.map(member => ({
            id: member.id, name: member.name, color: member.color, allowed: member.allowed, requested: member.requested,
            online: now - member.seenAt < 15_000, pointer: now - member.lastMove < 10_000 ? member.pointer : null
          }));
          const events = session.events.filter(event => event.sequence > after).flatMap(event => {
            const allowed = isHost && event.allowed && now - event.sentAt <= 2_000
              && session.participants.some(member => member.id === event.participantId && member.allowed);
            if (privateActions.has(event.action) && !allowed) return [];
            return [{ ...event, allowed }];
          });
          result = { hostName: session.name, frame: session.frame, participants, events, cursor: session.cursor, expiresAt: session.expiresAt };
        } else if (method === 'POST' && action === 'pointer') {
          const member = participant(key, session, now);
          const { x, y, action: pointerAction, frameSequence } = body;
          check(validCoordinate(x) && validCoordinate(y) && (['move', 'tap'].includes(pointerAction) || privateActions.has(pointerAction)));
          const controlOnly = privateActions.has(pointerAction);
          const allowed = pointerAction !== 'move' && member.allowed && Number.isSafeInteger(frameSequence)
            && session.frame && frameSequence > 0 && frameSequence <= session.frame.sequence && session.frame.sequence - frameSequence <= 10;
          if (controlOnly) check(allowed, 403, 'Control and recent frame required');
          const details = {};
          if (pointerAction === 'scroll') {
            check(validDelta(body.deltaX) && validDelta(body.deltaY));
            Object.assign(details, { deltaX: body.deltaX, deltaY: body.deltaY });
          } else if (pointerAction === 'type') {
            check(typeof body.text === 'string' && body.text.length > 0 && body.text.length <= 200 && !/[\u0000-\u001f\u007f]/.test(body.text));
            details.text = body.text;
          } else if (pointerAction === 'key') {
            check(['Backspace', 'Enter'].includes(body.key));
            details.key = body.key;
          }
          const last = pointerAction === 'move' ? member.lastMove : member.lastTap;
          check(!last || now - last >= (pointerAction === 'move' ? 80 : pointerAction === 'scroll' ? 100 : 250), 429, 'Pointer rate limited');
          if (pointerAction !== 'move') member.lastTap = now;
          member.lastMove = now;
          member.pointer = { x, y };
          session.events.push({
            sequence: ++session.cursor, participantId: member.id, action: pointerAction, x, y,
            allowed: Boolean(allowed), frameSequence: Number.isSafeInteger(frameSequence) ? frameSequence : null, sentAt: now, ...details
          });
          session.events = session.events.slice(-128);
          result = { cursor: session.cursor };
        } else if (method === 'POST' && action === 'request-control') {
          const member = participant(key, session, now);
          if (!member.allowed) member.requested = true;
          result = { requested: member.requested };
        } else if (method === 'POST' && action === 'control') {
          host(key, session);
          const { participantId, allowed } = body;
          check(typeof allowed === 'boolean');
          const member = session.participants.find(entry => entry.id === participantId);
          check(member, 404, 'Participant ended');
          member.allowed = allowed;
          member.requested = false;
          if (!allowed) {
            session.events = session.events.filter(event => event.participantId !== participantId || !privateActions.has(event.action));
            for (const event of session.events) if (event.participantId === participantId) event.allowed = false;
          }
          result = { allowed };
        } else reject(404, 'Endpoint not found');
        if (!write || await store.replace(id, row.version, session, previousFrameSequence)) return reply(result, status);
      }
      reject(503, 'Sharing busy; retry');
    } catch (error) {
      return reply({ error: error.status ? error.message : 'Request failed' }, error.status || 500);
    }
  };
}
