import { openSignal, sealSignal } from './signal-crypto.mjs';

const RELAY = 'https://8jnduecwz1.execute-api.us-east-1.amazonaws.com';
const STUN = 'stun:stun.l.google.com:19302';
const byId = id => document.getElementById(id);
const ui = Object.fromEntries(['join','join-form','name','invite','session','status','leave','participants','surface','frame','waiting','pointers','request','controls','typing','text','send-text','error'].map(id => [id, byId(id)]));
const token = (value, size) => typeof value === 'string' && new RegExp(`^[A-Za-z0-9_-]{${size}}$`).test(value);
const printable = (value, max) => typeof value === 'string' && value.length > 0 && value.length <= max && !/[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/.test(value);
const coord = value => Number.isFinite(value) && value >= 0 && value <= 1;
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
let peer, channel, abort, generation = 0, frameEpoch = 0, state, sequence = 0, position = { x:.5,y:.5 }, lastInput = 0, ping;

function parse(raw) {
  if (raw.length > 4096) throw Error('Invalid viewer invitation');
  const value = JSON.parse(raw);
  if (!value || Object.keys(value).sort().join(',') !== 'expiresAt,id,inviteToken,key,origin,role'
    || value.role !== 'viewer' || value.origin.replace(/\/$/, '') !== RELAY || !token(value.id,22) || !token(value.inviteToken,43) || !token(value.key,43)
    || !Number.isSafeInteger(value.expiresAt) || value.expiresAt <= Date.now() || value.expiresAt > Date.now()+125000) throw Error('Invalid or expired viewer invitation');
  return value;
}
function stop(message) {
  generation++;
  abort?.abort(); abort = null;
  if (channel?.readyState === 'open') { try {channel.send(JSON.stringify({type:'leave'}));} catch {} }
  if (channel) {channel.onclose=null;channel.close();channel=null;}
  if (peer) {peer.onconnectionstatechange=null;peer.close();peer=null;}
  state=null;sequence=0;frameEpoch++;ping=null;ui.frame.removeAttribute('src');ui.frame.hidden=true;ui.waiting.hidden=false;
  ui.session.hidden=true;ui.join.hidden=false;ui.invite.value='';ui.participants.replaceChildren();
  ui.error.hidden=!message;ui.error.textContent=message||'';ui.text.value='';
}
async function request(invite, suffix, method, credential, body, signal) {
  const response = await fetch(`${RELAY}/v1/rooms/${invite.id}/${suffix}`,{
    method,redirect:'error',cache:'no-store',credentials:'omit',referrerPolicy:'no-referrer',signal,
    headers:{Authorization:`Bearer ${credential}`,...(body?{'Content-Type':'application/json'}:{})},
    ...(body?{body:JSON.stringify(body)}:{})
  });
  if(response.status===429) {const error=Error('Busy');error.throttled=true;throw error;}
  if(!response.ok) throw Error('Invitation is no longer available');
  const reader=response.body.getReader();let size=0;const chunks=[];
  try {for(;;){const {value,done}=await reader.read();if(done)break;if((size+=value.length)>20000)throw Error('Invalid response');chunks.push(value);}}
  finally{reader.releaseLock();}
  const result=new Uint8Array(size);let offset=0;for(const chunk of chunks){result.set(chunk,offset);offset+=chunk.length;}
  return JSON.parse(new TextDecoder().decode(result));
}
function send(value) {
  if(channel?.readyState!=='open'||channel.bufferedAmount>65536)return false;
  const raw=JSON.stringify(value);if(raw.length>4096)return false;channel.send(raw);return true;
}
function setStatus() {
  if(!state)return;
  ui.status.textContent=state.paused?'Host paused sharing':state.allowed?'Control allowed':'View only';
  ui.request.hidden=state.allowed;ui.request.disabled=state.requested;ui.request.textContent=state.requested?'Control requested':'Request control';
  ui.controls.hidden=!state.allowed||!state.browserControlAvailable||state.paused;
  ui.typing.hidden=state.controlSurface!=='browser';
  ui.participants.replaceChildren();
  for(const participant of state.participants){
    const icon=document.createElement('span');icon.className='person';icon.title=participant.name;icon.textContent=Array.from(participant.name)[0]?.toUpperCase()||'?';
    if(/^#[0-9a-f]{6}$/i.test(participant.color))icon.style.backgroundColor=participant.color;
    ui.participants.append(icon);
  }
}
function imageRect(){
  const box=ui.frame.getBoundingClientRect(), iw=ui.frame.naturalWidth, ih=ui.frame.naturalHeight;
  if(!iw||!ih||!box.width||!box.height)return null;
  const scale=Math.min(box.width/iw,box.height/ih);
  const width=iw*scale,height=ih*scale;
  return {left:box.left+(box.width-width)/2,top:box.top+(box.height-height)/2,width,height};
}
function draw(){
  const canvas=ui.pointers, scale=devicePixelRatio||1, rect=ui.surface.getBoundingClientRect();
  canvas.width=Math.max(1,rect.width*scale);canvas.height=Math.max(1,rect.height*scale);
  const ctx=canvas.getContext('2d');ctx.scale(scale,scale);
  if(ui.frame.hidden)return;
  const img=imageRect();
  if(!img)return;
  const mark=(pointer,color,radius,stroke)=>{if(!coord(pointer?.x)||!coord(pointer?.y))return;ctx.beginPath();ctx.arc(img.left-rect.left+pointer.x*img.width,img.top-rect.top+pointer.y*img.height,radius,0,Math.PI*2);ctx.fillStyle=color;ctx.strokeStyle=color;ctx.lineWidth=3;stroke?ctx.stroke():ctx.fill();};
  for(const p of state?.participants||[]) if(p.id!==state.participantId)mark(p.pointer,/^#[0-9a-f]{6}$/i.test(p.color)?p.color:'#167c63',6,false);
  if(ping)mark(ping,'#167c63',17,true);
}
function validJPEGDimensions(image, width, height) {
  let bytes;
  try { bytes = Uint8Array.from(atob(image.slice('data:image/jpeg;base64,'.length)), c => c.charCodeAt(0)); }
  catch { return false; }
  if (bytes.length < 4 || bytes.length > 40000 || bytes[0] !== 255 || bytes[1] !== 216 || bytes.at(-2) !== 255 || bytes.at(-1) !== 217) return false;
  for (let i=2; i+4<bytes.length;) {
    if (bytes[i++] !== 255) return false;
    while (bytes[i] === 255) i++;
    const marker=bytes[i++];
    if (marker===217 || marker===218) return false;
    const length=(bytes[i]<<8)|bytes[i+1];
    if(length<2||i+length>bytes.length)return false;
    if ([192,193,194].includes(marker)) {
      if(length<8)return false;
      return ((bytes[i+3]<<8)|bytes[i+4])===height && ((bytes[i+5]<<8)|bytes[i+6])===width;
    }
    i+=length;
  }
  return false;
}
function message(raw){
  if(typeof raw!=='string'||raw.length>=60000)return;
  let value;try{value=JSON.parse(raw);}catch{return;}
  if(value.type==='viewer_state'){
    if(!token(value.participantId,22)||typeof value.allowed!=='boolean'||typeof value.requested!=='boolean'||!Array.isArray(value.participants)||value.participants.length>8
      ||!value.participants.every(p=>p&&token(p.id,22)&&printable(p.name,48)&&typeof p.allowed==='boolean'&&typeof p.requested==='boolean')
      ||new Set(value.participants.map(p=>p.id)).size!==value.participants.length
      ||!value.participants.some(p=>p.id===value.participantId&&p.allowed===value.allowed&&p.requested===value.requested))return;
    if(state&&state.participantId!==value.participantId){stop('Viewer identity changed');return;}
    state=value;
    if(state.paused){frameEpoch++;ui.frame.hidden=true;ui.frame.removeAttribute('src');ui.waiting.hidden=false;}
    setStatus();draw();
  }else if(value.type==='frame'&&state&&!state.paused&&Number.isSafeInteger(value.sequence)&&value.sequence>sequence
    &&Number.isInteger(value.width)&&value.width>0&&value.width<=700&&Number.isInteger(value.height)&&value.height>0&&value.height<=700
    &&typeof value.image==='string'&&value.image.length<=53360&&/^data:image\/jpeg;base64,[A-Za-z0-9+/]+={0,2}$/.test(value.image)&&validJPEGDimensions(value.image,value.width,value.height)){
    const pic=new Image();const expected=generation,expectedFrame=frameEpoch,seq=value.sequence;
    pic.onload=()=>{if(expected!==generation||expectedFrame!==frameEpoch||!state||state.paused||seq<=sequence||pic.naturalWidth!==value.width||pic.naturalHeight!==value.height)return;
      sequence=seq;ui.frame.src=value.image;ui.frame.hidden=false;ui.waiting.hidden=true;requestAnimationFrame(draw);};
    pic.src=value.image;
  }else if(value.type==='ended'){stop('The host ended sharing.');}
}
function pointer(action,extra={}){
  const now=performance.now();if(!state||state.paused||!sequence||ui.frame.hidden||now-lastInput<(action==='move'?100:250))return;
  if(!['move','tap'].includes(action)&&(!state.allowed||!state.browserControlAvailable))return;
  if(['type','key'].includes(action)&&state.controlSurface!=='browser')return;
  if(action==='type'&&!printable(extra.text,200))return;
  lastInput=now;send({type:'pointer',action,...position,frameSequence:sequence,...extra});
}
function locate(event){
  const rect=imageRect();
  if(!rect)return false;
  const x=(event.clientX-rect.left)/rect.width,y=(event.clientY-rect.top)/rect.height;
  if(!coord(x)||!coord(y))return false;
  position={x,y};return true;
}
ui.frame.addEventListener('pointermove',event=>{if(locate(event))pointer('move');});
ui.frame.addEventListener('click',event=>{if(!locate(event))return;pointer('tap');ping={...position};draw();setTimeout(()=>{ping=null;draw();},650);});
ui.request.onclick=()=>{if(state&&!state.allowed&&!state.requested)send({type:'request_control'});};
for(const button of document.querySelectorAll('[data-scroll]'))button.onclick=()=>pointer('scroll',{deltaX:0,deltaY:Number(button.dataset.scroll)});
for(const button of document.querySelectorAll('[data-key]'))button.onclick=()=>pointer('key',{key:button.dataset.key});
ui['send-text'].onclick=()=>{pointer('type',{text:ui.text.value});ui.text.value='';};
ui.leave.onclick=()=>stop();
window.addEventListener('resize',draw);
window.addEventListener('pagehide',()=>stop());
document.addEventListener('visibilitychange',()=>{if(document.hidden&&peer)stop();});
ui['join-form'].onsubmit=async event=>{
  event.preventDefault();let invite,name=ui.name.value.trim();
  try{if(!printable(name,48))throw Error('Enter your name');invite=parse(ui.invite.value);}catch{ui.error.hidden=false;ui.error.textContent='This is not a valid viewer invitation.';return;}
  stop();const attempt=generation;abort=new AbortController();const signal=abort.signal;
  ui.join.hidden=true;ui.session.hidden=false;ui.status.textContent='Joining…';
  try{
    const joined=await request(invite,'join','POST',invite.inviteToken,{},signal);
    if(!token(joined.peerToken,43))throw Error('Invalid join');
    let offer,throttles=0;ui.status.textContent='Waiting for host approval…';
    while(Date.now()<invite.expiresAt&&!signal.aborted){
      try{
        const room=await request(invite,'state?after=0','GET',joined.peerToken,null,signal);
        throttles=0;
        if(room.expiresAt!==invite.expiresAt||!Array.isArray(room.messages)||room.messages.length>1)throw Error('Invalid signaling state');
        if(room.messages.length){const msg=room.messages[0];if(!room.approved||msg.type!=='offer'||msg.seq!==1)throw Error('Unapproved offer');
          offer=await openSignal(invite.key,{session:invite.id,expires:invite.expiresAt,type:'offer',iv:msg.iv,ciphertext:msg.ciphertext});break;}
      }catch(error){if(!error.throttled||++throttles>4)throw error;await sleep(4000*throttles);continue;}
      await sleep(3500+Math.random()*400);
    }
    if(!offer||generation!==attempt)throw Error('Expired invitation');
    ui.status.textContent='Connecting directly…';
    const connection=peer=new RTCPeerConnection({iceServers:[{urls:STUN}]});
    connection.onconnectionstatechange=()=>{if(generation===attempt&&['failed','closed'].includes(connection.connectionState))stop('The viewer connection ended.');};
    connection.ondatachannel=event=>{
      if(event.channel.label!=='tether-viewer'||channel){event.channel.close();return;}
      channel=event.channel;
      channel.onopen=()=>{if(generation===attempt){ui.status.textContent='Connected · waiting for the host';send({type:'viewer_hello',name});}};
      channel.onmessage=event=>{if(generation===attempt)message(event.data);};
      channel.onclose=()=>{if(generation===attempt)stop('The host ended sharing.');};
    };
    await connection.setRemoteDescription({type:'offer',sdp:offer.sdp});
    await connection.setLocalDescription(await connection.createAnswer());
    if(connection.iceGatheringState!=='complete')await new Promise((resolve,reject)=>{
      const timeout=setTimeout(()=>reject(Error('ICE timeout')),15000);
      const callback=()=>{if(connection.iceGatheringState==='complete'){clearTimeout(timeout);connection.removeEventListener('icegatheringstatechange',callback);resolve();}};
      connection.addEventListener('icegatheringstatechange',callback);callback();
    });
    if(generation!==attempt)return;
    const answer=await sealSignal(invite.key,{version:1,type:'answer',session:invite.id,expires:invite.expiresAt,sdp:connection.localDescription.sdp});
    await request(invite,'messages','POST',joined.peerToken,answer,signal);
    setTimeout(()=>{if(generation===attempt&&channel?.readyState!=='open')stop('The viewer connection could not be established.');},Math.max(0,invite.expiresAt-Date.now()));
  }catch(error){if(generation===attempt)stop('Could not connect. Ask the host for a fresh viewer invitation.');}
};
function receiveFragmentInvitation(){
  if(!location.hash.startsWith('#invite='))return;
  const fragment=location.hash.slice(8);
  history.replaceState(null,'',location.pathname+location.search);
  stop();
  try{
    if(fragment.length>5500)throw Error('Invalid invitation');
    const value=fragment.replace(/-/g,'+').replace(/_/g,'/');
    const raw=atob(value+'='.repeat((4-value.length%4)%4));
    const invitation=new TextDecoder('utf-8',{fatal:true}).decode(Uint8Array.from(raw,c=>c.charCodeAt(0)));
    parse(invitation);
    ui.invite.value=invitation;
  }catch{
    ui.error.hidden=false;
    ui.error.textContent='This is not a valid viewer invitation.';
  }
}
window.addEventListener('hashchange',receiveFragmentInvitation);
receiveFragmentInvitation();
