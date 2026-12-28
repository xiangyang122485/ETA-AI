// 运行：node --test sidecar/node/dsh-plugin-manager-install.test.mjs
// r140 回归：pluginManager 走本地包源完成安装/版本列表/更新/卸载，并校验加载状态和失败回滚。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const sidecarPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'eta-sidecar.mjs');

async function freePort() {
  return await new Promise((resolve, reject) => {
    const server = net.createServer();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => { const { port } = server.address(); server.close(() => resolve(port)); });
  });
}
function makeTarGz(files) {
  const blocks = [];
  for (const [name, content] of Object.entries(files)) {
    const data = Buffer.from(content, 'utf8');
    const header = Buffer.alloc(512, 0);
    header.write(name, 0, 100, 'utf8');
    header.write('0000644\0', 100, 8, 'ascii');
    header.write('0000000\0', 108, 8, 'ascii');
    header.write('0000000\0', 116, 8, 'ascii');
    header.write(data.length.toString(8).padStart(11, '0') + '\0', 124, 12, 'ascii');
    header.write('00000000000\0', 136, 12, 'ascii');
    for (let i = 148; i < 156; i++) header[i] = 32;
    header[156] = '0'.charCodeAt(0);
    header.write('ustar\0', 257, 6, 'ascii');
    header.write('00', 263, 2, 'ascii');
    let sum = 0;
    for (const byte of header) sum += byte;
    header.write(sum.toString(8).padStart(6, '0') + '\0 ', 148, 8, 'ascii');
    blocks.push(header, data);
    const pad = (512 - (data.length % 512)) % 512;
    if (pad) blocks.push(Buffer.alloc(pad, 0));
  }
  blocks.push(Buffer.alloc(1024, 0));
  return zlib.gzipSync(Buffer.concat(blocks));
}
function packageFiles(version, tag) {
  return {
    'package/package.json': JSON.stringify({ name: '@probe/demo', version, type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' }, dsh: { bundle: { patch: './cordis.patch.yml' }, config: { tag } } }),
    'package/cordis.patch.yml': '- insert:\n    - id: probe-demo\n      name: "@probe/demo"\n      config: {}\n',
    'package/lib/index.js': `export const name = 'probe-demo';\nexport const inject = ['tools'];\nexport function apply(ctx, config) {\n  ctx.tools.register({ name: 'demo_info', description: 'demo info', parameters: { type: 'object', properties: {} }, async execute() { return { version: ${JSON.stringify(version)}, config }; } });\n}\n`,
  };
}
async function startRegistry() {
  const versions = {
    '1.0.0': { files: packageFiles('1.0.0', 'v1') },
    '2.0.0': { files: packageFiles('2.0.0', 'v2') },
  };
  const server = http.createServer((req, res) => {
    const pathname = decodeURIComponent(req.url.split('?')[0]);
    if (pathname === '/@probe/demo') {
      const base = `http://127.0.0.1:${server.address().port}`;
      const docs = {};
      const time = {};
      for (const [version, item] of Object.entries(versions)) {
        const tar = makeTarGz(item.files);
        item.tar = tar;
        docs[version] = { name: '@probe/demo', version, dsh: { bundle: { patch: './cordis.patch.yml' } }, dist: { tarball: `${base}/tarballs/demo-${version}.tgz`, integrity: 'sha512-' + crypto.createHash('sha512').update(tar).digest('base64') } };
        time[version] = version === '1.0.0' ? '2026-01-01T00:00:00.000Z' : '2026-02-01T00:00:00.000Z';
      }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ name: '@probe/demo', 'dist-tags': { latest: '2.0.0' }, versions: docs, time }));
      return;
    }
    const tarMatch = /^\/tarballs\/demo-([0-9.]+)\.tgz$/.exec(pathname);
    if (tarMatch && versions[tarMatch[1]]) {
      res.writeHead(200, { 'content-type': 'application/octet-stream' });
      res.end(versions[tarMatch[1]].tar || makeTarGz(versions[tarMatch[1]].files));
      return;
    }
    res.writeHead(404, { 'content-type': 'text/plain' });
    res.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, url: `http://127.0.0.1:${server.address().port}` };
}
async function waitForListening(child) {
  let output = '';
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 10000);
    const onData = (chunk) => { output += chunk.toString('utf8'); if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); } };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}
function makeRpc(port, token) {
  return async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
    return await response.json();
  };
}

