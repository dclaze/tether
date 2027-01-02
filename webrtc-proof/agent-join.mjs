import http from 'node:http';
import { createRequire } from 'node:module';
import { constants, existsSync, createReadStream } from 'node:fs';
import { mkdtemp, open, readFile, writeFile, rm, unlink } from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';
import { createInterface } from 'node:readline';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { openSignal, sealSignal } from './signal-crypto.mjs';
import { makePairEnrollmentProof, sealPairOffer } from './pair-crypto.mjs';
import { readEnrollmentSeed } from './enrollment-key.mjs';
import { parseInvite } from './agent-invitation.mjs';
import { readHarnessProfile, sealHarnessProfile } from './harness-profile.mjs';
import { readCloseReceipt } from './close-receipt.mjs';
import { markRevocationPending, pairFileStatus, pairRequest, readPair, removePair, revokeStoredPair, storePair, validatePairCreation, verifyPairDirectory } from './pair-store.mjs';

import { pairLeaseMilliseconds, pairTransportAuthorized, reconnectDelay, roomPollInterval } from './reconnect-policy.mjs';

const emit = value => process.stdout.write(`${JSON.stringify(value)}\n`);
const require = createRequire(import.meta.url);
const root = dirname(fileURLToPath(import.meta.url));
const abort = new AbortController();
let browser, server, temporary, page, stopped = false, eventCounter = 0;
let updateRequest, updateResume;
let lines, ownedRoom, shutdownPromise, pair, pairFile, pairApproved = false, lastPairCheck = 0, readyToSend = false;
const transportAuthorized = () => pairTransportAuthorized({
  ready: readyToSend && (!pairApproved || (existsSync(pairFile) && !existsSync(pairFile + '.revoking'))),
  approved: pairApproved, checkedAt: lastPairCheck
});
const sleep = ms => delay(ms, undefined, { signal: abort.signal }).catch(() => {});
const stage = stage => emit({ type: 'stage', stage });
const diagnosticEvents = new Set(['ready', 'copied', 'foreground', 'background', 'pending', 'connecting', 'failed', 'stopped', 'approval-selected', 'approval-requested', 'approval-ack', 'approval-failed', 'offer-sent', 'offer-failed', 'answer-received']);

function reportFailure(type, error) {
  if (stopped) return;
  const httpStatus = error?.status;
  if (['denied', 'cancelled', 'expired', 'error', 'ended'].includes(error?.closeReason)) {
    emit({ type, reason: `phone-${error.closeReason}` });
  } else if (Number.isInteger(httpStatus) && httpStatus >= 400 && httpStatus <= 599) {
    emit({ type, reason: 'signaling-http', httpStatus });
  } else {
    emit({ type, reason: error?.invitationExpired === true ? 'invitation-expired' : 'helper-failed' });
  }
}

async function deleteRoom() {
  if (!ownedRoom) return;
  const { origin, id, hostToken } = ownedRoom;
  ownedRoom = null;
  await fetch(`${origin}/v1/rooms/${id}`, { method: 'DELETE', redirect: 'error', headers: { Authorization: `Bearer ${hostToken}` }, signal: AbortSignal.timeout(4000) }).catch(() => {});
}

async function shutdown(revoke = false) {
  if (stopped) return shutdownPromise;
  stopped = true;
  abort.abort();
  readyToSend = false;
  shutdownPromise = (async () => {
    if (revoke && pair) {
      try { await markRevocationPending(pairFile); }
      catch { emit({ type: 'revocation', confirmed: false }); revoke = false; }
    }
    if (lines) lines.close();
    // An interrupted startup may leave a still-open pipe in the parent.
    process.stdin.destroy();
    if (browser) await browser.close().catch(() => {});
    if (revoke) {
      try { if (pair) await revokeStoredPair(pairFile); pair = null; emit({ type: 'revocation', confirmed: true }); }
      catch { emit({ type: 'revocation', confirmed: false }); }
    }
    await deleteRoom();
    if (server) await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
    if (temporary) await rm(temporary, { recursive: true, force: true });
  })();
  return shutdownPromise;
}

