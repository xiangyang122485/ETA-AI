// 运行：node --test sidecar/node/dsh-host-services.test.mjs
// r133 宿主机兼容回归：compaction/sessionTitle/typert 服务、schemastery collapse/extra、
// fiber assertActive/signal、嵌套插件函数配置保真、插件覆盖宿主 mcpManager 门面。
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
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

async function waitForListening(child) {
  let output = '';
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 8000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}

test('host services, schemastery metadata methods, nested function config and overridable facade work', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-host-services-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-host-services-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-host-services-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import z from '@deepseek-ai/schemastery';
export const name = 'eta-host-services-probe';
export const inject = ['sessionTitle', 'compaction', 'typert'];
export const Config = z.object({
  label: z.string().default('eta'),
  nested: z.object({ flag: z.boolean().default(true) }).volatile().collapse().extra('description', { zh: '嵌套区块' }),
});
export function apply(ctx, config) {
  let nestedState = null;
  ctx.provide('mcpManager', { marker: 'plugin-owned' });
  class Nested {
    constructor(nestedCtx, nestedConfig) {
      nestedCtx.fiber.assertActive();
      nestedState = {
        callback: typeof nestedConfig.callback === 'function' ? nestedConfig.callback() : 'missing',
        count: nestedConfig.count,
        hasUid: typeof nestedCtx.fiber.uid === 'string' && nestedCtx.fiber.uid.length > 0,
        hasSignal: nestedCtx.fiber.signal instanceof AbortSignal,
      };
    }
  }
  const fiber = ctx.plugin(Nested, { callback: () => 'callable', count: 7 });
  ctx.tools.register({
    name: 'host_services_probe',
    description: 'probe host services',
    parameters: { type: 'object', properties: {} },
    async execute() {
      await fiber;
      const nestedRaw = config.nested && typeof config.nested.get === 'function' ? config.nested.get() : config.nested;
      const sample = { id: 's1', events: [{ seq: 1, time: 100, type: 'user/message', data: { source: { kind: 'user' }, text: 'Hello host title' } }] };
      const title = ctx.sessionTitle.get(sample);
      const dispose = ctx.sessionTitle.register({ id: 'probe-provider', automatic: 'first-prompt', async generate() { return { title: 'Generated title', messageSeqs: [1] }; } });
      const refreshed = await ctx.sessionTitle.refresh({ id: 's2', events: [{ seq: 1, time: 101, type: 'user/message', data: { source: { kind: 'user' }, text: 'Please title me' } }] });
      const renamed = ctx.sessionTitle.rename({ id: 's3', append() { return { seq: 4 }; } }, 'Renamed session');
      await dispose();
      return {
        label: config.label,
        nestedFlag: nestedRaw && nestedRaw.flag,
        nestedState,
        title: title && title.title,
        refreshed: refreshed && refreshed.title,
        renamed: renamed && renamed.title,
        hasCompaction: !!ctx.compaction && typeof ctx.compaction.compactNow === 'function',
        hasTypertRegister: !!(ctx.get('typert') && typeof ctx.get('typert').register === 'function'),
        mcpManagerMarker: ctx.get('mcpManager') && ctx.get('mcpManager').marker,
      };
    },
  });
}
`);
  const port = await freePort();
  const token = 'host-services-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins')], {
    stdio: ['ignore', 'pipe', 'pipe'],
  });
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
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'host_services_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.deepEqual(result.result, {
      label: 'eta',
      nestedFlag: true,
      nestedState: { callback: 'callable', count: 7, hasUid: true, hasSignal: true },
      title: 'Hello host title',
      refreshed: 'Generated title',
      renamed: 'Renamed session',
      hasCompaction: true,
      hasTypertRegister: true,
      mcpManagerMarker: 'plugin-owned',
    });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
