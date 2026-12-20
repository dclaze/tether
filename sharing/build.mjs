import { build } from 'esbuild';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

await build({
  entryPoints: [fileURLToPath(new URL('worker.mjs', import.meta.url))],
  outfile: process.argv[2] || 'dist/server/index.js',
  format: 'esm',
  platform: 'browser',
  bundle: true,
  loader: { '.html': 'text', '.css': 'text' },
  plugins: [{
    name: 'viewer-source',
    setup(builder) {
      builder.onResolve({ filter: /viewer\.js\?source$/ }, () => ({
        path: fileURLToPath(new URL('viewer.js', import.meta.url)), namespace: 'viewer-source'
      }));
      builder.onLoad({ filter: /.*/, namespace: 'viewer-source' }, async args => ({
        contents: await readFile(args.path, 'utf8'), loader: 'text'
      }));
    }
  }]
});
