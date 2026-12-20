import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { chromium } from 'playwright-core';

const androidPeer = new URL('../android/app/src/main/assets/agent-peer/peer.js', import.meta.url);
const desktopPage = new URL('./peer.html', import.meta.url);
const desktopPeer = new URL('./peer.js', import.meta.url);
const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

async function waitFor(events, predicate, timeout = 10000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const found = events.find(predicate);
    if (found) return found;
    await sleep(50);
  }
  throw new Error('Expected peer event was not observed');
}

test('invitation expires without ending an established direct connection', { timeout: 20000 }, async context => {
  const server = createServer(async (request, response) => {
    const routes = { '/': desktopPage, '/peer.js': desktopPeer, '/android.js': androidPeer };
    if (request.url === '/android') return response.writeHead(200, { 'content-type': 'text/html' }).end('<script src="/android.js"></script>');
    if (!routes[request.url]) return response.writeHead(404).end();
    response.writeHead(200, { 'content-type': request.url.endsWith('.js') ? 'text/javascript' : 'text/html' });
    response.end(await readFile(routes[request.url]));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  context.after(() => new Promise(resolve => server.close(resolve)));
  const browser = await chromium.launch({ headless: true, executablePath: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' });
  context.after(() => browser.close());
  const android = await browser.newPage();
  const desktop = await browser.newPage();
  const androidEvents = [], desktopEvents = [];
  await android.exposeFunction('recordAgentEvent', raw => androidEvents.push(JSON.parse(raw)));
  await android.addInitScript(() => { window.agentNative = { postMessage: raw => window.recordAgentEvent(raw) }; });
  await desktop.exposeFunction('proofEvents', event => desktopEvents.push(event));
  const origin = `http://127.0.0.1:${server.address().port}`;
  await android.goto(`${origin}/android`);
  await desktop.goto(origin);
  const expires = Date.now() + 5000;
  await android.evaluate(deadline => window.tetherAgent.create('abcdefghijklmnopqrstuv', deadline, null), expires);
  const offer = await waitFor(androidEvents, event => event.type === 'offer');
  const answer = await desktop.evaluate(value => window.proof.answerOffer(value, null), offer);
  await android.evaluate(value => window.tetherAgent.applyAnswer(value), answer);
  await waitFor(androidEvents, event => event.type === 'open');
  await waitFor(desktopEvents, event => event.type === 'open');
  await sleep(Math.max(0, expires - Date.now()) + 300);
  await desktop.evaluate(() => window.proof.send('after invitation expiry'));
  await waitFor(androidEvents, event => event.type === 'request' && event.data === 'after invitation expiry');
  assert.equal(await android.evaluate(() => window.tetherAgent.send('still connected')), true);
  await waitFor(desktopEvents, event => event.type === 'message' && event.text === 'still connected');
});

test('an unconnected invitation still expires', { timeout: 10000 }, async context => {
  const browser = await chromium.launch({ headless: true, executablePath: process.env.CHROMIUM_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' });
  context.after(() => browser.close());
  const page = await browser.newPage();
  const events = [];
  await page.exposeFunction('recordAgentEvent', raw => events.push(JSON.parse(raw)));
  await page.addInitScript(() => { window.agentNative = { postMessage: raw => window.recordAgentEvent(raw) }; });
  await page.goto('about:blank');
  await page.addScriptTag({ path: androidPeer.pathname });
  await page.evaluate(deadline => window.tetherAgent.create('abcdefghijklmnopqrstuv', deadline, null), Date.now() + 1000);
  await waitFor(events, event => event.type === 'ended' && event.reason === 'expired', 4000);
});
