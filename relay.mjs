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
  async function resolve(token,right){
    check(typeof token==='string'&&token.length===72,401);
    const row=await db.prepare('SELECT * FROM signal_grants WHERE digest=?').bind(await fingerprint(token)).first();
    check(row&&row.until_ms>clock(),401);check(JSON.parse(row.rights).includes(right),403);return row;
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
  const commands=(room,after,limit)=>read(room,'agent',after,limit);
  const history=(room,after,limit)=>read(room,'site',after,limit);
  async function send(token,msg){
    const g=await resolve(token,msg?.kind);
    return put(g.room,'agent',msg,actions);
  }
  async function receive(token,after=0,wait=0,signal){
    check(Number.isFinite(wait)&&wait>=0&&wait<=20000);
    const end=Date.now()+wait;
    while(true){
      if(signal?.aborted)throw Object.assign(new Error('Disconnected'),{status:408});
      const g=await resolve(token,'observe');
      const batch=await history(g.room,after);
      if(batch.length||Date.now()>=end){await resolve(token,'observe');return batch}
      await delay(Math.min(700,end-Date.now()));
    }
  }
  async function handle(req){
    const reply=(data,status=200)=>Response.json(data,{status,headers:{'Cache-Control':'no-store'}});
    try{
      const auth=req.headers.get('authorization')||req.headers.get('x-relay-grant')||'';
      const token=auth.startsWith('Bearer ')?auth.slice(7):'';
      const u=new URL(req.url);
      if(req.method==='GET')return reply(await receive(token,Number(u.searchParams.get('after')||0),Number(u.searchParams.get('wait')||0),req.signal));
      check(req.method==='POST',405);check(req.headers.get('content-type')?.startsWith('application/json'),415);
      check(Number(req.headers.get('content-length')||0)<=16384,413);
      const raw=await req.text();check(raw.length<=16384,413);
      let msg;try{msg=JSON.parse(raw)}catch{check(false)}
      return reply(await send(token,msg));
    }catch(e){return reply({error:'Relay request rejected'},e.status||500)}
  }
  return {grant,revoke,resolve,publish,commands,history,send,receive,handle};
}
