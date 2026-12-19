import {createServer} from 'node:http';
import {createRelay} from './relay.mjs';
import {sqlite} from './sqlite.mjs';
import {agent} from './client.mjs';
const relay=createRelay(sqlite(),{events:{increment:x=>x?.by===1?{by:1}:null},actions:{highlight:x=>['blue','orange'].includes(x?.color)?{color:x.color}:null}});
const grant=await relay.grant('sample',['observe','highlight'],'sample-agent');
const server=createServer(async(req,res)=>{
  try{
    const url='http://127.0.0.1:'+server.address().port;
    if(req.headers.host!==new URL(url).host) {res.writeHead(403);res.end();return}
    let body='';for await(const chunk of req){body+=chunk;if(body.length>16384)throw Error()}
    const result=await relay.handle(new Request(url+req.url,{method:req.method,headers:req.headers,body:body||undefined}));
    res.writeHead(result.status,Object.fromEntries(result.headers));res.end(await result.text());
  }catch{res.writeHead(400);res.end()}
});
server.listen(0,'127.0.0.1',async()=>{
  try{
    const remote=agent('http://127.0.0.1:'+server.address().port+'/relay',grant.token);
    const incoming=remote.receive(0,3000);
    await relay.publish('sample',{id:'click-1',kind:'increment',data:{by:1}});
    const [event]=await incoming;
    console.log('Agent received',event);
    await remote.send('highlight',{color:'blue'},'cmd-'+event.seq);
    console.log('Site received',await relay.commands('sample',0));
    await relay.revoke('sample','sample-agent');
  }finally{server.close()}
});
