// Mount at a same-origin POST endpoint. The host authenticates the human and
// resolves the currently authorized room from its own durable session state.
export function createSiteEndpoint(relay,{origin,authorize,version=()=>null}){
  const siteOrigin=new URL(origin).origin;
  const check=(condition,status=400)=>{if(!condition)throw Object.assign(Error('Site relay request rejected'),{status})};
  return async function handle(request){
    const reply=(data,status=200)=>Response.json(data,{status,headers:{'Cache-Control':'no-store'}});
    try{
      check(request.method==='POST',405);
      check(new URL(request.url).origin===siteOrigin&&request.headers.get('origin')===siteOrigin,403);
      check(request.headers.get('content-type')?.startsWith('application/json'),415);
      check(Number(request.headers.get('content-length')||0)<=16384,413);
      const raw=await request.text();check(raw.length<=16384,413);
      let body;try{body=JSON.parse(raw)}catch{check(false)}
      const session=await authorize(request);
      check(session,401);
      const {room,label}=session;
      const status=await relay.siteStatus(room,label);
      switch(body?.op){
        case 'poll':{
          const currentVersion=await version(request);
          check(currentVersion===null||(typeof currentVersion==='string'&&currentVersion.length>0&&currentVersion.length<=128),500);
          return reply({...await relay.sitePoll(room,label),version:currentVersion});
        }
        case 'publish':
          check(status.rights.includes('observe'),403);
          check(body.message?.kind!=='relay.action'&&typeof body.message?.id==='string'&&!body.message.id.startsWith('relay:'));
          return reply(await relay.publish(room,body.message));
        case 'claim':return reply(await relay.siteClaim(room,label,body.seq,body.claim));
        case 'check':return reply(await relay.siteCheck(room,label,body.seq,body.claim));
        case 'finish':return reply(await relay.siteFinish(room,label,body.seq,body.claim,body.state));
        case 'revoke':await relay.revoke(room,label);return reply({revoked:true});
        default:check(false);
      }
    }catch(error){return reply({error:'Site relay request rejected'},error.status||500)}
  };
}
