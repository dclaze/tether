import { createServer } from 'node:https';
import { Readable } from 'node:stream';
import { DatabaseSync } from 'node:sqlite';
import { existsSync, readFileSync } from 'node:fs';
import { createRendezvous } from '../../sharing/rendezvous.mjs';

const db = new DatabaseSync(':memory:');
db.exec(readFileSync(new URL('../../sharing/rendezvous-schema.sql', import.meta.url), 'utf8'));
db.prepare("INSERT INTO rendezvous_maintenance (id, completed_at) VALUES ('cleanup', ?)").run(Date.now());
setInterval(() => db.prepare("UPDATE rendezvous_maintenance SET completed_at = ? WHERE id = 'cleanup'").run(Date.now()), 60000).unref();
const DB = { prepare(sql) {
  const statement = db.prepare(sql);
  return { first: async () => statement.get(), bind: (...values) => ({ first: async () => {
    try { return statement.get(...values); } catch (error) { process.stderr.write(`fixture database: ${error.message}\n`); throw error; }
  }, run: async () => {
    try { return { meta: { changes: Number(statement.run(...values).changes) } }; } catch (error) { process.stderr.write(`fixture database: ${error.message}\n`); throw error; }
  } }) };
} };
if (process.env.TETHER_FIXTURE_PAIR_ENROLLMENT) {
  const { enrollmentId, publicKey } = JSON.parse(process.env.TETHER_FIXTURE_PAIR_ENROLLMENT);
  const slot = Number(enrollmentId.split('-')[0]);
  db.prepare('INSERT INTO rendezvous_enrollments(slot,id,public_key) VALUES (?,?,?)').run(slot, enrollmentId, publicKey);
}
const handle = createRendezvous({ db: DB, rateKey: 'f'.repeat(43) });
const port = Number(process.env.TETHER_FIXTURE_PORT || 28765);
const server = createServer({ key: readFileSync(new URL('./app/build/fixture-tls.key', import.meta.url)), cert: readFileSync(new URL('./app/build/generated/fixture-res/raw/tether_fixture_ca.pem', import.meta.url)) }, async (incoming, outgoing) => {
  if (!incoming.url.startsWith('/teststage/')) return outgoing.writeHead(404).end();
  // Test-only outage injection. This is checked on every request, including
  // pooled HTTPS connections, so the revoke cannot accidentally succeed.
  if (process.env.TETHER_FIXTURE_REVOKE_BLOCK_FILE && existsSync(process.env.TETHER_FIXTURE_REVOKE_BLOCK_FILE) &&
      incoming.method === 'DELETE' && /^\/teststage\/v1\/pairs\/[A-Za-z0-9_-]{22}$/.test(incoming.url)) {
    return outgoing.writeHead(503, { 'Content-Type': 'application/json' }).end('{"error":"Fixture revoke unavailable"}');
  }
  let body;
  if (process.env.TETHER_FIXTURE_LEGACY_ROOMS === '1' && incoming.method === 'POST' && incoming.url === '/teststage/v1/rooms') {
    const chunks = [];
    for await (const chunk of incoming) chunks.push(chunk);
    const payload = Buffer.concat(chunks);
    if (Object.keys(JSON.parse(payload.toString('utf8'))).length) {
      return outgoing.writeHead(400, { 'Content-Type': 'application/json' }).end('{"error":"Invalid request"}');
    }
    body = Readable.toWeb(Readable.from([payload]));
  } else body = ['GET', 'HEAD'].includes(incoming.method) ? undefined : Readable.toWeb(incoming);
  const headers = new Headers(incoming.headers);
  headers.set('CF-Connecting-IP', '203.0.113.8');
  const response = await handle(new Request(`https://localhost:${port}${incoming.url.slice('/teststage'.length)}`, {
    method: incoming.method, headers, body, duplex: 'half'
  }));
  const route = incoming.url.replace(/\/v1\/rooms\/[A-Za-z0-9_-]{22}/, '/v1/rooms/:room');
  process.stdout.write(`${incoming.method} ${route} ${response.status}\n`);
  outgoing.writeHead(response.status, Object.fromEntries(response.headers)).end(Buffer.from(await response.arrayBuffer()));
});
server.listen(port, '127.0.0.1', () => process.stdout.write('fixture ready\n'));
