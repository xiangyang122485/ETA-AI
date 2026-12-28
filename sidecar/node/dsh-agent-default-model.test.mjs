// 运行：node --test sidecar/node/dsh-agent-default-model.test.mjs
// r141 回归：agentDefaultModel 宿主服务读取/保存默认模型选择并跨重启持久化。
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

test('agentDefaultModel service persists selection across restarts', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-default-model-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-default-model-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-default-model-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'eta-default-model-probe';
export const inject = ['agentDefaultModel', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'default_model_probe',
    description: 'probe agentDefaultModel',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      if (args && args.action === 'set') {
        await ctx.agentDefaultModel.saveSelection({ provider: 'deepseek', model: 'deepseek-chat', reasoningEffort: 'high' });
      } else if (args && args.action === 'bad') {
        try { await ctx.agentDefaultModel.saveSelection({ provider: '', model: '' }); return { rejected: false }; }
        catch (error) { return { rejected: true, code: error && error.code }; }
      } else if (args && args.action === 'clear-effort') {
        await ctx.agentDefaultModel.saveSelection({ provider: 'openai', model: 'gpt-5' });
      }
      return { selection: ctx.agentDefaultModel.currentSelection() };
    },
  });
}
`);

  const start = async () => {
    const port = await freePort();
    const token = 'default-model-token';
    const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
    await waitForListening(child);
    const rpc = async (method, params) => {
      const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
      return await response.json();
    };
    const invoke = async (args) => {
      const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'default_model_probe', args });
      assert.equal(result.ok, true, JSON.stringify(result));
      return result.result;
    };
    return { child, invoke };
  };

  let running;
  try {
    running = await start();
    const listed = await running.invoke({ action: 'get' });
    assert.deepEqual(listed.selection, { provider: '', model: '' });
    const bad = await running.invoke({ action: 'bad' });
    assert.equal(bad.rejected, true);
    assert.equal(bad.code, 'DEFAULT_MODEL_INVALID');
    const saved = await running.invoke({ action: 'set' });
    assert.deepEqual(saved.selection, { provider: 'deepseek', model: 'deepseek-chat', reasoningEffort: 'high' });
    running.child.kill('SIGTERM');
    await new Promise((resolve) => running.child.once('exit', resolve));

    running = await start();
    const persisted = await running.invoke({ action: 'get' });
    assert.deepEqual(persisted.selection, { provider: 'deepseek', model: 'deepseek-chat', reasoningEffort: 'high' });
    const cleared = await running.invoke({ action: 'clear-effort' });
    assert.deepEqual(cleared.selection, { provider: 'openai', model: 'gpt-5' });
  } finally {
    if (running && running.child.exitCode === null) {
      running.child.kill('SIGTERM');
      await new Promise((resolve) => running.child.once('exit', resolve));
    }
    fs.rmSync(root, { recursive: true, force: true });
  }
});
