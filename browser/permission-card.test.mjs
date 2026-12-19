import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFileSync,existsSync} from 'node:fs';
import {chromium} from 'playwright-core';

test('permission card renders in Chromium, supports isolated theming and emits explicit choices',async t=>{
  const server=createServer((req,res)=>{
    if(req.url==='/permission-card.mjs'){
      res.writeHead(200,{'Content-Type':'text/javascript'});
      res.end(readFileSync(new URL('../permission-card.mjs',import.meta.url)));
      return;
    }
    res.writeHead(200,{'Content-Type':'text/html'});
    res.end(`<!doctype html><title>Permission card test</title>
      <style>body { margin:8px } button { background:hotpink }
        #themed { --tether-accent:#202060; --tether-font:monospace; --tether-radius:0px; }
        #themed::part(card) { border:3px double #202060; }
        #themed::part(approve) { background:#202060; }
      </style>
      <form><button type="submit" id="outside">Outside</button>
      <div id="mount"></div></form>
      <script type="module">
        import {createPermissionCard} from '/permission-card.mjs';
        const request={id:'a-request',resource:'resource-id',requester:{
          label:'<img src=x onerror="window.injected=true">',issuer:'trusted.example',kind:'service'},
          rights:['observe','<script>window.injected=true<\\/script>'],
          requestUntil:Date.now()+60000,status:'pending'};
        window.events=[];window.submits=0;
        document.querySelector('form').onsubmit=e=>{e.preventDefault();submits++};
        const card=createPermissionCard(request,{resourceLabel:'Learner',requestCode:'ABC-123',
          rightLabel:right=>right==='observe'?'<b>View activity</b>':right});
        card.id='default';
        const themed=createPermissionCard({...request,requestUntil:Date.now()+60000},{approveLabel:'Connect',denyLabel:'Decline'});
        themed.id='themed';
        const expired=createPermissionCard({...request,requestUntil:Date.now()-1000});
        expired.id='expired';
        const approved=createPermissionCard({...request,status:'approved'});
        approved.id='approved';
        for(const item of [card,themed,expired,approved]){
          document.querySelector('#mount').append(item);
          for(const name of ['tether-approve','tether-deny']){
            item.addEventListener(name,e=>events.push([e.type,e.detail]));
          }
        }
      </script>`);
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>server.close());
  const browser=await chromium.launch({headless:true,...(existsSync(chromium.executablePath())?{executablePath:chromium.executablePath()}:{channel:'chrome'})});
  t.after(()=>browser.close());
  const page=await browser.newPage({viewport:{width:320,height:700}});
  await page.goto('http://127.0.0.1:'+server.address().port);
  const card=page.locator('#default');
  const approve=card.getByRole('button',{name:'Approve'});
  const deny=card.getByRole('button',{name:'Deny'});
  await approve.waitFor();
  assert.equal(await card.getByRole('region',{name:'Permission request'}).count(),1);
  // Shadow-root text and accessibility roles are queryable by the browser.
  assert.match(await card.locator('[part=card]').innerText(),/ABC-123/);
  assert.match(await card.locator('[part=card]').innerText(),/Learner/);
  assert.match(await card.locator('[part=card]').innerText(),/resource-id/);
  assert.match(await card.locator('[part=card]').innerText(),/trusted\.example/);
  assert.match(await card.locator('[part=card]').innerText(),/Conversation not independently verified/i);
  assert.equal(await card.locator('img, script').count(),0);
  assert.equal(await page.evaluate(()=>window.injected),undefined);
  assert.ok(await card.getByText('<img src=x onerror="window.injected=true">',{exact:true}).isVisible());
  assert.ok(await card.getByText('<script>window.injected=true</script>',{exact:true}).isVisible());
  assert.ok(await card.getByText('<b>View activity</b>',{exact:true}).isVisible());
  assert.ok(await card.getByText('observe',{exact:true}).isVisible());
  assert.equal(await card.locator('b').count(),0);
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),320);
  assert.equal(await page.locator('#expired').getByRole('button',{name:'Approve'}).isDisabled(),true);
  assert.equal(await page.locator('#expired').getByRole('button',{name:'Deny'}).isDisabled(),true);
  assert.equal(await page.locator('#approved').getByRole('button',{name:'Approve'}).isDisabled(),true);
  assert.equal(await page.evaluate(()=>events.length),0);
  const defaultStyle=await approve.evaluate(el=>getComputedStyle(el).backgroundColor);
  assert.notEqual(defaultStyle,'rgb(255, 105, 180)');
  const themed=page.locator('#themed');
  assert.equal(await themed.getByRole('button',{name:'Connect'}).evaluate(el=>getComputedStyle(el).backgroundColor),'rgb(32, 32, 96)');
  assert.equal(await themed.locator('[part=card]').evaluate(el=>getComputedStyle(el).borderTopWidth),'3px');
  assert.equal(await themed.locator('[part=card]').evaluate(el=>getComputedStyle(el).borderTopLeftRadius),'0px');
  assert.equal(await themed.getByRole('button',{name:'Connect'}).evaluate(el=>getComputedStyle(el).fontFamily),'monospace');
  assert.equal(await page.locator('#outside').evaluate(el=>getComputedStyle(el).backgroundColor),'rgb(255, 105, 180)');
  await card.evaluate(el=>el.tetherSetBusy(true));
  assert.equal(await card.getByRole('status').innerText(),'Processing decision…');
  assert.equal(await approve.isDisabled(),true);
  assert.equal(await deny.isDisabled(),true);
  await card.evaluate(el=>el.shadowRoot.querySelector('[part=approve]').click());
  assert.equal(await page.evaluate(()=>events.length),0);
  await card.evaluate(el=>el.tetherSetBusy(false));
  assert.equal(await approve.isDisabled(),false);
  await approve.evaluate(el=>el.click());
  assert.equal(await page.evaluate(()=>events.length),0);
  await approve.focus();
  await page.keyboard.press('Enter');
  await deny.click();
  assert.deepEqual(await page.evaluate(()=>events),[
    ['tether-approve',{id:'a-request',rights:['observe','<script>window.injected=true</script>']}],
    ['tether-deny',{id:'a-request'}]
  ]);
  await themed.getByRole('button',{name:'Connect'}).click();
  await themed.getByRole('button',{name:'Decline'}).click();
  assert.deepEqual(await page.evaluate(()=>events.slice(2)),[
    ['tether-approve',{id:'a-request',rights:['observe','<script>window.injected=true</script>']}],
    ['tether-deny',{id:'a-request'}]
  ]);
  assert.equal(await page.evaluate(()=>submits),0);
});
