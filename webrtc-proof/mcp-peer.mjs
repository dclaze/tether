import { spawn } from 'node:child_process';
import { constants, openSync, closeSync, fstatSync, readSync } from 'node:fs';
import { readFile, unlink } from 'node:fs/promises';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';
import { readEnrollmentSeed } from './enrollment-key.mjs';
import { harnessEnvironment } from './harness-profile.mjs';
import { parseInvite } from './agent-invitation.mjs';
import { markRevocationPending, pairFileStatus, readPair, revokeStoredPair, verifyPairDirectory } from './pair-store.mjs';

const joinScript = fileURLToPath(new URL('./agent-join.mjs', import.meta.url));
const safeStages = new Set(['starting-helper', 'starting-browser', 'creating-room', 'opening-local-page',
  'joining-room', 'resuming-update', 'enrolling-pair', 'storing-pair', 'awaiting-owner-approval', 'negotiating-webrtc']);
const diagnosticEvents = new Set(['ready', 'copied', 'foreground', 'background', 'pending', 'connecting', 'failed', 'stopped', 'approval-selected', 'approval-requested', 'approval-ack', 'approval-failed', 'offer-sent', 'offer-failed', 'answer-received']);
const maximumDiagnosticRetention = 10 * 60 * 1000;

// Snapshot private invitations before returning to the caller: the file may be
// unlinked as soon as tether_connect returns. Never put its contents in argv,
// the environment, status, or logs.
function snapshotInvitation(path) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const info = fstatSync(fd);
    if (!info.isFile() || (info.mode & 0o077) || info.size > 4096 || (process.getuid && info.uid !== process.getuid())) throw new Error('Private invite file required');
    const data = Buffer.alloc(4097);
    let size = 0;
    for (;;) {
      const n = readSync(fd, data, size, data.length - size, null);
      if (!n) break;
      size += n;
      if (size > 4096) throw new Error('Invalid invitation');
    }
    const raw = data.subarray(0, size);
    parseInvite(raw.toString('utf8'));
    return raw;
  } finally { closeSync(fd); }
}

export class AgentPeerBridge {
  constructor({ start = spawn, responseTimeout = 60000, recoveryBase = 1000, revocationBase = 15000,
    revokePair = revokeStoredPair, invitationTimeout = 45000, terminationGrace = 5000,
    diagnosticRetention = maximumDiagnosticRetention } = {}) {
    if (!Number.isSafeInteger(diagnosticRetention) || diagnosticRetention < 0 || diagnosticRetention > maximumDiagnosticRetention) throw new Error('Invalid diagnostic retention');
    this.start = start;
    this.responseTimeout = responseTimeout;
    this.state = 'closed';
    this.path = null;
    this.child = null;
    this.pending = null;
    this.linkPending = null;
    this.events = [];
    this.lastRequest = 0;
    this.processing = Promise.resolve();
    this.persistent = false;
    this.persistentConfig = null;
    this.recoveryTimer = null;
    this.recoveryBase = recoveryBase;
    this.recoveryDelay = recoveryBase;
    this.revocationBase = revocationBase;
    this.revocationDelay = revocationBase;
    this.revocationTimer = null;
    this.revocationFile = null;
    this.revocationInFlight = false;
    this.revokePair = revokePair;
    this.suspended = false;
    this.closedChildren = new WeakSet();
    this.terminatingChild = null;
    this.invitationTimeout = invitationTimeout;
    this.terminationGrace = terminationGrace;
    this.stage = null;
    this.lastFailureStage = null;
    this.lastFailureReason = null;
    this.lastFailureHttpStatus = null;
    this.lastFailureTimer = null;
    this.pairingDiagnostics = null;
    this.pairingDiagnosticsTimer = null;
    this.pairingDiagnosticsExpiry = null;
    this.diagnosticRetention = diagnosticRetention;
    this.traceStarted = null;
    this.traceEntries = [];
    this.traceTimer = null;
  }

