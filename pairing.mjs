import {verifyDPoP} from './dpop.mjs';
// Private server module. Identity objects must come from the host's authenticated
// identity provider. Request bodies and URLs are never a source of identity.
const text=encoderValue=>new TextEncoder().encode(encoderValue);
const hex=bytes=>Array.from(new Uint8Array(bytes),byte=>byte.toString(16).padStart(2,'0')).join('');
const sha256=async value=>crypto.subtle.digest('SHA-256',text(value));
const fingerprint=async value=>hex(await sha256(value));
const base64url=bytes=>btoa(String.fromCharCode(...new Uint8Array(bytes))).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'');
const verifierPattern=/^[A-Za-z0-9._~-]{43,128}$/;
const challengePattern=/^[A-Za-z0-9_-]{43}$/;
const idPattern=/^[0-9a-f-]{36}$/i;
const rightPattern=/^[a-zA-Z0-9_.:-]{1,128}$/;
const invalid=(condition,status=400)=>{if(!condition)throw Object.assign(Error('Pairing request rejected'),{status})};
const bounded=(value,max)=>typeof value==='string'&&value.length>0&&value.length<=max&&!/[\u0000-\u001f\u007f]/.test(value);
const timeOf=(value,max)=>Number.isSafeInteger(value)&&value>0&&value<=max;

// RFC 7636 S256 proof of possession. Keep verifier private until redeem.
export async function createPairingChallenge(){
  const verifier=base64url(crypto.getRandomValues(new Uint8Array(32)));
  return {verifier,challenge:base64url(await sha256(verifier))};
}
async function requesterIdentity(actor){
  invalid(actor&&bounded(actor.issuer,256)&&bounded(actor.subject,512)&&bounded(actor.label,128)&&
    ['service','account','client'].includes(actor.kind),401);
  return {key:await fingerprint(JSON.stringify([actor.issuer,actor.subject,actor.kind])),issuer:actor.issuer,label:actor.label,kind:actor.kind};
}
async function ownerIdentity(owner){
  invalid(bounded(owner,512),401);
  return fingerprint(owner);
}
function publicRequest(row){
  return {id:row.id,resource:row.resource,rights:JSON.parse(row.rights),
    requester:{issuer:row.requester_issuer,label:row.requester_label,kind:row.requester_kind},
    status:row.status,requestUntil:row.request_until,
    ...(row.approved_rights?{approvedRights:JSON.parse(row.approved_rights),until:row.grant_until}: {})};
}
function binding(row){
  return {id:row.id,room:row.room,label:row.label,rights:JSON.parse(row.approved_rights),until:row.grant_until,status:row.status};
}

export function createPairing(db,{rights,clock=Date.now,requestTtl=300000,grantTtl=1800000}={}){
  invalid(Array.isArray(rights)&&rights.length>0&&rights.length<=64&&rights.every(x=>typeof x==='string'&&rightPattern.test(x)));
  invalid(timeOf(requestTtl,900000)&&timeOf(grantTtl,86400000));
  const known=new Set(rights);
  function scoped(requested){
    invalid(Array.isArray(requested)&&requested.length>0&&requested.length<=64&&new Set(requested).size===requested.length&&requested.every(x=>known.has(x)));
    return requested;
  }
  async function row(id){
    invalid(typeof id==='string'&&idPattern.test(id));
    const current=await db.prepare('SELECT * FROM signal_pair_requests WHERE id=?').bind(id).first();
    invalid(current,404);
    return current;
  }
  async function start({requester,resource,rights:requested,challenge,sender}){
    const actor=await requesterIdentity(requester);
    invalid(bounded(resource,256)&&typeof challenge==='string'&&challengePattern.test(challenge)&&typeof sender==='string'&&challengePattern.test(sender));
    const id=crypto.randomUUID(),requestUntil=clock()+requestTtl;
    await db.prepare(`INSERT INTO signal_pair_requests
      (id,resource,requester_key,requester_issuer,requester_label,requester_kind,rights,challenge,sender_jkt,status,request_until,grant_ttl)
      VALUES (?,?,?,?,?,?,?,?,?,'pending',?,?)`)
      .bind(id,resource,actor.key,actor.issuer,actor.label,actor.kind,JSON.stringify(scoped(requested)),challenge,sender,requestUntil,grantTtl).run();
    return {id,requestUntil};
  }
  async function inspect(id){
    const current=await row(id);
    const info=publicRequest(current);
    if(['pending','approved'].includes(info.status)&&current.request_until<=clock())info.status='expired';
    if(info.status==='redeemed'&&current.grant_until<=clock())info.status='expired';
    return info;
  }
  async function approve(id,{owner,rights:approved}){
    const key=await ownerIdentity(owner),current=await row(id);
    invalid(current.status==='pending'&&current.request_until>clock(),409);
    const allowed=scoped(approved);
    invalid(allowed.every(right=>JSON.parse(current.rights).includes(right)),403);
    const room=crypto.randomUUID(),label='pair-'+id,now=clock();
    const approvedRow=await db.prepare(`UPDATE signal_pair_requests SET status='approved',owner_key=?,room=?,label=?,approved_rights=?,grant_until=?
      WHERE id=? AND status='pending' AND request_until>? RETURNING *`)
      .bind(key,room,label,JSON.stringify(allowed),now+current.grant_ttl,id,now).first();
    invalid(approvedRow,409);
    return binding(approvedRow);
  }
  async function deny(id,{owner}){
    const key=await ownerIdentity(owner);await row(id);
    const denied=await db.prepare(`UPDATE signal_pair_requests SET status='denied',owner_key=?
      WHERE id=? AND status='pending' AND request_until>? RETURNING id`).bind(key,id,clock()).first();
    invalid(denied,409);
    return {id,status:'denied'};
  }
  async function redeem(id,{requester,verifier,sender}){
    const actor=await requesterIdentity(requester);
    invalid(typeof verifier==='string'&&verifierPattern.test(verifier),401);
    const challenge=base64url(await sha256(verifier));
    let current=await row(id);
    // Do not reveal whether a request is approved to a different identity or client.
    invalid(current.requester_key===actor.key&&current.challenge===challenge&&current.sender_jkt===sender,403);
    const now=clock();
    invalid(current.request_until>now,410);
    if(current.status==='pending')return {id,status:'pending'};
    invalid(current.status==='approved'&&current.grant_until>now,409);
    const token=crypto.randomUUID()+crypto.randomUUID(),digest=await fingerprint(token);
    // The migration trigger installs the grant in this atomic UPDATE. Only one
    // concurrent redemption can transition approved -> redeemed and receive a token.
    current=await db.prepare(`UPDATE signal_pair_requests SET status='redeemed',redeem_digest=?
      WHERE id=? AND status='approved' AND requester_key=? AND challenge=? AND sender_jkt=? AND request_until>? AND grant_until>?
      RETURNING *`).bind(digest,id,actor.key,challenge,sender,now,now).first();
    invalid(current,409);
    return {...binding(current),token};
  }
  async function revoke(id,{owner}){
    const key=await ownerIdentity(owner);await row(id);
    // Revocation trigger deletes the same grant in this atomic transition.
    const revoked=await db.prepare(`UPDATE signal_pair_requests SET status='revoked'
      WHERE id=? AND owner_key=? AND status IN ('approved','redeemed') RETURNING id`).bind(id,key).first();
    invalid(revoked,403);
    return {id,status:'revoked'};
  }
    async function getBinding(id,{owner}){
    const key=await ownerIdentity(owner),current=await row(id);
    invalid(current.owner_key===key&&['approved','redeemed'].includes(current.status),403);
    return binding(current);
  }
  return {start,inspect,approve,deny,redeem,revoke,getBinding};
}

