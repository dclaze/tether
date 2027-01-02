const encoder = new TextEncoder();
const random = length => btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(length))))
  .replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
const hex = bytes => Array.from(new Uint8Array(bytes), value => value.toString(16).padStart(2, '0')).join('');
const digest = async value => hex(await crypto.subtle.digest('SHA-256', encoder.encode(value)));
const slots = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
const tokenPattern = /^[A-Za-z0-9_-]{43}$/;
const enrollmentPattern = /^(0|[1-9]|1[0-5])-[A-Za-z0-9_-]{1,48}$/;
const diagnosticEvents = new Set(['ready', 'copied', 'foreground', 'background', 'pending', 'connecting', 'failed', 'stopped', 'approval-selected', 'approval-requested', 'approval-ack', 'approval-failed', 'offer-sent', 'offer-failed', 'answer-received']);
const closeReasons = new Set(['denied', 'cancelled', 'expired', 'error', 'ended']);
const decode = value => Uint8Array.from(atob(value.replaceAll('-', '+').replaceAll('_', '/') + '='.repeat((4 - value.length % 4) % 4)), character => character.charCodeAt(0));

const fail = (status, message) => { throw Object.assign(new Error(message), { status }); };
const headers = {
  'Cache-Control': 'no-store', 'Content-Type': 'application/json; charset=utf-8',
  'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS',
  'Access-Control-Allow-Headers': 'Authorization, Content-Type', 'Access-Control-Max-Age': '600',
  'Referrer-Policy': 'no-referrer', 'X-Content-Type-Options': 'nosniff'
};
const reply = (body, status = 200) => new Response(JSON.stringify(body), { status, headers });
const onlyKeys = (value, keys) => value && typeof value === 'object' && !Array.isArray(value) &&
  Object.keys(value).sort().join(',') === keys.slice().sort().join(',');

async function readJson(request) {
  if (request.headers.get('content-type')?.split(';')[0].trim() !== 'application/json') fail(415, 'JSON required');
  if (Number(request.headers.get('content-length') || 0) > 17_000) fail(413, 'Request too large');
  const reader = request.body?.getReader();
  const decoder = new TextDecoder('utf-8', { fatal: true });
  let size = 0;
  let raw = '';
  try {
    if (reader) {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        size += value.length;
        if (size > 17_000) fail(413, 'Request too large');
        raw += decoder.decode(value, { stream: true });
      }
      raw += decoder.decode();
    }
    return JSON.parse(raw);
  } catch (error) {
    if (error.status) throw error;
    fail(400, 'Invalid JSON');
  } finally { if (reader) await reader.cancel().catch(() => {}); }
}