  trace(source, event) {
    if (this.traceStarted === null) return;
    this.traceEntries.push({ elapsedMs: Math.max(0, Math.round(performance.now() - this.traceStarted)), source, event });
    if (this.traceEntries.length > 64) this.traceEntries.shift();
  }

  connectionTrace() {
    return { events: this.traceEntries.map(entry => ({ ...entry })) };
  }

  expireTrace() {
    clearTimeout(this.traceTimer);
    this.traceTimer = setTimeout(() => { this.traceStarted = null; this.traceEntries = []; }, this.diagnosticRetention);
    this.traceTimer.unref();
  }

  status() {
    return {
      state: this.state, path: this.path,
      ...(this.pairingDiagnostics ? { pairingDiagnostics: this.pairingDiagnostics.slice() } : {}),
      ...(this.stage && ['joining', 'awaiting-owner-approval', 'waiting-for-offer', 'answer-sent', 'reconnecting'].includes(this.state) ? { stage: this.stage } : {}),
      ...(this.lastFailureStage && this.state !== 'connected' ? {
        lastFailureStage: this.lastFailureStage,
        lastFailureReason: this.lastFailureReason,
        ...(this.lastFailureHttpStatus ? { lastFailureHttpStatus: this.lastFailureHttpStatus } : {})
      } : {})
    };
  }

  ensureAvailable() {
    if (this.child || this.terminatingChild || this.persistentConfig || this.recoveryTimer || this.revocationFile) throw new Error('Already connecting or connected');
    this.suspended = false;
  }

  cancelRecovery() {
    clearTimeout(this.recoveryTimer);
    this.recoveryTimer = null;
    this.persistentConfig = null;
    this.recoveryDelay = this.recoveryBase;
  }

  scheduleRecovery(config) {
    if (this.suspended || this.persistentConfig !== config || this.recoveryTimer || this.child) return;
    this.state = 'reconnecting';
    const delay = this.recoveryDelay;
    this.recoveryDelay = Math.min(60000, delay * 2);
    this.recoveryTimer = setTimeout(async () => {
      this.recoveryTimer = null;
      if (this.suspended || this.persistentConfig !== config || this.child) return;
      try {
        const state = await pairFileStatus(config.pairFile);
        if (this.suspended || this.persistentConfig !== config || this.child) return;
        if (state === 'missing') { this.cancelRecovery(); this.state = 'closed'; return; }
        if (state === 'revocation-pending') {
          this.cancelRecovery();
          await this.revokePersistent({ pairFile: config.pairFile }).catch(() => {});
          return;
        }
        await readPair(config.pairFile);
        if (this.suspended || this.persistentConfig !== config || this.child) return;
        this.launchResume(config);
      } catch {
        this.scheduleRecovery(config);
      }
    }, delay);
  }

  launchResume(config) {
    const { pairFile, stun, harness } = config;
    this.launch([joinScript, '--resume-persistent', pairFile, ...(stun ? [`--stun=${stun}`] : [])], true, true, harness);
  }

  scheduleRevocation(path) {
    if (this.suspended || this.revocationFile !== path || this.revocationTimer) return;
    const delay = this.revocationDelay;
    this.revocationDelay = Math.min(300000, delay * 2);
    this.revocationTimer = setTimeout(() => {
      this.revocationTimer = null;
      if (!this.suspended && this.revocationFile === path) void this.revokePersistent({ pairFile: path }).catch(() => {});
    }, delay);
  }

  connect({ inviteFile, stun, harness } = {}) {
    this.ensureAvailable();
    if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
    const invitation = inviteFile ? snapshotInvitation(inviteFile) : null;
    const args = [joinScript, ...(invitation ? ['--invite-fd'] : ['--clipboard']), ...(stun ? [`--stun=${stun}`] : [])];
    this.launch(args, false, false, harness, invitation);
    return this.status();
  }

