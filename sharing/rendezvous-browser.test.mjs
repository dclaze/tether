import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { Readable } from 'node:stream';
import { spawn } from 'node:child_process';
import { DatabaseSync } from 'node:sqlite';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createRendezvous } from './rendezvous.mjs';

const chromePath = [process.env.CHROME_BIN, '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser'].find(path => path && existsSync(path));

test('Chrome peers establish a direct data channel through encrypted HTTP signaling',
  { timeout: 30_000, skip: chromePath ? false : 'Chrome is unavailable' }, async t => {
  const db = new DatabaseSync(':memory:');
  db.exec(readFileSync(new URL('rendezvous-schema.sql', import.meta.url), 'utf8'));
  db.prepare('INSERT INTO rendezvous_maintenance (id, completed_at) VALUES (?, ?)').run('cleanup', Date.now());
  const DB = { prepare(sql) {
    const statement = db.prepare(sql);
    return { first: async () => statement.get(), bind: (...values) => ({ first: async () => statement.get(...values),
      run: async () => ({ meta: { changes: Number(statement.run(...values).changes) } }) }) };
  } };
  const handle = createRendezvous({ db: DB, rateKey: 'r'.repeat(43) });
  let report;
  const reported = new Promise(resolve => { report = resolve; });
  const html = `<!doctype html><script type="module">
    import {createSignalKey,sealSignal,openSignal} from '/crypto.mjs';
    const api=async(path,method,token,body)=>{
      const response=await fetch(path,{method,headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body?{'Content-Type':'application/json'}:{})},...(body?{body:JSON.stringify(body)}:{})});
      return {status:response.status,body:await response.json()};
    };
    const gathered=peer=>new Promise((resolve,reject)=>{
      if(peer.iceGatheringState==='complete') return resolve();
      const timer=setTimeout(()=>reject(new Error('ICE timeout')),10000);
      peer.addEventListener('icegatheringstatechange',()=>{if(peer.iceGatheringState==='complete'){clearTimeout(timer);resolve();}});
    });
    try {
      const room=(await api('/v1/rooms','POST',null,{})).body, base='/v1/rooms/'+room.id;
      const peer=(await api(base+'/join','POST',room.inviteToken,{})).body;
      const hostConnection=new RTCPeerConnection({iceServers:[]}), peerConnection=new RTCPeerConnection({iceServers:[]});
      const received=new Promise(resolve=>peerConnection.ondatachannel=event=>event.channel.onmessage=message=>resolve(message.data));
      const channel=hostConnection.createDataChannel('synthetic');
      const opened=new Promise(resolve=>channel.onopen=resolve);
      await hostConnection.setLocalDescription(await hostConnection.createOffer());
      await gathered(hostConnection);
      const key=createSignalKey();
      const offer=await sealSignal(key,{version:1,type:'offer',session:room.id,expires:room.expiresAt,sdp:hostConnection.localDescription.sdp});
      const blocked=(await api(base+'/messages','POST',room.hostToken,offer)).status;
      const before=(await api(base+'/state?after=0','GET',peer.peerToken)).body.messages.length;
      await api(base+'/approve','POST',room.hostToken,{});
      const sentOffer=(await api(base+'/messages','POST',room.hostToken,offer)).status;
      const offerMessage=(await api(base+'/state?after=0','GET',peer.peerToken)).body.messages[0];
      const decodedOffer=await openSignal(key,{session:room.id,expires:room.expiresAt,...offerMessage});
      await peerConnection.setRemoteDescription({type:'offer',sdp:decodedOffer.sdp});
      await peerConnection.setLocalDescription(await peerConnection.createAnswer());
      await gathered(peerConnection);
      const answer=await sealSignal(key,{version:1,type:'answer',session:room.id,expires:room.expiresAt,sdp:peerConnection.localDescription.sdp});
      const sentAnswer=(await api(base+'/messages','POST',peer.peerToken,answer)).status;
      const answerMessage=(await api(base+'/state?after=0','GET',room.hostToken)).body.messages[0];
      const decodedAnswer=await openSignal(key,{session:room.id,expires:room.expiresAt,...answerMessage});
      await hostConnection.setRemoteDescription({type:'answer',sdp:decodedAnswer.sdp});
      await opened;
      channel.send('direct synthetic message');
      const message=await received;
      const candidatePair=[...await hostConnection.getStats()].map(row=>row[1]).find(row=>row.type==='candidate-pair'&&row.state==='succeeded');
      await api(base,'DELETE',room.hostToken);
      hostConnection.close(); peerConnection.close();
      await fetch('/test-result',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({blocked,before,sentOffer,sentAnswer,message,connected:!!candidatePair})});
    } catch(error) { await fetch('/test-result',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({error:String(error)})}); }
  </script>`;
  const server = createServer(async (incoming, outgoing) => {
    if (incoming.url === '/') { outgoing.writeHead(200, { 'Content-Type': 'text/html' }).end(html); return; }
    if (incoming.url === '/crypto.mjs') {
      outgoing.writeHead(200, { 'Content-Type': 'text/javascript' }).end(readFileSync(new URL('rendezvous-crypto.mjs', import.meta.url))); return;
    }
    if (incoming.url === '/test-result') {
      let raw = '';
      for await (const chunk of incoming) raw += chunk;
      report(JSON.parse(raw));
      outgoing.writeHead(204).end();
      return;
    }
    const body = ['GET', 'HEAD'].includes(incoming.method) ? undefined : Readable.toWeb(incoming);
    const requestHeaders = new Headers(incoming.headers);
    requestHeaders.set('CF-Connecting-IP', '203.0.113.8');
    const request = new Request(`http://127.0.0.1:${server.address().port}${incoming.url}`, {
      method: incoming.method, headers: requestHeaders, body, duplex: 'half'
    });
    const result = await handle(request);
    outgoing.writeHead(result.status, Object.fromEntries(result.headers)).end(Buffer.from(await result.arrayBuffer()));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const profile = mkdtempSync(join(tmpdir(), 'tether-signal-test-'));
  const chrome = spawn(chromePath, [
    '--headless=new', '--no-sandbox', '--disable-gpu', '--disable-background-networking', '--no-first-run',
    `--user-data-dir=${profile}`, `http://127.0.0.1:${server.address().port}/`
  ], { stdio: 'ignore' });
  t.after(async () => {
    chrome.kill('SIGTERM');
    await new Promise(resolve => { if (chrome.exitCode !== null || chrome.signalCode !== null) resolve(); else chrome.once('exit', resolve); });
    await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
    db.close();
    rmSync(profile, { recursive: true, force: true });
  });
  let timeout;
  const result = await Promise.race([reported, new Promise((_, reject) => { timeout = setTimeout(() => reject(new Error('Chrome test timed out')), 20_000); })])
    .finally(() => clearTimeout(timeout));
  assert.deepEqual(result, { blocked: 403, before: 0, sentOffer: 201, sentAnswer: 201, message: 'direct synthetic message', connected: true });
});
