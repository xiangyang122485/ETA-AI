// 运行：node --test sidecar/node/dsh-fs-write-chat-title.test.mjs
// r151 回归：fs 补全字节/补丁/删除/移动写接口并遵守 sandboxPolicy；主聊天会话标题经宿主回写。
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

function writePlugin(root, id) {
  const dir = path.join(root, 'plugins', id, 'lib');
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(root, 'plugins', id, 'package.json'), JSON.stringify({
    name: 'eta-fs-chat-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(root, 'plugins', id, 'plugin.json'), JSON.stringify({
    id, name: 'eta-fs-chat-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(dir, 'index.js'), `
import os from 'node:os';
import path from 'node:path';
export const name = 'eta-fs-chat-probe';
export const inject = ['fs', 'sessionTitle', 'sessions'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'fs_write_probe',
    description: 'probe fs byte/patch/delete/move methods with sandbox',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const root = process.cwd();
      const bin = await ctx.fs.resolve('./bytes.bin');
      const bytes = await ctx.fs.writeBytes(bin, new Uint8Array([104, 105, 10, 98, 121, 101]));
      const raw = await ctx.fs.readBytes(bin, undefined, 1024);
      const slice = await ctx.fs.readByteRange(bin, { offset: 3, length: 3 });
      const text = await ctx.fs.resolve('./patch.txt');
      await ctx.fs.writeText(text, 'one\\ntwo\\nthree\\n');
      const patched = await ctx.fs.patchText(text, [{ lineNumber: 2, oldLines: ['two'], newLines: ['TWO', '2.5'], isEndOfFile: false }]);
      const moved = await ctx.fs.resolve('./moved.txt');
      const moveOutcome = await ctx.fs.moveFile(text, moved, {}, undefined, { mode: 'workspace-write', workspaceRoot: root });
      const deleted = await ctx.fs.deleteFile(bin, undefined, undefined, { mode: 'workspace-write', workspaceRoot: root });
      let deniedBytes = null;
      try {
        await ctx.fs.writeBytes(await ctx.fs.resolve(path.join(os.homedir(), 'eta-fs-denied.bin')), new Uint8Array([1]), null, undefined, { mode: 'workspace-write', workspaceRoot: root });
      } catch (error) { deniedBytes = error.code; }
      let deniedMove = null;
      try {
        const outside = await ctx.fs.resolve(path.join(os.homedir(), 'eta-fs-moved-outside.txt'));
        await ctx.fs.moveFile(moved, outside, {}, undefined, { mode: 'read-only', workspaceRoot: root });
      } catch (error) { deniedMove = error.code; }
      return {
        bytesWrite: bytes.operation,
        readBytes: Buffer.from(raw).toString('utf8'),
        slice: Buffer.from(slice).toString('utf8'),
        patched: patched.after,
        movedDestination: moveOutcome.destination.after,
        sourceDeleted: moveOutcome.sourceDeleted,
        deleted: deleted.before,
        deniedBytes,
        deniedMove,
      };
    },
  });
  ctx.tools.register({
    name: 'chat_title_probe',
    description: 'probe host chat title writeback',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const hostSession = ctx.sessions.list().find((item) => String(item.id).startsWith('eta-chat:'));
      if (!hostSession) return { found: false };
      const renamed = ctx.sessionTitle.rename(hostSession, '新的主聊天标题');
      await new Promise((resolve) => setTimeout(resolve, 400));
      const again = ctx.sessions.list().find((item) => item.id === hostSession.id);
      return { found: true, title: renamed.title, headerTitle: again && again.header && again.header.title };
    },
  });
}
`);
}

test('fs write methods enforce sandbox and host chat title is renamed', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-fs-chat-'));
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
      if (request.method === 'host.snapshot') {
        envelope = {
          ok: true,
          result: {
            host: { applicationId: 'io.github.mangi.eta' },
            skills: [], agents: [],
            sessions: [{
              id: 'eta-chat:conv-1', title: '旧标题', source: 'eta-chat', createdAt: 1, updatedAt: 2,
              header: { id: 'eta-chat:conv-1', title: '旧标题', cwd: root, createdAt: 1, updatedAt: 2 },
              meta: { cwd: root, createdAt: 1, origin: 'eta-chat' }, events: [],
            }],
            mcpServers: [],
          },
        };
      } else if (request.method === 'sessions.rename') {
        envelope = { ok: true, result: { id: request.params.id, title: request.params.title, updatedAt: 3 } };
      } else {
        envelope = { ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: request.method } };
      }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(envelope));
    });
  });
  await new Promise((resolve) => host.listen(hostPort, '127.0.0.1', resolve));
  const port = await freePort();
  const token = 'fs-chat-token';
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
    await waitForListening(child);
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const fsResult = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'fs_write_probe', args: {} });
    assert.equal(fsResult.ok, true, JSON.stringify(fsResult));
    const out = fsResult.result;
    assert.equal(out.bytesWrite, 'create');
    assert.equal(out.readBytes, 'hi\nbye');
    assert.equal(out.slice, 'bye');
    assert.equal(out.patched, 'one\nTWO\n2.5\nthree\n');
    assert.equal(out.movedDestination, 'one\nTWO\n2.5\nthree\n');
    assert.equal(out.sourceDeleted, true);
    assert.equal(out.deleted, 'hi\nbye');
    assert.equal(out.deniedBytes, 'FS_SANDBOX_DENIED');
    assert.equal(out.deniedMove, 'FS_SANDBOX_DENIED');
    const titleResult = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'chat_title_probe', args: {} });
    assert.equal(titleResult.ok, true, JSON.stringify(titleResult));
    assert.deepEqual(titleResult.result, { found: true, title: '新的主聊天标题', headerTitle: '新的主聊天标题' });
    const renameCalls = calls.filter((call) => call.method === 'sessions.rename');
    assert.equal(renameCalls.length, 1);
    assert.deepEqual(renameCalls[0].params, { id: 'eta-chat:conv-1', title: '新的主聊天标题' });
    assert.equal(renameCalls[0].pluginId, 'pkg01');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => host.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
