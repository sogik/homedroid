// Run with node --test tests/custom-modules.test.cjs (no dependencies).
// Verifies the OpenMausBot and Gentle Shell catalog modules (including optional gentle-shell-server).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {spawnSync} = require('node:child_process');

const catalog = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
const resources = JSON.parse(fs.readFileSync('app/src/main/assets/resources.json', 'utf8'));
const dashboard = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');

function checkShSyntax(label, script) {
  const res = spawnSync('sh', ['-n'], {input: script, encoding: 'utf8'});
  assert.equal(res.status, 0, `${label} has invalid sh syntax: ${res.stderr}`);
}

test('openmausbot catalog module is configured for Alpine/proot supervision', () => {
  const app = catalog.find(a => a.id === 'openmausbot');
  assert.ok(app, 'openmausbot missing from apps.json');
  assert.equal(app.port, 8799);
  assert.equal(app.openable, false);
  assert.deepEqual(app.arches, ['arm64', 'amd64']);
  assert.deepEqual(app.update, {kind: 'npm', package: 'openmausbot'});
  assert.deepEqual(app.data, ['/root/.openmausbot']);
  assert.equal(app.env.IS_SANDBOX, '1');
  assert.match(app.install, /npm install -g --force openmausbot@latest/);
  assert.match(app.run.join(' '), /serve --no-pair/);
  // Optional Obscura browser: served on loopback CDP and handed to agent-browser.
  assert.match(app.run[2], /obscura serve --port 9222/);
  assert.match(app.run[2], /export AGENT_BROWSER_CDP=http:\/\/127\.0\.0\.1:9222/);
  assert.match(app.run[2], /if \[ -x \/usr\/local\/bin\/obscura \]/);
  // Obscura ships with the module: pinned release, checked against its SHA-256, installed atomically.
  assert.match(app.install, /^OBS_VER=0\.2\.9$/m);
  assert.match(app.install, /aarch64\) OBS_T=aarch64-linux; OBS_SUM=ef709abd0ebe8f1c777c8bf6b143420a9469a4982e3426f3eb626adcf029a527 ;;/);
  assert.match(app.install, /x86_64\)  OBS_T=x86_64-linux; OBS_SUM=c96b3997f6a9993b113d3f680d4c0799583dace51bc6329803b34d9ec9c71b25 ;;/);
  assert.match(app.install, /releases\/download\/v\$OBS_VER\/obscura-\$OBS_T\.tar\.gz/);
  assert.match(app.install, /sha256sum -c -/);
  assert.ok(app.install.indexOf('mv /opt/obscura.new /opt/obscura') > app.install.indexOf('sha256sum -c -'), 'Obscura is only swapped in after its checksum passes');
  assert.match(app.uninstall, /rm -rf \/opt\/obscura \/usr\/local\/bin\/obscura/);
  checkShSyntax('openmausbot.install', app.install);
  checkShSyntax('openmausbot.uninstall', app.uninstall);
  checkShSyntax('openmausbot.run', app.run[2]);
});

test('gentle-shell catalog module installs gentle-shell, engram and optional gentle-shell-server', () => {
  const app = catalog.find(a => a.id === 'gentle-shell');
  assert.ok(app, 'gentle-shell missing from apps.json');
  assert.equal(app.port, 7437);
  assert.equal(app.openable, false);
  assert.deepEqual(app.arches, ['arm64', 'amd64']);
  assert.deepEqual(app.update, {kind: 'npm', package: 'gentle-pi'});
  assert.deepEqual(app.data, ['/root/.gentle-shell', '/root/.engram']);
  assert.equal(app.env.IS_SANDBOX, '1');
  assert.equal(app.env.ENGRAM_PORT, '7437');
  assert.match(app.install, /npm install -g --force gentle-pi@latest @earendil-works\/pi-coding-agent@latest/);
  assert.match(app.install, /Gentleman-Programming\/engram/);
  assert.match(app.install, /checksums\.txt/);
  assert.match(app.install, /Gentleman-Programming\/gentle-shell-gpui/);
  assert.match(app.install, /SHA256SUMS/);
  assert.match(app.install, /sha256sum -c/);
  assert.match(app.install, /mv "\$TMP\/engram" \/usr\/local\/bin\/engram\.new/);
  assert.match(app.install, /mv "\$GSS_BIN" \/usr\/local\/bin\/gentle-shell-server\.new/);
  assert.match(app.run.join(' '), /engram/);
  assert.match(app.run.join(' '), /serve/);
  checkShSyntax('gentle-shell.install', app.install);
  checkShSyntax('gentle-shell.uninstall', app.uninstall);
  checkShSyntax('gentle-shell.run', app.run[2]);
});

test('openmausbot and gentle-shell have resource estimates, glyphs and settings hook', () => {
  for (const id of ['openmausbot', 'gentle-shell']) {
    assert.ok(resources[id], `${id} missing from resources.json`);
    assert.match(dashboard, new RegExp(`\\['${id}',\\s*'[a-z]+'\\]`));
  }
  assert.match(dashboard, /data-act="gsSettings"/);
  assert.match(dashboard, /modules\/gentle-shell\/server/);
});
