// Private server module. The host resolves human identity and room membership.
const fingerprint = async value => Array.from(new Uint8Array(await crypto.subtle.digest(
  'SHA-256', new TextEncoder().encode(value))), b=>b.toString(16).padStart(2,'0')).join('');
const validId = s => typeof s==='string' && /^[a-zA-Z0-9_.:-]{1,128}$/.test(s);
const check = (condition,status=400) => {if(!condition) throw Object.assign(new Error('Relay request rejected'),{status})};
const delay = ms=>new Promise(resolve=>setTimeout(resolve,ms));
export function createRelay(db,{events={},actions={},clock=Date.now}={}){
  const known = new Set(['observe',...Object.keys(actions)]);
  async function grant(room,rights,label,ttl=900000){
    check(validId(room) && Array.isArray(rights) && rights.length && rights.every(x=>known.has(x)));
    check(Number.isSafeInteger(ttl)&&ttl>0&&ttl<=86400000&&validId(label));
    const token=crypto.randomUUID()+crypto.randomUUID(), digest=await fingerprint(token), until=clock()+ttl;
    await db.prepare('INSERT INTO signal_grants (digest,room,rights,until_ms,label) VALUES (?,?,?,?,?)')
      .bind(digest,room,JSON.stringify(rights),until,label).run();
    return {token,until,label,rights};
  }
  async function revoke(room,label){
    check(validId(room)&&validId(label));
    await db.prepare('DELETE FROM signal_grants WHERE room=? AND label=?').bind(room,label).run();
  }
  async function resolve(token,right,sender,pairedOnly=false){
    check(typeof token==='string'&&token.length===72,401);
    const row=await db.prepare('SELECT * FROM signal_grants WHERE digest=?').bind(await fingerprint(token)).first();
    check(row&&row.until_ms>clock(),401);
    const paired=await db.prepare('SELECT status,sender_jkt FROM signal_pair_requests WHERE redeem_digest=?').bind(row.digest).first();
    check(!pairedOnly||paired,401);
    check(!paired||(paired.status==='redeemed'&&typeof sender==='string'&&sender===paired.sender_jkt),401);
    check(JSON.parse(row.rights).includes(right),403);return row;
  }
  async function put(room,side,msg,defs){
    check(validId(room)&&validId(msg?.id)&&validId(msg.kind)&&Object.hasOwn(defs,msg.kind));
    const payload=await defs[msg.kind](msg.data,room);
    check(payload && typeof payload==='object'&&!Array.isArray(payload));
    const raw=JSON.stringify(payload);check(new TextEncoder().encode(raw).length<=8192,413);
    await db.prepare('INSERT INTO signal_log (room,side,uid,kind,payload,sent) VALUES (?,?,?,?,?,?) ON CONFLICT(room,side,uid) DO NOTHING')
      .bind(room,side,msg.id,msg.kind,raw,clock()).run();
    const row=await db.prepare('SELECT seq,kind,payload,sent FROM signal_log WHERE room=? AND side=? AND uid=?').bind(room,side,msg.id).first();
    check(row?.kind===msg.kind&&row.payload===raw,409);
    return {seq:row.seq,id:msg.id,sent:row.sent};
  }
  async function read(room,side,after=0,limit=64){
    check(validId(room)&&Number.isSafeInteger(after)&&after>=0&&Number.isInteger(limit)&&limit>0&&limit<=100);
    const rows=await db.prepare('SELECT seq,uid,kind,payload,sent FROM signal_log WHERE room=? AND side=? AND seq>? ORDER BY seq LIMIT ?')
      .bind(room,side,after,limit).all();
    return rows.results.map(({seq,uid,kind,payload,sent})=>({seq,id:uid,kind,data:JSON.parse(payload),sent}));
  }
  // Site-only methods must stay behind the application's own authorization.
  const publish=(room,msg)=>put(room,'site',msg,events);
  // The website SDK uses a fresh room and a single grant per sharing session.
  async function grantSite(rights,label,ttl){
    const room=crypto.randomUUID();
    return {...await grant(room,rights,label,ttl),room};
  }
  async function siteStatus(room,label){
    check(validId(room)&&validId(label));
    const row=await db.prepare('SELECT rights,until_ms FROM signal_grants WHERE room=? AND label=? AND until_ms>?')
      .bind(room,label,clock()).first();
    check(row,401);
    return {room,label,rights:JSON.parse(row.rights),until:row.until_ms};
  }
  async function claimed(room,seq){
    return db.prepare(`SELECT c.*,l.uid,l.kind FROM signal_claims c JOIN signal_log l ON l.seq=c.seq
      WHERE c.room=? AND c.seq=?`).bind(room,seq).first();
  }
  async function flushReceipts(room){
    const pending=await db.prepare(`SELECT c.*,l.uid,l.kind FROM signal_claims c JOIN signal_log l ON l.seq=c.seq
      WHERE c.room=? AND (c.claim_reported=0 OR (c.outcome IS NOT NULL AND c.finish_reported=0))
      ORDER BY c.seq LIMIT 64`).bind(room).all();
    for(const row of pending.results){
      const receipt=state=>({id:'relay:'+row.seq+':'+state,kind:'relay.action',
        data:{id:row.uid,seq:row.seq,kind:row.kind,state}});
      const defs={'relay.action':x=>x};
      if(!row.claim_reported){
        await put(room,'site',receipt('claimed'),defs);
        await db.prepare('UPDATE signal_claims SET claim_reported=1 WHERE room=? AND seq=?').bind(room,row.seq).run();
      }
      if(row.outcome&&!row.finish_reported){
        await put(room,'site',receipt(row.outcome),defs);
        await db.prepare('UPDATE signal_claims SET finish_reported=1 WHERE room=? AND seq=?').bind(room,row.seq).run();
      }
    }
  }
  async function sitePoll(room,label){
    await siteStatus(room,label);
    await flushReceipts(room);
    const status=await siteStatus(room,label);
    const rows=await db.prepare(`SELECT l.seq,l.uid,l.kind,l.payload,l.sent FROM signal_log l
      WHERE l.room=? AND l.side='agent' AND NOT EXISTS (SELECT 1 FROM signal_claims c WHERE c.room=l.room AND c.seq=l.seq)
        AND l.kind IN (SELECT value FROM json_each(?)) ORDER BY l.seq LIMIT 64`).bind(room,JSON.stringify(status.rights)).all();
    return {...status,commands:rows.results.map(({seq,uid,kind,payload,sent})=>({seq,id:uid,kind,data:JSON.parse(payload),sent}))};
  }
  function validateClaim(seq,id){check(Number.isSafeInteger(seq)&&seq>0&&validId(id));}
  async function siteClaim(room,label,seq,id){
    validateClaim(seq,id);
    await siteStatus(room,label);
    // Atomic reservation of the action before any browser side effect. Lost or aborted
    // owners leave an explicitly uncertain receipt and can never re-dispatch the action.
    await db.prepare(`INSERT INTO signal_claims (room,seq,claim_id) SELECT ?,l.seq,? FROM signal_log l
      WHERE l.seq=? AND l.room=? AND l.side='agent' AND EXISTS (
        SELECT 1 FROM signal_grants g WHERE g.room=l.room AND g.label=? AND g.until_ms>?
        AND l.kind IN (SELECT value FROM json_each(g.rights))) ON CONFLICT(room,seq) DO NOTHING`)
      .bind(room,id,seq,room,label,clock()).run();
    const row=await claimed(room,seq);
    await flushReceipts(room);
    const status=await siteStatus(room,label);
    return {claimed:row?.claim_id===id&&!row.outcome&&status.rights.includes(row.kind),until:status.until};
  }
  async function siteCheck(room,label,seq,id){
    validateClaim(seq,id);
    const row=await claimed(room,seq);
    const status=await siteStatus(room,label);
    check(row?.claim_id===id&&!row.outcome&&status.rights.includes(row.kind),403);
    return {until:status.until};
  }
  async function siteFinish(room,label,seq,id,outcome){
    validateClaim(seq,id);
    check(['applied','denied','invalid','failed','uncertain'].includes(outcome));
    await siteStatus(room,label);
    const row=await claimed(room,seq);
    check(row?.claim_id===id,403);
    await db.prepare('UPDATE signal_claims SET outcome=? WHERE room=? AND seq=? AND claim_id=? AND outcome IS NULL')
      .bind(outcome,room,seq,id).run();
    const current=await claimed(room,seq);
    check(current.outcome===outcome,409);
    await flushReceipts(room);
    return {state:outcome};
  }
  const commands=(room,after,limit)=>read(room,'agent',after,limit);
  const history=(room,after,limit)=>read(room,'site',after,limit);
  async function send(token,msg,sender,pairedOnly){
    const g=await resolve(token,msg?.kind,sender,pairedOnly);
    return put(g.room,'agent',msg,actions);
  }
  async function receive(token,after=0,wait=0,signal,sender,pairedOnly){
    check(Number.isFinite(wait)&&wait>=0&&wait<=20000);
    const end=Date.now()+wait;
    while(true){
      if(signal?.aborted)throw Object.assign(new Error('Disconnected'),{status:408});
      const g=await resolve(token,'observe',sender,pairedOnly);
      const batch=await history(g.room,after);
      if(batch.length||Date.now()>=end){await resolve(token,'observe',sender,pairedOnly);return batch}
      await delay(Math.min(700,end-Date.now()));
    }
  }
  async function handle(req,{sender,pairedOnly=false}={}){
    const reply=(data,status=200)=>Response.json(data,{status,headers:{'Cache-Control':'no-store'}});
    try{
      const auth=req.headers.get('authorization')||req.headers.get('x-relay-grant')||'';
      const token=auth.startsWith('Bearer ')?auth.slice(7):auth.startsWith('DPoP ')&&sender?auth.slice(5):'';
      const u=new URL(req.url);
      if(req.method==='GET')return reply(await receive(token,Number(u.searchParams.get('after')||0),Number(u.searchParams.get('wait')||0),req.signal,sender,pairedOnly));
      check(req.method==='POST',405);check(req.headers.get('content-type')?.startsWith('application/json'),415);
      check(Number(req.headers.get('content-length')||0)<=16384,413);
      const raw=await req.text();check(raw.length<=16384,413);
      let msg;try{msg=JSON.parse(raw)}catch{check(false)}
      return reply(await send(token,msg,sender,pairedOnly));
    }catch(e){return reply({error:'Relay request rejected'},e.status||500)}
  }
  return {grant,revoke,resolve,publish,commands,history,send,receive,handle,grantSite,siteStatus,sitePoll,siteClaim,siteCheck,siteFinish};
}
