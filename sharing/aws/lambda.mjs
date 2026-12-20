import * as dynamo from '@aws-sdk/client-dynamodb';
import worker from '../rendezvous.mjs';
import { createDynamoD1 } from './dynamo-store.mjs';

const client = new dynamo.DynamoDBClient({});
const DB = createDynamoD1({ client, commands: dynamo, table: process.env.TETHER_TABLE });
const env = { DB, TETHER_RATE_KEY: process.env.TETHER_RATE_KEY };

export function createHandler(runtime) {
  return async event => {
    if (event.source === 'aws.events' && event['detail-type'] === 'Scheduled Event') {
      await worker.scheduled(event, runtime);
      return { cleaned: true };
    }
    const http = event.requestContext?.http;
    if (event.version !== '2.0' || !http?.sourceIp || !http?.method || !event.requestContext?.domainName) {
      return { statusCode: 400, body: '{"error":"Invalid gateway request"}' };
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

export const handler = createHandler(env);
