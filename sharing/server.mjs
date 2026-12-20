import { createServer } from 'node:http';
import { Readable } from 'node:stream';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { webcrypto } from 'node:crypto';
import { createMemoryStore, createSharingHandler, headers } from './core.mjs';

globalThis.crypto ??= webcrypto;
const assets = Object.fromEntries(['viewer.html', 'viewer.css', 'viewer.js'].map(name =>
  [name, readFileSync(new URL(name, import.meta.url))]));
const types = { 'viewer.html': 'text/html; charset=utf-8', 'viewer.css': 'text/css; charset=utf-8', 'viewer.js': 'text/javascript; charset=utf-8' };

export function createSharingServer(options = {}) {
  const store = createMemoryStore();
  const handle = createSharingHandler({ ...options, store });
  const server = createServer(async (request, response) => {
    try {
      const requestOrigin = options.publicOrigin || `http://127.0.0.1:${server.address().port}`;
      const url = new URL(request.url, requestOrigin);
      if (request.method === 'GET' && (/^\/viewer\/[A-Za-z0-9_-]{22}$/.test(url.pathname) || url.pathname === '/viewer.css' || url.pathname === '/viewer.js')) {
        const name = url.pathname.startsWith('/viewer/') ? 'viewer.html' : url.pathname.slice(1);
        response.writeHead(200, { ...headers, 'Content-Type': types[name] });
        response.end(assets[name]);
        return;
      }
      const body = ['GET', 'HEAD'].includes(request.method) ? undefined : Readable.toWeb(request);
      const result = await handle(new Request(url, { method: request.method, headers: request.headers, body, duplex: 'half' }));
      response.writeHead(result.status, Object.fromEntries(result.headers));
      response.end(Buffer.from(await result.arrayBuffer()));
    } catch {
      if (!response.destroyed) response.writeHead(500, headers).end();
    }
  });
  server.requestTimeout = 15_000;
  server.headersTimeout = 10_000;
  server.maxRequestsPerSocket = 1000;
  const timer = setInterval(() => store.cleanup((options.clock || Date.now)()), 1000);
  timer.unref();
  server.on('close', () => { clearInterval(timer); store.clear(); });
  return server;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const server = createSharingServer({ publicOrigin: process.env.SHARING_PUBLIC_ORIGIN });
  server.listen(Number(process.env.PORT || 8787), process.env.HOST || '127.0.0.1', () => {
    console.log('Tether sharing relay listening on port', server.address().port);
  });
}
