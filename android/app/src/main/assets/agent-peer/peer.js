(() => {
  let peer, channel, timer, pathTimer, session, expires;
  const notify = value => window.agentNative.postMessage(JSON.stringify(value));
  const stop = () => {
    clearTimeout(timer);
    clearInterval(pathTimer);
    if (channel) channel.close();
    if (peer) peer.close();
    channel = peer = null;
  };
  const selectedPath = async () => {
    const stats = await peer.getStats();
    let pair;
    for (const report of stats.values()) if (report.type === 'transport' && report.selectedCandidatePairId) pair = stats.get(report.selectedCandidatePairId);
    if (!pair) pair = [...stats.values()].find(report => report.type === 'candidate-pair' && report.selected === true && report.state === 'succeeded');
    if (pair?.state !== 'succeeded') return 'unknown';
    const local = stats.get(pair.localCandidateId), remote = stats.get(pair.remoteCandidateId);
    const types = ['host', 'srflx', 'prflx', 'relay'];
    return !local || !remote || !types.includes(local.candidateType) || !types.includes(remote.candidateType) ? 'unknown' : local.candidateType === 'relay' || remote.candidateType === 'relay' ? 'relay' : 'direct';
  };
  const gather = connection => new Promise((resolve, reject) => {
    if (connection.iceGatheringState === 'complete') return resolve();
    const timeout = setTimeout(() => reject(new Error('gather timeout')), 20000);
    connection.addEventListener('icegatheringstatechange', () => {
      if (connection.iceGatheringState === 'complete') { clearTimeout(timeout); resolve(); }
    });
  });
  const bindChannel = (active, dataChannel) => {
    channel = dataChannel;
    channel.onopen = async () => {
      if (active !== peer || Date.now() >= expires) return;
      clearTimeout(timer);
      let path = await selectedPath().catch(() => 'unknown');
      if (active !== peer || channel.readyState !== 'open') return;
      notify({ type: 'open', session, path });
      pathTimer = setInterval(async () => {
        const next = await selectedPath().catch(() => 'unknown');
        if (active !== peer || channel.readyState !== 'open' || next === path) return;
        path = next;
        notify({ type: 'path', session, path });
      }, 3000);
    };
    channel.onmessage = event => {
      if (active !== peer || typeof event.data !== 'string' || event.data.length > 100000) return;
      notify({ type: 'request', data: event.data });
    };
    channel.onclose = () => { if (active === peer) notify({ type: 'ended', reason: 'closed' }); };
  };
  const initialize = (newSession, newExpires, stunUrl) => {
    stop();
    if (typeof newSession !== 'string' || !newSession || !Number.isSafeInteger(newExpires) || newExpires <= Date.now() || newExpires > Date.now() + 125000) throw new Error('invalid session');
    session = newSession; expires = newExpires;
    timer = setTimeout(() => { stop(); notify({ type: 'ended', reason: 'expired' }); }, Math.min(120000, expires - Date.now()));
    if (stunUrl && (typeof stunUrl !== 'string' || !/^stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?$/.test(stunUrl))) throw new Error('invalid STUN');
    peer = new RTCPeerConnection({ iceServers: stunUrl ? [{ urls: stunUrl }] : [] });
    const active = peer;
    peer.onconnectionstatechange = () => {
      if (active === peer && peer.connectionState === 'failed') { stop(); notify({ type: 'ended', reason: 'failed' }); }
    };
    return active;
  };
  window.tetherAgent = {
    async accept(offer, stunUrl) {
      try {
        if (offer.version !== 1 || offer.type !== 'offer' || typeof offer.session !== 'string' || !offer.session || !Number.isSafeInteger(offer.expires) || offer.expires <= Date.now() || offer.expires > Date.now() + 125000 || typeof offer.sdp !== 'string' || !offer.sdp.startsWith('v=0') || offer.sdp.length > 100000) throw new Error('invalid offer');
        const active = initialize(offer.session, offer.expires, stunUrl);
        peer.ondatachannel = event => {
          if (channel || event.channel.label !== 'tether-proof') { event.channel.close(); return; }
          bindChannel(active, event.channel);
        };
        await peer.setRemoteDescription({ type: 'offer', sdp: offer.sdp });
        await peer.setLocalDescription(await peer.createAnswer());
        await gather(peer);
        if (active !== peer || Date.now() >= expires) return;
        notify({ type: 'answer', version: 1, session, expires, sdp: peer.localDescription.sdp });
      } catch { stop(); notify({ type: 'ended', reason: 'negotiation failed' }); }
    },
    async create(newSession, newExpires, stunUrl, label = "tether-proof") {
      try {
        const active = initialize(newSession, newExpires, stunUrl);
        if (label !== 'tether-proof' && label !== 'tether-viewer') throw new Error('invalid channel');
        bindChannel(active, peer.createDataChannel(label));
        await peer.setLocalDescription(await peer.createOffer());
        await gather(peer);
        if (active === peer && Date.now() < expires) notify({ type: 'offer', version: 1, session, expires, sdp: peer.localDescription.sdp });
      } catch { stop(); notify({ type: 'ended', reason: 'negotiation failed' }); }
    },
    async applyAnswer(answer) {
      try {
        if (!peer || Date.now() >= expires || answer.version !== 1 || answer.type !== 'answer' || answer.session !== session || answer.expires !== expires || typeof answer.sdp !== 'string' || !answer.sdp.startsWith('v=0')) throw new Error('invalid answer');
        await peer.setRemoteDescription({ type: 'answer', sdp: answer.sdp });
      } catch { stop(); notify({ type: 'ended', reason: 'invalid answer' }); }
    },
    send(value) {
      if (!channel || channel.readyState !== 'open' || typeof value !== 'string' || value.length > 60000) return false;
      channel.send(value); return true;
    },
    sendViewer(value) {
      if (!channel || channel.label !== 'tether-viewer' || channel.readyState !== 'open' || typeof value !== 'string' || value.length > 60000) return false;
      // A pause notification must reach the guest even if a frame is already queued.
      if (channel.bufferedAmount > 120000) {
        try { const state = JSON.parse(value); if (state.type !== 'viewer_state' || state.paused !== true) return false; }
        catch { return false; }
      }
      channel.send(value); return true;
    },
    stop
  };
})();
