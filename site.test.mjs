import test from 'node:test';
import assert from 'node:assert/strict';
import {createRelay} from './relay.mjs';
import {createSiteEndpoint} from './site-endpoint.mjs';
import {createSiteClient,createReloadWatcher} from './site.mjs';
import {sqlite} from './sqlite.mjs';
const origin='https://example.test';
const location={origin,href:origin+'/page',pathname:'/page'};
function storage(){
  const values=new Map();
  return {getItem:key=>values.get(key)??null,setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)};
}
const valid=data=>Number.isSafeInteger(data?.n)&&data.n>=0?{n:data.n}:null;
async function fixture(rights=['observe','point','commit']){
  const db=sqlite();
  const relay=createRelay(db,{actions:{point:valid,commit:valid},events:{selected:valid}});
  const grant=await relay.grantSite(rights,'trusted-agent');
  let session={room:grant.room,label:grant.label},authenticated=true,version='v1',failFinish=false;
  const handle=createSiteEndpoint(relay,{origin,authorize:()=>authenticated?session:null,version:()=>version});
  const fetch=async(url,init)=>{
    const headers=new Headers(init.headers);headers.set('origin',origin);
    if(failFinish&&JSON.parse(init.body).op==='finish')throw Error('network lost');
    return handle(new Request(url,{...init,headers}));
  };
  const make=(options={})=>createSiteClient({endpoint:'/site-relay',location,fetch,storage:storage(),...options});
  const direct=(body,source=origin)=>handle(new Request(origin+'/site-relay',{method:'POST',headers:{origin:source,'content-type':'application/json'},body:JSON.stringify(body)}));
  return {db,relay,grant,make,direct, setAuthenticated:value=>{authenticated=value},setVersion:value=>{version=value},
    setSession:value=>{session=value}, failFinish:value=>{failFinish=value},send:(kind,n,id)=>relay.send(grant.token,{id,kind,data:{n}}),
    receipts:async()=> (await relay.receive(grant.token)).filter(event=>event.kind==='relay.action').map(event=>[event.data.id,event.data.state])};
}

test('cookie-bound same-origin endpoint honors observation, scope, revocation, expiry and separate rooms',async()=>{
  const f=await fixture(['observe','point']);
  try{
    assert.equal((await f.direct({op:'poll'},'https://evil.test')).status,403);
    f.setAuthenticated(false);assert.equal((await f.direct({op:'poll'})).status,401);f.setAuthenticated(true);
    const client=f.make();
    await client.publish('selected',{n:1},'event');
    assert.equal((await f.relay.receive(f.grant.token))[0].data.n,1);
    await assert.rejects(f.send('commit',2,'blocked'),{status:403});
    await assert.rejects(client.publish('relay.action',{n:1},'forged'),{status:400});
    const other=await f.relay.grantSite(['observe','point'],'trusted-agent');
    await f.relay.send(other.token,{kind:'point',id:'other',data:{n:3}});
    assert.deepEqual((await (await f.direct({op:'poll'})).json()).commands,[]);
    assert.throws(()=>f.make({endpoint:'https://evil.test/site-relay'}));
    await client.revoke();
    assert.equal((await f.direct({op:'poll'})).status,401);
    await assert.rejects(f.relay.receive(f.grant.token),{status:401});
    const expired=await f.relay.grantSite(['observe'],'expired',1);
    f.setSession({room:expired.room,label:expired.label});
    await new Promise(resolve=>setTimeout(resolve,10));
    assert.equal((await f.direct({op:'poll'})).status,401);
  }finally{f.db.close()}
});

test('automatic allowlist, explicit review, validation and persistent claims prevent duplicate execution',async()=>{
  const f=await fixture();
  try{
    let runs=0,reviews=0;
    const actions={point:{mode:'automatic',validate:valid,run:()=>{runs++}},commit:{validate:valid,review:()=>{reviews++;return false},run:()=>{assert.fail('denied action ran')}}};
    await f.send('point',1,'a');await f.send('point',1,'a');await f.send('commit',3,'b');
    const one=f.make({actions}),two=f.make({actions});
    await Promise.all([one.poll(),two.poll()]);
    await f.make({actions}).poll(); // full page reload; no browser cursor needed
    assert.equal(runs,1);assert.equal(reviews,1);
    assert.deepEqual((await f.receipts()).sort(),[['a','applied'],['a','claimed'],['b','claimed'],['b','denied']].sort());
    await f.send('point',2,'c');
    await f.make({actions:{point:{mode:'automatic',validate:()=>null,run:()=>assert.fail('invalid action ran')}}}).poll();
    assert.ok((await f.receipts()).some(([id,state])=>id==='c'&&state==='invalid'));
  }finally{f.db.close()}
});

