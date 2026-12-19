import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {startDesk} from './desk.mjs';
import {chromium} from 'playwright-core';
import {existsSync} from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';

const launchOptions={headless:true,...(existsSync(chromium.executablePath())?
  {executablePath:chromium.executablePath()}:{channel:'chrome'})};

test('user grants control on an ordinary HTML page, reviews commands and can take it back',async t=>{
  const server=createServer((req,res)=>{
    res.writeHead(200,{'content-type':'text/html'});
    res.end(`<!doctype html><title>Inventory</title><h1>Shipment 42</h1>
      <input type="search" aria-label="Find"><input type="password" value="never-export">
      <input autocomplete="one-time-code" value="must-not-leak">
      <button onclick="document.querySelector('output').textContent='Sorted'">Sort</button>
      <button hidden>Hidden</button><output></output>`);
  });
  await new Promise(r=>server.listen(0,'127.0.0.1',r));
  t.after(()=>server.close());
  const origin='http://127.0.0.1:'+server.address().port;
  const desk=await startDesk(launchOptions);
  t.after(()=>desk.close());
  const {panel,page}=desk;
  await panel.fill('#address',origin);
  await panel.click('#open');
  await page.waitForSelector('button');
  await panel.waitForFunction(()=>!document.querySelector("#watch").disabled);
  assert.deepEqual(desk.status(),{state:'disconnected'});
  await assert.rejects(desk.events(0,0),/disconnected/);
  await panel.click('#watch');
  const [first]=await desk.events(0,4000);
  assert.equal(first.kind,'page');
  assert.equal(first.data.controls.length,2);
  assert.doesNotMatch(JSON.stringify(first),/never-export|must-not-leak|Shipment 42|Hidden/);
  const click={kind:'click',revision:first.data.revision,index:1};
  await assert.rejects(desk.act(click),/control/);
  await panel.click('#stop');
  await panel.check('#text');
  await panel.click('#control');
  const [view]=await desk.events(0,4000);
  assert.match(view.data.text,/Shipment 42/);
  await assert.rejects(desk.act(click),/stale/);
  const cmd={...click,revision:view.data.revision};
  const denied=desk.act(cmd);
  await panel.click('#deny',{timeout:3000});
  assert.equal((await denied).status,'denied');
  assert.equal(await page.textContent('output'),'');
  const accepted=desk.act(cmd);
  await panel.click('#approve',{timeout:3000});
  assert.equal((await accepted).status,'applied');
  assert.equal(await page.textContent('output'),'Sorted');
  await assert.rejects(desk.act(cmd),/stale/);
  const batch=await desk.events(view.seq,3000);
  const updated=batch.filter(e=>e.kind==='page').at(-1);
  assert.match(updated.data.text,/Sorted/);
  const waiting=desk.act({kind:'fill',index:0,revision:updated.data.revision,text:'Limes'});
  await panel.waitForSelector('#approve');
  await panel.click('#stop');
  assert.equal((await waiting).status,'revoked');
  assert.equal(await page.inputValue('[type=search]'),'');
  await assert.rejects(desk.events(0,0),/disconnected/);
  await panel.uncheck('#review');
  await panel.click('#control');
  const [fresh]=await desk.events(0,4000);
  const result=await desk.act({kind:'fill',index:0,revision:fresh.data.revision,text:'Basil'});
  assert.equal(result.status,'applied');
  assert.equal(await page.inputValue('[type=search]'),'Basil');
  assert.doesNotMatch(JSON.stringify(await desk.events(0,0)),/Basil/);
  await page.goto('about:blank');
  await delay(100);
  assert.equal(desk.status().state,'disconnected');
});
