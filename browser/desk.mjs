import {readFile} from 'node:fs/promises';
import {chromium} from 'playwright-core';
import {createRelay} from '../relay.mjs';
import {sqlite} from '../sqlite.mjs';
import {inspect} from './inspect.mjs';

const panelHTML=await readFile(new URL('./panel.html',import.meta.url),'utf8');
const pass=x=>x;
const lifetime=10*60_000;
const check=(ok,why)=>{if(!ok)throw Error(why)};
function originFor(value) {
  try {
    const u=new URL(value);
    if (u.username || u.password) return '';
    if (u.protocol==='https:' || (u.protocol==='http:' && ['localhost','127.0.0.1','[::1]'].includes(u.hostname))) return u.origin;
  } catch {}
  return '';
}

// Only the trusted local control panel gets a binding. The site is in a fresh,
// separate context. The agent sees only the four operations exported by the MCP server.
export async function startDesk(options={headless:false,channel:'chrome'}) {
  const browser=await chromium.launch({chromiumSandbox:true,...options});
  const context=await browser.newContext({acceptDownloads:false,permissions:[]});
  const page=await context.newPage();
  const ui=await browser.newContext({acceptDownloads:false});
  const panel=await ui.newPage();
  const db=sqlite();
  const relay=createRelay(db,{events:{page:pass,result:pass},actions:{click:pass,fill:pass,scroll:pass}});
  let active, pending, closed=false, loading=false, busy=false, capturing=false;
  let info='Your agent has no access yet.';
  const origin=()=>originFor(page.url());
  const allowed=s=>!!s && s===active && !closed && s.until>Date.now() && s.origin===origin();
  const status=()=>allowed(active)?{state:active.mode,origin:active.origin,until:active.until,
    review:active.review,pageText:active.text}:{state:'disconnected'};
  const paint=async()=>{
    if(closed)return;
    const s=active;
    const scope=s?[s.text?'Labels and page text':'Control labels only',
      s.mode==='watch'?'Read-only':s.review?'Individual review':'Automatic actions',
      'Ends '+new Date(s.until).toLocaleTimeString()].join(' · '):'';
    await panel.evaluate(data=>window.showDesk(data),{origin:origin(),mode:s?.mode,scope,info,loading,
      request:pending?.summary,id:pending?.id}).catch(()=>{if(!closed)close()});
  };

  async function stop(reason='Access ended. A new handoff needs your permission.') {
    const prev=active;
    active=undefined;
    pending?.finish('revoked');
    info=reason;
    if(prev){
      clearTimeout(prev.timer);
      await relay.revoke(prev.room,'local-agent');
      await prev.frame?.dispose().catch(()=>{});
      db.prepare('DELETE FROM signal_log WHERE room=?').bind(prev.room).run();
    }
    await paint();
  }
  async function close(){
    if(closed)return;
    closed=true;
    clearInterval(ticker);
    await stop();
    await browser.close().catch(()=>{});
    db.close();
  }
  const publish=(s,kind,data,id=crypto.randomUUID())=>relay.publish(s.room,{kind,data,id});
  async function capture(s,force=false){
    if(!allowed(s))return;
    const frame=await page.evaluateHandle(inspect,s.text);
    try {
      const view=await frame.evaluate(x=>x.view);
      if(!allowed(s))return;
      const key=JSON.stringify(view);
      if(!force && s.key===key)return;
      const data={...view,revision:crypto.randomUUID()};
      // A pathological label or page must never make the relay leak a raw error.
      while(Buffer.byteLength(JSON.stringify(data))>7800 && data.controls.length)data.controls.pop();
      if(Buffer.byteLength(JSON.stringify(data))>7800)data.text=data.text?.slice(0,400);
      const old=s.frame;
      s.frame=frame;s.view=data;s.key=key;
      await publish(s,'page',data);
      await old?.dispose().catch(()=>{});
    } finally {
      if(s.frame!==frame)await frame.dispose().catch(()=>{});
    }
  }
  async function start(msg){
    const host=origin();
    check(!active && !loading && host && host===msg.origin,'Site changed');
    const room=crypto.randomUUID();
    const rights=msg.operation==='control'?['observe','click','fill','scroll']:['observe'];
    const grant=await relay.grant(room,rights,'local-agent',lifetime);
    check(!active && host===origin() && !closed,'Site changed');
    const s=active={...grant,room,origin:host,mode:msg.operation,review:msg.review!==false,text:msg.text===true};
    s.timer=setTimeout(()=>{if(s===active)void stop('Ten minutes elapsed. Access ended.')},lifetime);
    info='Close this window or stop sharing to disconnect.';
    await paint();
    await capture(s);
  }
  function review(id,summary) {
    return new Promise(resolve=>{
      const timeout=setTimeout(()=>finish('denied'),30_000);
      function finish(result) {
        clearTimeout(timeout);
        pending=undefined;
        resolve(result);
      }
      pending={id,summary,finish};
      void paint();
      void panel.bringToFront().catch(()=>finish('denied'));
    });
  }
  async function dispatch({frame},msg){
    check(frame===panel.mainFrame() && panel.url()==='about:blank','Untrusted panel');
    switch(msg.operation){
      case 'open':{
        check(!active && !loading,'Stop sharing first');
        const url=msg.url.includes('://')?msg.url:'https://'+msg.url;
        check(originFor(url),'Use HTTPS');
        loading=true;
        info='Opening site…';
        await paint();
        try{
          await page.goto(url,{waitUntil:'domcontentloaded',timeout:20_000});
          info='Verify the site above before handing it over.';
        } catch {info='The site did not load. Check the address.'}
        finally {loading=false;await paint();await panel.bringToFront()}
        break;
      }
      case 'watch':case 'control':await start(msg);break;
      case 'approve':case 'deny':
        if(pending && msg.id===pending.id)pending.finish(msg.operation==='approve'?'approved':'denied');
        await paint();
        break;
      case 'stop':await stop();break;
    }
  }
  async function events(after=0,wait=0){
    const s=active;
    check(allowed(s),'Relay disconnected. Wait for a human handoff.');
    const batch=await relay.receive(s.token,after,wait).catch(()=>{throw Error('Relay disconnected')});
    check(allowed(s),'Relay disconnected');
    return batch;
  }
  async function act(command){
    const s=active;
    check(allowed(s)&&s.mode==='control','Human control grant required');
    check(!busy && !capturing,'Busy. Retry after the current operation.');
    busy=true;
    try{
      const {revision,kind,index,text,direction}=command;
      check(s.view && revision===s.view.revision,'View is stale. Read the latest page event.');
      const item=s.view.controls[index];
      const scroll=kind==='scroll';
      check(scroll ? ['up','down'].includes(direction):
        Number.isInteger(index) && item?.kind===kind && ['click','fill'].includes(kind),'Unsupported control');
      if(kind==='fill')check(typeof text==='string'&&text.length<=400&&!/[\u0000-\u001f]/.test(text),'Invalid text');
      const summary=scroll?'Scroll '+direction:kind==='click'?'Click “'+item.label+'”':'Fill “'+item.label+'” with “'+text+'”';
      const id=crypto.randomUUID();
      // The typed value is used directly, never persisted as a command payload.
      await relay.send(s.token,{kind,id,data:scroll?{revision,direction}:{revision,index}});
      if(!allowed(s))return {status:'revoked'};
      let result=s.review?await review(id,summary):'approved';
      if(!allowed(s))return {status:'revoked'};
      if(result==='approved'){
        await capture(s);
        if(!allowed(s))return {status:'revoked'};
        if(s.view.revision!==revision)result='stale';
        else{
          const target=scroll?null:await s.frame.evaluateHandle((frame,i)=>frame.nodes[i],index);
          try{
            await relay.resolve(s.token,kind);
            if(!allowed(s))return {status:'revoked'};
            if(scroll)await page.mouse.wheel(0,direction==='down'?480:-480);
            else if(kind==='fill')await target.asElement().fill(text,{timeout:1500});
            else await target.asElement().click({timeout:1500,noWaitAfter:true});
            result='applied';
          }catch{result='unconfirmed'}
          finally{await target?.dispose().catch(()=>{})}
        }
      }
      if(!allowed(s))return {status:'disconnected'};
      await publish(s,'result',{command:id,status:result});
      if(result==='applied'||result==='unconfirmed')await capture(s,true).catch(()=>{});
      return {id,status:result};
    } finally {busy=false}
  }
  const ticker=setInterval(async()=>{
    if(!active||busy||capturing)return;
    capturing=true;
    try{await capture(active)}catch{}finally{capturing=false}
  },500);
  context.on('page',other=>{if(other!==page)void other.close().catch(()=>{})});
  page.on('framenavigated',frame=>{
    if(frame!==page.mainFrame())return;
    if(active && !allowed(active))void stop('The site changed. Access ended.');
    else {if(active)active.key=null;void paint()}
  });
  for(const tab of [page,panel])tab.on('close',()=>void close());
  panel.on('framenavigated',()=>void close());
  browser.on('disconnected',()=>void close());
  await panel.setContent(panelHTML);
  await panel.exposeBinding('dispatchToDesk',dispatch);
  await paint();
  return {page,panel,events,act,status,close,isClosed:()=>closed};
}
