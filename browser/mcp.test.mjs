import {test} from 'node:test';
import assert from 'node:assert/strict';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {StdioClientTransport} from '@modelcontextprotocol/sdk/client/stdio.js';
import {InMemoryTransport} from '@modelcontextprotocol/sdk/inMemory.js';
import {fileURLToPath} from 'node:url';
import {existsSync} from 'node:fs';
import {chromium} from 'playwright-core';
import {startDesk} from './desk.mjs';
import {createServer} from './mcp.mjs';

const newClient=()=>new Client({name:'fixture-client',version:'1.0.0'});

test('an independent agent can discover the stdio server and has no ambient authority',async t=>{
  const client=newClient();
  const transport=new StdioClientTransport({command:process.execPath,
    args:[fileURLToPath(new URL('mcp.mjs',import.meta.url))]});
  await client.connect(transport);
  t.after(()=>client.close());
  const {tools}=await client.listTools();
  assert.deepEqual(tools.map(x=>x.name).sort(),['relay_act','relay_disconnect','relay_events','relay_open','relay_status']);
  const status=await client.callTool({name:'relay_status',arguments:{}});
  assert.deepEqual(status.structuredContent,{state:'closed'});
  const noGrant=await client.callTool({name:'relay_events',arguments:{}});
  assert.equal(noGrant.isError,true);
});

test('MCP client receives site changes and controls one approved origin',async t=>{
  let desk;
  const {server,close}=createServer(async()=>{
    const path=chromium.executablePath();
    desk=await startDesk({headless:true,...(existsSync(path)?{executablePath:path}:{channel:'chrome'})});
    return desk;
  });
  const [left,right]=InMemoryTransport.createLinkedPair();
  const client=newClient();
  await server.connect(left);
  await client.connect(right);
  t.after(async()=>{await close();await client.close();await server.close()});
  const call=(name,args={})=>client.callTool({name,arguments:args});
  assert.equal((await call('relay_open')).structuredContent.state,'disconnected');
  const {page,panel}=desk;
  await page.route('https://fixture.example/**',route=>route.fulfill({
    contentType:'text/html',body:'<button onclick="this.innerText=\'Done\'">Count</button><a href="/two">Details</a>'}));
  await page.goto('https://fixture.example/');
  await panel.uncheck('#review');
  await panel.click('#control');
  const res=(await call('relay_events',{wait:3000})).structuredContent;
  const {revision,controls}=res.events[0].data;
  assert.equal(controls[0].label,'Count');
  const bad=await call('relay_act',{kind:'evaluate',revision});
  assert.equal(bad.isError,true);
  const clicked=await call('relay_act',{kind:'click',index:0,revision});
  assert.equal(clicked.structuredContent.status,'applied');
  const after=(await call('relay_events',{after:res.nextAfter})).structuredContent;
  assert.equal(after.events.at(-1).data.controls[0].label,'Done');
  const before=after.nextAfter;
  const incoming=call('relay_events',{after:before,wait:4000});
  await page.click('button');
  await page.evaluate(()=>document.querySelector('button').innerText='Manual edit');
  assert.equal((await incoming).structuredContent.events.at(-1).data.controls[0].label,'Manual edit');
  await panel.click('#stop');
  assert.equal((await call('relay_events')).isError,true);
  assert.equal((await call('relay_disconnect')).structuredContent.state,'closed');
});
