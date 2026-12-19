import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFileSync,existsSync} from 'node:fs';
import {chromium} from 'playwright-core';
import {createRelay} from '../relay.mjs';
import {createSiteEndpoint} from '../site-endpoint.mjs';
import {sqlite} from '../sqlite.mjs';

const source=readFileSync(new URL('../site.mjs',import.meta.url));
const valid=data=>Number.isSafeInteger(data?.n)?{n:data.n}:null;

test('an opted-in browser emits named events, applies scoped actions, defers a real reload and revokes',async t=>{
  const db=sqlite();t.after(()=>db.close());
  const relay=createRelay(db,{events:{picked:valid},actions:{mark:valid}});
  const grant=await relay.grantSite(['observe','mark'],'guide');
  let version='v1',endpoint;
  const server=createServer(async(req,res)=>{
    if(req.url==='/site.mjs'){res.writeHead(200,{'Content-Type':'text/javascript'});res.end(source);return}
    if(req.url==='/site-relay'){
      const chunks=[];for await(const chunk of req)chunks.push(chunk);
      const reply=await endpoint(new Request(origin+req.url,{method:req.method,headers:req.headers,body:Buffer.concat(chunks)}));
      res.writeHead(reply.status,Object.fromEntries(reply.headers));res.end(await reply.text());return;
    }
    res.writeHead(200,{'Content-Type':'text/html','Cache-Control':'no-store','Set-Cookie':'session=test-owner; HttpOnly; SameSite=Strict; Path=/'});
    res.end(`<!doctype html><title>SDK opt-in</title><main data-build="${version}">
      <button id="share">Share</button><button id="pick">Pick</button><button id="stop">Stop</button>
      <input type="checkbox" id="dirty" checked><output id="marked"></output><output id="state"></output>
      <script type="module">
      import {createSiteClient} from '/site.mjs';
      const client=createSiteClient({endpoint:'/site-relay',interval:500,
        actions:{mark:{mode:'automatic',validate:x=>Number.isSafeInteger(x.n)?x:null,
          run:x=>document.querySelector('#marked').value=x.n}},
        onStatus:({state})=>document.querySelector('#state').value=state,
        refresh:{version:document.querySelector('main').dataset.build,
          canReload:async()=>!document.querySelector('#dirty').checked}});
      document.querySelector('#share').onclick=()=>{sessionStorage.setItem('sharing','yes');client.start()};
      document.querySelector('#pick').onclick=()=>client.publish('picked',{n:7},'picked-one');
      document.querySelector('#stop').onclick=()=>{sessionStorage.removeItem('sharing');client.revoke()};
      if(sessionStorage.getItem('sharing')==='yes')client.start();
      </script></main>`);
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>server.close());
  const origin='http://127.0.0.1:'+server.address().port;
  endpoint=createSiteEndpoint(relay,{origin,authorize:req=>req.headers.get('cookie')==='session=test-owner'?{room:grant.room,label:grant.label}:null,version:()=>version});
  const browser=await chromium.launch({headless:true,...(existsSync(chromium.executablePath())?{executablePath:chromium.executablePath()}:{channel:'chrome'})});
  t.after(()=>browser.close());
  const page=await browser.newPage();
  await page.goto(origin);
  assert.equal(await page.textContent('#state'),'');
  await page.click('#share');
  await page.waitForFunction(()=>document.querySelector('#state').value==='current');
  await page.click('#pick');
  const send=()=>relay.send(grant.token,{kind:'mark',data:{n:3},id:'mark-one'});
  await send();await send();
  await page.waitForFunction(()=>document.querySelector('#marked').value==='3');
  const events=await relay.receive(grant.token);
  assert.ok(events.some(event=>event.kind==='picked'&&event.data.n===7));
  await page.waitForFunction(()=>document.querySelector('#state').value==='current');
  version='v2';
  await page.waitForFunction(()=>document.querySelector('#state').value==='reload-deferred');
  assert.equal(await page.getAttribute('main','data-build'),'v1');
  await page.uncheck('#dirty');
  await page.waitForFunction(()=>document.querySelector('main').dataset.build==='v2');
  await page.waitForFunction(()=>document.querySelector('#state').value==='current');
  assert.equal(await page.textContent('#marked'),''); // old command wasn't run in fresh document
  await page.click('#stop');
  await page.waitForFunction(()=>document.querySelector('#state').value==='disconnected');
  await assert.rejects(relay.receive(grant.token),{status:401});
});