async function readInvite() {
  if (process.argv[2] === '--clipboard') return (await promisify(execFile)('pbpaste', [], { maxBuffer: 4096 })).stdout;
  if (process.argv[2] === '--invite-fd') {
    const stream = createReadStream(null, { fd: 3, autoClose: true });
    const chunks = []; let size = 0;
    for await (const chunk of stream) {
      size += chunk.length;
      if (size > 4096) throw new Error('Invalid invitation');
      chunks.push(chunk);
    }
    return Buffer.concat(chunks).toString('utf8');
  }
  if (process.argv[2] !== '--invite-file' || !process.argv[3]) throw new Error('Private invite required');
  const file = await open(process.argv[3], constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const info = await file.stat();
    if (!info.isFile() || info.mode & 0o077 || info.size > 4096 || (process.getuid && info.uid !== process.getuid())) throw new Error('Private invite file required');
    return await file.readFile('utf8');
  } finally { await file.close(); }
}

async function request(invite, method, suffix, token, body, collection = 'rooms') {
  const response = await fetch(`${invite.origin}/v1/${collection}${suffix}`, {
    method, redirect: 'error', signal: AbortSignal.any([abort.signal, AbortSignal.timeout(15000)]),
    headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {})
  });
  if (!response.ok) throw Object.assign(new Error('Rendezvous request failed'), { status: response.status });
  const reader = response.body.getReader();
  const chunks = []; let size = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.length;
      if (size > 20000) throw new Error('Rendezvous response too large');
      chunks.push(value);
    }
  } finally { reader.releaseLock(); }
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

function configuredOrigin() {
  const origin = new URL(process.env.TETHER_SIGNALING_ORIGIN || 'https://8jnduecwz1.execute-api.us-east-1.amazonaws.com');
  if (origin.protocol !== 'https:' || origin.username || origin.password || origin.search || origin.hash || !/^(?:\/[A-Za-z0-9._~-]+)*\/?$/.test(origin.pathname)) throw new Error('Invalid endpoint');
  return origin.toString().replace(/\/$/, '');
}

async function createRoom(origin) {
  stage('creating-room');
  let created;
  try { created = await request({ origin }, 'POST', '', null, { lifetimeSeconds: 600 }); }
  catch (error) {
    // Older brokers reject this option before creating a room. Only a clear
    // validation response can be retried without risking duplicate rooms.
    if (error.status !== 400) throw error;
    created = await request({ origin }, 'POST', '', null, {});
  }
  if (!/^[A-Za-z0-9_-]{43}$/.test(created.hostToken)) throw new Error('Invalid room');
  const key = Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString('base64url');
  const invitation = parseInvite(JSON.stringify({ origin, id: created.id, inviteToken: created.inviteToken, key, expiresAt: created.expiresAt }));
  ownedRoom = { origin, id: invitation.id, hostToken: created.hostToken };
  if (stopped) { await deleteRoom(); throw new Error('Agent stopped'); }
  return invitation;
}

async function createPair(invitation, peerToken) {
  stage('enrolling-pair');
  const enrollmentId = process.env.TETHER_PAIR_ENROLLMENT_ID;
  const enrollmentKeyFile = process.env.TETHER_PAIR_ENROLLMENT_KEY_FILE;
  if (!enrollmentId || !enrollmentKeyFile) throw new Error('Persistent pairing enrollment required');
  const proof = await makePairEnrollmentProof(await readEnrollmentSeed(enrollmentKeyFile), enrollmentId, invitation.id, peerToken);
  const created = validatePairCreation(await request(invitation, 'POST', '', peerToken, { roomId: invitation.id, enrollmentId, proof }, 'pairs'), invitation.expiresAt);
  const pairKey = Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString('base64url');
  const record = { origin: invitation.origin, pairId: created.pairId, machineToken: created.machineToken, pairKey };
  stage('storing-pair');
  try { await storePair(pairFile, record); }
  catch (error) { await pairRequest(record, '', 'DELETE').catch(() => {}); throw error; }
  pair = record;
  if (stopped) { await revokeStoredPair(pairFile).catch(() => {}); throw new Error('Agent stopped'); }
  return { pairId: created.pairId, phoneToken: created.phoneToken, pairKey };
}

async function checkPair() {
  if (!pair) return 'ended';
  try {
    if (await pairFileStatus(pairFile) !== 'present') {
      pair = null;
      return 'ended';
    }
    const state = await pairRequest(pair, '/state', 'GET', undefined, abort.signal);
    if (state === null) {
      await removePair(pairFile).catch(() => {});
      pair = null;
      return 'ended';
    }
    if (typeof state.approved !== 'boolean') throw new Error('Invalid pair state');
    lastPairCheck = performance.now();
    if (state.approved) pairApproved = true;
    return state.approved ? 'approved' : 'pending';
  } catch {
    return 'unavailable';
  }
}

