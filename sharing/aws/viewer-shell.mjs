import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { buildSync } from 'esbuild';

const viewerDirectory = new URL('../../viewer-web/', import.meta.url);
const hash = content => "'sha256-" + createHash('sha256').update(content).digest('base64') + "'";

function replaceOne(html, marker, replacement) {
  if (html.split(marker).length !== 2) throw new Error('Viewer entry marker changed');
  return html.replace(marker, () => replacement);
}

// Build once at CDK synthesis. Opening the generic viewer uses one API request,
// even when the signaling stage is serving a peer negotiation.
export function buildViewerShell() {
  let html = readFileSync(new URL('index.html', viewerDirectory), 'utf8');
  const css = readFileSync(new URL('viewer.css', viewerDirectory), 'utf8');
  const script = buildSync({
    entryPoints: [fileURLToPath(new URL('viewer.mjs', viewerDirectory))],
    bundle: true, write: false, platform: 'browser', format: 'iife', minify: true,
    target: ['safari15', 'chrome100'], legalComments: 'none'
  }).outputFiles[0].text;
  if (/<\/script/i.test(script) || /<\/style/i.test(css)) throw new Error('Unsafe inline viewer content');
  const meta = html.match(/<meta http-equiv="Content-Security-Policy"[^>]*>/g);
  if (meta?.length !== 1) throw new Error('Viewer policy marker changed');
  html = replaceOne(html, meta[0], '');
  html = replaceOne(html, '<link rel="stylesheet" href="./viewer.css">', '<style>' + css + '</style>');
  html = replaceOne(html, '<script type="module" src="./viewer.mjs"></script>', '<script>' + script + '</script>');
  // A data favicon avoids a second unauthenticated browser request.
  html = replaceOne(html, '</head>', '<link rel="icon" href="data:,"></head>');
  const policy = [
    "default-src 'none'",
    'script-src ' + hash(script),
    'style-src ' + hash(css),
    'img-src data:',
    'connect-src https://8jnduecwz1.execute-api.us-east-1.amazonaws.com',
    "frame-ancestors 'none'",
    "object-src 'none'",
    "base-uri 'none'",
    "form-action 'none'"
  ].join('; ');
  return {
    body: html,
    headers: {
      'Content-Type': 'text/html; charset=utf-8',
      'Content-Security-Policy': policy,
      'Referrer-Policy': 'no-referrer',
      'X-Content-Type-Options': 'nosniff',
      'X-Frame-Options': 'DENY',
      'Cross-Origin-Resource-Policy': 'same-origin',
      'Cache-Control': 'no-store'
    }
  };
}
