// Browser-only ESM. No agent credential or unrestricted DOM access is needed.
function sessionStore(){try{return globalThis.sessionStorage}catch{return undefined}}
function readStorage(storage,key){try{return JSON.parse(storage?.getItem(key)||'null')}catch{return null}}
function writeStorage(storage,key,value){
  try{
    if(value===null)storage?.removeItem(key);
    else storage?.setItem(key,JSON.stringify(value));
  }catch{/* Storage restrictions must not trigger repeated reloads or actions. */}
}
const validVersion=value=>typeof value==='string'&&value.length>0&&value.length<=128;
const noop=()=>{};

// Start only after the site's owner/user opts in. A dirty-form or outbox gate may
// defer indefinitely. One attempted reload is remembered per old/new revision.
export function createReloadWatcher({version,fetchVersion,canReload,onStatus=noop,interval=2500,
  location=globalThis.location,storage=sessionStore(),reload=()=>location.reload()}={}){
  if(!validVersion(version)||typeof fetchVersion!=='function'||typeof canReload!=='function')
    throw Error('Reload requires a loaded version, a version fetcher and a safety check');
  const key='site-signal-relay:reload:'+location.pathname;
  let attempted=readStorage(storage,key),generation=0,timer=null,running=false,pending;
  const report=state=>{onStatus(state);return state};
  async function update(currentGeneration){
    const latest=await fetchVersion();
    if(generation!==currentGeneration)return 'stopped';
    if(!validVersion(latest))return report('version-unavailable');
    if(latest===version){
      if(attempted?.to===version){attempted=null;writeStorage(storage,key,null)}
      return report('current');
    }
    if(attempted?.from===version&&attempted?.to===latest)return report('reload-awaiting-version');
    const safe=await canReload({from:version,to:latest});
    if(generation!==currentGeneration)return 'stopped';
    if(safe!==true)return report('reload-deferred');
    attempted={from:version,to:latest};
    writeStorage(storage,key,attempted);
    // If session storage is unavailable, fail closed instead of causing a reload loop.
    const saved=readStorage(storage,key);
    if(saved?.from!==version||saved?.to!==latest)return report('reload-storage-unavailable');
    report('reloading');
    reload();
    return 'reloading';
  }
  function check(){
    if(!pending)pending=update(generation).finally(()=>{pending=undefined});
    return pending;
  }
  function tick(){
    if(!running)return;
    const currentGeneration=generation;
    check().catch(()=>report('version-unavailable')).finally(()=>{
      if(running&&generation===currentGeneration)timer=setTimeout(tick,Math.max(interval,500));
    });
  }
  return {check,start(){if(!running){running=true;tick()}},stop(){
    running=false;generation++;clearTimeout(timer);
  }};
}