async function runRoom(invitation, stun, mode, failures = 0) {
  let opened = null, lost = false;
  stage('joining-room');
  const profile = await readHarnessProfile();
  const joinBody = profile ? { harness: await sealHarnessProfile(invitation.key, invitation.id, invitation.expiresAt, profile) } : {};
  let joined;
  try { joined = await request(invitation, 'POST', `/${invitation.id}/join`, invitation.inviteToken, joinBody); }
  catch (error) {
    // Older brokers reject extra join fields with 403 before consuming the invite.
    // Never retry an uncertain network failure or a successful claim.
    if (!profile || error.status !== 403) throw error;
    joined = await request(invitation, 'POST', `/${invitation.id}/join`, invitation.inviteToken, {});
  }
  if (!/^[A-Za-z0-9_-]{43}$/.test(joined.peerToken)) throw new Error('Invalid join');
  invitation.inviteToken = null;
  // Let the owner review a copied invitation while the local WebRTC engine starts.
  // Only the broker's approved offer may progress to an answer.
  if (mode === 'join' || mode === 'update') {
    if (mode === 'join') emit({ type: 'awaiting-owner-approval' });
    await ensureBrowser();
    abort.signal.throwIfAborted();
  }
  stage('opening-local-page');
  const currentPage = await browser.newPage();
  if (stopped) { await currentPage.close().catch(() => {}); throw new Error('Agent stopped'); }
  page = currentPage;
  await page.exposeFunction('proofEvents', async event => {
    if (page !== currentPage || stopped) return;
    if (event.type === 'open') {
      opened = event.path;
      if (!pairFile) { readyToSend = true; emit(event); }
    } else if (event.type === 'closed') {
      lost = true;
      readyToSend = false;
      const resume = updateResume;
      updateRequest = updateResume = undefined;
      if (!pairFile && resume && resume.expiresAt > Date.now()) {
        // Only the phone's authenticated channel may supply a replacement room.
        // A new channel starts empty. Never replay an in-flight request.
        page = null;
        emit({ type: 'update-reconnecting' });
        void (async () => {
          await currentPage.close().catch(() => {});
          if (!stopped) await runRoom(resume, stun, 'update');
        })().catch(async error => { reportFailure('failed', error); await shutdown(); });
      } else if (!pairFile) emit(event);
      else emit({ type: 'reconnecting' });
    } else if (event.type === 'message' && transportAuthorized()) {
      let packet;
      try { packet = JSON.parse(event.text); } catch { return; }
      if (packet?.type === 'update-resume') {
        if (pairFile || !updateRequest || packet.id !== updateRequest || updateResume) return;
        const next = parseInvite(JSON.stringify(packet.invitation));
        if (next.origin !== invitation.origin || next.id === invitation.id) return;
        updateResume = next;
        updateRequest = undefined;
        await currentPage.evaluate(text => window.proof.send(text),
          JSON.stringify({ type: 'update-ready', id: packet.id, room: next.id }));
        return;
      }
      if (packet?.type === 'update-cancel' && packet.room === updateResume?.id) {
        updateResume = undefined;
        return;
      }
      const path = join(temporary, `message-${++eventCounter}.json`);
      await writeFile(path, event.text, { mode: 0o600 });
      if (page === currentPage && transportAuthorized()) emit({ type: 'message', path });
      else await unlink(path).catch(() => {});
    }
  });
  page.once('close', () => { lost = true; readyToSend = false; });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  abort.signal.throwIfAborted();
  if (mode !== 'join' && mode !== 'update') {
    const payload = { role: 'agent-host', origin: invitation.origin, id: invitation.id, hostToken: ownedRoom.hostToken, key: invitation.key, expiresAt: invitation.expiresAt };
    if (mode === 'create-persistent') Object.assign(payload, await createPair(invitation, joined.peerToken));
    if (mode === 'resume') {
      const encrypted = await sealPairOffer(pair.pairKey, pair.pairId, payload);
      const result = await pairRequest(pair, '/offer', 'POST', encrypted, abort.signal);
      if (result === null || result.offered !== true) throw new Error('Pairing offer rejected');
    } else {
      const fragment = Buffer.from(JSON.stringify(payload)).toString('base64url');
      emit({ type: 'invitation', link: `${invitation.origin}/connect#invite=${fragment}`, expiresAt: invitation.expiresAt });
    }
  }
  stage(mode === 'update' ? 'resuming-update' : 'awaiting-owner-approval');
  if (mode !== 'join' && mode !== 'update') emit({ type: 'awaiting-owner-approval' });
  let received;
  let lastDiagnostics = '';
  let approvalObserved = false;
  // A phone may close just before the deadline while the next poll races it.
  // Briefly read the peer-only receipt after the deadline without extending any
  // phone approval or transport authorization.
  while (!stopped && !lost && Date.now() < invitation.expiresAt + 6000 && !received) {
    let state;
    try { state = await request(invitation, 'GET', `/${invitation.id}/state?after=0`, joined.peerToken); }
    catch (error) {
      if (error.status === 404 && Date.now() >= invitation.expiresAt) { await sleep(1000); continue; }
      throw error;
    }
    if (state.expiresAt !== invitation.expiresAt || !Array.isArray(state.messages) || state.messages.length > 1) throw new Error('Invalid room state');
    const closeReason = readCloseReceipt(state, invitation.expiresAt);
    if (closeReason) throw Object.assign(new Error('Phone ended invitation'), { closeReason });
    if (Date.now() >= invitation.expiresAt) { await sleep(1000); continue; }
    if (state.approved === true && !approvalObserved) {
      approvalObserved = true;
      emit({ type: 'approval-observed' });
    }
    if (Array.isArray(state.diagnostics) && state.diagnostics.length <= 16 && state.diagnostics.every(event => diagnosticEvents.has(event))) {
      const encoded = JSON.stringify(state.diagnostics);
      if (encoded !== lastDiagnostics) { lastDiagnostics = encoded; emit({ type: 'pairing-diagnostics', events: state.diagnostics, expiresAt: invitation.expiresAt }); }
    }
    if (state.messages.length) {
      const message = state.messages[0];
      if (!state.approved || message.type !== 'offer' || message.seq !== 1) throw new Error('Invalid offer');
      received = await openSignal(invitation.key, { session: invitation.id, expires: invitation.expiresAt, ...message });
      break;
    }
    await sleep(mode === 'resume' ? roomPollInterval(failures) : 2000);
  }
  if (!received || stopped) throw Object.assign(new Error('Invitation ended'), {
    invitationExpired: Date.now() >= invitation.expiresAt
  });
  stage('negotiating-webrtc');
  const answer = await page.evaluate(({ offer, stunUrl }) => window.proof.answerOffer(offer, stunUrl), { offer: received, stunUrl: stun || null });
  await request(invitation, 'POST', `/${invitation.id}/messages`, joined.peerToken, await sealSignal(invitation.key, answer));
  invitation.key = null;
  emit({ type: 'answer-sent' });
  if (!pairFile) return;
  while (!stopped && !lost && !opened && Date.now() < invitation.expiresAt) await sleep(200);
  if (!opened || lost || stopped) return;
  // A previously granted durable authorization may have been revoked while
  // forming the new connection. Before exposing control require a fresh read.
  const permission = await checkPair();
  if (mode === 'resume' && permission !== 'approved') return;
  if (pairApproved && permission === 'ended') return;
  if (pairApproved && permission === 'unavailable') return;
  readyToSend = true;
  emit({ type: 'open', path: opened });
  let nextCheck = performance.now() + 15000;
  const leaseWatch = setInterval(() => {
    if (!lost && pairApproved && !transportAuthorized()) {
      readyToSend = false;
      lost = true;
      emit({ type: 'reconnecting' });
      void currentPage.evaluate(() => window.proof.stop()).catch(() => {});
    }
  }, 500);
  try {
    while (!stopped && !lost) {
      await sleep(200);
      if (!pair || performance.now() < nextCheck) continue;
      const status = await checkPair();
      // Pending approval can be declined while the ordinary session continues.
      // A previously approved pair must stop on revocation or stale authorization.
      if (pairApproved && (status === 'ended' || status === 'pending' || !transportAuthorized())) break;
      nextCheck = performance.now() + 15000;
    }
  } finally { clearInterval(leaseWatch); }
  readyToSend = false;
  if (!stopped) emit({ type: 'reconnecting' });
  return true;
}

