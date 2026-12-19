import test from 'node:test';
import assert from 'node:assert/strict';
import {createPairing,createPairingEndpoint,createPairingChallenge} from './pairing.mjs';
import {createDPoPKey,createDPoPHandler,verifyDPoP} from './dpop.mjs';
import {readFileSync} from 'node:fs';
import {DatabaseSync} from 'node:sqlite';
import {createRelay} from './relay.mjs';
import {sqlite} from './sqlite.mjs';
import {generateKeyPair,exportJWK,SignJWT} from 'jose';

const origin='https://site.test',pairUrl=origin+'/api/pairing',agentUrl=origin+'/api/agent';
const valid=x=>Number.isSafeInteger(x?.n)?{n:x.n}:null;
const requester={issuer:'trusted-service-provider',subject:'service-a',label:'Verified service A',kind:'service'};
const other={...requester,subject:'service-b',label:'Verified service B'};
function fixture({clock=Date.now,requestTtl=300000,grantTtl=1800000}={}){
  const db=sqlite(),relay=createRelay(db,{events:{view:valid},actions:{point:valid,commit:valid},clock});
  const pairing=createPairing(db,{rights:['observe','point','commit'],clock,requestTtl,grantTtl});
  const handle=createPairingEndpoint(pairing,{db,origin,clock,
    authenticateRequester:req=>({'service-a':requester,'service-b':other})[req.headers.get('X-Test-Service')],
    authenticateOwner:req=>req.headers.get('X-Test-Owner'),
    canApprove:(owner,info)=>owner==='owner-a'&&info.resource==='learner-a'});
  const resource=createDPoPHandler(relay,db,{clock});
  return {db,relay,pairing,handle,resource};
}
async function post(f,body,{key,service='service-a',owner,source,proof}={}){
  const headers={'Content-Type':'application/json'};
  if(key||proof){headers['X-Test-Service']=service;headers.DPoP=proof||await key.proof('POST',pairUrl)}
  if(owner)headers['X-Test-Owner']=owner;
  if(source!==undefined)headers.Origin=source;
  const res=await f.handle(new Request(pairUrl,{method:'POST',headers,body:JSON.stringify(body)}));
  return {status:res.status,body:await res.json()};
}
const owner={owner:'owner-a',source:origin};
async function begin(f){
  const key=await createDPoPKey(),challenge=await createPairingChallenge();
  const response=await post(f,{op:'start',resource:'learner-a',rights:['observe','point'],challenge:challenge.challenge,
    requester:{issuer:'FAKE',subject:'FAKE',label:'Fake verified ChatGPT conversation',kind:'account'}},{key});
  assert.equal(response.status,200);
  return {key,challenge,id:response.body.id,url:response.body.approvalUrl};
}
async function approve(f,id,rights=['observe','point']){return post(f,{op:'approve',id,rights},owner)}
async function redeem(f,session,options={}){
  return post(f,{op:'redeem',id:session.id,verifier:session.challenge.verifier},{key:session.key,...options});
}
async function resource(f,session,token,{method='GET',url=agentUrl,data,proof,key=session.key}={}){
  const headers={'Authorization':'DPoP '+token,'DPoP':proof||await key.proof(method,url,token)};
  if(data)headers['Content-Type']='application/json';
  return f.resource(new Request(url,{method,headers,body:data?JSON.stringify(data):undefined}));
}

