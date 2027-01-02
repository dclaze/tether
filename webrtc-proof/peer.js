const MAX_SIGNAL = 100_000;
const MAX_MESSAGE = 100000;
const elements = Object.fromEntries(['offer', 'review', 'identity', 'approve', 'copy', 'message', 'send', 'stop', 'status'].map(name => [name, document.getElementById(name)]));
let connection, channel, reviewed, answer, expiryTimer;

function close(reason) {
  clearTimeout(expiryTimer);
  if (channel) channel.close();
  if (connection) connection.close();
  channel = connection = reviewed = answer = undefined;
  elements.approve.disabled = elements.copy.disabled = elements.send.disabled = true;
  elements.offer.value = '';
  elements.status.textContent = reason;
}

function checkSignal(signal, type, session) {
  if (!signal || signal.version !== 1 || signal.type !== type || typeof signal.session !== 'string' || !signal.session || signal.session.length > 160 || signal.session !== session || !Number.isSafeInteger(signal.expires) || signal.expires <= Date.now() || signal.expires > Date.now() + 605_000 || typeof signal.sdp !== 'string' || signal.sdp.length > MAX_SIGNAL || !signal.sdp.startsWith('v=0')) throw new Error('Invalid, expired, or mismatched signal');
}

function armExpiry(expires) {
  clearTimeout(expiryTimer);
  expiryTimer = setTimeout(() => close('Session expired'), Math.min(600_000, Math.max(0, expires - Date.now())));
}

async function gather(peer) {
  if (peer.iceGatheringState === 'complete') return;
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('ICE gathering timed out')), 10000);
    peer.addEventListener('icegatheringstatechange', () => {
      if (peer.iceGatheringState === 'complete') { clearTimeout(timeout); resolve(); }
    });
  });
}

async function pathType() {
  const stats = await connection.getStats();
  let pair;
  for (const report of stats.values()) {
    if (report.type === 'transport' && report.selectedCandidatePairId) pair = stats.get(report.selectedCandidatePairId);
  }
  if (!pair) for (const report of stats.values()) if (report.type === 'candidate-pair' && report.nominated && report.state === 'succeeded') pair = report;
  const local = pair && stats.get(pair.localCandidateId);
  const remote = pair && stats.get(pair.remoteCandidateId);
  if (!local || !remote) return 'unknown';
  return local.candidateType === 'relay' || remote.candidateType === 'relay' ? 'relay' : 'direct';
}

function bindChannel(dataChannel) {
  channel = dataChannel;
  channel.onopen = async () => {
    if (!reviewed || reviewed.expires <= Date.now()) return close('Session expired');
    clearTimeout(expiryTimer);
    const path = await pathType().catch(() => 'unknown');
    elements.send.disabled = false;
    elements.status.textContent = `Connected; selected path: ${path}`;
    window.proofEvents?.({ type: 'open', path });
  };
  channel.onmessage = event => {
    if (typeof event.data !== 'string' || event.data.length > MAX_MESSAGE) return close('Invalid message');
    elements.status.textContent = `Received: ${event.data}`;
    window.proofEvents?.({ type: 'message', text: event.data });
  };
  channel.onclose = () => { elements.send.disabled = true; elements.status.textContent = 'Connection ended'; window.proofEvents?.({ type: 'closed' }); };
}

function newPeer(signal, stunUrl) {
  reviewed = signal;
  armExpiry(signal.expires);
  if (stunUrl && (typeof stunUrl !== 'string' || !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stunUrl))) throw new Error('Invalid STUN server');
  connection = new RTCPeerConnection({ iceServers: stunUrl ? [{ urls: stunUrl }] : [] });
  connection.ondatachannel = event => bindChannel(event.channel);
  connection.onconnectionstatechange = () => {
    if (connection && ['failed', 'closed'].includes(connection.connectionState)) close('Connection ended');
  };
  return connection;
}

