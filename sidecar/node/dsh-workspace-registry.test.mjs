// 运行：node --test sidecar/node/dsh-workspace-registry.test.mjs
// r146 回归：workspaceRegistry 真实实体、会话挂载/排序/标题/环境与删除。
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

test('workspaceRegistry creates workspaces, attaches/detaches sessions and manages environments', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-workspace-'));
  const workspacePath = fs.realpathSync(fs.mkdirSync(path.join(root, 'alpha'), { recursive: true }) || path.join(root, 'alpha'));
  const extraDir = fs.realpathSync(fs.mkdirSync(path.join(root, 'extra'), { recursive: true }) || path.join(root, 'extra'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-workspace-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-workspace-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import path from 'node:path';
export const name = 'eta-workspace-probe';
export const inject = ['workspaceRegistry', 'workspaceController', 'sessions', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'workspace_probe',
    description: 'probe workspaceRegistry',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      const action = args && args.action;
      if (action === 'create') {
        let missingError = null;
        try { await ctx.workspaceRegistry.create(args.missing); } catch (error) { missingError = { code: error.code, name: error.name }; }
        const ws = await ctx.workspaceRegistry.create(args.workspace, 'Alpha');
        const wsField = {
          id: ws.id, path: ws.path, title: ws.title, sessionIds: ws.sessionIds,
          defaultEnvironmentId: ws.defaultEnvironmentId, hasSetTitle: typeof ws.setTitle === 'function',
          hasAttachSession: typeof ws.attachSession === 'function', hasInsertSessionBefore: typeof ws.insertSessionBefore === 'function',
          hasDetachSession: typeof ws.detachSession === 'function',
        };
        ctx.sessions.create({ id: 's1', meta: { cwd: args.workspace } });
        ctx.sessions.create({ id: 's2', meta: { cwd: args.workspace } });
        await ws.attachSession('s1');
        await ws.attachSession('s1');
        await ws.attachSession('s2');
        let unknownError = null;
        try { await ws.attachSession('missing-session'); } catch (error) { unknownError = { code: error.code, name: error.name }; }
        await ws.insertSessionBefore('s1', 's2');
        const attached = ws.sessionIds.slice();
        await ws.setTitle('Alpha Renamed');
        const renamed = ws.title;
        await ws.detachSession('s1');
        const afterDetach = ws.sessionIds.slice();
        await ws.attachSession('s1');
        const afterReattach = ws.sessionIds.slice();
        const list = ctx.workspaceRegistry.list().map((item) => ({ id: item.id, title: item.title, sessionIds: item.sessionIds.slice() }));
        const byPath = await ctx.workspaceRegistry.resolveByPath(args.workspace);
        const bySession = ctx.workspaceRegistry.resolveBySession('s2');
        const projection = ctx.workspaceController.list().workspaces.find((item) => item.workspaceId === ws.id);
        return { wsField, missingError, unknownError, attached, renamed, afterDetach, afterReattach, list, byPath: byPath && byPath.id, bySession: bySession && bySession.id, projection };
      }
      if (action === 'environments') {
        const ws = ctx.workspaceRegistry.list().find((item) => item.path === args.workspace);
        const env = ctx.workspaceRegistry.environments.require(ws.defaultEnvironmentId);
        const main = ctx.workspaceRegistry.environments.mainDirectory(ws.defaultEnvironmentId);
        const updated = await ctx.workspaceRegistry.environments.setResources(ws.defaultEnvironmentId, [{ kind: 'dir', path: main }, { kind: 'dir', path: args.extra }]);
        let duplicateError = null;
        try { await ctx.workspaceRegistry.environments.setResources(ws.defaultEnvironmentId, [{ kind: 'dir', path: main }, { kind: 'dir', path: main }]); } catch (error) { duplicateError = error.code; }
        let invalidError = null;
        try { await ctx.workspaceRegistry.environments.setResources(ws.defaultEnvironmentId, [{ kind: 'dir', path: 'relative/path' }]); } catch (error) { invalidError = error.code; }
        const unavailable = await ctx.workspaceRegistry.environments.unavailable([{ kind: 'dir', path: main }, { kind: 'dir', path: path.join(main, 'not-there') }]);
        return { envId: env.id, envResources: env.resources, main, updatedResources: updated.resources, duplicateError, invalidError, unavailable };
      }
      if (action === 'delete') {
        const ws = ctx.workspaceRegistry.list().find((item) => item.path === args.workspace);
        const deleted = await ctx.workspaceRegistry.delete(ws.id);
        const again = await ctx.workspaceRegistry.delete(ws.id);
        const missing = ctx.workspaceRegistry.get(ws.id);
        return { deleted, again, missing: missing === undefined, remaining: ctx.workspaceRegistry.list().map((item) => item.id) };
      }
      return {};
    },
  });
}
`);

  let child;
  try {
    const port = await freePort();
    const token = 'workspace-token';
    child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
    await waitForListening(child);
    const rpc = async (method, params) => (await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) })).json();
    const invoke = async (args) => {
      const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'workspace_probe', args: { ...args, workspace: workspacePath, extra: extraDir, missing: path.join(root, 'missing-dir') } });
      assert.equal(result.ok, true, JSON.stringify(result));
      return result.result;
    };
    const created = await invoke({ action: 'create' });
    assert.equal(created.missingError.code, 'WORKSPACE_PATH_INVALID');
    assert.deepEqual(created.wsField, {
      id: 'workspace:' + workspacePath, path: workspacePath, title: 'Alpha', sessionIds: [], defaultEnvironmentId: 'env:workspace:' + workspacePath,
      hasSetTitle: true, hasAttachSession: true, hasInsertSessionBefore: true, hasDetachSession: true,
    });
    assert.equal(created.unknownError.code, 'WORKSPACE_SESSION_UNKNOWN');
    assert.deepEqual(created.attached, ['s1', 's2']);
    assert.equal(created.renamed, 'Alpha Renamed');
    assert.deepEqual(created.afterDetach, ['s2']);
    assert.deepEqual(created.afterReattach, ['s1', 's2']);
    assert.deepEqual(created.list, [{ id: 'workspace:' + workspacePath, title: 'Alpha Renamed', sessionIds: ['s1', 's2'] }]);
    assert.equal(created.byPath, 'workspace:' + workspacePath);
    assert.equal(created.bySession, 'workspace:' + workspacePath);
    assert.equal(created.projection.workspaceId, 'workspace:' + workspacePath);
    assert.equal(created.projection.title, 'Alpha Renamed');
    assert.deepEqual(created.projection.sessionIds, ['s1', 's2']);

    const envs = await invoke({ action: 'environments' });
    assert.equal(envs.envId, 'env:workspace:' + workspacePath);
    assert.deepEqual(envs.envResources, [{ kind: 'dir', path: workspacePath }]);
    assert.equal(envs.main, workspacePath);
    assert.deepEqual(envs.updatedResources, [{ kind: 'dir', path: workspacePath }, { kind: 'dir', path: extraDir }]);
    assert.equal(envs.duplicateError, 'ENVIRONMENT_RESOURCES_INVALID');
    assert.equal(envs.invalidError, 'ENVIRONMENT_RESOURCES_INVALID');
    assert.deepEqual(envs.unavailable, [{ kind: 'dir', path: path.join(workspacePath, 'not-there') }]);

    const deleted = await invoke({ action: 'delete' });
    assert.equal(deleted.deleted, true);
    assert.equal(deleted.again, false);
    assert.equal(deleted.missing, true);
  } finally {
    if (child && child.exitCode === null) { child.kill('SIGTERM'); await new Promise((resolve) => child.once('exit', resolve)); }
    fs.rmSync(root, { recursive: true, force: true });
  }
});
