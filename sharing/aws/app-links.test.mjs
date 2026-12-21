import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { runInNewContext } from 'node:vm';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { createHandler } from './lambda.mjs';
import { buildViewerShell } from './viewer-shell.mjs';

const noDatabase = { DB: { prepare() { throw Error('Static app links must not access database'); } } };
const handler = createHandler(noDatabase, buildViewerShell());
const event = (method, rawPath, rawQueryString = '') => ({
  version: '2.0', rawPath, rawQueryString,
  requestContext: { http: { sourceIp: '203.0.113.1', method }, domainName: 'local.test' }
});
const associationPath = '/.well-known/assetlinks.json';

test('public Android association declares only the exact signed preview package', async () => {
  const response = await handler(event('GET', associationPath));
  assert.equal(response.statusCode, 200);
  assert.equal(response.headers['Content-Type'], 'application/json');
  assert.equal(response.headers.Location, undefined);
  assert.deepEqual(JSON.parse(response.body), [{
    relation: ['delegate_permission/common.handle_all_urls'],
    target: {
      namespace: 'android_app',
      package_name: 'chat.dclaze.tether.browser.jolt2',
      sha256_cert_fingerprints: ['32:8F:58:1B:B5:25:CA:94:80:EE:FB:34:E0:F5:64:45:FF:E1:2A:D9:96:4D:C2:22:5D:DE:E2:05:AA:66:88:26']
    }
  }]);
  assert.equal((await handler(event('HEAD', associationPath))).body, '');
});

test('fallback page is generic, hash-CSP, no database access and exact routes', async () => {
  const response = await handler(event('GET', '/connect'));
  assert.equal(response.statusCode, 200);
  assert.equal(response.headers['Cache-Control'], 'no-store');
  assert.equal(response.headers['Referrer-Policy'], 'no-referrer');
  assert.equal(response.headers['X-Content-Type-Options'], 'nosniff');
  assert.equal(response.headers['X-Frame-Options'], 'DENY');
  assert.match(response.headers['Content-Security-Policy'], /connect-src 'none'/);
  assert.match(response.headers['Content-Security-Policy'], /frame-ancestors 'none'/);
  const script = response.body.match(/<script>([\s\S]+)<\/script>/)[1];
  const digest = createHash('sha256').update(script).digest('base64');
  assert.ok(response.headers['Content-Security-Policy'].includes("'sha256-" + digest + "'"));
  assert.ok(!response.headers['Content-Security-Policy'].includes('unsafe-inline'));
  assert.deepEqual(await handler({ ...event('GET', '/connect'), headers: { Authorization: 'Bearer synthetic' } }), response);
  for (const path of [associationPath, '/connect']) {
    assert.equal((await handler(event('HEAD', path))).body, '');
    assert.equal((await handler(event('GET', path, 'invite=synthetic'))).statusCode, 400);
    assert.equal((await handler(event('POST', path))).statusCode, 405);
  }
  assert.equal((await handler(event('GET', '/viewer'))).statusCode, 200);
  assert.equal((await handler(event('GET', '/v1/rooms'))).statusCode, 503);
});

test('fallback only constructs an explicit package-targeted intent after one user gesture', async () => {
  const response = await handler(event('GET', '/connect'));
  const script = response.body.match(/<script>([\s\S]+)<\/script>/)[1];
  const assignments = [];
  const status = {};
  const open = { addEventListener(name, listener) { this[name] = listener; } };
  const window = { addEventListener(name, listener) { this[name] = listener; } };
  const location = { hash: '#invite=synthetic_base64url-123', pathname: '/connect', assign: url => assignments.push(url) };
  const history = { replaceState(_state, _title, path) { assert.equal(path, '/connect'); location.hash = ''; } };
  runInNewContext(script, { document: { getElementById: id => id === 'open' ? open : status }, window, location, history });
  assert.equal(location.hash, '');
  assert.equal(open.hidden, false);
  assert.deepEqual(assignments, []);
  location.hash = '#invite=replacement_123';
  window.hashchange();
  assert.equal(location.hash, '');
  open.click();
  open.click();
  assert.deepEqual(assignments, [
    'intent://8jnduecwz1.execute-api.us-east-1.amazonaws.com/connect#invite=replacement_123#Intent;scheme=https;package=chat.dclaze.tether.browser.jolt2;end'
  ]);
  location.hash = '#invite=abc#Intent;package=other.app';
  window.hashchange();
  assert.equal(location.hash, '');
  assert.equal(open.hidden, true);
  open.click();
  assert.equal(assignments.length, 1);
});

