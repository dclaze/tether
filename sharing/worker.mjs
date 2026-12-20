import { createSharingHandler, headers } from './core.mjs';
import { createD1Store } from './d1.mjs';
import html from './viewer.html';
import css from './viewer.css';
import js from './viewer.js?source';

let lastCleanup = 0;
const assets = {
  '/viewer.css': { body: css, type: 'text/css; charset=utf-8' },
  '/viewer.js': { body: js, type: 'text/javascript; charset=utf-8' }
};

export default {
  async fetch(request, env, context) {
    const url = new URL(request.url);
    const asset = assets[url.pathname] || (/^\/viewer\/[A-Za-z0-9_-]{22}$/.test(url.pathname) ? { body: html, type: 'text/html; charset=utf-8' } : undefined);
    if (request.method === 'GET' && asset) {
      return new Response(asset.body, { headers: { ...headers, 'Content-Type': asset.type } });
    }
    const store = createD1Store(env.DB);
    const now = Date.now();
    if (now - lastCleanup > 60_000) {
      lastCleanup = now;
      const cleanup = store.cleanup(now).catch(() => {});
      if (context?.waitUntil) context.waitUntil(cleanup);
      else await cleanup;
    }
    return createSharingHandler({ store, publicOrigin: env.SHARING_PUBLIC_ORIGIN || url.origin })(request);
  },
  async scheduled(_event, env) {
    await createD1Store(env.DB).cleanup(Date.now());
  }
};