test('pluginManager installs, lists versions, updates and removes registry plugins', async () => {
  const registry = await startRegistry();
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-pm-install-'));
  const pluginsDir = path.join(root, 'plugins');
  const dataDir = path.join(root, 'data');
  const probeDir = path.join(pluginsDir, 'pkgpm');
  fs.mkdirSync(path.join(probeDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(probeDir, 'package.json'), JSON.stringify({ name: '@probe/pm-bridge', version: '1.0.0', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' } }));
  fs.writeFileSync(path.join(probeDir, 'plugin.json'), JSON.stringify({ id: 'pkgpm', name: 'PM Probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {} }));
  fs.writeFileSync(path.join(probeDir, 'lib/index.js'), `
export const name = 'pm-probe';
export const inject = ['tools', 'pluginManager'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'pm_probe', description: 'plugin manager bridge', parameters: { type: 'object', properties: { action: { type: 'string' }, spec: { type: 'string' }, target: { type: 'string' }, version: { type: 'string' }, enabled: { type: 'boolean' } } },
    async execute(args) {
      if (args.action === 'install') return await ctx.pluginManager.installBundle(args.spec, args.enabled === undefined ? undefined : { enabled: args.enabled });
      if (args.action === 'remove') return await ctx.pluginManager.removeBundle(args.target);
      if (args.action === 'update') return await ctx.pluginManager.updateBundle(args.target, args.version);
      if (args.action === 'versions') return await ctx.pluginManager.listVersions(args.target);
      if (args.action === 'bundles') return ctx.pluginManager.listBundles();
      return null;
    },
  });
}
`);
  const token = 'pm-token';
  const port = await freePort();
  const env = { ...process.env, ETA_NPM_REGISTRY: registry.url };
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, '--data-dir', dataDir], { stdio: ['ignore', 'pipe', 'pipe'], env });
  const rpc = makeRpc(port, token);
  const call = (action, extra = {}) => rpc('plugins.invokeTool', { plugin: 'pkgpm', tool: 'pm_probe', args: { action, ...extra } });
  try {
    await waitForListening(child);
    const missing = await call('install', { spec: '@probe/missing@1.0.0' });
    assert.equal(missing.ok, true, JSON.stringify(missing));
    assert.equal(missing.result.changed, false);
    assert.match(missing.result.error.diagnostic, /404|not found/i);

    const installed = await call('install', { spec: '@probe/demo@1.0.0' });
    assert.equal(installed.ok, true, JSON.stringify(installed));
    assert.equal(installed.result.changed, true, JSON.stringify(installed.result));
    assert.equal(installed.result.application, 'applied');
    assert.equal(installed.result.bundle, '@probe/demo');
    assert.equal(installed.result.version, '1.0.0');
    assert.equal(installed.result.enabled, true);
    const demoId = installed.result.id;
    assert.match(demoId, /^pkg-probe-demo-[0-9a-f]{6}$/);

    const listed = await rpc('plugins.list', {});
    const demoRow = listed.result.plugins.find((item) => item.id === demoId);
    assert.ok(demoRow, JSON.stringify(listed.result.plugins.map((item) => item.id)));
    assert.equal(demoRow.state, 'loaded');
    assert.equal(demoRow.name, '@probe/demo');
    assert.equal(demoRow.version, '1.0.0');
    const info1 = await rpc('plugins.invokeTool', { plugin: demoId, tool: 'demo_info', args: {} });
    assert.equal(info1.ok, true, JSON.stringify(info1));
    assert.deepEqual(info1.result, { version: '1.0.0', config: { tag: 'v1' } });

    const again = await call('install', { spec: '@probe/demo@1.0.0' });
    assert.equal(again.ok, true, JSON.stringify(again));
    assert.equal(again.result.changed, false);
    assert.equal(again.result.error.code, 'already-installed');

    const versions = await call('versions', { target: '@probe/demo' });
    assert.equal(versions.ok, true, JSON.stringify(versions));
    assert.equal(versions.result.status, 'listed', JSON.stringify(versions.result));
    assert.equal(versions.result.installed, '1.0.0');
    assert.deepEqual(versions.result.versions.map((item) => item.version), ['2.0.0']);

    const updated = await call('update', { target: '@probe/demo', version: '2.0.0' });
    assert.equal(updated.ok, true, JSON.stringify(updated));
    assert.equal(updated.result.from, '1.0.0');
    assert.equal(updated.result.to, '2.0.0');
    assert.equal(updated.result.result.changed, true, JSON.stringify(updated.result));
    const info2 = await rpc('plugins.invokeTool', { plugin: demoId, tool: 'demo_info', args: {} });
    assert.equal(info2.ok, true, JSON.stringify(info2));
    assert.deepEqual(info2.result, { version: '2.0.0', config: { tag: 'v2' } });
    const afterUpdate = await rpc('plugins.list', {});
    assert.equal(afterUpdate.result.plugins.find((item) => item.id === demoId).version, '2.0.0');

    const removed = await call('remove', { target: '@probe/demo' });
    assert.equal(removed.ok, true, JSON.stringify(removed));
    assert.equal(removed.result.changed, true, JSON.stringify(removed.result));
    assert.equal(fs.existsSync(path.join(pluginsDir, demoId)), false);
    const afterRemove = await rpc('plugins.list', {});
    assert.equal(afterRemove.result.plugins.some((item) => item.id === demoId), false);
    const gone = await rpc('plugins.invokeTool', { plugin: demoId, tool: 'demo_info', args: {} });
    assert.equal(gone.ok, false);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => registry.server.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
