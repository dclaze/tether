import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const require=createRequire(import.meta.url);
const {chromium}=require('playwright-core');
const root=dirname(fileURLToPath(import.meta.url));
const origin='https://8jnduecwz1.execute-api.us-east-1.amazonaws.com';
const invitation=id=>JSON.stringify({role:'viewer',origin,id:id.repeat(22),inviteToken:'a'.repeat(43),key:'b'.repeat(43),expiresAt:Date.now()+120000});
const fragment=value=>'#invite='+Buffer.from(value).toString('base64url');
const server=createServer(async(req,res)=>{
  const path=req.url==='/'?'index.html':req.url.slice(1);
  if(!['index.html','viewer.css','viewer.mjs','signal-crypto.mjs'].includes(path)){res.writeHead(404).end();return;}
  res.writeHead(200,{'Content-Type':path.endsWith('.html')?'text/html':path.endsWith('.css')?'text/css':'text/javascript'}).end(await readFile(join(root,path)));
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const browser=await chromium.launch({headless:true,executablePath:process.env.CHROMIUM_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
try{
  const page=await browser.newPage({viewport:{width:390,height:844}});
  const requests=[];
  page.on('request',r=>{if(r.url().startsWith(origin))requests.push(r.method());});
  const first=invitation('a'), second=invitation('b');
  await page.goto(`http://127.0.0.1:${server.address().port}/${fragment(first)}`);
  await page.waitForFunction(()=>location.hash==='');
  assert.equal(await page.locator('#invite').inputValue(),first);
  assert.equal(await page.locator('#invite').getAttribute('type'),'password');
  await page.evaluate(value=>location.hash=value,fragment(second));
  await page.waitForFunction(()=>location.hash==='');
  assert.equal(await page.locator('#invite').inputValue(),second);
  await page.evaluate(value=>location.hash=value,fragment('{"role":"agent"}'));
  await page.waitForFunction(()=>location.hash==='');
  assert.equal(await page.locator('#invite').inputValue(),'');
  assert.equal(await page.locator('#error').isVisible(),true);
  assert.deepEqual(requests,[],'Pasted invitation must not connect until viewer explicitly joins');
  console.log('Initial and same-document viewer fragments hidden, replaced and rejected safely before join.');
}finally{
  await browser.close();
  await new Promise(resolve=>{server.close(resolve);server.closeAllConnections();});
}
