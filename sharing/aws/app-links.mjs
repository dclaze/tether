import { createHash } from 'node:crypto';
import { agentGuide } from './agent-guide.mjs';

// Public, immutable-in-a-build association for the signed Tether preview.
// The Android manifest separately restricts handling to the /connect path.
const assetLinks = JSON.stringify([{
  relation: ['delegate_permission/common.handle_all_urls'],
  target: {
    namespace: 'android_app',
    package_name: 'chat.dclaze.tether.browser.jolt2',
    sha256_cert_fingerprints: [
      '32:8F:58:1B:B5:25:CA:94:80:EE:FB:34:E0:F5:64:45:FF:E1:2A:D9:96:4D:C2:22:5D:DE:E2:05:AA:66:88:26'
    ]
  }
}]);

// The fragment stays on the device. A package-targeted Android Chrome intent
// preserves the native HTTPS handler without exposing it to a custom scheme.
const connectScript = `(() => {
  const status = document.getElementById('status');
  const open = document.getElementById('open');
  let pending;
  function receiveInvitation() {
    const fragment = location.hash;
    if (fragment) history.replaceState(null, '', location.pathname);
    pending = /^#invite=[A-Za-z0-9_-]{1,3000}$/.test(fragment) ? fragment : null;
    open.hidden = !pending;
    open.disabled = false;
    status.textContent = pending ? 'Tap Open Tether to continue.' : 'This page needs a fresh connection invitation.';
  }
  open.addEventListener('click', () => {
    if (!pending) return;
    const fragment = pending;
    pending = null;
    open.disabled = true;
    status.textContent = 'Opening Tether. If nothing opens, this browser could not connect.';
    location.assign('intent://8jnduecwz1.execute-api.us-east-1.amazonaws.com/connect'
      + fragment + '#Intent;scheme=https;package=chat.dclaze.tether.browser.jolt2;end');
  });
  window.addEventListener('hashchange', receiveInvitation);
  receiveInvitation();
})();`;
const connectScriptHash = createHash('sha256').update(connectScript).digest('base64');

const connectPage = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="referrer" content="no-referrer">
  <link rel="icon" href="data:,">
  <title>Connect to Tether</title>
</head>
<body>
  <main>
    <h1>Connect to Tether</h1>
    <p>This private invitation opens the installed Tether app on your Android phone.</p>
    <p id="status">This page needs a fresh connection invitation.</p>
    <button type="button" id="open" hidden>Open Tether</button>
    <noscript>This browser cannot launch Tether from this page.</noscript>
  </main>
  <script>${connectScript}</script>
</body>
</html>`;

const headers = {
  'Cache-Control': 'no-store',
  'Content-Security-Policy': "default-src 'none'; img-src data:; connect-src 'none'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'; form-action 'none'",
  'Referrer-Policy': 'no-referrer',
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Cross-Origin-Resource-Policy': 'same-origin'
};

export function appLinkResponse(path, method, query) {
  if (path !== '/.well-known/assetlinks.json' && path !== '/connect' && path !== '/AGENTS.md') return null;
  if (query) return { statusCode: 400, headers, body: '' };
  if (!['GET', 'HEAD'].includes(method)) {
    return { statusCode: 405, headers: { ...headers, Allow: 'GET, HEAD' }, body: '' };
  }
  if (path === '/AGENTS.md') return {
    statusCode: 200,
    headers: { ...headers, 'Content-Type': 'text/markdown; charset=utf-8' },
    body: method === 'HEAD' ? '' : agentGuide
  };
  const association = path === '/.well-known/assetlinks.json';
  return {
    statusCode: 200,
    headers: { ...headers,
      'Content-Type': association ? 'application/json' : 'text/html; charset=utf-8',
      ...(association ? {} : {
        'Content-Security-Policy': headers['Content-Security-Policy'] + "; script-src 'sha256-" + connectScriptHash + "'"
      })
    },
    body: method === 'HEAD' ? '' : association ? assetLinks : connectPage
  };
}