export function createSiteClient({endpoint,actions={},onStatus=noop,interval=1500,refresh,
  fetch:fetcher=globalThis.fetch,location=globalThis.location,storage=sessionStore()}={}){
  const url=new URL(endpoint,location.href);
  if(url.origin!==location.origin||url.username||url.password)throw Error('Site relay must be same-origin');
  if(url.protocol!=='https:'&&!(url.protocol==='http:'&&['localhost','127.0.0.1','[::1]'].includes(url.hostname)))
    throw Error('Site relay requires HTTPS');
  let controller=new AbortController(),running=false,generation=0,timer,pending,session,latestVersion=null;
  const report=(state,details={})=>onStatus({state,...details});
  const refreshWatcher=refresh&&createReloadWatcher({...refresh,location,storage,
    fetchVersion:refresh.fetchVersion||(()=>latestVersion),onStatus:state=>report(state)});
  const journalKey='site-signal-relay:receipts:'+url.pathname;
  let journal=readStorage(storage,journalKey)||[];
  if(!Array.isArray(journal))journal=[];
  function save(){writeStorage(storage,journalKey,journal.length?journal:null)}
  async function request(body,signal){
    const response=await fetcher(url,{method:'POST',credentials:'same-origin',redirect:'error',cache:'no-store',
      headers:{'Content-Type':'application/json'},signal,body:JSON.stringify(body)});
    if(!response.ok)throw Object.assign(Error('Site relay HTTP '+response.status),{status:response.status});
    return response.json();
  }
  async function flush(signal){
    journal=journal.filter(item=>item.room===session.room);save();
    for(const item of [...journal]){
      await request({op:'finish',seq:item.seq,claim:item.claim,state:item.state},signal);
      journal=journal.filter(entry=>entry!==item);save();
    }
  }
  function stop(){
    running=false;generation++;clearTimeout(timer);controller.abort();refreshWatcher?.stop();session=undefined;
  }
  async function execute(command,room,signal){
    const claim=crypto.randomUUID();
    const reserved=await request({op:'claim',seq:command.seq,claim},signal);
    if(!reserved.claimed||signal.aborted)return;
    const action=Object.hasOwn(actions,command.kind)?actions[command.kind]:undefined;
    let state='invalid';
    const lifetime=new AbortController();
    const expire=()=>lifetime.abort();
    signal.addEventListener('abort',expire,{once:true});
    const timer=setTimeout(expire,Math.max(0,reserved.until-Date.now()));
    try{
      if(action&&typeof action.validate==='function'&&typeof action.run==='function'){
        const data=await action.validate(command.data);
        if(data&&typeof data==='object'&&!lifetime.signal.aborted){
          // Review is the default. The host must explicitly mark a low-impact action automatic.
          state='denied';
          const authorized=action.mode==='automatic'||(typeof action.review==='function'&&
            await action.review(data,{id:command.id,signal:lifetime.signal})===true);
          if(authorized&&!lifetime.signal.aborted){
            await request({op:'check',seq:command.seq,claim},lifetime.signal);
            if(!lifetime.signal.aborted&&Date.now()<reserved.until){
              state='uncertain';
              await action.run(data,{id:command.id,signal:lifetime.signal});
              if(!lifetime.signal.aborted)state='applied';
            }
          }
        }
      }
    }catch{
      // A handler may have performed a partial operation before throwing.
      if(state!=='uncertain')state='denied';
    }finally{clearTimeout(timer);signal.removeEventListener('abort',expire)}
    journal.push({room,seq:command.seq,claim,state});save();
    if(!signal.aborted)await flush(signal);
  }
  async function update(signal){
    const status=await request({op:'poll'},signal);
    if(signal.aborted)return;
    session=status;latestVersion=status.version;
    report('connected',{room:status.room,label:status.label,rights:status.rights,until:status.until});
    await flush(signal);
    if(refreshWatcher){
      const state=await refreshWatcher.check();
      if(state!=='current')return;
    }
    for(const command of status.commands){
      if(signal.aborted||!status.rights.includes(command.kind))break;
      await execute(command,status.room,signal);
    }
  }
  function poll(){
    if(controller.signal.aborted)controller=new AbortController();
    if(!pending){
      const signal=controller.signal;
      pending=update(signal).catch(error=>{
        if(signal.aborted)return;
        if(error.status===401||error.status===403){stop();report('disconnected')}
        else{report('connection-error');throw error}
      }).finally(()=>{pending=undefined});
    }
    return pending;
  }
  function tick(){
    if(!running)return;
    const currentGeneration=generation;
    poll().catch(noop).finally(()=>{if(running&&generation===currentGeneration)timer=setTimeout(tick,Math.max(interval,500))});
  }
  return {
    poll,start(){if(!running){running=true;tick()}},stop,
    async publish(kind,data,id=crypto.randomUUID()){
      return request({op:'publish',message:{id,kind,data}},controller.signal);
    },
    async revoke(){
      stop();
      await request({op:'revoke'});
      report('disconnected');
    }
  };
}
