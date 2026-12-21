// Run with node --test tests/compose-stacks.test.cjs (no dependencies).
// Verifies the OCI Compose Stacks dashboard surface and mock API parity.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {createMockServer} = require('./dashboard-mock/server.cjs');

const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');

test('dashboard exposes the Stacks nav link, POLL route, view section and EN/PT-BR copy', () => {
  assert.match(html, /href="#stacks" data-tab="stacks"/);
  assert.match(html, /const POLL = \{[^}]*\bstacks:\s*\d+/);
  assert.match(html, /<section data-view="stacks" class="hidden">/);
  assert.match(html, /else if \(tab === 'stacks'\) await renderStacks\(\);/);
  assert.match(html, /renderJob\(stacksData\.job,\s*\$\('#stackJob'\)\);/);
  assert.doesNotMatch(html, /icon\('refresh'\)/);
  assert.match(html, /const stacksCopy = \{[\s\S]*en:[\s\S]*'pt-BR':/);
});

test('empty Stacks page uses the Mail-style intro, what you get/need, limits and New stack action in EN and PT-BR', () => {
  const vm = require('node:vm');
  const grab = (start, end) => { const i = html.indexOf(start); assert.ok(i >= 0, start); return html.slice(i, html.indexOf(end, i)); };
  const src = grab('const stacksCopy = {', 'const STACK_TEMPLATE') + grab('function stacksEmptyHtml', '\nasync function renderStacks')
    + grab('const mailBullets', '\n') + '\n';
  const ctx = {esc: s => String(s).replace(/[&<>"]/g, c => `&#${c.charCodeAt(0)};`), icon: n => `<i:${n}>`};
  vm.runInNewContext(src + 'this.copy = stacksCopy; this.render = stacksEmptyHtml;', ctx);
  for (const loc of ['en', 'pt-BR']) {
    const c = ctx.copy[loc];
    for (const k of ['introTitle', 'intro', 'getTitle', 'needTitle', 'limitsTitle', 'limitsHint']) assert.ok(c[k], `${loc}.${k}`);
    assert.equal(c.get.length, ctx.copy.en.get.length);
    assert.equal(c.need.length, ctx.copy.en.need.length);
    assert.equal(c.limits.length, ctx.copy.en.limits.length);
    const out = ctx.render(c);
    assert.match(out, /grid-column:1\/-1/);
    assert.ok(out.includes(c.introTitle) && out.includes(c.getTitle) && out.includes(c.needTitle));
    assert.equal((out.match(/<li>/g) || []).length, c.get.length + c.need.length + c.limits.length);
    assert.match(out, new RegExp(`data-act="newStack">[^<]*<i:plus>${c.newBtn}</button>`));
  }
});

test('mock server supports the full /api/stacks CRUD, toggle and pull lifecycle', async t => {
  const server = createMockServer({log: () => {}, delayMs: 1, jobStepMs: 1, stopMs: 10});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });

  const req = async (path, method = 'GET', body) => {
    const r = await fetch(`${base}/api/${path}`, {
      method,
      headers: {
        Authorization: 'Bearer demo',
        ...(body === undefined ? {} : {'Content-Type': 'application/json'}),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    return {status: r.status, body: await r.json()};
  };

  const initial = await req('stacks');
  assert.equal(initial.status, 200);
  assert.deepEqual(initial.body.stacks, []);

  const created = await req('stacks', 'POST', {
    name: 'My Web',
    yaml: 'services:\n  app:\n    image: nginx:1.27-alpine\n',
  });
  assert.equal(created.status, 200);
  assert.equal(created.body.stack.id, 'my-web');

  const toggled = await req('stacks/my-web/toggle', 'POST', {enabled: false});
  assert.equal(toggled.status, 200);
  assert.equal(toggled.body.enabled, false);

  const pulled = await req('stacks/my-web/pull', 'POST');
  assert.equal(pulled.status, 200);

  const removed = await req('stacks/my-web', 'DELETE');
  assert.equal(removed.status, 200);

  const after = await req('stacks');
  assert.deepEqual(after.body.stacks, []);
});