  async createPersistentLink({ pairFile, stun, harness } = {}) {
    await verifyPairDirectory(pairFile);
    const state = await pairFileStatus(pairFile);
    if (state === 'revocation-pending') throw new Error('Persistent revocation pending');
    if (state !== 'missing') throw new Error('Pairing credential already exists; resume it');
    if (!process.env.TETHER_PAIR_ENROLLMENT_ID || !process.env.TETHER_PAIR_ENROLLMENT_KEY_FILE) throw new Error('Persistent pairing enrollment required');
    await readEnrollmentSeed(process.env.TETHER_PAIR_ENROLLMENT_KEY_FILE);
    return this.createLink({ stun, pairFile, harness });
  }

  async resumePersistent({ pairFile, stun, harness } = {}) {
    if (this.revocationFile === pairFile) return this.status();
    this.ensureAvailable();
    if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
    const state = await pairFileStatus(pairFile);
    if (state === 'revocation-pending') {
      await this.revokePersistent({ pairFile }).catch(() => {});
      return this.status();
    }
    await readPair(pairFile);
    this.ensureAvailable();
    harnessEnvironment(harness);
    this.persistentConfig = { pairFile, stun, harness };
    this.events = [];
    this.launchResume(this.persistentConfig);
    return this.status();
  }

  async revokePersistent({ pairFile }) {
    if (this.child || (this.persistentConfig && this.persistentConfig.pairFile !== pairFile)) throw new Error('Already connecting or connected');
    if (this.revocationInFlight || (this.revocationFile && this.revocationFile !== pairFile)) throw new Error('Persistent revocation pending');
    this.cancelRecovery();
    this.suspended = false;
    clearTimeout(this.revocationTimer);
    this.revocationTimer = null;
    this.revocationFile = pairFile;
    this.revocationInFlight = true;
    this.state = 'revocation-pending';
    this.path = null;
    try {
      await markRevocationPending(pairFile);
      await this.revokePair(pairFile);
      this.revocationFile = null;
      this.revocationDelay = this.revocationBase;
      this.state = 'closed';
    } catch (error) {
      if (await pairFileStatus(pairFile).catch(() => 'revocation-pending') === 'revocation-pending') {
        this.scheduleRevocation(pairFile);
        throw new Error('Persistent revocation pending; will retry until confirmed');
      }
      this.revocationFile = null;
      this.state = 'closed';
      throw error;
    } finally { this.revocationInFlight = false; }
  }

