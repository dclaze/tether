import { readFile } from 'node:fs/promises';
import { createPublicKey } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
import { DynamoDBClient, PutItemCommand, DeleteItemCommand } from '@aws-sdk/client-dynamodb';

function enrollmentSlot(id) {
  if (typeof id !== 'string' || !/^(0|[1-9]|1[0-5])-[A-Za-z0-9_-]{1,48}$/.test(id)) throw new Error('Invalid enrollment ID');
  return Number(id.split('-')[0]);
}

export async function enrollMachine(client, table, manifest) {
  if (!manifest || Object.keys(manifest).sort().join(',') !== 'enrollmentId,publicKey') throw new Error('Public enrollment manifest required');
  const { enrollmentId, publicKey } = manifest;
  const slot = enrollmentSlot(enrollmentId);
  if (typeof publicKey !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(publicKey) ||
      Buffer.from(publicKey, 'base64url').toString('base64url') !== publicKey) throw new Error('Invalid public key');
  createPublicKey({ key: { kty: 'OKP', crv: 'Ed25519', x: publicKey }, format: 'jwk' });
  await client.send(new PutItemCommand({ TableName: table, Item: {
    pk: { S: `enrollment#${slot}` }, id: { S: enrollmentId }, public_key: { S: publicKey }
  }, ConditionExpression: 'attribute_not_exists(pk)' }));
}

export async function removeEnrollment(client, table, enrollmentId) {
  const slot = enrollmentSlot(enrollmentId);
  await client.send(new DeleteItemCommand({ TableName: table, Key: { pk: { S: `enrollment#${slot}` } },
    ConditionExpression: 'id = :id', ExpressionAttributeValues: { ':id': { S: enrollmentId } } }));
}

async function main() {
  const [operation, argument, table = 'tether-signaling'] = process.argv.slice(2);
  if (!argument || !['add', 'remove'].includes(operation) || !/^[A-Za-z0-9_.-]{3,255}$/.test(table) || process.argv.length > 5) throw new Error('Invalid command');
  const client = new DynamoDBClient({});
  try {
    if (operation === 'add') {
      const manifest = JSON.parse(await readFile(argument, 'utf8'));
      await enrollMachine(client, table, manifest);
    } else await removeEnrollment(client, table, argument);
    console.log(operation === 'add' ? 'Machine enrollment added.' : 'Future enrollment disabled.');
  } finally { client.destroy(); }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(() => {
    console.error('Enrollment change failed. Check owner credentials, input and slot availability.');
    process.exitCode = 1;
  });
}
