// 运行：node --test sidecar/node/dsh-config-editor.test.mjs
// r139 回归：loader.entries + configEditor 真实编辑插件配置、持久化、热重载，并在插件拒绝配置时回滚。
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
    const onData = (chunk) => { output += chunk.toString('utf8'); if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); } };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}
function startSidecar(port, token, pluginsDir, dataDir) {
  return spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, '--data-dir', dataDir], { stdio: ['ignore', 'pipe', 'pipe'] });
}
function makeRpc(port, token) {
  return async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
    return await response.json();
  };
}

test('configEditor edits plugin config, persists across restart and rolls back rejected config', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-config-editor-'));
  const pluginsDir = path.join(root, 'plugins');
  const dataDir = path.join(root, 'data');
  const pluginDir = path.join(pluginsDir, 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({ name: '@probe/config-plugin', version: '1.0.0', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' } }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({ id: 'pkg01', name: 'Config Probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: { greeting: 'default', count: 1 } }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'config-probe';
export const inject = ['tools', 'loader', 'configEditor'];
export function apply(ctx, config) {
  if (config && config.reject) throw new Error('config rejected by probe');
  ctx.tools.register({
    name: 'config_probe',
    description: 'probe config editor',
    parameters: { type: 'object', properties: { action: { type: 'string' }, greeting: { type: 'string' }, count: { type: 'number' }, reject: { type: 'boolean' } } },
    async execute(args) {
      const entry = [...ctx.loader.entries()].find((row) => row.options && row.options.id === 'pkg01');
      if (!args || !args.action) {
        return { config, entryConfig: entry && entry.options.config, entryId: entry && entry.id, writable: ctx.configEditor.canWrite(entry), entries: [...ctx.loader.entries()].length, sameEntry: ctx.configEditor.entries().includes(entry) };
      }
      if (args.action === 'set') {
        await ctx.configEditor.edit(entry, (current, inherited) => ({ ...inherited, ...current, greeting: args.greeting, count: args.count }));
        return { edited: true };
      }
      if (args.action === 'set-bad') {
        try {
          await ctx.configEditor.edit(entry, (current, inherited) => ({ ...inherited, ...current, reject: true }));
          return { edited: true, rejected: false };
        } catch (error) {
          return { edited: false, rejected: true, message: String(error && error.message || error) };
        }
      }
      if (args.action === 'reset') {
        await ctx.configEditor.edit(entry, (_current, inherited) => ({ ...inherited }));
        return { reset: true };
      }
      return null;
    },
  });
}
`);
  const token = 'config-token';
  let port = await freePort();
  let child = startSidecar(port, token, pluginsDir, dataDir);
  let rpc = makeRpc(port, token);
  try {
    await waitForListening(child);
    const initial = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: {} });
    assert.equal(initial.ok, true, JSON.stringify(initial));
    assert.deepEqual(initial.result.config, { greeting: 'default', count: 1 });
    assert.deepEqual(initial.result.entryConfig, { greeting: 'default', count: 1 });
    assert.equal(initial.result.writable, true);
    assert.equal(initial.result.sameEntry, true);
    assert.equal(initial.result.entries, 1);

    const edited = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: { action: 'set', greeting: 'hello', count: 7 } });
    assert.equal(edited.ok, true, JSON.stringify(edited));
    assert.deepEqual(edited.result, { edited: true });
    const after = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: {} });
    assert.equal(after.ok, true, JSON.stringify(after));
    assert.deepEqual(after.result.config, { greeting: 'hello', count: 7 });
    assert.equal(fs.existsSync(path.join(dataDir, 'dshgo-plugin-config.json')), true);
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'dshgo-plugin-config.json'), 'utf8')), { pkg01: { greeting: 'hello', count: 7 } });

    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    port = await freePort();
    child = startSidecar(port, token, pluginsDir, dataDir);
    rpc = makeRpc(port, token);
    await waitForListening(child);
    const restarted = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: {} });
    assert.equal(restarted.ok, true, JSON.stringify(restarted));
    assert.deepEqual(restarted.result.config, { greeting: 'hello', count: 7 });

    const bad = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: { action: 'set-bad' } });
    assert.equal(bad.ok, true, JSON.stringify(bad));
    assert.equal(bad.result.rejected, true, JSON.stringify(bad));
    assert.match(bad.result.message, /plugin rejected configuration/);
    const afterBad = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: {} });
    assert.equal(afterBad.ok, true, JSON.stringify(afterBad));
    assert.deepEqual(afterBad.result.config, { greeting: 'hello', count: 7 });
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'dshgo-plugin-config.json'), 'utf8')), { pkg01: { greeting: 'hello', count: 7 } });
    const state = await rpc('plugins.list', {});
    assert.equal(state.result.plugins[0].state, 'loaded');

    const reset = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: { action: 'reset' } });
    assert.equal(reset.ok, true, JSON.stringify(reset));
    const afterReset = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'config_probe', args: {} });
    assert.deepEqual(afterReset.result.config, { greeting: 'default', count: 1 });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('loader exposes DSH bundle patch entry id and configEditor resolves it', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-config-bundle-'));
  const pluginsDir = path.join(root, 'plugins');
  const dataDir = path.join(root, 'data');
  const pluginDir = path.join(pluginsDir, 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({ name: '@probe/dsh-bundle', version: '1.0.0', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' }, dsh: { bundle: { patch: './cordis.patch.yml' } } }));
  fs.writeFileSync(path.join(pluginDir, 'cordis.patch.yml'), '- insert:\n    - id: bundle-entry-id\n      name: "@probe/dsh-bundle"\n      config: {}\n');
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'bundle-probe';
export const inject = ['tools', 'loader', 'configEditor'];
export function apply(ctx, config) {
  ctx.tools.register({
    name: 'bundle_cfg', description: 'probe bundle config', parameters: { type: 'object', properties: { value: { type: 'string' } } },
    async execute(args) {
      const entry = [...ctx.loader.entries()].find((row) => row.options && row.options.id === 'bundle-entry-id');
      if (!entry) return { found: false, ids: [...ctx.loader.entries()].map((row) => row.options.id) };
      if (args && args.value !== undefined) {
        await ctx.configEditor.edit(entry, (current, inherited) => ({ ...inherited, ...current, value: args.value }));
        return { edited: true, id: entry.options.id };
      }
      return { found: true, id: entry.options.id, metaId: entry.metaId, config, writable: ctx.configEditor.canWrite(entry) };
    },
  });
}
`);
  const token = 'bundle-token';
  const port = await freePort();
  const child = startSidecar(port, token, pluginsDir, dataDir);
  const rpc = makeRpc(port, token);
  try {
    await waitForListening(child);
    const before = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'bundle_cfg', args: {} });
    assert.equal(before.ok, true, JSON.stringify(before));
    assert.equal(before.result.found, true);
    assert.equal(before.result.id, 'bundle-entry-id');
    assert.equal(before.result.metaId, 'pkg01');
    assert.equal(before.result.writable, true);
    const edited = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'bundle_cfg', args: { value: 'changed' } });
    assert.equal(edited.ok, true, JSON.stringify(edited));
    assert.deepEqual(edited.result, { edited: true, id: 'bundle-entry-id' });
    const after = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'bundle_cfg', args: {} });
    assert.equal(after.ok, true, JSON.stringify(after));
    assert.deepEqual(after.result.config, { value: 'changed' });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
