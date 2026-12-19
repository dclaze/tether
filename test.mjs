import test from 'node:test';
import assert from 'node:assert/strict';
import {createRelay} from './relay.mjs';
import {sqlite} from './sqlite.mjs';
import {agent} from './client.mjs';
const input={id:'e1',kind:'select',data:{n:2}};
const action={id:'a1',kind:'point',data:{n:3}};
const valid=d=>Number.isInteger(d?.n)&&d.n>=0&&d.n<10?{n:d.n}:null;
const build=(clock=Date.now)=>createRelay(sqlite(),{events:{select:valid},actions:{point:valid},clock});
test('a grant cannot cross rooms or exceed its rights',async()=>{
  const r=build(),g=await r.grant('a',['observe'],'one');
  await r.publish('b',input);assert.deepEqual(await r.receive(g.token),[]);
  await assert.rejects(r.send(g.token,action),{status:403});
  await assert.rejects(r.grant('b',['eval'],'agent'),{status:400});
  await assert.rejects(r.send('no',action),{status:401});
});
test('replayed writes, conflicts, ordering, acknowledgments and cursors',async()=>{
  const r=build(),g=await r.grant('a',['observe','point'],'one');
  const resp=await r.publish('a',input);assert.deepEqual(await r.publish('a',input),resp);
  await assert.rejects(r.publish('a',{...input,data:{n:5}}),{status:409});
  await r.publish('a',{...input,id:'e2'});assert.deepEqual((await r.receive(g.token,resp.seq)).map(x=>x.id),['e2']);
  const ack=await r.send(g.token,action);assert.deepEqual(await r.send(g.token,action),ack);
  assert.equal((await r.commands('a')).length,1);assert.deepEqual(await r.commands('b'),[]);
  await assert.rejects(r.send(g.token,{...action,data:{n:'invalid'}}),{status:400});
  await assert.rejects(r.receive(g.token,-1),{status:400});
});
test('expiry and revocation during long poll',async()=>{
  let t=0;const r=build(()=>t),g=await r.grant('a',['observe'],'agent',1000);
  t=1000;await assert.rejects(r.receive(g.token),{status:401});
  const next=await r.grant('a',['observe'],'agent');
  const p=r.receive(next.token,0,1200);
  setTimeout(()=>r.revoke('a','agent'),40);await assert.rejects(p,{status:401});
});
test('HTTP authentication, scoped transport, duplicate event recovery',async()=>{
  const r=build(),g=await r.grant('a',['observe','point'],'agent');
  const url='https://example.test/relay';
  assert.equal((await r.handle(new Request(url))).status,401);
  const prior=globalThis.fetch;globalThis.fetch=(url,params)=>r.handle(new Request(url,params));
  try{
    const a=agent(url,g.token),cancel=new AbortController();
    const seen=[],p=a.watch(e=>{seen.push(e.id);cancel.abort()},{signal:cancel.signal,wait:1800});
    await r.publish('a',input);await p;assert.deepEqual(seen,['e1']);
    await a.send('point',{n:4},'guide');assert.equal((await r.commands('a'))[0].data.n,4);
    await assert.rejects(a.send('execute',{code:'no'}),{status:403});
    assert.throws(()=>agent('http://example.test/test',g.token));
  }finally{globalThis.fetch=prior}
});
