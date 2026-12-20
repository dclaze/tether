import { spawn } from 'node:child_process';
import { readFile, unlink } from 'node:fs/promises';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';

const joinScript = fileURLToPath(new URL('./agent-join.mjs', import.meta.url));

export class AgentPeerBridge {
  constructor({ start = spawn, responseTimeout = 60000 } = {}) {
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
  }

  status() { return { state: this.state, path: this.path }; }

  connect({ inviteFile, stun } = {}) {
    if (this.child) throw new Error('Already connecting or connected');
    if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
    const args = [joinScript, ...(inviteFile ? ['--invite-file', inviteFile] : ['--clipboard']), ...(stun ? [`--stun=${stun}`] : [])];
    this.launch(args);
    return this.status();
  }

  async createLink({ stun } = {}) {
    if (this.child) throw new Error('Already connecting or connected');
    if (stun && !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stun)) throw new Error('Invalid STUN server');
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.child) this.fail(this.child);
      }, 45000);
      this.linkPending = { resolve, reject, timer };
      try { this.launch([joinScript, '--create-link', ...(stun ? [`--stun=${stun}`] : [])]); }
      catch (error) { clearTimeout(timer); this.linkPending = null; reject(error); }
    });
  }

  launch(args) {
    const child = this.start(process.execPath, args, { stdio: ['pipe', 'pipe', 'ignore'], env: process.env });
    this.child = child;
    this.state = 'joining';
    this.path = null;
    this.events = [];
    const lines = createInterface({ input: child.stdout });
    lines.on('line', line => {
      this.processing = this.processing.then(() => this.receive(line, child)).catch(() => this.fail(child));
    });
    child.on('error', () => this.fail(child));
    child.on('close', () => { lines.close(); this.fail(child); });
    child.stdin.on('error', () => this.fail(child));
  }

  async receive(line, child) {
    if (this.child !== child || line.length > 4096) return;
    const event = JSON.parse(line);
    if (this.state === 'closing' && event.type !== 'closed' && event.type !== 'failed') return;
    if (event.type === 'invitation' && this.linkPending) {
      const url = new URL(event.link);
      if (url.protocol !== 'https:' || url.search || !url.pathname.endsWith('/connect') || !/^#invite=[A-Za-z0-9_-]+$/.test(url.hash)
          || !Number.isSafeInteger(event.expiresAt) || event.expiresAt <= Date.now() || event.expiresAt > Date.now() + 125000) throw new Error('Invalid link');
      const pending = this.linkPending; this.linkPending = null;
      clearTimeout(pending.timer);
      this.state = 'awaiting-owner-approval';
      pending.resolve({ state: this.state, link: event.link, expiresAt: event.expiresAt });
    } else if (event.type === 'joining' || event.type === 'awaiting-owner-approval' || event.type === 'answer-sent') {
      if (this.state !== 'connected') this.state = event.type;
    } else if (event.type === 'open') {
      this.state = 'connected';
      this.path = ['direct', 'relay', 'unknown'].includes(event.path) ? event.path : 'unknown';
    } else if (event.type === 'message' && typeof event.path === 'string') {
      const raw = await readFile(event.path, 'utf8');
      await unlink(event.path).catch(() => {});
      if (this.child !== child || raw.length > 100000) return;
      const message = JSON.parse(raw);
      if (message.type === 'result' && this.pending?.id === message.id && typeof message.allowed === 'boolean') {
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
      this.fail(child);
    }
  }

  fail(child) {
    if (this.child !== child) return;
    this.child = null;
    this.state = 'closed';
    this.path = null;
    if (this.linkPending) {
      clearTimeout(this.linkPending.timer);
      this.linkPending.reject(new Error('Connection ended before an invitation was created'));
      this.linkPending = null;
    }
    if (this.pending) {
      clearTimeout(this.pending.timer);
      this.pending.reject(new Error('Connection ended; action outcome may be unknown'));
      this.pending = null;
    }
    if (child.exitCode === null) child.kill();
  }

  async request(type, fields = {}) {
    if (!this.child || this.state !== 'connected') throw new Error('Agent is not connected');
    if (this.pending) throw new Error('Another action is awaiting a response');
    const child = this.child;
    const id = randomUUID();
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.pending?.id === id) this.pending = null;
        reject(new Error('Action timed out; outcome may be unknown, do not automatically retry'));
      }, this.responseTimeout);
      this.pending = { id, resolve, reject, timer };
      const delay = Math.max(0, 1000 - (Date.now() - this.lastRequest));
      setTimeout(() => {
        if (this.child !== child || this.pending?.id !== id) return;
        this.lastRequest = Date.now();
        child.stdin.write(`${JSON.stringify({ type: 'send', text: JSON.stringify({ type, id, ...fields }) })}\n`);
      }, delay);
    });
  }

  takeEvents() { return this.events.splice(0); }

  async close() {
    const child = this.child;
    if (!child) return;
    this.state = 'closing';
    if (this.pending) {
      clearTimeout(this.pending.timer);
      this.pending.reject(new Error('Connection ended; action outcome may be unknown'));
      this.pending = null;
    }
    child.stdin.write('{"type":"stop"}\n');
    if (child.exitCode !== null) return;
    await new Promise(resolve => {
      const timeout = setTimeout(() => { child.kill('SIGKILL'); this.fail(child); resolve(); }, 5000);
      child.once('close', () => { clearTimeout(timeout); resolve(); });
    });
  }
}
