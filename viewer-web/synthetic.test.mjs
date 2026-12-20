import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile, writeFile, rm } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { sealSignal, openSignal } from '../webrtc-proof/signal-crypto.mjs';

const require = createRequire(import.meta.url);
const { chromium } = require('playwright-core');
const root = dirname(fileURLToPath(import.meta.url));
const relay = 'https://8jnduecwz1.execute-api.us-east-1.amazonaws.com';
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const nativeInvite = process.env.TETHER_NATIVE_VIEWER_INVITE;
const native = Boolean(nativeInvite);
const participantId = 'p'.repeat(22);
let room, browser, server, host, guest;
const key = Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString('base64url');

async function waitFor(check, label, timeout = 30000) {
  const deadline = Date.now()+timeout;
  while(Date.now()<deadline){const value=await check();if(value)return value;await sleep(200);}
  throw Error(label);
}
async function request(method,path,token,body){
  const result=await fetch(relay+'/v1/rooms'+path,{method,redirect:'error',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body?{'Content-Type':'application/json'}:{})},...(body?{body:JSON.stringify(body)}:{})});
  if(!result.ok)throw Error('Relay fixture HTTP '+result.status);
  return result.json();
}
async function pollRoom(check){
  const deadline=room.expiresAt;
  while(Date.now()<deadline){
    try{const state=await request('GET','/'+room.id+'/state?after=0',room.hostToken);const value=check(state);if(value)return value;}
    catch(error){if(!error.message.includes('429'))throw error;}
    await sleep(3500);
  }
  throw Error('Synthetic room expired');
}
async function main(){
  server=createServer(async(req,res)=>{
    const path=req.url==='/'?'index.html':req.url.slice(1);
    if(path==='host.html'){res.writeHead(200,{'Content-Type':'text/html'}).end('<!doctype html><html><body><canvas width="360" height="520"></canvas></body></html>');return;}
    if(!['index.html','viewer.css','viewer.mjs','signal-crypto.mjs'].includes(path)){res.writeHead(404).end();return;}
    res.writeHead(200,{'Content-Type':path.endsWith('.html')?'text/html':path.endsWith('.css')?'text/css':'text/javascript','Cache-Control':'no-store'}).end(await readFile(join(root,path)));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const base='http://127.0.0.1:'+server.address().port;
  browser=await chromium.launch({headless:true,executablePath:process.env.CHROMIUM_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
  host=await browser.newPage();
  await host.goto(base+'/host.html');
  guest=native?null:await browser.newPage({viewport:{width:390,height:844},isMobile:true,hasTouch:true});
  if(guest){
    await guest.goto(base);
    assert.equal(await guest.locator('#session').isVisible(),false);
    await guest.locator('#name').fill('Synthetic viewer');
  }
  room=await request('POST','',null,{});
  const invite={role:'viewer',origin:relay,id:room.id,inviteToken:room.inviteToken,key,expiresAt:room.expiresAt};
  if(native) {
    await writeFile(nativeInvite,JSON.stringify(invite),{mode:0o600,flag:"wx"});
    console.log('Synthetic native invite ready; waiting for guest.');
  } else {
    await guest.locator('#invite').fill(JSON.stringify(invite));
    await guest.getByRole('button',{name:'Join view-only'}).click();
  }
  await pollRoom(state=>state.joined);
  await request('POST','/'+room.id+'/approve',room.hostToken,{});
  const offer=await host.evaluate(async({id,expires,native})=>{
    const connection=window.hostConnection=new RTCPeerConnection({iceServers:[{urls:'stun:stun.l.google.com:19302'}]});
    const channel=window.hostChannel=connection.createDataChannel('tether-viewer');
    window.incoming=[]; channel.onmessage=event=>{window.incoming.push(JSON.parse(event.data));};
    await connection.setLocalDescription(await connection.createOffer());
    if(connection.iceGatheringState!=='complete')await new Promise(resolve=>{const timer=setTimeout(resolve,15000);connection.onicegatheringstatechange=()=>{if(connection.iceGatheringState==='complete'){clearTimeout(timer);resolve();}};});
    return {version:1,session:id,type:'offer',expires,sdp:connection.localDescription.sdp};
  },{id:room.id,expires:room.expiresAt,native});
  await request('POST','/'+room.id+'/messages',room.hostToken,await sealSignal(key,offer));
  const answerMessage=await pollRoom(state=>state.messages.find(message=>message.type==='answer'));
  const answer=await openSignal(key,{session:room.id,expires:room.expiresAt,type:'answer',iv:answerMessage.iv,ciphertext:answerMessage.ciphertext});
  await host.evaluate(answer=>window.hostConnection.setRemoteDescription({type:answer.type,sdp:answer.sdp}),answer);
  await waitFor(()=>host.evaluate(()=>window.incoming.find(x=>x.type==='viewer_hello')),'Viewer hello missing');
  console.log('Synthetic guest admitted and viewer hello received.');
  async function sendState(allowed,requested=false,controlSurface='openui'){
    await host.evaluate(state=>window.hostChannel.send(JSON.stringify(state)),{type:'viewer_state',participantId,allowed,requested,paused:false,browserControlAvailable:true,controlSurface,participants:[{id:participantId,name:'Synthetic viewer',color:'#167c63',allowed,requested,pointer:null}]});
  }
  async function sendFrame(sequence,label){
    await host.evaluate(({sequence,label})=>{
      const canvas=document.querySelector('canvas'),c=canvas.getContext('2d');
      c.fillStyle='#f4f8f4';c.fillRect(0,0,360,520);c.fillStyle='#193d34';c.font='bold 28px sans-serif';c.fillText('tether',24,48);
      c.font='bold 21px sans-serif';c.fillText(label,24,110);c.fillStyle='#167c63';c.fillRect(24,160,312,62);c.fillRect(24,240,312,62);
      c.fillStyle='white';c.font='18px sans-serif';c.fillText('Option A',45,198);c.fillText('Option B',45,278);
      window.hostChannel.send(JSON.stringify({type:'frame',sequence,width:360,height:520,image:canvas.toDataURL('image/jpeg',.65)}));
    },{sequence,label});
  }
  await sendState(false);await sendFrame(1,'Synthetic decision');
  if(guest){
    await guest.locator('#frame').waitFor({state:'visible'});
    assert.equal(await guest.locator('#status').textContent(),'View only');
    assert.equal(await guest.locator('#controls').isVisible(),false);
    await guest.locator('#frame').tap();
    const ping=await waitFor(()=>host.evaluate(()=>window.incoming.find(x=>x.type==='pointer'&&x.action==='tap')),'View-only tap missing');
    assert.equal(ping.frameSequence,1);
    await guest.getByRole('button',{name:'Request control'}).click();
  }
  const requested=await waitFor(()=>host.evaluate(()=>window.incoming.find(x=>x.type==='request_control')),'No control request',native?90000:20000);
  assert.equal(requested.type,'request_control');
  await sendState(true);await sendFrame(2,'Approved decision');
  if(guest){
    await guest.locator('#controls').waitFor({state:'visible'});
    assert.equal(await guest.locator('#typing').isVisible(),false);
    await sleep(400);await guest.locator('#frame').tap();
  }
  const controlled=await waitFor(()=>host.evaluate(()=>window.incoming.find(x=>x.type==='pointer'&&x.action==='tap'&&x.frameSequence===2)),'Approved decision tap missing',native?60000:20000);
  assert.ok(controlled.x>=0&&controlled.x<=1);
  await sendState(false);await sendFrame(3,'Control revoked');
  if(guest){
    await guest.locator('#controls').waitFor({state:'hidden'});
    await guest.screenshot({path:process.env.TETHER_VIEWER_SCREENSHOT||'/tmp/tether-viewer-mobile.png'});
    await guest.getByRole('button',{name:'Leave'}).click();
  }
  console.log('View-only frame, request/grant, decision tap and revocation verified.');
}
try{await main();}
finally{
  if(room){await request('DELETE','/'+room.id,room.hostToken).catch(()=>{});}
  await browser?.close();
  if(server)await new Promise(resolve=>{server.close(resolve);server.closeAllConnections();});
  if(nativeInvite)await rm(nativeInvite,{force:true});
}