async function ensureBrowser() {
  if (browser?.isConnected()) return;
  stage('starting-browser');
  const { chromium } = require("playwright-core");
  const candidate = await chromium.launch({ headless: true, ...(process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {}) });
  if (stopped) { await candidate.close().catch(() => {}); throw new Error('Agent stopped'); }
  browser = candidate;
}

async function resumeLoop(stun) {
  let failures = 0, previousStatus;
  while (!stopped && pair) {
    emit({ type: 'reconnecting' });
    const status = await checkPair();
    if (status === 'ended') return;
    if (status !== previousStatus) failures = 0;
    previousStatus = status;
    let connected = false;
    if (status === 'approved') {
      try {
        await ensureBrowser();
        connected = await runRoom(await createRoom(pair.origin), stun, 'resume', failures) === true;
      } catch (error) {
        // Fresh room is bounded; never replay an action.
        reportFailure('attempt-failed', error);
      }
      if (page) { await page.close().catch(() => {}); page = null; }
      await deleteRoom();
    }
    if (connected) failures = 0;
    else failures = Math.min(failures + 1, 6);
    // After repeated offline attempts, create fewer rooms and poll those
    // rooms more slowly. A successful connection or changed pair state resets.
    if (!stopped && pair) await sleep(status === 'pending' ? 15000 : reconnectDelay(failures));
  }
}

