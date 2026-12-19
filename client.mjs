// One client per grant. Advance and persist the cursor only after processing.
export function agent(url,grant,extraHeaders={}){
  const endpoint=new URL(url);
  if(endpoint.protocol!=='https:'&&!(endpoint.protocol==='http:'&&['localhost','127.0.0.1','[::1]'].includes(endpoint.hostname)))throw Error('HTTPS required');
  if(endpoint.username||endpoint.password)throw Error('No credentials in URLs');
  async function request(query,body,signal){
    const u=new URL(endpoint);u.search=new URLSearchParams(query);
    const res=await fetch(u,{method:body?'POST':'GET',redirect:'error',signal,
      headers:{...extraHeaders,'X-Relay-Grant':'Bearer '+grant,'Content-Type':'application/json'},
      body:body?JSON.stringify(body):undefined});
    if(!res.ok)throw Object.assign(Error('Relay HTTP '+res.status),{status:res.status});
    return res.json();
  }
  return {
    receive:(after=0,wait=0,signal)=>request({after,wait},null,signal),
    send:(kind,data,id=crypto.randomUUID())=>request({},{id,kind,data}),
    async watch(onMessage,{after=0,signal,wait=15000}={}){
      while(!signal?.aborted){
        const batch=await request({after,wait},null,signal);
        for(const msg of batch){if(signal?.aborted)return;await onMessage(msg);after=msg.seq}
      }
    }
  }
}