export function createRendezvous({ db, rateKey, clock = Date.now, maxRooms = 64 }) {
  if (!db || typeof rateKey !== 'string' || rateKey.length < 32 || !Number.isSafeInteger(maxRooms) || maxRooms < 1 || maxRooms > 64) {
    throw new Error('Rendezvous configuration required');
  }
  const hmacKey = crypto.subtle.importKey('raw', encoder.encode(rateKey), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  async function limit(request, category, now) {
    const ip = request.headers.get('CF-Connecting-IP');
    if (!ip || !/^[A-Fa-f0-9:.]{3,45}$/.test(ip)) fail(503, 'Trusted client address required');
    const minute = Math.floor(now / 60_000);
    const bucket = hex(await crypto.subtle.sign('HMAC', await hmacKey, encoder.encode(`${minute}:${category}:${ip}`)));
    const expires = (minute + 2) * 60_000;
    const cap = category === 'create' ? 5 : 120;
    const update = () => db.prepare(`INSERT INTO rendezvous_rates (bucket, expires_at, count)
      SELECT ?, ?, 1 WHERE (SELECT COUNT(*) FROM rendezvous_rates) < 2048 OR EXISTS (SELECT 1 FROM rendezvous_rates WHERE bucket = ?)
      ON CONFLICT(bucket) DO UPDATE SET count = count + 1 WHERE count < ? RETURNING count`).bind(bucket, expires, bucket, cap).first();
    let result = await update();
    if (!result) {
      await db.prepare('DELETE FROM rendezvous_rates WHERE expires_at <= ?').bind(now).run();
      result = await update();
    }
    if (!result) fail(429, 'Rate limit');
  }

  // Persistent connection grants are separate from short-lived signaling rooms.
  // Each pair occupies one of 64 fixed slots and never stores a plaintext invitation.
  async function pair(request, url, now) {
    const path = '/v1/pairs';
    const auth = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(request.headers.get('authorization') || '');
    if (!auth) fail(401, 'Capability required');
    const token = await digest(auth[1]);
    const body = request.method === 'POST' ? await readJson(request) : null;
    if (request.method === 'POST' && url.pathname === path) {
      if (!onlyKeys(body, ['roomId', 'enrollmentId', 'proof']) || typeof body.roomId !== 'string' || !/^[A-Za-z0-9_-]{22}$/.test(body.roomId) ||
          typeof body.enrollmentId !== 'string' || !enrollmentPattern.test(body.enrollmentId) ||
          typeof body.proof !== 'string' || !/^[A-Za-z0-9_-]{86}$/.test(body.proof)) fail(400, 'Invalid request');
      const enrollmentSlot = Number(body.enrollmentId.split('-')[0]);
      const enrollment = await db.prepare('SELECT id, public_key FROM rendezvous_enrollments WHERE slot = ?').bind(enrollmentSlot).first();
      if (!enrollment || enrollment.id !== body.enrollmentId || !tokenPattern.test(enrollment.public_key)) fail(403, 'Enrollment unavailable');
      const publicKey = await crypto.subtle.importKey('raw', decode(enrollment.public_key), 'Ed25519', false, ['verify']);
      if (!await crypto.subtle.verify('Ed25519', publicKey, decode(body.proof),
        encoder.encode(JSON.stringify(['tether-pair-enrollment-v1', body.enrollmentId, body.roomId, auth[1]])))) fail(403, 'Enrollment unavailable');
      let room;
      let reserved = false;
      for (let attempt = 0; attempt < 8; attempt++) {
        room = await db.prepare('SELECT version, expires_at, state FROM rendezvous_rooms WHERE id = ?').bind(body.roomId).first();
        if (!room || room.expires_at <= clock()) fail(404, 'Room ended');
        const roomState = JSON.parse(room.state);
        if (roomState.peer !== token) fail(403, 'Peer only');
        if (roomState.closed) fail(404, 'Room ended');
        if (roomState.pairEnrolled) fail(409, 'Room already enrolled');
        roomState.pairEnrolled = true;
        const update = await db.prepare('UPDATE rendezvous_rooms SET state = ?, version = version + 1 WHERE id = ? AND version = ?')
          .bind(JSON.stringify(roomState), body.roomId, room.version).run();
        if (update.meta.changes === 1) { reserved = true; break; }
      }
      if (!reserved) fail(503, 'Room busy');
      const phoneToken = random(32);
      const machineToken = random(32);
      const initial = JSON.stringify({ phone: await digest(phoneToken), machine: await digest(machineToken), approved: false, offer: null });
      const offset = crypto.getRandomValues(new Uint8Array(1))[0] % 4;
      for (let attempt = 0; attempt < 4; attempt++) {
        const slot = slots[enrollmentSlot * 4 + (offset + attempt) % 4];
        const pairId = slot + random(16).slice(1);
        const result = await db.prepare('INSERT INTO rendezvous_pairs (slot, id, version, expires_at, state) VALUES (?, ?, 0, ?, ?) ON CONFLICT(slot) DO UPDATE SET id = excluded.id, version = 0, expires_at = excluded.expires_at, state = excluded.state WHERE rendezvous_pairs.expires_at <= ?')
          .bind(pairId[0], pairId, room.expires_at, initial, now).run();
        if (result.meta.changes === 1) return reply({ pairId, phoneToken, machineToken, expiresAt: room.expires_at }, 201);
      }
      fail(503, 'Pair capacity reached');
    }
    const route = /^\/v1\/pairs\/([A-Za-z0-9_-]{22})(?:\/(approve|state|offer))?$/.exec(url.pathname);
    if (!route) fail(404, 'Endpoint not found');
    const [, id, action] = route;
    for (let attempt = 0; attempt < 8; attempt++) {
      const row = await db.prepare('SELECT version, expires_at, state FROM rendezvous_pairs WHERE slot = ? AND id = ?').bind(id[0], id).first();
      if (!row || (row.expires_at !== null && row.expires_at <= clock())) fail(404, 'Pair ended');
      const state = JSON.parse(row.state);
      const role = token === state.phone ? 'phone' : token === state.machine ? 'machine' : null;
      if (!role) fail(403, 'Invalid capability');
      if (request.method === 'GET' && action === 'state') {
        const offer = state.offer?.expiresAt > clock() ? state.offer : null;
        return reply({ approved: state.approved, offer });
      }
      let result;
      let expiresAt = row.expires_at;
      let remove = false;
      if (request.method === 'POST' && action === 'approve') {
        if (role !== 'phone') fail(403, 'Phone only');
        if (!onlyKeys(body, [])) fail(400, 'Invalid request');
        state.approved = true;
        expiresAt = null;
        result = { approved: true };
      } else if (request.method === 'POST' && action === 'offer') {
        if (role !== 'machine' || !state.approved) fail(403, 'Approval required');
        if (!onlyKeys(body, ['id', 'expiresAt', 'iv', 'ciphertext']) || typeof body.id !== 'string' || !/^[A-Za-z0-9_-]{22}$/.test(body.id) ||
            !Number.isSafeInteger(body.expiresAt) || body.expiresAt <= now || body.expiresAt > now + 600_000 ||
            typeof body.iv !== 'string' || !/^[A-Za-z0-9_-]{16}$/.test(body.iv) ||
            typeof body.ciphertext !== 'string' || !/^[A-Za-z0-9_-]{22,2048}$/.test(body.ciphertext)) fail(400, 'Invalid offer');
        const room = await db.prepare('SELECT version, expires_at, state FROM rendezvous_rooms WHERE id = ?').bind(body.id).first();
        if (!room || room.expires_at !== body.expiresAt) fail(400, 'Invalid room');
        const offerRoom = JSON.parse(room.state);
        if (!offerRoom.peer || offerRoom.closed) fail(400, 'Invalid room');
        state.offer = body;
        result = { offered: true };
      } else if (request.method === 'DELETE' && !action) {
        remove = true;
        result = { ended: true };
      } else fail(404, 'Endpoint not found');
      const update = remove
        ? db.prepare('DELETE FROM rendezvous_pairs WHERE slot = ? AND id = ? AND version = ?').bind(id[0], id, row.version)
        : db.prepare('UPDATE rendezvous_pairs SET state = ?, expires_at = ?, version = version + 1 WHERE slot = ? AND id = ? AND version = ? AND (expires_at IS NULL OR expires_at > ?)')
          .bind(JSON.stringify(state), expiresAt, id[0], id, row.version, clock());
      if ((await update.run()).meta.changes === 1) return reply(result);
    }
    fail(503, 'Pair busy');
  }

  return async request => {
    try {
      if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers });
      const url = new URL(request.url);
      const now = clock();
      if (request.method === 'POST' && (['/v1/rooms', '/v1/pairs'].includes(url.pathname) || /^\/v1\/pairs\/[A-Za-z0-9_-]{22}\/offer$/.test(url.pathname) || /^\/v1\/rooms\/[A-Za-z0-9_-]{22}\/messages$/.test(url.pathname))) {
        const cleanup = await db.prepare("SELECT completed_at FROM rendezvous_maintenance WHERE id = 'cleanup'").first();
        if (!cleanup || cleanup.completed_at > now + 5_000 || now - cleanup.completed_at > 120_000) fail(503, 'Cleanup unavailable');
      }
      await limit(request, request.method === 'POST' && ['/v1/rooms', '/v1/pairs'].includes(url.pathname) ? 'create' : 'api', now);
      if (url.pathname === '/v1/pairs' || url.pathname.startsWith('/v1/pairs/')) return await pair(request, url, now);
      if (request.method === 'POST' && url.pathname === '/v1/rooms') {
        const options = await readJson(request);
        if (!onlyKeys(options, []) && !(onlyKeys(options, ['lifetimeSeconds']) && options.lifetimeSeconds === 600)) fail(400, 'Invalid request');
        await db.prepare('DELETE FROM rendezvous_rooms WHERE expires_at <= ?').bind(now).run();
        await db.prepare('DELETE FROM rendezvous_rates WHERE expires_at <= ?').bind(now).run();
        const id = random(16);
        const hostToken = random(32);
        const inviteToken = random(32);
        const expiresAt = now + (options.lifetimeSeconds === 600 ? 600_000 : 120_000);
        const state = { host: await digest(hostToken), invite: await digest(inviteToken), peer: null, approved: false, messages: [], limits: {}, deliveries: {} };
        const result = await db.prepare(`INSERT INTO rendezvous_rooms (id, version, expires_at, state)
          SELECT ?, 0, ?, ? WHERE (SELECT COUNT(*) FROM rendezvous_rooms) < ?`)
          .bind(id, expiresAt, JSON.stringify(state), maxRooms).run();
        if (result.meta.changes !== 1) fail(503, 'Capacity reached');
        return reply({ id, hostToken, inviteToken, expiresAt }, 201);
      }
      const route = /^\/v1\/rooms\/([A-Za-z0-9_-]{22})(?:\/(join|approve|messages|state|diagnostics|close))?$/.exec(url.pathname);
      if (!route) fail(404, 'Endpoint not found');
      const auth = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(request.headers.get('authorization') || '');
      if (!auth) fail(401, 'Capability required');
      const token = await digest(auth[1]);
      const action = route[2];
      const body = request.method === 'POST' ? await readJson(request) : null;
      const peerToken = action === 'join' && request.method === 'POST' ? random(32) : null;
      const peerDigest = peerToken ? await digest(peerToken) : null;
      for (let attempt = 0; attempt < 8; attempt++) {
        const row = await db.prepare('SELECT version, expires_at, state FROM rendezvous_rooms WHERE id = ?').bind(route[1]).first();
        if (!row || row.expires_at <= clock()) fail(404, 'Room ended');
        const state = JSON.parse(row.state);
        const role = token === state.host ? 'host' : token === state.peer ? 'peer' : token === state.invite ? 'invite' : null;
        if (!role) fail(403, 'Invalid capability');
        if (role === 'invite' && !(request.method === 'POST' && action === 'join')) fail(403, 'Invalid capability');
        const currentSecond = Math.floor(clock() / 1000);
        const previous = state.limits[role];
        const count = previous?.second === currentSecond ? previous.count + 1 : 1;
        const total = (previous?.total || 0) + 1;
        if (count > 8 || total > 400) fail(429, 'Room rate limit');
        state.limits[role] = { second: currentSecond, count, total };
        let result;
        let status = 200;
        let remove = false;
        let closeExpiry = null;
        if (state.closed) {
          if (role !== 'peer' || request.method !== 'GET' || action !== 'state') fail(403, 'Room ended');
          result = { joined: true, approved: false, expiresAt: state.deadline, messages: [], closeReason: state.closed };
        } else if (request.method === 'POST' && action === 'close') {
          if (role !== 'host') fail(403, 'Host only');
          if (!onlyKeys(body, ['reason']) || !closeReasons.has(body.reason)) fail(400, 'Invalid close reason');
          if (state.approved) fail(409, 'Already approved');
          if (!state.peer) remove = true;
          else {
            // Keep only the joined peer's digest, original deadline and fixed
            // code for two minutes. The room cannot be approved or controlled.
            for (const key of Object.keys(state)) if (!['peer', 'limits'].includes(key)) delete state[key];
            state.closed = body.reason;
            state.deadline = row.expires_at;
            closeExpiry = clock() + 120000;
          }
          result = { ended: true };
        } else if (request.method === 'POST' && action === 'join') {
          if (role !== 'invite' || (!onlyKeys(body, []) && !onlyKeys(body, ['harness']))) fail(403, 'Invalid invitation');
          if (body.harness !== undefined) {
            const profile = body.harness;
            if (!onlyKeys(profile, ['iv', 'ciphertext']) || typeof profile.iv !== 'string' || !/^[A-Za-z0-9_-]{16}$/.test(profile.iv) ||
                typeof profile.ciphertext !== 'string' || !/^[A-Za-z0-9_-]{22,11500}$/.test(profile.ciphertext)) fail(400, 'Invalid harness');
            state.harness = profile;
          }
          state.invite = null;
          state.peer = peerDigest;
          result = { peerToken };
          status = 201;
        } else if (request.method === 'POST' && action === 'approve') {
          if (role !== 'host') fail(403, 'Host only');
          if (!onlyKeys(body, [])) fail(400, 'Invalid request');
          if (!state.peer) fail(409, 'Peer has not joined');
          state.approved = true;
          delete state.harness;
          result = { approved: true };
        } else if (request.method === 'POST' && action === 'diagnostics') {
          if (role !== 'host') fail(403, 'Host only');
          if (!onlyKeys(body, ['event']) || !diagnosticEvents.has(body.event)) fail(400, 'Invalid diagnostic');
          state.diagnostics = [...(state.diagnostics || []).slice(-15), body.event];
          result = { recorded: true };
        } else if (request.method === 'POST' && action === 'messages') {
          if (!state.approved) fail(403, 'Approval required');
          if (!onlyKeys(body, ['type', 'iv', 'ciphertext']) || !['offer', 'answer'].includes(body.type) ||
              typeof body.iv !== 'string' || !/^[A-Za-z0-9_-]{16}$/.test(body.iv) ||
              typeof body.ciphertext !== 'string' || !/^[A-Za-z0-9_-]{22,16534}$/.test(body.ciphertext)) fail(400, 'Invalid signal');
          if ((role === 'host' && body.type !== 'offer') || (role === 'peer' && body.type !== 'answer')) fail(403, 'Wrong signal role');
          if (state.messages.some(message => message.type === body.type) || (body.type === 'answer' && !state.messages.some(message => message.type === 'offer'))) fail(409, 'Signal already sent or offer missing');
          const message = { seq: state.messages.length + 1, sender: role, ...body };
          state.messages.push(message);
          result = { seq: message.seq };
          status = 201;
        } else if (request.method === 'GET' && action === 'state') {
          const after = Number(url.searchParams.get('after') || 0);
          if (!Number.isSafeInteger(after) || after < 0 || after > state.messages.length) fail(400, 'Invalid cursor');
          const messages = state.approved ? state.messages.filter(message => message.sender !== role && message.seq > after) : [];
          for (const message of messages) {
            const count = (state.deliveries[message.seq] || 0) + 1;
            if (count > 4) fail(429, 'Signal delivery limit');
            state.deliveries[message.seq] = count;
          }
          result = { joined: Boolean(state.peer), approved: state.approved, expiresAt: row.expires_at,
            messages: messages.map(({ sender, ...message }) => message),
            ...(role === 'peer' && state.diagnostics ? { diagnostics: state.diagnostics } : {}),
            ...(role === 'host' && !state.approved && state.harness ? { harness: state.harness } : {}) };
        } else if (request.method === 'DELETE' && !action) {
          if (role !== 'host') fail(403, 'Host only');
          remove = true;
          result = { ended: true };
        } else fail(404, 'Endpoint not found');
        const update = remove
          ? db.prepare('DELETE FROM rendezvous_rooms WHERE id = ? AND version = ?').bind(route[1], row.version)
          : closeExpiry !== null
          ? db.prepare('UPDATE rendezvous_rooms SET state = ?, expires_at = ?, version = version + 1 WHERE id = ? AND version = ?')
            .bind(JSON.stringify(state), closeExpiry, route[1], row.version)
          : db.prepare('UPDATE rendezvous_rooms SET state = ?, version = version + 1 WHERE id = ? AND version = ?')
            .bind(JSON.stringify(state), route[1], row.version);
        if ((await update.run()).meta.changes === 1) return reply(result, status);
      }
      fail(503, 'Room busy');
    } catch (error) {
      return reply({ error: error.status ? error.message : 'Request failed' }, error.status || 500);
    }
  };
}

export default {
  async fetch(request, env) {
    try { return await createRendezvous({ db: env.DB, rateKey: env.TETHER_RATE_KEY })(request); }
    catch { return reply({ error: 'Rendezvous unavailable' }, 503); }
  },
  async scheduled(_event, env) {
    const now = Date.now();
    await env.DB.prepare('DELETE FROM rendezvous_rooms WHERE expires_at <= ?').bind(now).run();
    await env.DB.prepare('DELETE FROM rendezvous_rates WHERE expires_at <= ?').bind(now).run();
    await env.DB.prepare('DELETE FROM rendezvous_pairs WHERE expires_at <= ?').bind(now).run();
    await env.DB.prepare("INSERT INTO rendezvous_maintenance (id, completed_at) VALUES ('cleanup', ?) ON CONFLICT(id) DO UPDATE SET completed_at = excluded.completed_at")
      .bind(now).run();
  }
};
