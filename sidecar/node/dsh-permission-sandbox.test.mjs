// 运行：node --test sidecar/node/dsh-permission-sandbox.test.mjs
// r145 回归：permissionPresets / sandboxPolicy / approval 使用真实会话状态、waterfall 答复者与持久化预设。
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

test('permissionPresets, sandboxPolicy and approval use real state and waterfall answerers', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-permission-'));
  const workspace = path.join(root, 'workspace');
  fs.mkdirSync(workspace, { recursive: true });
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-permission-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-permission-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'eta-permission-probe';
export const inject = ['permissionPresets', 'sandboxPolicy', 'approval', 'tools'];
export function apply(ctx) {
  ctx.on('approval/request', async (req, next) => {
    if (req && req.toolName === 'allow_me') return 'allowed-once';
    if (req && req.toolName === 'deny_me') return 'rejected';
    return await next();
  });
  ctx.tools.register({
    name: 'permission_probe',
    description: 'probe permission services',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      const action = args && args.action;
      if (action === 'catalog') {
        return { catalog: ctx.permissionPresets.catalog(), workspaceWrite: ctx.permissionPresets.resolve('workspace-write') };
      }
      if (action === 'bad-preset') {
        try { ctx.permissionPresets.resolve('no-such-preset'); return { rejected: false }; }
        catch (error) { return { rejected: true, message: error.message }; }
      }
      const session = { id: 'sess-1', meta: { cwd: args.workspace }, events: [] };
      if (action === 'set-danger') {
        let notifications = 0;
        const dispose = ctx.permissionPresets.subscribe(() => { notifications += 1; });
        const out = ctx.permissionPresets.set(session, 'danger-full-access');
        dispose();
        return {
          out,
          current: ctx.permissionPresets.current(session),
          selection: ctx.permissionPresets.currentValue(session),
          sandbox: ctx.sandboxPolicy.resolve({ session }),
          approvalPolicy: ctx.approval.overrideOf(session),
          approvalAsk: await ctx.approval.request({ agent: { session }, toolName: 'allow_me' }),
          pendingPolicy: ctx.permissionPresets.current({ id: 'other-session' }),
          notifications,
        };
      }
      if (action === 'set-workspace') {
        ctx.permissionPresets.set(session, 'workspace-write');
        const disposeRoot = ctx.sandboxPolicy.registerWritableRoot(session, args.workspace);
        const token = Symbol('exec');
        const disposeMode = ctx.sandboxPolicy.registerExecutionMode(token, 'danger-full-access');
        const withRoots = ctx.sandboxPolicy.resolve({ session });
        const withParent = ctx.sandboxPolicy.resolve({ session, parent: token });
        disposeMode();
        disposeRoot();
        return {
          current: ctx.permissionPresets.current(session),
          sandbox: ctx.sandboxPolicy.resolve({ session }),
          withRoots,
          withParent,
          approvalPolicy: ctx.approval.overrideOf(session),
          approved: await ctx.approval.request({ agent: { session }, toolName: 'allow_me' }),
          denied: await ctx.approval.request({ agent: { session }, toolName: 'deny_me' }),
          unavailable: await ctx.approval.request({ agent: { session }, toolName: 'unknown_tool' }),
        };
      }
      if (action === 'abort') {
        const controller = new AbortController();
        const expected = ctx.approval.request({ agent: { session }, toolName: 'allow_me', signal: controller.signal });
        controller.abort();
        return { outcome: await expected };
      }
      if (action === 'initial') {
        return {
          catalog: ctx.permissionPresets.catalog(),
          current: ctx.permissionPresets.current(session),
          sandbox: ctx.sandboxPolicy.resolve({ session }),
        };
      }
      return {};
    },
  });
}
`);

  const start = async () => {
    const port = await freePort();
    const token = 'permission-token';
    const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
    await waitForListening(child);
    const rpc = async (method, params) => (await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) })).json();
    const invoke = async (args) => {
      const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'permission_probe', args: { ...args, workspace } });
      assert.equal(result.ok, true, JSON.stringify(result));
      return result.result;
    };
    return { child, invoke };
  };

  let running;
  try {
    running = await start();
    const initial = await running.invoke({ action: 'initial' });
    assert.equal(initial.catalog.defaultPreset, 'workspace-write');
    assert.deepEqual(initial.catalog.options.map((item) => item.value), ['workspace-write', 'danger-full-access']);
    assert.equal(initial.current, 'workspace-write');
    assert.equal(initial.sandbox.mode, 'workspace-write');
    assert.equal(initial.sandbox.workspaceRoot, workspace);

    const catalog = await running.invoke({ action: 'catalog' });
    assert.deepEqual(catalog.workspaceWrite, {
      sandbox: 'workspace-write', approval: 'ask', name: 'workspace-write',
      description: 'Write inside the workspace and permitted temporary directories; wider retries require approval.',
    });
    const bad = await running.invoke({ action: 'bad-preset' });
    assert.equal(bad.rejected, true);
    assert.match(bad.message, /unknown preset "no-such-preset"/);

    const danger = await running.invoke({ action: 'set-danger' });
    assert.deepEqual(danger.out, { currentValue: 'danger-full-access' });
    assert.equal(danger.current, 'danger-full-access');
    assert.equal(danger.selection, 'danger-full-access');
    assert.equal(danger.sandbox.mode, 'danger-full-access');
    assert.equal(danger.sandbox.workspaceRoot, workspace);
    assert.equal(danger.approvalPolicy, 'never');
    assert.equal(danger.approvalAsk, 'rejected');
    assert.equal(danger.pendingPolicy, 'workspace-write');
    assert.equal(danger.notifications, 1);

    const workspaceRun = await running.invoke({ action: 'set-workspace' });
    assert.equal(workspaceRun.current, 'workspace-write');
    assert.deepEqual(workspaceRun.sandbox, { mode: 'workspace-write', workspaceRoot: workspace, sessionId: 'sess-1' });
    assert.deepEqual(workspaceRun.withRoots, { mode: 'workspace-write', workspaceRoot: workspace, additionalWritableRoots: [workspace], sessionId: 'sess-1' });
    assert.deepEqual(workspaceRun.withParent, { mode: 'danger-full-access', workspaceRoot: workspace, additionalWritableRoots: [workspace], sessionId: 'sess-1' });
    assert.equal(workspaceRun.approvalPolicy, 'ask');
    assert.equal(workspaceRun.approved, 'allowed-once');
    assert.equal(workspaceRun.denied, 'rejected');
    assert.equal(workspaceRun.unavailable, 'unavailable');

    const aborted = await running.invoke({ action: 'abort' });
    assert.equal(aborted.outcome, 'cancelled');

    // 持久化：danger-full-access 状态被写入 dataDir，重启后同一 session 仍保持
    await running.invoke({ action: 'set-danger' });
    running.child.kill('SIGTERM');
    await new Promise((resolve) => running.child.once('exit', resolve));
    running = await start();
    const persisted = await running.invoke({ action: 'initial' });
    assert.equal(persisted.current, 'danger-full-access');
    assert.equal(persisted.sandbox.mode, 'danger-full-access');
  } finally {
    if (running && running.child.exitCode === null) {
      running.child.kill('SIGTERM');
      await new Promise((resolve) => running.child.once('exit', resolve));
    }
    fs.rmSync(root, { recursive: true, force: true });
  }
});
