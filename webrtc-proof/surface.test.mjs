import { test } from 'node:test';
import assert from 'node:assert/strict';
import { prepareSurface } from './surface.mjs';

const raw = '<script a="x">&</script>';
const escaped = '&lt;script a=&quot;x&quot;&gt;&amp;&lt;/script&gt;';
const meta = { surface: 'demo', title: 'Preview' };
const json = JSON.stringify;

function render(format, source) {
  const result = prepareSurface({ ...meta, format, source });
  assert.equal(result.format, 'html');
  assert.equal(result.surface, meta.surface);
  assert.equal(result.title, meta.title);
  assert.match(result.source, /^<meta name="viewport"[^>]*>/);
  const body = result.source.replace(/^<meta[^>]*>/, '');
  if (format === 'html') return body;
  assert.match(body, /^<style>.+<\/style>/);
  return body.slice(body.indexOf('</style>') + 8);
}

test('html and svg retain intentional markup', () => {
  assert.equal(render('html', raw), raw);
  const svg = '<svg><circle r="5"/></svg>';
  assert.equal(render('svg', svg), svg);
});

for (const format of ['text', 'code']) {
  test(format + ' escapes literal content', () => {
    assert.equal(render(format, raw), '<pre>' + escaped + '</pre>');
  });
}

test('json pretty prints and escapes keys and values', () => {
  assert.equal(render('json', '{"<x>":"&"}'),
    '<pre>{\n  &quot;&lt;x&gt;&quot;: &quot;&amp;&quot;\n}</pre>');
});

test('markdown escapes inline and fenced content and preserves literal code', () => {
  const lines = ['## **' + raw + '**', '- `item`', '', '```', '**' + raw + '**', '```'];
  assert.equal(render('markdown', lines.join('\n')), [
    '<h2><strong>' + escaped + '</strong></h2>', '<li><code>item</code></li>',
    '<div><br></div>', '<pre>', '**' + escaped + '**', '</pre>',
  ].join('\n'));
});

test('table escapes headers and cells and displays scalar values', () => {
  assert.equal(render('table', json([[raw], [raw, 0, false]])),
    '<table><tr><th>' + escaped + '</th></tr><tr><td>' + escaped +
    '</td><td>0</td><td>false</td></tr></table>');
});

test('table enforces row shape and inclusive size limits', () => {
  const rows = Array(2000).fill([]);
  const columns = Array(64).fill(1);
  assert.equal(render('table', json(rows)).match(/<tr>/g).length, 2000);
  assert.equal(render('table', json([columns])).match(/<th>/g).length, 64);
  for (const data of [{}, [], [[], null], [...rows, []], [[...columns, 1]]]) {
    assert.throws(() => render('table', json(data)), /Row data/);
  }
});

const chart = (values, type, labels = [raw, 'B']) => render('chart', json({ values, type, labels }));

test('default bars and lines handle signed values and escape labels', () => {
  const bars = chart([-1, 1]);
  assert.equal(bars, chart([-1, 1], 'bar'));
  assert.equal(bars.match(/<rect /g).length, 2);
  assert.ok(bars.includes(escaped + '</td><td>-1</td>'));
  assert.match(chart([-1, 1], 'line'), /<polyline .*points="80,176 240,12"/);
  assert.doesNotMatch(chart([0, 0]), /NaN|Infinity/);
});

test('pie sizes and offsets slices by proportion', () => {
  const pie = chart([1, 3], 'pie');
  assert.equal(pie.match(/<circle /g).length, 2);
  assert.match(pie, /stroke-dasharray="25 75"/);
  assert.match(pie, /stroke-dasharray="75 25" stroke-dashoffset="-25"/);
});

test('chart rejects invalid series, types, nonfinite values and invalid pies', () => {
  const full = Array(512).fill(1);
  assert.equal(chart(full, 'bar', full).match(/<rect /g).length, 512);
  for (const args of [[[], 'bar', []], [[1]], [[1, '2']], [[1, 2], 'area'],
    [null], [[1, 2], 'line', 'AB'], [[...full, 1], 'bar', [...full, 1]]]) {
    assert.throws(() => chart(...args), /Chart data/);
  }
  assert.throws(() => render('chart', '{"labels":["a"],"values":[1e999]}'), /Chart data/);
  for (const values of [[-1, 2], [0, 0]]) {
    assert.throws(() => chart(values, 'pie'), /Pie data/);
  }
});

for (const [format, subtype] of [['image', 'svg+xml'], ['audio', 'mpeg'], ['video', 'mp4']]) {
  test(format + ' accepts matching embedded data and rejects unsafe sources', () => {
    const src = 'data:' + format + '/' + subtype + ';base64,YQ==';
    assert.equal(render(format, src), format === 'image'
      ? '<img alt="Preview" src="' + src + '">'
      : '<' + format + ' controls src="' + src + '"></' + format + '>');
    for (const bad of ['https://example.org/file', 'data:application/pdf;base64,YQ==',
      src.replace(';base64', ''), src.replace('YQ==', ''), src + '" onload="alert(1)']) {
      assert.throws(() => render(format, bad), /Embedded media required/);
    }
  });
}

for (const format of ['app', 'patch']) {
  test(format + ' passes through valid objects and requires a surface', () => {
    const data = format === 'app' ? { 'index.html': raw, 'main.js': '' } : { count: 3 };
    const input = { ...meta, format, source: json(data) };
    if (format === 'patch') delete input.title;
    assert.strictEqual(prepareSurface(input), input);
    assert.throws(() => prepareSurface({ ...input, surface: '' }), /Object required/);
    for (const source of ['null', '[]', '1', '"string"']) {
      assert.throws(() => prepareSurface({ ...input, source }), /Object required/);
    }
  });
}

test('app requires title, nonempty index and string files', () => {
  const input = { ...meta, format: 'app', source: json({ 'index.html': raw }) };
  assert.throws(() => prepareSurface({ ...input, title: '' }), /Missing app files/);
  for (const files of [{}, { 'index.html': '' }, { 'index.html': raw, js: 3 }]) {
    assert.throws(() => prepareSurface({ ...input, source: json(files) }), /Missing app files/);
  }
});

test('synthetic hello-world app uses the stable tether-app-v1 file map', () => {
  const input = {
    format: 'app', title: 'Hello World', surface: 'hello-world',
    source: json({
      'index.html': '<main><h1>Hello, Tether</h1><button id="hello">Hello</button><output id="out"></output><script src="app.js"></script></main>',
      'app.js': "hello.onclick=()=>out.textContent='Hello from a Tether app'",
      'styles.css': 'body{font:20px system-ui;padding:24px}',
    }),
  };
  const prepared = prepareSurface(input);
  assert.equal(prepared.format, 'app');
  assert.equal(prepared.surface, 'hello-world');
  const files = JSON.parse(prepared.source);
  assert.deepEqual(Object.keys(files).sort(), ['app.js', 'index.html', 'styles.css']);
  assert.match(files['index.html'], /Hello, Tether/);
});

test('rejects malformed JSON and unknown formats', () => {
  for (const format of ['app', 'patch', 'json', 'table', 'chart']) {
    assert.throws(() => prepareSurface({ ...meta, format, source: '{' }), SyntaxError);
  }
  assert.throws(() => prepareSurface({ format: 'unknown', source: raw }), /Unknown format/);
});