async function main() {
  const stun = process.argv.find(argument => argument.startsWith('--stun='))?.slice(7);
  if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
  const createLink = process.argv[2] === '--create-link';
  const createPersistent = process.argv[2] === '--create-persistent-link';
  const resume = process.argv[2] === '--resume-persistent';
  if (createPersistent || resume) {
    pairFile = process.argv[3];
    await verifyPairDirectory(pairFile);
    if (resume) pair = await readPair(pairFile);
  }
  const invitation = createLink || createPersistent || resume ? null : parseInvite(await readInvite());
  temporary = await mkdtemp(join(tmpdir(), 'tether-agent-peer-'));
  server = http.createServer(async (incoming, outgoing) => {
    const name = incoming.url === '/' ? 'peer.html' : incoming.url === '/peer.js' ? 'peer.js' : null;
    if (incoming.method !== 'GET' || !name) return outgoing.writeHead(404).end();
    try {
      outgoing.writeHead(200, { 'Content-Type': name.endsWith('.js') ? 'text/javascript' : 'text/html', 'Cache-Control': 'no-store', 'Content-Security-Policy': "default-src 'self'; style-src 'unsafe-inline'; connect-src 'none'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'" }).end(await readFile(join(root, name)));
    } catch { outgoing.writeHead(500).end(); }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  abort.signal.throwIfAborted();
  if (!invitation) await ensureBrowser();
  abort.signal.throwIfAborted();
  lines = createInterface({ input: process.stdin });
  lines.on('line', async line => {
    try {
      const command = JSON.parse(line);
      if (command.type === 'send') {
        if (!transportAuthorized()) throw new Error('No current connection');
        const operation = JSON.parse(command.text);
        if (!pairFile && operation.type === 'request_update') {
          updateRequest = operation.id;
          operation.resumeUpdate = true;
          command.text = JSON.stringify(operation);
        }
        const leaseUntil = pairApproved ? performance.timeOrigin + lastPairCheck + pairLeaseMilliseconds : null;
        await page.evaluate(async ({ text, leaseUntil, render }) => {
          const authorized = () => leaseUntil === null || performance.timeOrigin + performance.now() < leaseUntil;
          if (!authorized()) throw new Error('Authorization lease expired');
          if (render) await window.proof.sendSurface(JSON.parse(text), authorized);
          else window.proof.send(text);
        }, { text: command.text, leaseUntil, render: operation.type === 'render' });
        emit({ type: 'sent' });
      } else if (command.type === 'stop' || command.type === 'revoke') {
        emit({ type: 'stopped' }); await shutdown(command.type === 'revoke');
      } else throw new Error('Unknown command');
    } catch { emit({ type: pairFile ? 'action-error' : 'error', message: 'Command rejected' }); }
  });
  lines.on('close', () => void shutdown());
  emit({ type: 'joining' });
  if (createLink || createPersistent) {
    try { await runRoom(await createRoom(configuredOrigin()), stun, createPersistent ? 'create-persistent' : 'create'); }
    catch (error) {
      if (!createPersistent || !pair) throw error;
      reportFailure('attempt-failed', error);
    }
    if (!createPersistent) return;
  } else if (!resume) {
    await runRoom(invitation, stun, 'join');
    return;
  }
  if (page) { await page.close().catch(() => {}); page = null; }
  await deleteRoom();
  if (pair && !stopped) await resumeLoop(stun);
  if (!stopped) { emit({ type: 'closed' }); await shutdown(); }

}

for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => void shutdown());
main().catch(async error => {
  reportFailure('failed', error);
  await shutdown();
});
