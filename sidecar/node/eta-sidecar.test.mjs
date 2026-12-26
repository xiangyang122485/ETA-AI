// 运行：node --test sidecar/node/eta-sidecar.test.mjs
// 端到端验证侧车插件隔离事件总线：跨插件派发、异常隔离、重载清理与事件名校验。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const sidecarPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'eta-sidecar.mjs');

function writePlugin(root, id, files) {
  const dir = path.join(root, id);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'plugin.json'), JSON.stringify({
    id,
    name: id,
    version: '1.0.0',
    entry: 'index.mjs',
    compat: 'cordis',
  }));
  for (const [name, content] of Object.entries(files)) {
    fs.writeFileSync(path.join(dir, name), content);
  }
}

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
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 5000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) {
        clearTimeout(timer);
        resolve();
      }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => {
      clearTimeout(timer);
      reject(new Error(`sidecar exited early (${code}): ${output}`));
    });
  });
}

test('cordis plugin event bus delivers, isolates failures and resets on reload', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-test-'));
  const token = 'event-bus-test-token';
  writePlugin(root, 'demo.observer', {
    'index.mjs': `export function apply(ctx) {\n  const events = [];\n  ctx.on('demo.ping', (value) => { events.push(value); });\n  ctx.tools.register({\n    name: 'read-events',\n    description: 'read received events',\n    parameters: { type: 'object', properties: {} },\n    execute: () => ({ events: events.slice(), count: events.length }),\n  });\n}\n`,
  });
  writePlugin(root, 'demo.thrower', {
    'index.mjs': `export function apply(ctx) {\n  ctx.on('demo.ping', () => { throw new Error('listener boom'); });\n  ctx.tools.register({\n    name: 'noop',\n    description: 'noop',\n    parameters: { type: 'object', properties: {} },\n    execute: () => true,\n  });\n}\n`,
  });
  writePlugin(root, 'demo.emitter', {
    'index.mjs': `export function apply(ctx) {\n  ctx.tools.register({\n    name: 'ping',\n    description: 'emit ping event',\n    parameters: { type: 'object', properties: { value: { type: 'string' } } },\n    execute: (args) => ({ delivered: ctx.emit('demo.ping', String(args.value || '')) }),\n  });\n  ctx.tools.register({\n    name: 'bad-event',\n    description: 'emit invalid event',\n    parameters: { type: 'object', properties: {} },\n    execute: () => ctx.emit('bad event', {}),\n  });\n}\n`,
  });
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', root], {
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
    assert.equal(listed.ok, true);
    assert.equal(listed.result.plugins.filter((plugin) => plugin.state === 'loaded').length, 3);

    const ping = await rpc('plugins.invokeTool', { plugin: 'demo.emitter', tool: 'ping', args: { value: 'first' } });
    assert.equal(ping.ok, true);
    assert.equal(ping.result.delivered, 1);

    const read = await rpc('plugins.invokeTool', { plugin: 'demo.observer', tool: 'read-events', args: {} });
    assert.deepEqual(read.result, { events: ['first'], count: 1 });

    const bad = await rpc('plugins.invokeTool', { plugin: 'demo.emitter', tool: 'bad-event', args: {} });
    assert.equal(bad.ok, false);
    assert.equal(bad.error.code, 'PLUGIN_EVENT_INVALID');

    const reloaded = await rpc('plugins.reload', {});
    assert.equal(reloaded.ok, true);
    assert.equal(reloaded.result.count, 3);
    const pingAgain = await rpc('plugins.invokeTool', { plugin: 'demo.emitter', tool: 'ping', args: { value: 'second' } });
    assert.equal(pingAgain.result.delivered, 1);
    const readAgain = await rpc('plugins.invokeTool', { plugin: 'demo.observer', tool: 'read-events', args: {} });
    assert.deepEqual(readAgain.result, { events: ['second'], count: 1 });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('plugin storage persists across reload, isolates plugins and enforces bounds', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-storage-'));
  const dataDir = path.join(root, 'plugin-data');
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  const token = 'storage-test-token';
  writePlugin(pluginsDir, 'demo.store', {
    'index.mjs': `export function apply(ctx) {\n  ctx.tools.register({\n    name: 'put',\n    description: 'put value',\n    parameters: { type: 'object', properties: { key: { type: 'string' }, value: {} } },\n    execute: (args) => ctx.storage.set(args.key, args.value),\n  });\n  ctx.tools.register({\n    name: 'read',\n    description: 'read value',\n    parameters: { type: 'object', properties: { key: { type: 'string' } } },\n    execute: (args) => ctx.storage.get(args.key, 'NONE'),\n  });\n  ctx.tools.register({\n    name: 'keys',\n    description: 'list keys',\n    parameters: { type: 'object', properties: {} },\n    execute: () => ctx.storage.keys(),\n  });\n  ctx.tools.register({\n    name: 'bad-key',\n    description: 'read invalid key',\n    parameters: { type: 'object', properties: {} },\n    execute: () => ctx.storage.get('bad key'),\n  });\n}\n`,
  });
  writePlugin(pluginsDir, 'demo.isolated', {
    'index.mjs': `export function apply(ctx) {\n  ctx.tools.register({\n    name: 'read',\n    description: 'read value',\n    parameters: { type: 'object', properties: { key: { type: 'string' } } },\n    execute: (args) => ctx.storage.get(args.key, 'NONE'),\n  });\n  ctx.tools.register({\n    name: 'put',\n    description: 'put value',\n    parameters: { type: 'object', properties: { key: { type: 'string' }, value: {} } },\n    execute: (args) => ctx.storage.set(args.key, args.value),\n  });\n}\n`,
  });
  writePlugin(pluginsDir, 'demo.native', {
    'index.mjs': `export default function setup(ctx) {\n  ctx.registerMethod('state', () => ctx.storage.get('shared', 'NONE'));\n  ctx.registerMethod('set', (args) => ctx.storage.set('shared', args.value));\n}\n`,
  });
  // native plugin needs compat eta manifest; rewrite its manifest
  fs.writeFileSync(path.join(pluginsDir, 'demo.native', 'plugin.json'), JSON.stringify({
    id: 'demo.native',
    name: 'demo.native',
    version: '1.0.0',
    entry: 'index.mjs',
    compat: 'eta',
  }));
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, '--data-dir', dataDir], {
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
    const put = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'put', args: { key: 'shared', value: { count: 1 } } });
    assert.equal(put.ok, true);
    assert.equal(put.result, true);
    const read = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'read', args: { key: 'shared' } });
    assert.deepEqual(read.result, { count: 1 });
    assert.equal(read.result.count, 1);

    const isolatedRead = await rpc('plugins.invokeTool', { plugin: 'demo.isolated', tool: 'read', args: { key: 'shared' } });
    assert.equal(isolatedRead.result, 'NONE');
    await rpc('plugins.invokeTool', { plugin: 'demo.isolated', tool: 'put', args: { key: 'shared', value: 'other' } });
    const readAgain = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'read', args: { key: 'shared' } });
    assert.deepEqual(readAgain.result, { count: 1 });

    const nativeState = await rpc('plugins.invoke', { plugin: 'demo.native', method: 'state', params: {} });
    assert.equal(nativeState.result, 'NONE');
    await rpc('plugins.invoke', { plugin: 'demo.native', method: 'set', params: { value: 'native' } });
    const nativeStateAgain = await rpc('plugins.invoke', { plugin: 'demo.native', method: 'state', params: {} });
    assert.equal(nativeStateAgain.result, 'native');

    const badKey = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'bad-key', args: {} });
    assert.equal(badKey.ok, false);
    assert.equal(badKey.error.code, 'PLUGIN_STORAGE_INVALID');

    const big1 = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'put', args: { key: 'big1', value: 'x'.repeat(200000) } });
    assert.equal(big1.ok, true);
    const big2 = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'put', args: { key: 'big2', value: 'y'.repeat(70000) } });
    assert.equal(big2.ok, false);
    assert.equal(big2.error.code, 'PLUGIN_STORAGE_LIMIT');
    const keys = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'keys', args: {} });
    assert.deepEqual(keys.result, ['big1', 'shared']);

    const reloaded = await rpc('plugins.reload', {});
    assert.equal(reloaded.ok, true);
    const afterReload = await rpc('plugins.invokeTool', { plugin: 'demo.store', tool: 'read', args: { key: 'shared' } });
    assert.deepEqual(afterReload.result, { count: 1 });
    const nativeAfterReload = await rpc('plugins.invoke', { plugin: 'demo.native', method: 'state', params: {} });
    assert.equal(nativeAfterReload.result, 'native');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('full cordis package tree loads package.json, cjs entry, node_modules and dynamic services', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-package-'));
  const pluginsDir = path.join(root, 'plugins');
  const pluginDir = path.join(pluginsDir, 'demo.pkg');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.mkdirSync(path.join(pluginDir, 'node_modules', '@acme', 'helper'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'demo.pkg',
    name: 'Package Demo',
    version: '1.0.0',
    entry: 'lib/index.cjs',
    compat: 'cordis',
    timeoutMs: 3000,
  }));
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'demo-package',
    version: '1.0.0',
    main: 'lib/index.cjs',
    type: 'commonjs',
    dsh: {},
    dependencies: { '@acme/helper': '1.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'node_modules', '@acme', 'helper', 'package.json'), JSON.stringify({
    name: '@acme/helper', version: '1.0.0', main: 'index.js',
  }));
  fs.writeFileSync(path.join(pluginDir, 'node_modules', '@acme', 'helper', 'index.js'), 'module.exports = { value: 42 };');
  fs.writeFileSync(path.join(pluginDir, 'lib', 'sub.cjs'), 'module.exports = { bonus: 8 };');
  fs.writeFileSync(path.join(pluginDir, 'lib', 'index.cjs'), `
const helper = require('@acme/helper');
const sub = require('./sub.cjs');
module.exports = {
  apply(ctx) {
    ctx.provide('demo.dynamic', { value: helper.value + sub.bonus });
    ctx.inject(['demo.dynamic'], (child) => {
      ctx.tools.register({
        name: 'pkg-value',
        description: 'read package dependency and injected service',
        execute: () => child['demo.dynamic'].value,
      });
    });
    ctx.plugin(function childPlugin(childCtx) {
      childCtx.tools.register({
        name: 'child-tool',
        description: 'tool registered by ctx.plugin',
        execute: () => 'child',
      });
    });
  },
};
`);
  const token = 'package-tree-token';
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir], {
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
    assert.equal(listed.ok, true);
    const plugin = listed.result.plugins.find((item) => item.id === 'demo.pkg');
    assert.ok(plugin);
    assert.equal(plugin.state, 'loaded', plugin.error || 'expected loaded');
    assert.deepEqual(plugin.provides, ['demo.dynamic']);
    const value = await rpc('plugins.invokeTool', { plugin: 'demo.pkg', tool: 'pkg-value', args: {} });
    assert.equal(value.ok, true);
    assert.equal(value.result, 50);
    const childTool = await rpc('plugins.invokeTool', { plugin: 'demo.pkg', tool: 'child-tool', args: {} });
    assert.equal(childTool.ok, true);
    assert.equal(childTool.result, 'child');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('incremental reload updates target and dependents while preserving unrelated plugin state', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-hot-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  const dataDir = path.join(root, 'plugin-data');
  const token = 'hot-reload-token';
  const writeManifest = (id, extra) => {
    fs.writeFileSync(path.join(pluginsDir, id, 'plugin.json'), JSON.stringify({
      id, name: id, version: '1.0.0', entry: 'index.mjs', compat: 'cordis', ...extra,
    }));
  };
  const providerSource = `import { label } from './label.mjs';\nimport { suffix } from '@acme/helper';\nexport function apply(ctx) {\n  ctx.provide('demo.value', { value: label + '-' + suffix });\n  ctx.tools.register({ name: 'value', description: 'provider value', execute: () => ctx.get('demo.value').value });\n}\n`;
  writePlugin(pluginsDir, 'demo.provider', { 'index.mjs': providerSource, 'label.mjs': `export const label = 'v1';\n` });
  fs.mkdirSync(path.join(pluginsDir, 'demo.provider', 'node_modules', '@acme', 'helper'), { recursive: true });
  fs.writeFileSync(path.join(pluginsDir, 'demo.provider', 'node_modules', '@acme', 'helper', 'package.json'), JSON.stringify({
    name: '@acme/helper', version: '1.0.0', type: 'module', main: 'index.js',
  }));
  fs.writeFileSync(path.join(pluginsDir, 'demo.provider', 'node_modules', '@acme', 'helper', 'index.js'), `export const suffix = 'v1';\n`);
  writeManifest('demo.provider', { provides: ['demo.value'] });
  writePlugin(pluginsDir, 'demo.consumer', {
    'index.mjs': `export function apply(ctx) {\n  ctx.inject(['demo.value'], (child) => {\n    ctx.tools.register({ name: 'read-value', description: 'consumer read', execute: () => child['demo.value'].value });\n  });\n}\n`,
  });
  writeManifest('demo.consumer', { requires: ['demo.value'] });
  writePlugin(pluginsDir, 'demo.other', {
    'index.mjs': `let count = 0;\nexport function apply(ctx) {\n  ctx.tools.register({ name: 'count', description: 'increment state', execute: () => ++count });\n}\n`,
  });
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, '--data-dir', dataDir], {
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
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.provider', tool: 'value', args: {} })).result, 'v1-v1');
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.consumer', tool: 'read-value', args: {} })).result, 'v1-v1');
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.other', tool: 'count', args: {} })).result, 1);

    fs.writeFileSync(path.join(pluginsDir, 'demo.provider', 'label.mjs'), `export const label = 'v2';\n`);
    fs.writeFileSync(path.join(pluginsDir, 'demo.provider', 'node_modules', '@acme', 'helper', 'index.js'), `export const suffix = 'v2';\n`);
    const reloaded = await rpc('plugins.reload', { plugins: ['demo.provider'] });
    assert.equal(reloaded.ok, true);
    assert.equal(reloaded.result.mode, 'incremental');
    assert.deepEqual(reloaded.result.reloaded, ['demo.consumer', 'demo.provider']);
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.provider', tool: 'value', args: {} })).result, 'v2-v2');
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.consumer', tool: 'read-value', args: {} })).result, 'v2-v2');
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.other', tool: 'count', args: {} })).result, 2);
    assert.equal(fs.readdirSync(path.join(dataDir, '.reload')).length, 3);

    fs.rmSync(path.join(pluginsDir, 'demo.consumer'), { recursive: true, force: true });
    const removed = await rpc('plugins.reload', { plugins: ['demo.consumer'] });
    assert.equal(removed.ok, true);
    assert.equal(removed.result.count, 2);
    assert.equal(removed.result.plugins.some((plugin) => plugin.id === 'demo.consumer'), false);
    assert.equal((await rpc('plugins.invokeTool', { plugin: 'demo.other', tool: 'count', args: {} })).result, 3);
    assert.equal(fs.readdirSync(path.join(dataDir, '.reload')).length, 2);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('deferred cordis inject resolves when a later plugin provides the service', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-inject-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  const token = 'inject-retry-token';
  writePlugin(pluginsDir, 'demo.a.waiter', {
    'index.mjs': `export function apply(ctx) {\n  ctx.inject(['demo.late'], (child) => {\n    ctx.tools.register({ name: 'late-value', description: 'value from late provider', execute: () => child['demo.late'].value });\n  });\n}\n`,
  });
  writePlugin(pluginsDir, 'demo.b.emitter', {
    'index.mjs': `export function apply(ctx) {\n  ctx.on('demo.multi', (value) => value === 'skip' ? null : value + '-a');\n  ctx.on('demo.multi', (value) => Promise.resolve(value + '-b'));\n  ctx.tools.register({ name: 'parallel', description: 'parallel event', execute: (args) => ctx.parallel('demo.multi', args.value) });\n  ctx.tools.register({ name: 'bail', description: 'bail event', execute: (args) => ctx.bail('demo.multi', args.value) });\n}\n`,
  });
  writePlugin(pluginsDir, 'demo.z.provider', {
    'index.mjs': `export function apply(ctx) {\n  ctx.provide('demo.late', { value: 'ready' });\n}\n`,
  });
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir], {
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
    const waiter = listed.result.plugins.find((plugin) => plugin.id === 'demo.a.waiter');
    assert.ok(waiter);
    assert.equal(waiter.state, 'loaded');
    const late = await rpc('plugins.invokeTool', { plugin: 'demo.a.waiter', tool: 'late-value', args: {} });
    assert.equal(late.ok, true, JSON.stringify(late.error));
    assert.equal(late.result, 'ready');

    const parallel = await rpc('plugins.invokeTool', { plugin: 'demo.b.emitter', tool: 'parallel', args: { value: 'v' } });
    assert.equal(parallel.ok, true);
    assert.deepEqual(parallel.result, ['v-a', 'v-b']);
    const bail = await rpc('plugins.invokeTool', { plugin: 'demo.b.emitter', tool: 'bail', args: { value: 'skip' } });
    assert.equal(bail.ok, true);
    assert.equal(bail.result, 'skip-b');

    const diagnostics = await rpc('node.diagnostics', {});
    assert.equal(diagnostics.ok, true);
    assert.equal(typeof diagnostics.result.runtime.arch, 'string');
    assert.equal(typeof diagnostics.result.runtime.toolchain, 'object');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});


test('dsh-tools and cordis shims resolve peer imports, support Service classes and normalize flat tool schemas', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sidecar-shim-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  const token = 'shim-test-token';
  writePlugin(pluginsDir, 'demo.dshshim', {
    'index.mjs': `import { defineTool } from '@deepseek-ai/dsh-tools';\nimport { Service } from '@deepseek-ai/cordis';\nclass DemoService extends Service {\n  constructor(ctx) { super(ctx, 'demo.shim'); this.value = 'shimmed'; }\n}\nexport function apply(ctx) {\n  ctx.plugin(DemoService);\n  ctx.tools.register(defineTool({\n    name: 'shim-info',\n    description: 'use DSH shim and flat parameters',\n    parameters: { query: { type: 'string', description: 'query text', required: true } },\n    handler: (args) => ({ value: ctx.get('demo.shim').value, query: args.query }),\n  }));\n}\n`,
  });
  const port = await freePort();
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir], {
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
    const plugin = listed.result.plugins.find((item) => item.id === 'demo.dshshim');
    assert.ok(plugin);
    assert.equal(plugin.state, 'loaded', plugin.error || 'expected loaded');
    assert.deepEqual(plugin.provides, ['demo.shim']);
    const schema = plugin.tools[0].parameters;
    assert.equal(schema.type, 'object');
    assert.deepEqual(schema.required, ['query']);
    assert.equal(schema.properties.query.type, 'string');
    const result = await rpc('plugins.invokeTool', { plugin: 'demo.dshshim', tool: 'shim-info', args: { query: 'hi' } });
    assert.equal(result.ok, true, JSON.stringify(result.error));
    assert.deepEqual(result.result, { value: 'shimmed', query: 'hi' });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
