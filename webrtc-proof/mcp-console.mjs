import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';

const names = {
  connect: 'tether_connect', connect_link: 'tether_connect_link', connect_persistent: 'tether_connect_persistent', resume_persistent: 'tether_resume_persistent', revoke_persistent: 'tether_revoke_persistent', status: 'tether_status', trace: 'tether_trace', view: 'tether_view', tap: 'tether_tap', scroll: 'tether_scroll', navigate: 'tether_navigate', type_text: 'tether_type_text', key: 'tether_key',
  render: 'tether_render', present_openui: 'tether_present_openui', present_decision: 'tether_present_decision', view_canvas: 'tether_view_canvas', jolt_message: 'tether_jolt_message', jolt_react: 'tether_jolt_react', jolt_sound: 'tether_jolt_sound', show_jolt: 'tether_show_jolt', jolt_status: 'tether_jolt_status', close_openui: 'tether_close_openui', show_home: 'tether_show_home', request_update: 'tether_request_update', update_status: 'tether_update_status', events: 'tether_events', disconnect: 'tether_disconnect'
};
const client = new Client({ name: 'tether-local-console', version: '1' });
const transport = new StdioClientTransport({ command: process.execPath, args: [fileURLToPath(new URL('./mcp.mjs', import.meta.url))], env: process.env });
const emit = result => process.stdout.write(`${JSON.stringify(result)}\n`);
let directory, input, closing = false, queue = Promise.resolve();

async function close() {
  if (closing) return;
  closing = true;
  input?.close();
  await client.close().catch(() => {});
  if (directory) await rm(directory, { recursive: true, force: true });
}

async function handle(line) {
  let command;
  try { command = JSON.parse(line); } catch { return emit({ ok: false, error: 'Invalid command' }); }
  if (!command || typeof command !== 'object' || Array.isArray(command)) return emit({ ok: false, error: 'Invalid command' });
  const id = typeof command.id === 'string' && /^[A-Za-z0-9._-]{1,80}$/.test(command.id) ? command.id : undefined;
  if (command.type === 'stop') { emit({ id, ok: true, state: 'stopped' }); await close(); return; }
  const name = names[command.type];
  if (!name) return emit({ id, ok: false, error: 'Unknown command' });
  const args = command.arguments && typeof command.arguments === 'object' && !Array.isArray(command.arguments) ? command.arguments : {};
  try {
    const result = await client.callTool({ name, arguments: args });
    if (result.isError) return emit({ id, ok: false, error: result.content?.[0]?.text || 'Tether operation failed' });
    const image = result.content?.find(item => item.type === 'image' && item.mimeType === 'image/jpeg');
    let imagePath;
    if (image) {
      imagePath = join(directory, 'screen.jpg');
      await writeFile(imagePath, Buffer.from(image.data, 'base64'), { mode: 0o600 });
    }
    emit({ id, ok: true, data: result.structuredContent ?? {}, ...(imagePath ? { imagePath } : {}) });
  } catch { emit({ id, ok: false, error: 'Tether operation failed; check status before retrying' }); }
}

async function main() {
  directory = await mkdtemp(join(tmpdir(), 'tether-console-'));
  await client.connect(transport);
  input = createInterface({ input: process.stdin });
  input.on('line', line => { queue = queue.then(() => handle(line)); });
  input.on('close', () => { if (!closing) void queue.finally(close); });
  emit({ type: 'ready' });
}

for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => void close());
main().catch(async () => { emit({ ok: false, error: 'Unable to start Tether console' }); await close(); });
