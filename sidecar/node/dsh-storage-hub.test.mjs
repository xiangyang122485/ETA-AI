// 运行：node --test sidecar/node/dsh-storage-hub.test.mjs
// r144 回归：storage 宿主服务提供 DSH 的 backend registry、form mount 和旧 KV 兼容层。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const sidecarPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'eta-sidecar.mjs');

async function freePort() {
  return await new Promise((resolve, reject) => {
    const server = net.createServer();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => { const { port } = server.address(); server.close(() => resolve(port)); });
  });
}
async function waitForListening(child) {
  let output = '';
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 10000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}

test('storage hub exposes backend registry, form mount and legacy KV', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-storage-hub-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-storage-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-storage-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'eta-storage-probe';
export const inject = ['storage', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'storage_probe',
    description: 'probe storage hub',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      const action = args && args.action;
      if (action === 'backends') {
        const backend = { kv: null, async close() {} };
        const dispose = ctx.storage.backend.register('json', backend);
        const out = { names: ctx.storage.backend.names(), same: ctx.storage.backend.get('json') === backend };
        let duplicate;
        try { ctx.storage.backend.register('json', backend); } catch (error) { duplicate = { name: error.name, code: error.code }; }
        let missing;
        try { ctx.storage.backend.get('nope'); } catch (error) { missing = { name: error.name, code: error.code }; }
        dispose();
        const stale = ctx.storage.backend.names();
        const next = { kv: null, async close() {} };
        const disposeNext = ctx.storage.backend.register('json', next);
        dispose();
        const keptNext = ctx.storage.backend.get('json') === next;
        disposeNext();
        return { ...out, duplicate, missing, stale, keptNext, afterAll: ctx.storage.backend.names() };
      }
      if (action === 'forms') {
        const facility = { hello: 'world' };
        const dispose = ctx.storage.mount('domain', facility);
        const out = { same: ctx.storage.form('domain') === facility, domainSame: ctx.storage.domain === facility };
        let duplicate;
        try { ctx.storage.mount('domain', facility); } catch (error) { duplicate = { name: error.name, code: error.code }; }
        dispose();
        let missing;
        try { ctx.storage.form('domain'); } catch (error) { missing = { name: error.name, code: error.code }; }
        return { ...out, duplicate, missing };
      }
      if (action === 'kv') {
        ctx.storage.set('a', { v: 1 });
        ctx.storage.set('b', 2);
        const got = ctx.storage.get('a');
        const list = ctx.storage.keys().slice();
        const deleted = ctx.storage.delete('a');
        const after = ctx.storage.keys();
        ctx.storage.clear();
        return { got, list, deleted, after, empty: ctx.storage.keys() };
      }
      return {};
    },
  });
}
`);

  let child;
  try {
    const port = await freePort();
    const token = 'storage-hub-token';
    child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
    await waitForListening(child);
    const rpc = async (method, params) => (await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) })).json();
    const invoke = async (args) => {
      const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'storage_probe', args });
      assert.equal(result.ok, true, JSON.stringify(result));
      return result.result;
    };
    const backends = await invoke({ action: 'backends' });
    assert.deepEqual(backends, {
      names: ['json'], same: true,
      duplicate: { name: 'StorageError', code: 'duplicate-backend' },
      missing: { name: 'StorageError', code: 'backend-not-found' },
      stale: [], keptNext: true, afterAll: [],
    });
    const forms = await invoke({ action: 'forms' });
    assert.deepEqual(forms, {
      same: true, domainSame: true,
      duplicate: { name: 'StorageError', code: 'duplicate-mount' },
      missing: { name: 'StorageError', code: 'form-not-mounted' },
    });
    const kv = await invoke({ action: 'kv' });
    assert.deepEqual(kv, { got: { v: 1 }, list: ['a', 'b'], deleted: true, after: ['b'], empty: [] });
  } finally {
    if (child && child.exitCode === null) { child.kill('SIGTERM'); await new Promise((resolve) => child.once('exit', resolve)); }
    fs.rmSync(root, { recursive: true, force: true });
  }
});
