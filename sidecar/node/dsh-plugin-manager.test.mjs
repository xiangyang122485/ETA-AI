// 运行：node --test sidecar/node/dsh-plugin-manager.test.mjs
// r137 回归：pluginManager 宿主服务真实列出插件、持久化启停并重建插件图；虚拟 DSH profile 供市场/管理插件识别。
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

test('pluginManager lists, disables, persists and re-enables plugins with a virtual DSH profile', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-plugin-manager-'));
  const pluginsDir = path.join(root, 'plugins');
  const dataDir = path.join(root, 'data');
  const alphaDir = path.join(pluginsDir, 'pkg01');
  const betaDir = path.join(pluginsDir, 'pkg02');
  for (const dir of [alphaDir, betaDir]) fs.mkdirSync(path.join(dir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(alphaDir, 'package.json'), JSON.stringify({ name: '@probe/alpha', version: '1.2.3', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' } }));
  fs.writeFileSync(path.join(alphaDir, 'plugin.json'), JSON.stringify({ id: 'pkg01', name: 'Alpha Plugin', version: '1.2.3', entry: 'lib/index.js', compat: 'cordis', config: {} }));
  fs.writeFileSync(path.join(alphaDir, 'lib/index.js'), `
import fs from 'node:fs';
import path from 'node:path';
export const name = 'alpha-probe';
export const inject = ['tools', 'pluginManager'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'alpha_manager', description: 'probe plugin manager', parameters: { type: 'object', properties: { target: { type: 'string' }, enabled: { type: 'boolean' } } },
    async execute(args) {
      if (args && args.target) return await ctx.pluginManager.setBundleEnabled(args.target, args.enabled !== false);
      const profile = JSON.parse(fs.readFileSync(path.join(process.env.DSH_HOME, 'profiles', 'web', 'package.json'), 'utf8'));
      return { plugins: await ctx.pluginManager.listPlugins(), bundles: await ctx.pluginManager.listBundles(), profile };
    },
  });
}
`);
  fs.writeFileSync(path.join(betaDir, 'package.json'), JSON.stringify({ name: '@probe/beta', version: '2.0.0', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' } }));
  fs.writeFileSync(path.join(betaDir, 'plugin.json'), JSON.stringify({ id: 'pkg02', name: 'Beta Plugin', version: '2.0.0', entry: 'lib/index.js', compat: 'cordis', config: {} }));
  fs.writeFileSync(path.join(betaDir, 'lib/index.js'), `
export const name = 'beta-probe';
export const inject = ['tools'];
export function apply(ctx) {
  ctx.tools.register({ name: 'beta_ping', description: 'beta', parameters: { type: 'object', properties: {} }, async execute() { return { pong: 'beta' }; } });
}
`);
  const token = 'pm-token';
  let port = await freePort();
  let child = startSidecar(port, token, pluginsDir, dataDir);
  let rpc = makeRpc(port, token);
  try {
    await waitForListening(child);
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.deepEqual(listed.result.plugins.map((plugin) => plugin.id).sort(), ['pkg01', 'pkg02']);
    const initial = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'alpha_manager', args: {} });
    assert.equal(initial.ok, true, JSON.stringify(initial));
    assert.equal(initial.result.plugins.length, 2);
    assert.deepEqual(initial.result.plugins.map((row) => row.moduleName).sort(), ['@probe/alpha', '@probe/beta']);
    assert.equal(initial.result.plugins.every((row) => row.enabled === true && row.state === 'loaded'), true);
    assert.deepEqual(initial.result.profile.dsh.profile.bundles.sort(), ['@probe/alpha', '@probe/beta']);
    assert.deepEqual(Object.keys(initial.result.profile.dependencies).sort(), ['@probe/alpha', '@probe/beta']);

    const disabled = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'alpha_manager', args: { target: '@probe/beta', enabled: false } });
    assert.equal(disabled.ok, true, JSON.stringify(disabled));
    assert.equal(disabled.result.ok, true);
    assert.equal(disabled.result.enabled, false);
    const afterDisable = await rpc('plugins.list', {});
    assert.deepEqual(afterDisable.result.plugins.map((plugin) => plugin.id), ['pkg01']);
    const betaCall = await rpc('plugins.invokeTool', { plugin: 'pkg02', tool: 'beta_ping', args: {} });
    assert.equal(betaCall.ok, false);
    const stateAfterDisable = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'alpha_manager', args: {} });
    assert.equal(stateAfterDisable.result.plugins.find((row) => row.id === 'pkg02').enabled, false);
    assert.equal(stateAfterDisable.result.plugins.find((row) => row.id === 'pkg02').state, 'disabled');
    assert.ok(stateAfterDisable.result.profile.dsh.profile.bundles.includes('@probe/beta'));
    assert.ok(fs.existsSync(path.join(dataDir, 'dshgo-plugin-manager.json')));
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'dshgo-plugin-manager.json'), 'utf8')), ['pkg02']);

    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    port = await freePort();
    child = startSidecar(port, token, pluginsDir, dataDir);
    rpc = makeRpc(port, token);
    await waitForListening(child);
    const restarted = await rpc('plugins.list', {});
    assert.deepEqual(restarted.result.plugins.map((plugin) => plugin.id), ['pkg01']);

    const enabled = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'alpha_manager', args: { target: '@probe/beta', enabled: true } });
    assert.equal(enabled.ok, true, JSON.stringify(enabled));
    assert.equal(enabled.result.enabled, true);
    const afterEnable = await rpc('plugins.list', {});
    assert.deepEqual(afterEnable.result.plugins.map((plugin) => plugin.id).sort(), ['pkg01', 'pkg02']);
    const betaAgain = await rpc('plugins.invokeTool', { plugin: 'pkg02', tool: 'beta_ping', args: {} });
    assert.equal(betaAgain.ok, true, JSON.stringify(betaAgain));
    assert.deepEqual(betaAgain.result, { pong: 'beta' });
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'dshgo-plugin-manager.json'), 'utf8')), []);
  } finally {
    try { child.kill('SIGTERM'); } catch {}
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});