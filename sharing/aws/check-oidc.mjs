import { pathToFileURL } from 'node:url';

export function checkClaims(claims) {
  if (claims.aud !== 'sts.amazonaws.com' ||
      claims.sub !== 'repo:dclaze@1400324/tether@1503428688:environment:tether-signaling-production-v2') {
    throw new Error('GitHub OIDC subject or audience differs from the configured AWS trust');
  }
}

async function main() {
  const requestUrl = process.env.ACTIONS_ID_TOKEN_REQUEST_URL;
  const requestToken = process.env.ACTIONS_ID_TOKEN_REQUEST_TOKEN;
  if (!requestUrl || !requestToken) throw new Error('GitHub OIDC request context unavailable');
  const url = new URL(requestUrl);
  if (url.protocol !== 'https:') throw new Error('GitHub OIDC request requires HTTPS');
  url.searchParams.set('audience', 'sts.amazonaws.com');
  const response = await fetch(url, { headers: { Authorization: `Bearer ${requestToken}` } });
  if (!response.ok) throw new Error(`GitHub OIDC request failed: ${response.status}`);
  const { value } = await response.json();
  const parts = value?.split('.');
  if (parts?.length !== 3) throw new Error('GitHub OIDC response is malformed');
  checkClaims(JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8')));
  process.stdout.write('GitHub OIDC subject and audience match the deployment trust.\n');
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