  async createLink({ stun, pairFile, harness } = {}) {
    this.ensureAvailable();
    if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.child) this.fail(this.child, true);
      }, this.invitationTimeout);
      this.linkPending = { resolve, reject, timer };
      try {
        const mode = pairFile ? ['--create-persistent-link', pairFile] : ['--create-link'];
        if (pairFile) this.persistentConfig = { pairFile, stun, harness };
        this.launch([joinScript, ...mode, ...(stun ? [`--stun=${stun}`] : [])], Boolean(pairFile), false, harness);
      }
      catch (error) { this.cancelRecovery(); clearTimeout(timer); this.linkPending = null; reject(error); }
    });
  }

  launch(args, persistent = false, preserveEvents = false, harness, invitation = null) {
    const env = harnessEnvironment(harness);
    this.persistent = persistent;
    const child = this.start(process.execPath, args, { stdio: invitation ? ['pipe', 'pipe', 'ignore', 'pipe'] : ['pipe', 'pipe', 'ignore'], env });
    this.child = child;
    this.state = 'joining';
    clearTimeout(this.traceTimer);
    if (!preserveEvents) { this.traceStarted = performance.now(); this.traceEntries = []; }
    this.trace('agent', 'starting-helper');
    this.path = null;
    this.stage = 'starting-helper';
    this.pairingDiagnostics = null;
    this.pairingDiagnosticsExpiry = null;
    clearTimeout(this.pairingDiagnosticsTimer);
    if (!preserveEvents) {
      this.lastFailureStage = this.lastFailureReason = this.lastFailureHttpStatus = null;
      clearTimeout(this.lastFailureTimer);
    }
    if (!preserveEvents) this.events = [];
    const lines = createInterface({ input: child.stdout });
    lines.on('line', line => {
      this.processing = this.processing.then(() => this.receive(line, child)).catch(() => this.fail(child));
    });
    child.on('error', () => this.fail(child));
    child.on('close', () => { this.closedChildren.add(child); lines.close(); void this.processing.finally(() => this.fail(child)); });
    child.stdin.on('error', () => this.fail(child));
    if (invitation) {
      child.stdio[3].on('error', () => this.fail(child));
      child.stdio[3].end(invitation);
    }
  }

  async receive(line, child) {
    if (this.child !== child || line.length > 4096) return;
    const event = JSON.parse(line);
    const now = Date.now();
    if (event.type === 'pairing-diagnostics' && Number.isSafeInteger(event.expiresAt)
        && event.expiresAt > now && event.expiresAt <= now + 605000
        && (this.pairingDiagnosticsExpiry === null || this.pairingDiagnosticsExpiry === event.expiresAt)
        && Array.isArray(event.events) && event.events.length <= 16
        && event.events.every(value => diagnosticEvents.has(value))) {
      const previous = this.pairingDiagnostics || [];
      let common = 0;
      while (common < previous.length && common < event.events.length && previous[common] === event.events[common]) common++;
      for (const value of event.events.slice(common)) this.trace('phone', value);
      this.pairingDiagnostics = event.events.slice();
      this.pairingDiagnosticsExpiry = event.expiresAt;
      clearTimeout(this.pairingDiagnosticsTimer);
      this.pairingDiagnosticsTimer = setTimeout(() => { this.pairingDiagnostics = null; }, event.expiresAt - now + this.diagnosticRetention);
      this.pairingDiagnosticsTimer.unref();
      return;
    }
    if (event.type === 'stage' && safeStages.has(event.stage)) {
      this.stage = event.stage;
      this.trace('agent', event.stage);
      return;
    }
    if (this.state === 'closing' && event.type !== 'closed' && event.type !== 'failed') return;
    if (event.type === 'invitation' && this.linkPending) {
      const url = new URL(event.link);
      if (url.protocol !== 'https:' || url.search || !url.pathname.endsWith('/connect') || !/^#invite=[A-Za-z0-9_-]+$/.test(url.hash)
          || !Number.isSafeInteger(event.expiresAt) || event.expiresAt <= Date.now() || event.expiresAt > Date.now() + 605000) throw new Error('Invalid link');
      const pending = this.linkPending; this.linkPending = null;
      clearTimeout(pending.timer);
      this.state = 'awaiting-owner-approval';
      pending.resolve({ state: this.state, link: event.link, expiresAt: event.expiresAt });
    } else if (event.type === 'update-reconnecting' && !this.persistent && this.state === 'connected') {
      this.state = 'reconnecting'; this.path = null;
      this.rejectPending('Connection ended for update; action outcome may be unknown');
    } else if (event.type === 'reconnecting' && this.persistent) {
      this.state = 'reconnecting'; this.path = null;
      this.rejectPending('Connection ended; action outcome may be unknown');
    } else if (event.type === 'attempt-failed' && this.persistent) {
      this.recordFailure(false, event);
    } else if (event.type === 'action-error' && this.persistent) {
      this.rejectPending('Connection ended; action outcome may be unknown');
    } else if (event.type === 'approval-observed') {
      if (this.state !== 'connected') { this.state = 'waiting-for-offer'; this.stage = 'waiting-for-offer'; }
      this.trace('broker', 'approval-observed');
    } else if (event.type === 'joining' || event.type === 'awaiting-owner-approval' || event.type === 'answer-sent') {
      if (this.state !== 'connected') this.state = event.type;
      this.trace('agent', event.type);
    } else if (event.type === 'open') {
      this.trace('agent', 'channel-open');
      this.state = 'connected';
      this.stage = null;
      this.lastFailureStage = this.lastFailureReason = this.lastFailureHttpStatus = null;
      clearTimeout(this.lastFailureTimer);
      this.recoveryDelay = this.recoveryBase;
      this.path = ['direct', 'relay', 'unknown'].includes(event.path) ? event.path : 'unknown';
    } else if (event.type === 'message' && typeof event.path === 'string') {
      const raw = await readFile(event.path, 'utf8');
      await unlink(event.path).catch(() => {});
      if (this.child !== child || raw.length > 100000) return;
      const message = JSON.parse(raw);
      if (message.type === 'result' && this.pending?.id === message.id && typeof message.allowed === 'boolean') {
        this.trace('agent', message.allowed ? 'action-allowed' : 'action-denied');
        const pending = this.pending;
        this.pending = null;
        clearTimeout(pending.timer);
        pending.resolve(message);
      } else if (message.type === 'viewer_choice' && message.source === 'guest' && message.nameSelfReported === true && typeof message.participantId === 'string' && /^[A-Za-z0-9_-]{22}$/.test(message.participantId) && typeof message.name === 'string' && message.name.length <= 48 && typeof message.option === 'string' && message.option.length <= 200) {
        this.events.push({ type: 'viewer_choice', source: 'guest', nameSelfReported: true, participantId: message.participantId, name: message.name, option: message.option });
        if (this.events.length > 64) this.events.shift();
      } else if (message.type === 'suggestion' && typeof message.text === 'string' && message.text.length <= 4096) {
        this.events.push({ type: 'suggestion', text: message.text });
        if (this.events.length > 64) this.events.shift();
      }
    } else if (event.type === 'closed' || event.type === 'failed' || event.type === 'error') {
      this.fail(child, false, event.type === 'failed' ? event :
        event.type === 'closed' && this.state === 'connected' ? { reason: 'channel-closed' } : null);
    }
  }

  recordFailure(timedOut, failure) {
    if (this.state === 'closing') return;
    const connected = this.state === 'connected';
    if (!connected && !this.stage) return;
    if (!connected && !timedOut && !failure && this.lastFailureStage === this.stage) return;
    this.lastFailureStage = connected ? 'connected' : this.stage;
    this.lastFailureReason = timedOut ? 'invitation-timeout' : 'helper-failed';
    this.lastFailureHttpStatus = null;
    if (failure?.reason === 'invitation-expired') this.lastFailureReason = 'invitation-expired';
    if (connected && failure?.reason === 'channel-closed') this.lastFailureReason = 'channel-closed';
    if (['phone-denied', 'phone-cancelled', 'phone-expired', 'phone-error', 'phone-ended'].includes(failure?.reason)) this.lastFailureReason = failure.reason;
    if (failure?.reason === 'signaling-http' && Number.isInteger(failure.httpStatus)
      && failure.httpStatus >= 400 && failure.httpStatus <= 599) {
      this.lastFailureReason = 'signaling-http';
      this.lastFailureHttpStatus = failure.httpStatus;
    }
    clearTimeout(this.lastFailureTimer);
    this.lastFailureTimer = setTimeout(() => {
      this.lastFailureStage = this.lastFailureReason = this.lastFailureHttpStatus = null;
    }, this.diagnosticRetention);
    this.lastFailureTimer.unref();
  }

  fail(child, timedOut = false, failure = null) {
    if (this.child !== child) return;
    this.trace('agent', timedOut ? 'helper-timeout' : 'connection-ended');
    this.expireTrace();
    this.recordFailure(timedOut, failure);
    this.child = null;
    this.state = 'closed';
    this.path = null;
    if (this.linkPending) {
      clearTimeout(this.linkPending.timer);
      this.lastFailureStage = this.stage || 'starting-helper';
      const reason = timedOut ? 'invitation timeout' : 'helper ended';
      this.linkPending.reject(new Error(`Connection ended before an invitation was created (${reason}; stage: ${this.lastFailureStage})`));
      this.linkPending = null;
    }
    this.stage = null;
    this.rejectPending('Connection ended; action outcome may be unknown');
    const config = this.persistentConfig;
    if (config && !this.suspended) {
      this.state = 'reconnecting';
      if (this.closedChildren.has(child) || child.exitCode !== null || child.signalCode) this.scheduleRecovery(config);
      else child.once('close', () => this.scheduleRecovery(config));
    }
    if (!this.closedChildren.has(child) && child.exitCode === null && !child.signalCode) {
      this.terminatingChild = child;
      const force = setTimeout(() => {
        if (!this.closedChildren.has(child) && child.exitCode === null && !child.signalCode) child.kill('SIGKILL');
      }, this.terminationGrace);
      child.once('close', () => {
        clearTimeout(force);
        if (this.terminatingChild === child) this.terminatingChild = null;
      });
      child.kill();
    }
  }

  rejectPending(message) {
    if (!this.pending) return;
    clearTimeout(this.pending.timer);
    this.pending.reject(new Error(message));
    this.pending = null;
  }

  async request(type, fields = {}) {
    if (!this.child || this.state !== 'connected') throw new Error('Agent is not connected');
    if (this.pending) throw new Error('Another action is awaiting a response');
    const child = this.child;
    const id = randomUUID();
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.pending?.id === id) this.pending = null;
        this.trace('agent', 'action-timeout');
        reject(new Error('Action timed out; outcome may be unknown, do not automatically retry'));
      }, this.responseTimeout);
      this.pending = { id, resolve, reject, timer };
      const delay = Math.max(0, 1000 - (Date.now() - this.lastRequest));
      setTimeout(() => {
        if (this.child !== child || this.pending?.id !== id) return;
        this.lastRequest = Date.now();
        this.trace('agent', 'action-sent');
        child.stdin.write(`${JSON.stringify({ type: 'send', text: JSON.stringify({ type, id, ...fields }) })}\n`);
      }, delay);
    });
  }

  takeEvents() { return this.events.splice(0); }

  async close({ revoke = false } = {}) {
    const child = this.child || this.terminatingChild;
    const pairFile = this.persistentConfig?.pairFile || this.revocationFile;
    this.suspended = true;
    this.cancelRecovery();
    clearTimeout(this.revocationTimer);
    this.revocationTimer = null;
    this.state = 'closing';
    this.rejectPending('Connection ended; action outcome may be unknown');
    let markerError;
    if (revoke && pairFile) {
      // Persist revocation intent before shutting down the helper or making
      // any network call. A crash at either boundary cannot resurrect it.
      try {
        if (await pairFileStatus(pairFile) !== 'missing') await markRevocationPending(pairFile);
      } catch (error) { markerError = error; }
    }
    if (child && child.exitCode === null && !child.signalCode) {
      const closed = new Promise(resolve => {
        const timeout = setTimeout(() => { child.kill('SIGKILL'); this.fail(child); resolve(); }, this.terminationGrace);
        child.once('close', () => { clearTimeout(timeout); resolve(); });
      });
      if (this.child === child) child.stdin.write('{"type":"stop"}\n');
      await closed;
    }
    await this.processing;
    this.state = 'closed'; this.path = null;
    this.trace('agent', 'closed');
    this.expireTrace();
    if (revoke && pairFile) {
      this.suspended = false;
      if (markerError) throw markerError;
      // A pair may have finished writing just as its helper was stopped.
      if (await pairFileStatus(pairFile) !== 'missing') await this.revokePersistent({ pairFile });
      else this.revocationFile = null;
    }
  }
}