test('reload replays a lost final acknowledgment but never a claimed handler',async()=>{
  const f=await fixture();
  try{
    const store=storage();let calls=0;
    const actions={point:{mode:'automatic',validate:valid,run:()=>{calls++}}};
    await f.send('point',1,'a');
    f.failFinish(true);
    await assert.rejects(f.make({storage:store,actions}).poll(),/network lost/);
    f.failFinish(false);
    await f.make({storage:store,actions}).poll();
    assert.equal(calls,1);
    assert.deepEqual(await f.receipts(),[['a','claimed'],['a','applied']]);
    await f.send('point',1,'crashed');
    const [command]= (await (await f.direct({op:'poll'})).json()).commands;
    assert.equal((await (await f.direct({op:'claim',seq:command.seq,claim:'gone-page'})).json()).claimed,true);
    await f.make({actions}).poll();
    assert.equal(calls,1);
    assert.deepEqual(await f.receipts(),[['a','claimed'],['a','applied'],['crashed','claimed']]);
  }finally{f.db.close()}
});

test('revocation while reviewing prevents dispatch',async()=>{
  const f=await fixture();
  try{
    let resolveReview,reviewStarted;
    const started=new Promise(resolve=>{reviewStarted=resolve});
    const client=f.make({actions:{commit:{validate:valid,review:()=>new Promise(resolve=>{resolveReview=resolve;reviewStarted()}),run:()=>assert.fail('revoked action ran')}}});
    await f.send('commit',1,'sensitive');
    const poll=client.poll();await started;
    await f.relay.revoke(f.grant.room,f.grant.label);
    resolveReview(true);await poll;
    assert.equal((await f.direct({op:'poll'})).status,401);
  }finally{f.db.close()}
});

test('version refresh is opt-in, async-deferred and guarded against stale-cache reload loops',async()=>{
  let latest='v1',clean=false,reloads=0;
  const options={version:'v1',fetchVersion:async()=>latest,canReload:async()=>clean,location,storage:storage(),reload:()=>{reloads++}};
  const watcher=createReloadWatcher(options);
  assert.equal(reloads,0);
  assert.equal(await watcher.check(),'current');
  latest='v2';assert.equal(await watcher.check(),'reload-deferred');assert.equal(reloads,0);
  clean=true;assert.equal(await watcher.check(),'reloading');assert.equal(reloads,1);
  assert.equal(await createReloadWatcher(options).check(),'reload-awaiting-version');assert.equal(reloads,1);
  assert.equal(await createReloadWatcher({...options,version:'v2'}).check(),'current');
  latest='v3';assert.equal(await createReloadWatcher({...options,version:'v2'}).check(),'reloading');assert.equal(reloads,2);
  assert.equal(await createReloadWatcher({...options,storage:{setItem(){throw Error()},getItem(){return null}}}).check(),'reload-storage-unavailable');
  assert.equal(reloads,2);
});

test('integrated refresh defers queued actions until new build is loaded',async()=>{
  const f=await fixture();
  try{
    const store=storage();let clean=false,runs=0,reloads=0;
    const actions={point:{mode:'automatic',validate:valid,run:()=>{runs++}}};
    const refresh={version:'v1',canReload:async()=>clean,reload:()=>{reloads++}};
    await f.send('point',1,'a');f.setVersion('v2');
    const client=f.make({actions,storage:store,refresh});
    await client.poll();assert.equal(runs,0);assert.equal(reloads,0);
    clean=true;await client.poll();assert.equal(reloads,1);assert.equal(runs,0);
    await f.make({actions,storage:store,refresh:{...refresh,version:'v2'}}).poll();assert.equal(runs,1);
  }finally{f.db.close()}
});

test('local stop aborts an in-flight handler and prevents another dispatch',async()=>{
  const f=await fixture();
  try{
    let started,aborted=false,runs=0;
    const running=new Promise(resolve=>{started=resolve});
    const client=f.make({actions:{point:{mode:'automatic',validate:valid,run:async(_data,{signal})=>{
      runs++;started();await new Promise(resolve=>signal.addEventListener('abort',()=>{aborted=true;resolve()},{once:true}));
    }}}});
    await f.send('point',1,'one');await f.send('point',2,'two');
    const poll=client.poll();await running;client.stop();await poll;
    assert.equal(aborted,true);assert.equal(runs,1);
    assert.deepEqual(await f.receipts(),[['one','claimed']]);
  }finally{f.db.close()}
});
