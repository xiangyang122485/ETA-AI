// 运行：node --test sidecar/node/dsh-shell-host-services.test.mjs
// r148 回归：官方 ctx.shell resolve/execute 契约与 configForms/workspaces/resources/modules 等宿主服务注册表。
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

test('ctx.shell official resolve/execute contract and named host registries work', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-shell-services-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-shell-services-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-shell-services-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import { ShellExecutor } from '@deepseek-ai/dsh-shell';
export const name = 'eta-shell-services-probe';
export const inject = ['shell', 'configForms', 'workspaces', 'settingsSchema', 'resources', 'modules', 'cmdlineArgs'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'shell_host_probe',
    description: 'probe shell and host registries',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const resolved = ctx.shell.resolve({ command: 'printf shell-ok', timeoutMs: 5000, onExpiry: 'kill' });
      const foreground = await ctx.shell.execute(resolved);
      const fgResult = await foreground.result();
      await foreground.done;

      const bgSpec = ctx.shell.resolve({ command: 'printf first; sleep 0.15; printf second', timeoutMs: 5000 });
      const bg = await ctx.shell.execute(bgSpec);
      await bg.done;
      const bgFirst = bg.readOutput();
      const bgSecond = bg.readOutput();

      const timeoutStarted = Date.now();
      const timedSpec = ctx.shell.resolve({ command: 'while :; do :; done', timeoutMs: 120, onExpiry: 'kill' });
      const timed = await ctx.shell.execute(timedSpec);
      const timedResult = await timed.result();
      const timeoutElapsed = Date.now() - timeoutStarted;

      const failProc = await ctx.shell.execute(ctx.shell.resolve({ command: 'printf out; printf err >&2; exit 3', timeoutMs: 5000 }));
      const failResult = await failProc.result();
      const observed = failProc.observed.stdout.readFrom(0);

      const configDispose = ctx.configForms.register('demo', { schema: { type: 'object' } });
      const settingsDispose = ctx.settingsSchema.register('demo-settings', { schema: { type: 'string' }, defaultValue: 'x' });
      const resourceDispose = ctx.resources.register('demo-resource', { content: 'resource-body' });
      const moduleDispose = ctx.modules.register('demo-module', { resolve: () => ({ id: 'resolved-demo' }) });
      const registryCheck = {
        configForm: ctx.configForms.get('demo') !== undefined && ctx.configForms.schema('demo').type === 'object' && ctx.configForms.list().includes('demo'),
        settings: ctx.settingsSchema.get('demo-settings').defaultValue === 'x' && ctx.settingsSchema.list().includes('demo-settings'),
        resource: ctx.resources.read('demo-resource') === 'resource-body' && ctx.resources.list().includes('demo-resource'),
        module: ctx.modules.resolve('demo-module').id === 'resolved-demo' && ctx.modules.list().includes('demo-module'),
        workspaces: Array.isArray(ctx.workspaces.list()) && typeof ctx.cmdlineArgs.all() === 'object',
        shellShim: typeof ShellExecutor === 'function',
      };
      configDispose(); settingsDispose(); resourceDispose(); moduleDispose();
      registryCheck.disposed = ctx.configForms.get('demo') === undefined && ctx.resources.get('demo-resource') === undefined;

      return {
        program: ctx.shell.program,
        sandboxMode: ctx.shell.sandboxMode ?? null,
        resolved: { command: resolved.command, timeoutMs: resolved.timeoutMs, onExpiry: resolved.onExpiry, stdoutMaxBytes: typeof resolved.stdoutMaxBytes, hasWorkdir: typeof resolved.workdir === 'string' },
        foreground: { status: foreground.status, exitCode: foreground.exitCode, stdout: fgResult.stdout.text, stderr: fgResult.stderr.text, timedOut: fgResult.timedOut, aborted: fgResult.aborted, doneResolved: true },
        background: { status: bg.status, exitCode: bg.exitCode, firstDelta: bgFirst.delta, secondDelta: bgSecond.delta },
        timeout: { timedOut: timedResult.timedOut, aborted: timedResult.aborted, timeoutMs: timedResult.timeoutMs, elapsed: timeoutElapsed, status: timed.status },
        failure: { exitCode: failResult.exitCode, stdout: failResult.stdout.text, stderr: failResult.stderr.text, observed: observed.text, observedLossy: observed.lossy },
        registryCheck,
      };
    },
  });
}
`);
  const port = await freePort();
  const token = 'shell-services-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
  const rpc = async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
    return await response.json();
  };
  try {
    await waitForListening(child);
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'shell_host_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    const out = result.result;
    assert.deepEqual(out.program, { dialect: 'bash', executable: 'bash' });
    assert.equal(out.sandboxMode, 'workspace-write');
    assert.equal(out.resolved.command, 'printf shell-ok');
    assert.equal(out.resolved.timeoutMs, 5000);
    assert.equal(out.resolved.onExpiry, 'kill');
    assert.equal(out.resolved.stdoutMaxBytes, 'number');
    assert.equal(out.resolved.hasWorkdir, true);
    assert.equal(out.foreground.status, 'completed');
    assert.equal(out.foreground.exitCode, 0);
    assert.equal(out.foreground.stdout, 'shell-ok');
    assert.equal(out.foreground.stderr, '');
    assert.equal(out.foreground.timedOut, false);
    assert.equal(out.background.status, 'completed');
    assert.equal(out.background.exitCode, 0);
    assert.ok(out.background.firstDelta.includes('first') && out.background.firstDelta.includes('second'), out.background.firstDelta);
    assert.equal(out.background.secondDelta, '');
    assert.equal(out.timeout.timedOut, true);
    assert.equal(out.timeout.aborted, false);
    assert.equal(out.timeout.timeoutMs, 120);
    assert.ok(out.timeout.elapsed < 3000, `timeout elapsed ${out.timeout.elapsed}`);
    assert.equal(out.failure.exitCode, 3);
    assert.equal(out.failure.stdout, 'out');
    assert.equal(out.failure.stderr, 'err');
    assert.equal(out.failure.observed, 'out');
    assert.equal(out.failure.observedLossy, false);
    assert.deepEqual(out.registryCheck, { configForm: true, settings: true, resource: true, module: true, workspaces: true, shellShim: true, disposed: true });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