const chromePath = [process.env.CHROME_BIN, '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser'].find(path => path && existsSync(path));
test('fallback renders locally with strict CSP, scrubs fragments and makes no network requests',
  { timeout: 30_000, skip: chromePath ? false : 'Chrome unavailable' }, async () => {
    const requests = [];
    const server = createServer(async (request, response) => {
      requests.push(request.url);
      const url = new URL(request.url, 'http://localhost');
      const result = await handler(event(request.method, url.pathname, url.search.slice(1)));
      response.writeHead(result.statusCode, result.headers).end(result.body);
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    let browser;
    try {
      browser = await chromium.launch({ executablePath: chromePath, headless: true, args: ['--no-sandbox'] });
      const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
      const errors = [];
      const external = [];
      const base = 'http://127.0.0.1:' + server.address().port;
      page.on('pageerror', error => errors.push(error.message));
      page.on('console', message => { if (message.type() === 'error' && /Content Security Policy/i.test(message.text())) errors.push(message.text()); });
      await page.route('**/*', async route => {
        if (route.request().url().startsWith(base)) return route.continue();
        external.push(route.request().url()); return route.abort();
      });
      await page.goto(base + '/connect#invite=synthetic_123');
      await page.waitForFunction(() => !location.hash);
      assert.equal(await page.getByRole('button', { name: 'Open Tether' }).isVisible(), true);
      assert.equal(await page.locator('#status').textContent(), 'Tap Open Tether to continue.');
      await page.goto(base + '/connect#invite=invalid%20fragment');
      await page.waitForFunction(() => !location.hash);
      assert.equal(await page.getByRole('button', { name: 'Open Tether' }).isVisible(), false);
      assert.equal(await page.locator('#status').textContent(), 'This page needs a fresh connection invitation.');
      assert.deepEqual(requests, ['/connect']);
      assert.deepEqual(external, []);
      assert.deepEqual(errors, []);
    } finally {
      if (browser) await browser.close();
      await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
    }
  });

test('public agent guide is static, private-capability-free and usable by MCP clients', async () => {
  const response = await handler(event('GET', '/AGENTS.md'));
  assert.equal(response.statusCode, 200);
  assert.equal(response.headers['Content-Type'], 'text/markdown; charset=utf-8');
  assert.equal(response.headers['Cache-Control'], 'no-store');
  assert.equal(response.headers['Referrer-Policy'], 'no-referrer');
  assert.equal(response.headers['X-Content-Type-Options'], 'nosniff');
  assert.match(response.headers['Content-Security-Policy'], /default-src 'none'/);
  assert.match(response.body, /webrtc-proof\/mcp\.mjs/);
  assert.match(response.body, /tether_connect_link/);
  assert.match(response.body, /explicit phone\s+approval/);
  assert.match(response.body, /guest choice cannot grant agent control/);
  assert.match(response.body, /DURABLE-AGENT\.md/);
  assert.doesNotMatch(response.body, /#invite=|\?token=|\.execute-api\.|\/Users\//);
  const head = await handler(event('HEAD', '/AGENTS.md'));
  assert.deepEqual(head, { ...response, body: '' });
  const query = await handler(event('GET', '/AGENTS.md', 'private=synthetic'));
  assert.equal(query.statusCode, 400);
  assert.equal(query.body, '');
  const post = await handler(event('POST', '/AGENTS.md'));
  assert.equal(post.statusCode, 405);
  assert.equal(post.headers.Allow, 'GET, HEAD');
  assert.equal(post.body, '');
});
