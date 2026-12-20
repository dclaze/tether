import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';

test('local console uses MCP and starts without phone authority', { timeout: 10000 }, async context => {
  const child = spawn(process.execPath, [fileURLToPath(new URL('./mcp-console.mjs', import.meta.url))], { stdio: ['pipe', 'pipe', 'pipe'] });
  context.after(() => child.kill());
  const lines = createInterface({ input: child.stdout });
  const events = [];
  lines.on('line', line => events.push(JSON.parse(line)));
  const waitFor = async predicate => {
    for (let attempt = 0; attempt < 100; attempt++) {
      const found = events.find(predicate);
      if (found) return found;
      await new Promise(resolve => setTimeout(resolve, 30));
    }
    assert.fail('Console response timed out');
  };
  await waitFor(event => event.type === 'ready');
  child.stdin.write('{"id":"status","type":"status"}\n');
  assert.equal((await waitFor(event => event.id === 'status')).data.state, 'closed');
  child.stdin.write('{"id":"view","type":"view"}\n');
  const view = await waitFor(event => event.id === 'view');
  assert.equal(view.ok, false);
  assert.match(view.error, /not connected/);
  child.stdin.write('{"id":"stop","type":"stop"}\n');
  assert.equal((await waitFor(event => event.id === 'stop')).ok, true);
});
