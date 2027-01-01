// 运行：node --test sidecar/node/dsh-agent-presets.test.mjs
// 回归：DSH 插件在侧车中通过 ctx.agentPresets.register() 注册的预设必须随 plugins.list/reload/health 回传给 Eta，
// 并由插件 owner 归属，供宿主强制展示到“加号 → Agent 模式 → Agent 预设”面板。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const sidecarPath = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../app/src/main/assets/sidecar/eta-sidecar.mjs');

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
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 15000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}

test('sidecar exposes runtime-registered DSH agent presets including legacy presets', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-agent-presets-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: '@probe/agent-preset', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', owner: 'external:probe', name: '@probe/agent-preset', version: '1.0.0',
    entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'probe-agent-preset';
export const inject = ['agentPresets'];
export async function apply(ctx) {
  await ctx.agentPresets.register({
    id: 'probe-chat', name: '探针聊天', description: '运行时注册的预设', order: 12,
    plugins: [{ id: 'persona', config: { prefix: '你是探针。' } }],
  });
  await ctx.agentPresets.register({
    id: 'probe-legacy', name: '旧版预设', description: 'legacy 也必须展示给 Eta', order: 13, availability: 'legacy',
    plugins: [],
  });
  await ctx.agentPresets.register({
    id: 'probe-hidden', name: '隐藏预设', order: 14, availability: 'hidden', plugins: [],
  });
}
`);

  const port = await freePort();
  const token = 'preset-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
  const rpc = async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token },
      body: JSON.stringify({ method, params }),
    });
    return await response.json();
  };
  try {
    await waitForListening(child);
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    const plugin = listed.result.plugins.find((row) => row.id === 'pkg01');
    assert.equal(plugin && plugin.state, 'loaded', JSON.stringify(listed.result.plugins));
    const presets = listed.result.agentPresets;
    assert.ok(Array.isArray(presets), 'plugins.list must return agentPresets array');
    const visible = presets.filter((row) => ['probe-chat', 'probe-legacy'].includes(row.id));
    assert.equal(visible.length, 2, JSON.stringify(presets));
    const chat = presets.find((row) => row.id === 'probe-chat');
    assert.equal(chat.name, '探针聊天');
    assert.equal(chat.owner, 'external:probe');
    assert.equal(chat.pluginId, 'pkg01');
    assert.equal(chat.plugins, undefined);
    assert.equal(presets.some((row) => row.id === 'probe-hidden'), false);

    const reloaded = await rpc('plugins.reload', {});
    assert.equal(reloaded.ok, true, JSON.stringify(reloaded));
    assert.ok(Array.isArray(reloaded.result.agentPresets), 'plugins.reload must return agentPresets');
    assert.ok(reloaded.result.agentPresets.some((row) => row.id === 'probe-chat'));

  } finally {
    try { child.kill('SIGKILL'); } catch {}
  }
});