test('link alone has no authority, approval authenticates owner and provider identity, exact scope and sender required',async()=>{
  const f=fixture();try{
    const s=await begin(f),approvalUrl=new URL(s.url);
    assert.equal(approvalUrl.origin,origin);assert.equal(approvalUrl.pathname,'/pair');
    assert.deepEqual([...approvalUrl.searchParams],[['request',s.id]]);
    assert.ok(!s.url.includes(s.challenge.verifier)&&!s.url.includes(s.challenge.challenge));
    assert.equal((await f.handle(new Request(s.url))).status,405);
    const noOwner=await post(f,{op:'inspect',id:s.id},{source:origin});assert.equal(noOwner.status,401);
    assert.equal((await post(f,{op:'inspect',id:s.id},{owner:'owner-b',source:origin})).status,403);
    assert.equal((await post(f,{op:'approve',id:s.id,rights:['observe']},{owner:'owner-a',source:'https://evil.test'})).status,403);
    assert.equal((await post(f,{op:'approve',id:s.id,rights:['observe']},{owner:'owner-a'})).status,403);
    const info=await post(f,{op:'inspect',id:s.id},owner);
    assert.deepEqual(info.body.requester,{issuer:requester.issuer,label:requester.label,kind:requester.kind});
    assert.equal(info.body.requester.subject,undefined);
    assert.equal((await redeem(f,s)).body.status,'pending');
    assert.equal((await approve(f,s.id,['observe','commit'])).status,403);
    const approved=await approve(f,s.id,['observe']);assert.equal(approved.status,200);
    assert.equal(approved.body.token,undefined);assert.equal(approved.body.status,'approved');
    assert.equal((await approve(f,s.id,['observe'])).status,409);
    assert.equal((await f.pairing.getBinding(s.id,{owner:'owner-a'})).room,approved.body.room);
    assert.equal((await post(f,{op:'redeem',id:s.id,verifier:s.challenge.verifier},{key:s.key,service:'service-b'})).status,403);
    const otherKey=await createDPoPKey();assert.equal((await redeem(f,s,{key:otherKey})).status,403);
    const otherChallenge=await createPairingChallenge();
    assert.equal((await post(f,{op:'redeem',id:s.id,verifier:otherChallenge.verifier},{key:s.key})).status,403);
    const grant=await redeem(f,s);assert.equal(grant.status,200);assert.equal(grant.body.status,'redeemed');
    assert.equal(grant.body.room,approved.body.room);assert.deepEqual(grant.body.rights,['observe']);
    assert.match(grant.body.token,/^[0-9a-f-]{72}$/i);
    assert.equal((await redeem(f,s)).status,409);
    await f.relay.publish(grant.body.room,{id:'view',kind:'view',data:{n:1}});
    const read=await resource(f,s,grant.body.token);assert.equal(read.status,200);assert.equal((await read.json())[0].data.n,1);
    const denied=await resource(f,s,grant.body.token,{method:'POST',data:{id:'action',kind:'point',data:{n:2}}});assert.equal(denied.status,403);
    const stolen=await resource(f,s,grant.body.token,{key:otherKey});assert.equal(stolen.status,401);
    // Legacy bearer routes and private direct methods cannot use a paired grant without sender proof.
    assert.equal((await f.relay.handle(new Request(agentUrl,{headers:{Authorization:'Bearer '+grant.body.token}}))).status,401);
    await assert.rejects(f.relay.receive(grant.body.token),{status:401});
    const ordinary=await f.relay.grant('old',['observe'],'legacy');
    assert.equal((await resource(f,s,ordinary.token)).status,401);
    assert.equal((await f.relay.handle(new Request(agentUrl,{headers:{Authorization:'Bearer '+ordinary.token}}))).status,200);
  }finally{f.db.close()}
});

test('DPoP proof replays, path/method mismatch, token hash mismatch and stale or forged JWT fail',async()=>{
  const f=fixture();try{
    const s=await begin(f);await approve(f,s.id);const grant=(await redeem(f,s)).body;
    const token=grant.token,proof=await s.key.proof('GET',agentUrl,token);
    const concurrent=await Promise.all([resource(f,s,token,{proof}),resource(f,s,token,{proof})]);
    assert.deepEqual(concurrent.map(x=>x.status).sort(),[200,401]);
    const wrongMethod=await s.key.proof('POST',agentUrl,token);
    assert.equal((await resource(f,s,token,{proof:wrongMethod})).status,401);
    const wrongPath=await s.key.proof('GET',origin+'/other',token);
    assert.equal((await resource(f,s,token,{proof:wrongPath})).status,401);
    const wrongToken=await s.key.proof('GET',agentUrl,'another-token');
    assert.equal((await resource(f,s,token,{proof:wrongToken})).status,401);
    const malformed=await resource(f,s,token,{proof:'not-a-jwt'});assert.equal(malformed.status,401);
    const keys=await generateKeyPair('ES256',{extractable:true}),jwk=await exportJWK(keys.publicKey);
    const stale=await new SignJWT({htm:'GET',htu:agentUrl,iat:Math.floor(Date.now()/1000)-120,jti:crypto.randomUUID()})
      .setProtectedHeader({typ:'dpop+jwt',alg:'ES256',jwk}).sign(keys.privateKey);
    await assert.rejects(verifyDPoP(f.db,new Request(agentUrl,{headers:{DPoP:stale}})),{status:401});
    const validProof=await new SignJWT({htm:'GET',htu:agentUrl,iat:Math.floor(Date.now()/1000),jti:crypto.randomUUID()})
      .setProtectedHeader({typ:'dpop+jwt',alg:'ES256',jwk}).sign(keys.privateKey);
    assert.equal(typeof await verifyDPoP(f.db,new Request(agentUrl,{headers:{DPoP:validProof}})),'string');
    // A DPoP proof for a public JWK signed by another private key is invalid.
    const foreign=await generateKeyPair('ES256');
    const forged=await new SignJWT({htm:'GET',htu:agentUrl,iat:Math.floor(Date.now()/1000),jti:crypto.randomUUID()})
      .setProtectedHeader({typ:'dpop+jwt',alg:'ES256',jwk}).sign(foreign.privateKey);
    await assert.rejects(verifyDPoP(f.db,new Request(agentUrl,{headers:{DPoP:forged}})),{status:401});
    const action=await resource(f,s,token,{method:'POST',data:{id:'mark',kind:'point',data:{n:3}}});assert.equal(action.status,200);
    assert.equal((await f.relay.commands(grant.room)).length,1);
  }finally{f.db.close()}
});

