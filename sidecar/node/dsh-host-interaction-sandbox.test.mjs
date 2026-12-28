// 运行：node --test sidecar/node/dsh-host-interaction-sandbox.test.mjs
// r149 回归：侧车插件审批/提问经宿主回环桥接返回真实结果，以及 fs/shell 的 sandboxPolicy 约束。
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

async function freePort() {
  return await new Promise((resolve, reject) => {
    const server = net.createServer();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => { const { port } = server.address(); server.close(() => resolve(port)); });
  });
}

async function waitForListening(child, label) {
  let output = '';
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`${label} did not start: ${output}`)), 10000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`${label} exited early (${code}): ${output}`)); });
  });
}

function writePlugin(root, id) {
  const dir = path.join(root, 'plugins', id, 'lib');
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(root, 'plugins', id, 'package.json'), JSON.stringify({
    name: 'eta-interaction-sandbox-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(root, 'plugins', id, 'plugin.json'), JSON.stringify({
    id, name: 'eta-interaction-sandbox-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(dir, 'index.js'), `
import os from 'node:os';
import path from 'node:path';
export const name = 'eta-interaction-sandbox-probe';
export const inject = ['approval', 'userQuestions', 'fs', 'shell'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'interaction_probe',
    description: 'probe host approval and userQuestions bridge',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const approval = await ctx.approval.request({ toolName: 'write_file', reason: '需要确认写入工作区' });
      const asked = await ctx.userQuestions.ask({
        questions: [{ id: 'q1', question: '选择一项', options: [{ label: 'A' }, { label: 'B' }] }],
      });
      return { approval, asked };
    },
  });
  ctx.tools.register({
    name: 'sandbox_probe',
    description: 'probe fs and shell sandbox policy enforcement',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const root = process.cwd();
      const inside = await ctx.fs.resolve('./inside.txt');
      const written = await ctx.fs.writeText(inside, 'hello');
      let readOnly = null;
      try {
        await ctx.fs.writeText(await ctx.fs.resolve('./ro.txt'), 'x', null, undefined, { mode: 'read-only', workspaceRoot: root });
      } catch (error) { readOnly = error.code; }
      let outside = null;
      try {
        await ctx.fs.writeText(await ctx.fs.resolve(path.join(os.homedir(), 'eta-sandbox-outside.txt')), 'x', null, undefined, { mode: 'workspace-write', workspaceRoot: root });
      } catch (error) { outside = error.code; }
      const exec = await ctx.shell.execute({
        command: 'printf ok', workdir: root, timeoutMs: 5000,
        sandboxPolicy: { mode: 'workspace-write', workspaceRoot: root },
      });
      const execResult = await exec.result();
      let shellReadOnly = null;
      try {
        const denied = await ctx.shell.execute({
          command: 'printf no', workdir: root, timeoutMs: 5000,
          sandboxPolicy: { mode: 'read-only', workspaceRoot: root },
        });
        await denied.result();
      } catch (error) { shellReadOnly = error.code; }
      let shellOutside = null;
      try {
        const denied = await ctx.shell.execute({
          command: 'printf no', workdir: os.homedir(), timeoutMs: 5000,
          sandboxPolicy: { mode: 'workspace-write', workspaceRoot: root },
        });
        await denied.result();
      } catch (error) { shellOutside = error.code; }
      return {
        operation: written.operation,
        readOnly,
        outside,
        shell: { exitCode: execResult.exitCode, stdout: execResult.stdout.text, sandbox: execResult.sandbox },
        shellReadOnly,
        shellOutside,
      };
    },
  });
}
`);
}

test('host approval and userQuestions bridge return real host answers', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-host-interaction-'));
  writePlugin(root, 'pkg01');
  const calls = [];
  const hostPort = await freePort();
  const host = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk.toString('utf8'); });
    req.on('end', () => {
      const request = JSON.parse(body || '{}');
      calls.push({ method: request.method, params: request.params || {}, pluginId: req.headers['x-eta-plugin-id'] });
      let envelope = { ok: true, result: {} };
      if (request.method === 'approval.request') envelope = { ok: true, result: { outcome: 'allowed-once' } };
      else if (request.method === 'userInteraction.ask') envelope = { ok: true, result: { status: 'answered', answers: [{ id: 'q1', selected: ['A'], custom: '补充说明' }] } };
      else if (request.method === 'approval.cancel' || request.method === 'userInteraction.cancel') envelope = { ok: true, result: { cancelled: true } };
      else envelope = { ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: request.method } };
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(envelope));
    });
  });
  await new Promise((resolve) => host.listen(hostPort, '127.0.0.1', resolve));
  const port = await freePort();
  const token = 'interaction-token';
  const child = spawn(process.execPath, [
    sidecarPath, '--port', String(port), '--token', token,
    '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data'),
    '--host-callback', `http://127.0.0.1:${hostPort}/host`, '--host-token', 'host-secret',
  ], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] });
  const rpc = async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }),
    });
    return await response.json();
  };
  try {
    await waitForListening(child, 'sidecar');
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'interaction_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.approval, 'allowed-once');
    assert.deepEqual(result.result.asked, { answers: [{ id: 'q1', selected: ['A'], custom: '补充说明' }] });
    const interactionCalls = calls.filter((call) => call.method === 'approval.request' || call.method === 'userInteraction.ask');
    assert.deepEqual(interactionCalls.map((call) => call.method), ['approval.request', 'userInteraction.ask']);
    assert.equal(interactionCalls[0].pluginId, 'pkg01');
    assert.equal(interactionCalls[0].params.toolName, 'write_file');
    assert.equal(interactionCalls[0].params.reason, '需要确认写入工作区');
    assert.equal(interactionCalls[1].params.questions[0].question, '选择一项');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => host.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('fs and shell enforce sandboxPolicy instead of ignoring it', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-sandbox-enforce-'));
  writePlugin(root, 'pkg01');
  const port = await freePort();
  const token = 'sandbox-token';
  const child = spawn(process.execPath, [
    sidecarPath, '--port', String(port), '--token', token,
    '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data'),
  ], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] });
  const rpc = async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }),
    });
    return await response.json();
  };
  try {
    await waitForListening(child, 'sidecar');
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'sandbox_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    const out = result.result;
    assert.equal(out.operation, 'create');
    assert.equal(out.readOnly, 'FS_SANDBOX_DENIED');
    assert.equal(out.outside, 'FS_SANDBOX_DENIED');
    assert.equal(out.shell.exitCode, 0);
    assert.equal(out.shell.stdout, 'ok');
    assert.deepEqual(out.shell.sandbox, { mode: 'workspace-write', denied: false, enforcement: 'partial' });
    assert.equal(out.shellReadOnly, 'SHELL_SANDBOX_DENIED');
    assert.equal(out.shellOutside, 'SHELL_SANDBOX_DENIED');
    assert.equal(fs.readFileSync(path.join(root, 'inside.txt'), 'utf8'), 'hello');
    assert.equal(fs.existsSync(path.join(root, 'ro.txt')), false);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
