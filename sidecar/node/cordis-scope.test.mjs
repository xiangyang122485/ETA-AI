// 运行：node --test sidecar/node/cordis-scope.test.mjs
// r92 Cordis 作用域、嵌套 Fiber 生命周期、共享 DSH 宿主服务与宿主回调协议回归。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const sidecarPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'eta-sidecar.mjs');

function writePlugin(root, id, files, plugin = {}) {
  const dir = path.join(root, id);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'plugin.json'), JSON.stringify({
    id,
    name: id,
    version: '1.0.0',
    entry: 'index.mjs',
    compat: 'cordis',
    ...plugin,
  }));
  for (const [name, content] of Object.entries(files)) fs.writeFileSync(path.join(dir, name), content);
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
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 6000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}

async function startSidecar(pluginsDir, extraArgs = []) {
  const port = await freePort();
  const token = 'scope-test-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, ...extraArgs], {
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
  await waitForListening(child);
  return { child, rpc, stop: async () => { child.kill('SIGTERM'); await new Promise((resolve) => child.once('exit', resolve)); } };
}

test('cordis isolate, extend, intercept and nested fiber lifecycle work', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-scope-'));
  writePlugin(root, 'demo.scope', {
    'index.mjs': `export async function apply(ctx) {
  ctx.provide('greeting', { value: 'root' });
  ctx.provide('math', { inc(n) { return n + 1; } });
  const isoA = ctx.isolate('greeting', 'a');
  isoA.provide('greeting', { value: 'A' });
  const isoB = ctx.isolate('greeting', 'b');
  isoB.provide('greeting', { value: 'B' });
  const ext = ctx.extend({ tag: 'custom' });
  const doubled = ctx.intercept('math', { inc: (next, n) => next(n) * 2 });
  const after = ctx.intercept('math', { inc: { after(res) { return res + 1; } } });
  let childReady = false;
  const child = ctx.plugin({
    name: 'child',
    inject: ['late'],
    apply(childCtx) {
      childCtx.provide('childSvc', { ok: true });
      childCtx.tools.register({ name: 'child_tool', description: 'child', parameters: {}, execute: () => ({ late: childCtx.late.value }) });
      childReady = true;
    },
  });
  ctx.provide('late', { value: 'ready' });
  await child;
  let activeChild = child;
  ctx.tools.register({ name: 'scope_probe', description: 'probe scopes', parameters: {}, execute: () => ({
    root: ctx.greeting.value,
    isoA: isoA.greeting.value,
    isoB: isoB.greeting.value,
    again: ctx.get('greeting').value,
    tag: ext.tag,
    base: ctx.math.inc(3),
    doubled: doubled.math.inc(3),
    after: after.math.inc(3),
    childSvc: ctx.get('childSvc').ok,
    childReady,
  }) });
  ctx.tools.register({ name: 'dispose_child', description: 'dispose child fiber', parameters: {}, execute: async () => {
    await activeChild.dispose();
    const toolGone = ctx.tools.list().every((tool) => tool.name !== 'child_tool');
    let svcGone = false;
    try { ctx.get('childSvc'); } catch (error) { svcGone = error.code === 'PLUGIN_SERVICE_UNAVAILABLE'; }
    return { toolGone, svcGone };
  } });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const listed = await sidecar.rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins));
    const probe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.scope', tool: 'scope_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result, {
      root: 'root', isoA: 'A', isoB: 'B', again: 'root', tag: 'custom',
      base: 4, doubled: 8, after: 5, childSvc: true, childReady: true,
    });
    const disposed = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.scope', tool: 'dispose_child', args: {} });
    assert.equal(disposed.ok, true, JSON.stringify(disposed));
    assert.deepEqual(disposed.result, { toolGone: true, svcGone: true });
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('shared DSH host services are visible across plugins and cleaned on dispose', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-hoststore-'));
  writePlugin(root, 'host.a', {
    'index.mjs': `export function apply(ctx) {
  ctx.skills.register({ name: 'skill-a', description: 'shared skill' });
  ctx.agents.register({ id: 'agent-a', name: 'Agent A' });
  ctx.sessions.create({ id: 'session-a', meta: { owner: 'host.a' } });
  ctx.subagents.registerProvider({ name: 'provider-a', spawn: async () => ({ ok: true }) });
  ctx.tools.register({ name: 'host_a', description: 'host a', parameters: {}, execute: () => ({ ok: true }) });
}`,
  });
  writePlugin(root, 'host.b', {
    'index.mjs': `export function apply(ctx) {
  ctx.tools.register({ name: 'host_b_list', description: 'list host state', parameters: {}, execute: () => ({
    skills: ctx.skills.list().map((skill) => skill.name),
    agents: ctx.agents.list().map((agent) => agent.id),
    sessions: ctx.sessions.list().map((session) => session.id),
    providers: ctx.subagents.list(),
  }) });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const listed = await sidecar.rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.deepEqual(listed.result.hostServices.counts, { sessions: 1, agents: 1, skills: 1, subagentProviders: 1 });
    assert.deepEqual(listed.result.hostServices.skills, ['skill-a']);
    const before = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(before.ok, true, JSON.stringify(before));
    assert.deepEqual(before.result, { skills: ['skill-a'], agents: ['agent-a'], sessions: ['session-a'], providers: ['provider-a'] });

    const reloaded = await sidecar.rpc('plugins.reload', { plugins: ['host.a'] });
    assert.equal(reloaded.ok, true, JSON.stringify(reloaded));
    assert.equal(reloaded.result.mode, 'incremental');
    const afterReload = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(afterReload.ok, true, JSON.stringify(afterReload));
    assert.deepEqual(afterReload.result, { skills: ['skill-a'], agents: ['agent-a'], sessions: ['session-a'], providers: ['provider-a'] });
    const listedAfter = await sidecar.rpc('plugins.list', {});
    assert.deepEqual(listedAfter.result.hostServices.counts, { sessions: 1, agents: 1, skills: 1, subagentProviders: 1 });

    fs.rmSync(path.join(root, 'host.a'), { recursive: true, force: true });
    const removed = await sidecar.rpc('plugins.reload', { plugins: ['host.a'] });
    assert.equal(removed.ok, true, JSON.stringify(removed));
    const afterRemove = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(afterRemove.ok, true, JSON.stringify(afterRemove));
    assert.deepEqual(afterRemove.result, { skills: [], agents: [], sessions: [], providers: [] });
    assert.deepEqual(afterRemove.result.skills, []);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('ctx.host.call posts to the configured loopback host callback', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-hostcall-'));
  const requests = [];
  const callbackPort = await freePort();
  const callbackServer = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk.toString('utf8'); });
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      requests.push({ token: req.headers['x-eta-host-token'], payload });
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: true, result: { method: payload.method, value: payload.params.value } }));
    });
  });
  await new Promise((resolve) => callbackServer.listen(callbackPort, '127.0.0.1', resolve));
  writePlugin(root, 'demo.host', {
    'index.mjs': `export function apply(ctx) {
  ctx.tools.register({ name: 'host_probe', description: 'call host bridge', parameters: {}, execute: async () => ({
    available: ctx.host.available(),
    reply: await ctx.host.call('skills.lookup', { value: 'abc' }),
  }) });
}`,
  });
  const sidecar = await startSidecar(root, ['--host-callback', `http://127.0.0.1:${callbackPort}/host`, '--host-token', 'host-secret']);
  try {
    const probe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.host', tool: 'host_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result, { available: true, reply: { method: 'skills.lookup', value: 'abc' } });
    assert.equal(requests.length, 1);
    assert.equal(requests[0].token, 'host-secret');
    assert.deepEqual(requests[0].payload, { method: 'skills.lookup', params: { value: 'abc' } });
  } finally {
    await sidecar.stop();
    await new Promise((resolve) => callbackServer.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