test('concurrent redeem yields exactly one grant, revocation is atomic, denial and expiry reject issuance',async()=>{
  let now=Date.now();const f=fixture({clock:()=>now,requestTtl:5000,grantTtl:20000});
  try{
    const s=await begin(f);await approve(f,s.id);
    const results=await Promise.all([redeem(f,s),redeem(f,s)]);
    assert.deepEqual(results.map(x=>x.status).sort(),[200,409]);
    const grant=results.find(x=>x.status===200).body;
    assert.equal((await resource(f,s,grant.token)).status,200);
    assert.equal((await post(f,{op:'revoke',id:s.id},{owner:'owner-b',source:origin})).status,403);
    assert.equal((await post(f,{op:'revoke',id:s.id},owner)).status,200);
    assert.equal((await resource(f,s,grant.token)).status,401);
    assert.equal((await redeem(f,s)).status,409);
    const denied=await begin(f);assert.equal((await post(f,{op:'deny',id:denied.id},owner)).status,200);
    assert.equal((await redeem(f,denied)).status,409);
    const revokedBeforeRedeem=await begin(f);await approve(f,revokedBeforeRedeem.id);
    await post(f,{op:'revoke',id:revokedBeforeRedeem.id},owner);
    assert.equal((await redeem(f,revokedBeforeRedeem)).status,409);
    const expired=await begin(f);now+=5001;
    assert.equal((await approve(f,expired.id)).status,409);assert.equal((await redeem(f,expired)).status,410);
    assert.equal((await f.pairing.inspect(expired.id)).status,'expired');
    const expiresGrant=await begin(f);await approve(f,expiresGrant.id);const live=(await redeem(f,expiresGrant)).body;
    now+=20001;assert.equal((await resource(f,expiresGrant,live.token)).status,401);
    assert.equal((await f.pairing.inspect(expiresGrant.id)).status,'expired');
  }finally{f.db.close()}
});


test('additive pairing migration preserves prior relay rows',()=>{
  const schema=readFileSync(new URL('./schema.sql',import.meta.url),'utf8');
  const added=readFileSync(new URL('./pairing-schema.sql',import.meta.url),'utf8');
  assert.ok(schema.endsWith(added));
  const db=new DatabaseSync(':memory:');
  try{
    db.exec(schema.slice(0,-added.length));
    db.prepare('INSERT INTO signal_grants (digest,room,rights,until_ms,label) VALUES (?,?,?,?,?)').run('old-digest','old-room','["observe"]',123,'old-agent');
    db.prepare('INSERT INTO signal_log (room,side,uid,kind,payload,sent) VALUES (?,?,?,?,?,?)').run('old-room','site','old-view','view','{}',1);
    db.exec(added);
    assert.equal(db.prepare('SELECT digest FROM signal_grants').get().digest,'old-digest');
    assert.equal(db.prepare('SELECT uid FROM signal_log').get().uid,'old-view');
    assert.equal(db.prepare('SELECT count(*) AS n FROM signal_pair_requests').get().n,0);
    assert.equal(db.prepare('SELECT count(*) AS n FROM signal_dpop_replays').get().n,0);
  }finally{db.close()}
});
