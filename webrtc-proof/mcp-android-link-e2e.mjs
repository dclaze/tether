import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';

const exec=promisify(execFile);
const adb=process.env.ADB || `${process.env.HOME}/Library/Android/sdk/platform-tools/adb`;
const serial=process.env.ANDROID_SERIAL || 'emulator-5554';
const app='chat.dclaze.tether.browser.jolt2.sharetest';
const base=process.env.TETHER_SIGNALING_ORIGIN || 'https://localhost:28765/teststage';
const certificate=fileURLToPath(new URL('./android-fixture/app/build/generated/fixture-res/raw/tether_fixture_ca.pem',import.meta.url));
const client=new Client({name:'synthetic-agent-connect-link',version:'1'});
const transport=new StdioClientTransport({
  command:process.execPath,args:[fileURLToPath(new URL('./mcp.mjs',import.meta.url))],
  env:{...process.env,TETHER_SIGNALING_ORIGIN:base,...(base.startsWith('https://localhost:')?{NODE_EXTRA_CA_CERTS:certificate}:{}),
    NODE_OPTIONS:'--dns-result-order=ipv4first',CHROMIUM_PATH:process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'}
});
async function waitFor(check,timeout=60000) {
  const deadline=Date.now()+timeout;
  while(Date.now()<deadline){if(await check())return;await new Promise(resolve=>setTimeout(resolve,250));}
  throw new Error('Synthetic link fixture timeout');
}
const exists=async name=>{try{await exec(adb,['-s',serial,'shell','run-as',app,'test','-f',`files/${name}`],{timeout:3000});return true;}catch{return false;}};
const touch=name=>exec(adb,['-s',serial,'shell','run-as',app,'touch',`files/${name}`]);
async function writePrivate(name,value) {
  // Capability is passed through stdin only, never command-line args or test output.
  const child=spawn(adb,['-s',serial,'shell','run-as',app,'sh','-c',`"umask 077; cat > files/${name}.tmp && mv files/${name}.tmp files/${name}"`],{stdio:['pipe','ignore','ignore']});
  await new Promise((resolve,reject)=>{child.once('error',reject);child.once('close',code=>code===0?resolve():reject(new Error('Private fixture write failed')));child.stdin.end(value);});
}
const call=(name,args={})=>client.callTool({name,arguments:args});
const status=async()=>(await call('tether_status')).structuredContent.state;
async function invite() {
  const result=await call('tether_connect_link',{stun:process.env.TETHER_TEST_STUN ?? 'stun:stun.l.google.com:19302'});
  assert.equal(result.isError,undefined); const link=result.structuredContent.link;
  const url=new URL(link); assert.equal(url.search,''); assert.equal(url.href.split('#')[0],base+'/connect');
  assert.match(url.hash,/^#invite=[A-Za-z0-9_-]+$/);
  const payload=JSON.parse(Buffer.from(url.hash.slice(8),'base64url'));
  assert.equal(payload.role,'agent-host');
  assert.equal(payload.origin,base);
  assert.equal(payload.expiresAt,result.structuredContent.expiresAt);
  assert.equal((await call('tether_status')).structuredContent.link,undefined);
  return link;
}
try {
  await client.connect(transport);
  await waitFor(()=>exists('agent-link-ready'));
  const denied=await invite();
  await writePrivate('agent-link-deny.txt',denied);
  await waitFor(()=>exists('agent-link-deny-visible'));
  assert.equal(await status(),'awaiting-owner-approval');
  assert.equal((await call('tether_view_canvas')).isError,true);
  await touch('agent-link-deny-now');
  await waitFor(async()=>await status()==='closed');
  const approved=await invite();
  assert.notEqual(approved,denied);
  await writePrivate('agent-link-approve.txt',approved);
  await waitFor(()=>exists('agent-link-approve-visible'));
  assert.equal(await status(),'awaiting-owner-approval');
  assert.equal((await call('tether_view_canvas')).isError,true);
  await touch('agent-link-approve-now');
  await waitFor(async()=>await status()==='connected');
  await waitFor(()=>exists('agent-link-connected'));
  const canvas=await call('tether_view_canvas');assert.equal(canvas.structuredContent.allowed,true);
  assert.equal((await call('tether_jolt_message',{text:'Synthetic link message'})).structuredContent.allowed,true);
  await waitFor(()=>exists('agent-link-message'));
  assert.equal((await call('tether_disconnect')).structuredContent.state,'closed');
  process.stdout.write('Synthetic connect-link passed: cold/warm owner consent, deny, exact MCP grant, replay, canvas and rendered Jolt message.\n');
} finally { await client.close(); }
