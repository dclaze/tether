import {calculateJwkThumbprint,decodeProtectedHeader,exportJWK,generateKeyPair,importJWK,jwtVerify,SignJWT} from 'jose';

// RFC 9449 DPoP, using JOSE for JWS and JWK thumbprints and native WebCrypto for
// the access-token hash. This module intentionally supports only ES256/P-256.
const reject=(condition,status=401)=>{if(!condition)throw Object.assign(Error('DPoP request rejected'),{status})};
const thumbprintPattern=/^[A-Za-z0-9_-]{43}$/;
const base64url=bytes=>btoa(String.fromCharCode(...new Uint8Array(bytes))).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'');
const tokenHash=async token=>base64url(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(token)));
function target(url){const u=new URL(url);u.search='';u.hash='';return u.href}

export async function createDPoPKey(){
  // The private key remains nonextractable and in this process's memory.
  const {publicKey,privateKey}=await generateKeyPair('ES256',{extractable:false});
  const jwk=await exportJWK(publicKey);
  const thumbprint=await calculateJwkThumbprint(jwk);
  async function proof(method,url,token){
    const claims={htm:method.toUpperCase(),htu:target(url),iat:Math.floor(Date.now()/1000),jti:crypto.randomUUID()};
    if(token!==undefined)claims.ath=await tokenHash(token);
    return new SignJWT(claims).setProtectedHeader({typ:'dpop+jwt',alg:'ES256',jwk}).sign(privateKey);
  }
  return {thumbprint,proof};
}

export async function verifyDPoP(db,request,{token,clock=Date.now}={}){
  const proof=request.headers.get('DPoP');
  reject(typeof proof==='string'&&proof.length>0&&proof.length<=8192);
  let header,claims,key,thumbprint;
  try{
    header=decodeProtectedHeader(proof);
    const jwk=header.jwk;
    reject(header.typ==='dpop+jwt'&&header.alg==='ES256'&&jwk?.kty==='EC'&&jwk.crv==='P-256'&&
      thumbprintPattern.test(jwk.x)&&thumbprintPattern.test(jwk.y)&&!Object.hasOwn(jwk,'d')&&
      !header.jku&&!header.x5u&&!header.x5c&&!header.crit);
    key=await importJWK(jwk,'ES256');
    ({payload:claims}=await jwtVerify(proof,key,{typ:'dpop+jwt',algorithms:['ES256'],requiredClaims:['jti','iat','htm','htu'],currentDate:new Date(clock())}));
    thumbprint=await calculateJwkThumbprint(jwk);
  }catch{reject(false)}
  const now=clock(),seconds=Math.floor(now/1000);
  reject(claims.htm===request.method.toUpperCase()&&claims.htu===target(request.url)&&
    Number.isSafeInteger(claims.iat)&&claims.iat>=seconds-60&&claims.iat<=seconds+5&&
    typeof claims.jti==='string'&&claims.jti.length>0&&claims.jti.length<=128);
  if(token===undefined)reject(claims.ath===undefined);
  else reject(typeof token==='string'&&claims.ath===await tokenHash(token));
  // A proof accepted in one operation cannot authenticate another operation even
  // on concurrent servers. Keep replay entries beyond the entire acceptance window.
  await db.prepare('DELETE FROM signal_dpop_replays WHERE expires<=?').bind(now).run();
  const inserted=await db.prepare(`INSERT INTO signal_dpop_replays (jkt,jti,expires)
    VALUES (?,?,?) ON CONFLICT(jkt,jti) DO NOTHING RETURNING jti`).bind(thumbprint,claims.jti,now+120000).first();
  reject(inserted);
  return thumbprint;
}

export function createDPoPHandler(relay,db,{clock=Date.now}={}){
  return async function handle(request){
    try{
      const authorization=request.headers.get('authorization')||'';
      reject(authorization.startsWith('DPoP '));
      const token=authorization.slice(5);
      const sender=await verifyDPoP(db,request,{token,clock});
      return relay.handle(request,{sender,pairedOnly:true});
    }catch(error){return Response.json({error:'DPoP request rejected'},{status:error.status||500,headers:{'Cache-Control':'no-store'}})}
  };
}
