const $ = id => document.getElementById(id);
const sessionId = location.pathname.split('/').pop();
let invite = new URLSearchParams(location.hash.slice(1)).get('token');
let participantToken, participantId, cursor = 0, renderedSequence = 0, loadingSequence = 0;
let members = [], ended = false, nextMove = 0, nextScroll = 0;
let anchor = { x: .5, y: .5 };
const hasControl = () => members.some(member => member.id === participantId && member.allowed);
const pointerElements = new Map();

async function api(action, { token = participantToken, method = 'GET', data } = {}) {
  const response = await fetch(`/v1/sessions/${sessionId}/${action}`, {
    method, headers: { Authorization: `Bearer ${token}`, ...(data ? { 'Content-Type': 'application/json' } : {}) },
    ...(data ? { body: JSON.stringify(data) } : {}), cache: 'no-store'
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    throw Object.assign(new Error(detail.error || 'Connection failed'), { status: response.status });
  }
  return response.json();
}

function showFrame(frame) {
  if (!frame || frame.sequence <= loadingSequence) return;
  loadingSequence = frame.sequence;
  const image = new Image();
  image.onload = () => {
    if (frame.sequence < renderedSequence || ended) return;
    $('frame').src = image.src;
    renderedSequence = frame.sequence;
    $('surface').hidden = false;
    $('waiting').hidden = true;
  };
  image.onerror = () => { if (loadingSequence === frame.sequence) loadingSequence = renderedSequence; };
  image.src = frame.image;
}

function place(element, x, y) {
  element.style.left = `${x * 100}%`;
  element.style.top = `${y * 100}%`;
}

function renderMembers(participants) {
  $('participants').replaceChildren();
  for (const member of participants) {
    const avatar = document.createElement('span');
    avatar.className = 'avatar' + (member.online === false ? ' offline' : '');
    const initial = document.createElement('span');
    initial.className = 'initial';
    initial.style.backgroundColor = member.color;
    initial.textContent = member.name[0].toLocaleUpperCase();
    const name = document.createElement('span');
    name.textContent = member.name + (member.id === participantId ? ' (you)' : '');
    avatar.append(initial, name);
    $('participants').append(avatar);
    if (member.pointer && member.id !== participantId) {
      let pair = pointerElements.get(member.id);
      if (!pair) {
        const dot = document.createElement('span');
        dot.className = 'pointer';
        const label = document.createElement('span');
        label.className = 'pointer-label';
        $('pointers').append(dot, label);
        pair = { dot, label };
        pointerElements.set(member.id, pair);
      }
      pair.dot.style.backgroundColor = pair.label.style.backgroundColor = member.color;
      pair.label.textContent = member.name;
      place(pair.dot, member.pointer.x, member.pointer.y);
      place(pair.label, member.pointer.x, member.pointer.y);
    }
  }
  for (const [id, pair] of pointerElements) {
    if (!participants.some(member => member.id === id && member.pointer)) {
      pair.dot.remove();
      pair.label.remove();
      pointerElements.delete(id);
    }
  }
  const own = participants.find(member => member.id === participantId);
  $('mode').textContent = own?.allowed ? 'Control granted' : own?.requested ? 'Control requested' : 'View only';
  $('hint').textContent = own?.allowed ? 'Tap the page to interact with the host’s browser.' : 'Tap the page to point something out.';
  $('control-tools').hidden = !own?.allowed;
  if (!own?.allowed) $('type-text').value = '';
  $('request-control').disabled = own?.allowed || own?.requested || ended;
  $('request-control').textContent = own?.allowed ? 'Control granted' : own?.requested ? 'Requested' : 'Request control';
}

function ping(event) {
  const member = members.find(member => member.id === event.participantId);
  if (!member || event.action !== 'tap') return;
  const marker = document.createElement('span');
  marker.className = 'ping';
  marker.style.borderColor = member.color;
  place(marker, event.x, event.y);
  $('pointers').append(marker);
  setTimeout(() => marker.remove(), 900);
}

function endSession() {
  ended = true;
  $('status').textContent = 'Session ended';
  $('waiting').textContent = 'The host ended sharing or the session expired.';
  $('waiting').hidden = false;
  $('surface').hidden = true;
  $('frame').removeAttribute('src');
  $('pointers').replaceChildren();
  $('participants').replaceChildren();
  $('request-control').disabled = true;
  $('hint').textContent = '';
  $('control-tools').hidden = true;
  $('type-text').value = '';
  $('mode').textContent = 'Disconnected';
  participantToken = invite = null;
}

async function poll() {
  if (ended) return;
  try {
    const state = await api(`state?after=${cursor}`);
    $('host-name').textContent = state.hostName + '’s browser';
    $('status').textContent = 'Live';
    members = state.participants;
    showFrame(state.frame);
    renderMembers(members);
    for (const event of state.events) ping(event);
    cursor = state.cursor;
  } catch (error) {
    if ([401, 403, 404].includes(error.status)) return endSession();
    $('status').textContent = 'Reconnecting…';
    $('surface').hidden = true;
    $('frame').removeAttribute('src');
    $('waiting').textContent = 'Reconnecting to the host…';
    $('waiting').hidden = false;
    renderedSequence = loadingSequence = 0;
    $('request-control').disabled = true;
    $('control-tools').hidden = true;
    $('type-text').value = '';
  }
  if (!ended) setTimeout(poll, 450);
}

$('join-form').addEventListener('submit', async event => {
  event.preventDefault();
  const button = event.currentTarget.querySelector('button');
  button.disabled = true;
  $('join-error').textContent = '';
  try {
    if (!invite) throw new Error('Open the invitation link to join.');
    const joined = await api('join', { token: invite, method: 'POST', data: { name: $('name').value.trim() } });
    participantToken = joined.participantToken;
    participantId = joined.participantId;
    invite = null;
    history.replaceState(null, '', location.pathname);
    $('join').hidden = true;
    $('session').hidden = false;
    poll();
  } catch (error) {
    $('join-error').textContent = error.message;
    button.disabled = false;
  }
});
$('request-control').addEventListener('click', async () => {
  $('request-control').disabled = true;
  try { await api('request-control', { method: 'POST', data: {} }); }
  catch { $('request-control').disabled = false; }
});

function sendPointer(event, action) {
  if (ended || !renderedSequence) return;
  if (action === 'move') {
    if (event.pointerType === 'touch' || performance.now() < nextMove) return;
    nextMove = performance.now() + 120;
  }
  const rect = $('frame').getBoundingClientRect();
  const x = Math.min(1, Math.max(0, (event.clientX - rect.left) / rect.width));
  const y = Math.min(1, Math.max(0, (event.clientY - rect.top) / rect.height));
  anchor = { x, y };
  api('pointer', { method: 'POST', data: { x, y, action, frameSequence: renderedSequence } }).catch(() => {});
}
$('frame').addEventListener('pointermove', event => sendPointer(event, 'move'));
$('frame').addEventListener('click', event => sendPointer(event, 'tap'));
async function sendControl(action, details) {
  if (!hasControl() || ended || !renderedSequence) return;
  try {
    await api('pointer', { method: 'POST', data: { ...anchor, action, frameSequence: renderedSequence, ...details } });
    return true;
  } catch {
    $('hint').textContent = 'Control action could not be delivered.';
  }
}
$('frame').addEventListener('wheel', event => {
  if (!hasControl()) return;
  event.preventDefault();
  if (performance.now() < nextScroll) return;
  nextScroll = performance.now() + 140;
  const scale = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? 500 : 1;
  const clamp = value => Math.max(-1000, Math.min(1000, value * scale));
  sendControl('scroll', { deltaX: clamp(event.deltaX), deltaY: clamp(event.deltaY) });
}, { passive: false });
$('scroll-up').addEventListener('click', () => sendControl('scroll', { deltaX: 0, deltaY: -400 }));
$('scroll-down').addEventListener('click', () => sendControl('scroll', { deltaX: 0, deltaY: 400 }));
$('type-form').addEventListener('submit', async event => {
  event.preventDefault();
  const text = $('type-text').value;
  if (text && await sendControl('type', { text })) $('type-text').value = '';
});
$('backspace').addEventListener('click', () => sendControl('key', { key: 'Backspace' }));
$('enter').addEventListener('click', () => sendControl('key', { key: 'Enter' }));
if (!invite) $('join-error').textContent = 'Open the invitation link to join.';
