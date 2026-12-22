import * as dynamo from '@aws-sdk/client-dynamodb';
import { gunzipSync } from 'node:zlib';
import worker from '../rendezvous.mjs';
import { createDynamoD1 } from './dynamo-store.mjs';
import { appLinkResponse } from './app-links.mjs';

const client = new dynamo.DynamoDBClient({});
const DB = createDynamoD1({ client, commands: dynamo, table: process.env.TETHER_TABLE });
const env = { DB, TETHER_RATE_KEY: process.env.TETHER_RATE_KEY };

export function createHandler(runtime, viewerShell = null) {
  return async event => {
    if (event.source === 'aws.events' && event['detail-type'] === 'Scheduled Event') {
      await worker.scheduled(event, runtime);
      return { cleaned: true };
    }
    const http = event.requestContext?.http;
    if (event.version !== '2.0' || !http?.sourceIp || !http?.method || !event.requestContext?.domainName) {
      return { statusCode: 400, body: '{"error":"Invalid gateway request"}' };
    }
    const staticAppLink = appLinkResponse(event.rawPath, http.method.toUpperCase(), event.rawQueryString);
    if (staticAppLink) return staticAppLink;
    // Static, generic shell. No invitation, identity, room or database lookup.
    if (viewerShell && event.rawPath === '/viewer') {
      const method = http.method.toUpperCase();
      if (event.rawQueryString) return { statusCode: 400, headers: { 'Cache-Control': 'no-store' }, body: '' };
      if (!['GET', 'HEAD'].includes(method)) return { statusCode: 405,
        headers: { 'Cache-Control': 'no-store', Allow: 'GET, HEAD' }, body: '' };
      return { statusCode: 200, headers: viewerShell.headers, body: method === 'HEAD' ? '' : viewerShell.body };
    }
    const headers = new Headers(event.headers || {});
    headers.set('CF-Connecting-IP', http.sourceIp);
    const method = http.method.toUpperCase();
    const body = ['GET', 'HEAD'].includes(method) ? undefined : event.isBase64Encoded
      ? Buffer.from(event.body || '', 'base64') : event.body || undefined;
    const url = new URL(event.rawPath || '/', `https://${event.requestContext.domainName}`);
    url.search = event.rawQueryString || '';
    const result = await worker.fetch(new Request(url, { method, headers, body }), runtime);
    return { statusCode: result.status, headers: Object.fromEntries(result.headers), body: await result.text() };
  };
}

export function decodeViewerShell(encoded) {
  return JSON.parse(gunzipSync(Buffer.from(encoded, 'base64')).toString('utf8'));
}

export const handler = createHandler(env, typeof TETHER_VIEWER_SHELL_GZIP === 'undefined' ? null : decodeViewerShell(TETHER_VIEWER_SHELL_GZIP));
