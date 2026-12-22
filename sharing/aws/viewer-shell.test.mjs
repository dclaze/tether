import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { gzipSync } from 'node:zlib';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { buildViewerShell } from './viewer-shell.mjs';
import { createHandler, decodeViewerShell } from './lambda.mjs';

const origin = 'https://8jnduecwz1.execute-api.us-east-1.amazonaws.com';
const shell = buildViewerShell();
const noDatabase = { DB: { prepare() { throw Error('Viewer must not access database'); } } };
const handler = createHandler(noDatabase, shell);
const event = (method, rawPath = '/viewer', rawQueryString = '') => ({
  version: '2.0', rawPath, rawQueryString,
  requestContext: { http: { sourceIp: '203.0.113.1', method }, domainName: 'local.test' }
});

test('compressed inline viewer exactly preserves its page and policy', () => {
  const encoded = gzipSync(Buffer.from(JSON.stringify(shell))).toString('base64');
  assert.deepEqual(decodeViewerShell(encoded), shell);
});

test('generic viewer response is static, strict and independent of room admission', async () => {
  const first = await handler(event('GET'));
  const second = await handler({ ...event('GET'), headers: { Authorization: 'Bearer synthetic' } });
  assert.deepEqual(first, second);
  assert.equal(first.statusCode, 200);
  assert.equal(first.headers['Cache-Control'], 'no-store');
  assert.equal(first.headers['Referrer-Policy'], 'no-referrer');
  assert.equal(first.headers['X-Content-Type-Options'], 'nosniff');
  assert.equal(first.headers['X-Frame-Options'], 'DENY');
  assert.match(first.headers['Content-Security-Policy'], /frame-ancestors 'none'/);
  assert.match(first.headers['Content-Security-Policy'], /default-src 'none'/);
  const contents = [first.body.match(/<script>([\s\S]+)<\/script>/)[1], first.body.match(/<style>([\s\S]+)<\/style>/)[1]];
  for (const content of contents) {
    const digest = createHash('sha256').update(content).digest('base64');
    assert.ok(first.headers['Content-Security-Policy'].includes("'sha256-" + digest + "'"));
  }
  assert.ok(!first.headers['Content-Security-Policy'].includes('unsafe-inline'));
  assert.equal((await handler(event('HEAD'))).body, '');
  assert.equal((await handler(event('GET', '/viewer', 'invite=synthetic'))).statusCode, 400);
  assert.equal((await handler(event('POST'))).statusCode, 405);
  assert.equal((await handler(event('GET', '/v1/rooms'))).statusCode, 503);
});

const chromePath = [process.env.CHROME_BIN, '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser'].find(path => path && existsSync(path));

test('single-response viewer renders, strips fragment, rejects agent invite and waits for admission',
  { timeout: 30_000, skip: chromePath ? false : 'Chrome unavailable' }, async () => {
    const localRequests = [];
    const server = createServer(async (request, response) => {
      const url = new URL(request.url, 'http://localhost');
      localRequests.push(url.pathname);
      const result = await handler(event(request.method, url.pathname, url.search.slice(1)));
      response.writeHead(result.statusCode, result.headers).end(result.body);
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    let browser;
    try {
      browser = await chromium.launch({ executablePath: chromePath, headless: true, args: ['--no-sandbox'] });
      const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
      const errors = [];
      page.on('pageerror', error => errors.push(error.message));
      page.on('console', message => { if (message.type() === 'error' && /Content Security Policy/i.test(message.text())) errors.push(message.text()); });
      const relayRequests = [];
      const expiresAt = Date.now() + 110_000;
      // Fully intercepted synthetic relay. CI never creates a hosted room.
      await page.route(origin + '/**', async route => {
        const request = route.request();
        const method = request.method();
        relayRequests.push(method + ' ' + new URL(request.url()).pathname);
        const headers = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'Authorization, Content-Type',
          'Access-Control-Allow-Methods': 'GET, POST, OPTIONS' };
        if (method === 'OPTIONS') return route.fulfill({ status: 204, headers, body: '' });
        return route.fulfill({ status: method === 'POST' ? 201 : 200, headers,
          contentType: 'application/json',
          body: JSON.stringify(method === 'POST' ? { peerToken: 'p'.repeat(43) } :
            { joined: true, approved: false, expiresAt, messages: [] }) });
      });
      const invite = role => JSON.stringify({ expiresAt, id: 'i'.repeat(22), inviteToken: 't'.repeat(43), key: 'k'.repeat(43), origin, role });
      const url = role => `http://127.0.0.1:${server.address().port}/viewer#invite=${Buffer.from(invite(role)).toString('base64url')}`;
      await page.goto(url('agent'));
      assert.equal(new URL(page.url()).hash, '');
      assert.equal(await page.locator('#invite').inputValue(), '');
      await page.locator('#error').waitFor({ state: 'visible' });
      assert.equal(relayRequests.length, 0);
      assert.equal(await page.locator('#frame').isVisible(), false);
      await page.goto(url('viewer'));
      await page.waitForFunction(() => location.hash === '');
      assert.equal(relayRequests.length, 0);
      assert.equal(await page.locator('#invite').inputValue(), invite('viewer'));
      await page.locator('#name').fill('Synthetic viewer');
      await page.getByRole('button', { name: 'Join view-only' }).click();
      await page.waitForFunction(() => document.querySelector('#status').textContent === 'Waiting for host approval…');
      await page.waitForFunction(() => !document.querySelector('#session').hidden);
      assert.ok(relayRequests.some(request => request.endsWith('/join')));
      assert.equal(await page.locator('#frame').isVisible(), false);
      assert.equal(await page.locator('#controls').isVisible(), false);
      assert.equal(errors.length, 0, errors.join('\n'));
      assert.deepEqual(localRequests, ['/viewer']);
    } finally {
      if (browser) await browser.close();
      await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
    }
  });