// Mount at a same-origin JSON POST endpoint. The host supplies actual auth and
// resource authorization; the adapter never trusts a self-asserted identity.
export function createPairingEndpoint(pairing,{db,origin,approvalPath='/pair',authenticateRequester,authenticateOwner,canApprove,clock=Date.now}){
  const siteOrigin=new URL(origin).origin,landing=new URL(approvalPath,siteOrigin);
  invalid(landing.origin===siteOrigin&&!landing.username&&!landing.password&&!landing.search&&!landing.hash);
  invalid(landing.protocol==='https:'||(landing.protocol==='http:'&&['localhost','127.0.0.1','[::1]'].includes(landing.hostname)));
  invalid(db&&typeof db.prepare==='function');
  invalid(typeof authenticateRequester==='function'&&typeof authenticateOwner==='function'&&typeof canApprove==='function');
  return async function handle(request){
    const reply=(data,status=200)=>Response.json(data,{status,headers:{'Cache-Control':'no-store','Referrer-Policy':'no-referrer','X-Content-Type-Options':'nosniff'}});
    try{
      invalid(request.method==='POST',405);
      invalid(new URL(request.url).origin===siteOrigin,403);
      const source=request.headers.get('origin');
      invalid(source===null||source===siteOrigin,403);
      invalid(request.headers.get('content-type')?.startsWith('application/json'),415);
      invalid(Number(request.headers.get('content-length')||0)<=8192,413);
      const raw=await request.text();invalid(raw.length<=8192,413);
      let body;try{body=JSON.parse(raw)}catch{invalid(false)}
      if(body?.op==='start'||body?.op==='redeem'){
        const requester=await authenticateRequester(request);
        invalid(requester,401);
        const sender=await verifyDPoP(db,request,{clock});
        if(body.op==='start'){
          const result=await pairing.start({requester,resource:body.resource,rights:body.rights,challenge:body.challenge,sender});
          const approvalUrl=new URL(landing);approvalUrl.searchParams.set('request',result.id);
          return reply({...result,approvalUrl:approvalUrl.href});
        }
        return reply(await pairing.redeem(body.id,{requester,verifier:body.verifier,sender}));
      }
      invalid(source===siteOrigin,403);
      const owner=await authenticateOwner(request);
      invalid(owner,401);
      const info=await pairing.inspect(body?.id);
      invalid(await canApprove(owner,info,request)===true,403);
      switch(body.op){
        case 'inspect':return reply(info);
        case 'approve':return reply(await pairing.approve(body.id,{owner,rights:body.rights}));
        case 'deny':return reply(await pairing.deny(body.id,{owner}));
        case 'revoke':return reply(await pairing.revoke(body.id,{owner}));
        default:invalid(false);
      }
    }catch(error){return reply({error:'Pairing request rejected'},error.status||500)}
  };
}