window.proof = {
  async createOffer(session) {
    if (!session || session.length > 160) throw new Error('Thread ID required');
    close('Creating offer');
    const signal = { version: 1, type: 'offer', session, expires: Date.now() + 120_000 };
    const peer = newPeer(signal);
    bindChannel(peer.createDataChannel('tether-proof'));
    await peer.setLocalDescription(await peer.createOffer());
    await gather(peer);
    return { ...signal, sdp: peer.localDescription.sdp };
  },
  async acceptAnswer(signal) {
    if (!connection || !reviewed) throw new Error('No pending offer');
    checkSignal(signal, 'answer', reviewed.session);
    if (signal.expires !== reviewed.expires) throw new Error('Answer expiry mismatch');
    await connection.setRemoteDescription({ type: 'answer', sdp: signal.sdp });
  },
  async answerOffer(signal, stunUrl) {
    close('Preparing answer');
    checkSignal(signal, 'offer', signal.session);
    const peer = newPeer(signal, stunUrl);
    await peer.setRemoteDescription({ type: 'offer', sdp: signal.sdp });
    await peer.setLocalDescription(await peer.createAnswer());
    await gather(peer);
    return { version: 1, type: 'answer', session: signal.session, expires: signal.expires, sdp: peer.localDescription.sdp };
  },
  async sendSurface({id, source}, authorized) {
    const owner = channel, deadline = performance.now() + 20000;
    for (let offset = 0; offset < source.length; offset += 12000) {
      while (owner?.bufferedAmount > 262144 && performance.now() < deadline && owner === channel && authorized())
        await new Promise(resolve => setTimeout(resolve, 20));
      if (!authorized() || owner !== channel || performance.now() >= deadline) throw new Error('Transfer interrupted');
      this.send(JSON.stringify({type:'render_part', id, offset, part:source.slice(offset, offset + 12000),
        last:offset + 12000 >= source.length}));
    }
  },
  send(text) {
    if (!reviewed || channel?.readyState !== 'open' || typeof text !== 'string' || !text || text.length > MAX_MESSAGE) throw new Error('Connection unavailable or invalid message');
    channel.send(text);
  },
  stop() { close('Stopped'); }
};

elements.review.onclick = () => {
  const raw = elements.offer.value;
  close('Reviewing request');
  try {
    if (raw.length > MAX_SIGNAL) throw new Error('Signal too large');
    const signal = JSON.parse(raw);
    checkSignal(signal, 'offer', signal.session);
    reviewed = signal;
    elements.identity.textContent = `Approval allows a two-way text channel until ${new Date(signal.expires).toLocaleTimeString()}.`;
    elements.approve.disabled = false;
  } catch { elements.identity.textContent = 'Invalid, expired, or mismatched request.'; }
};

elements.approve.onclick = async () => {
  try {
    const signal = reviewed;
    checkSignal(signal, 'offer', signal.session);
    elements.approve.disabled = true;
    elements.offer.value = '';
    const peer = newPeer(signal);
    await peer.setRemoteDescription({ type: 'offer', sdp: signal.sdp });
    await peer.setLocalDescription(await peer.createAnswer());
    await gather(peer);
    answer = JSON.stringify({ version: 1, type: 'answer', session: signal.session, expires: signal.expires, sdp: peer.localDescription.sdp });
    elements.copy.disabled = false;
    elements.status.textContent = 'Approved. Copy the private answer to the agent.';
  } catch { close('Could not approve request'); }
};
elements.copy.onclick = async () => { try { await navigator.clipboard.writeText(answer); elements.status.textContent = 'Private answer copied'; } catch { elements.status.textContent = 'Clipboard unavailable'; } };
elements.send.onclick = () => { try { window.proof.send(elements.message.value); elements.message.value = ''; } catch { elements.status.textContent = 'Message not sent'; } };
elements.stop.onclick = () => close('Stopped');
window.addEventListener('pagehide', () => close('Stopped'));
