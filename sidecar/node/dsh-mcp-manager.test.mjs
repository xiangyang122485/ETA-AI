// 运行：node --test sidecar/node/dsh-mcp-manager.test.mjs
// r143 回归：mcpManager 真实 streamable-http/stdio 客户端、工具注册与调用、重启与探活。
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

test('mcpManager connects streamable-http and stdio servers, registers tools and supports restart/probe', async () => {
  const calls = [];
  const mock = http.createServer((req, res) => {
    let raw = '';
    req.setEncoding('utf8');
    req.on('data', (chunk) => { raw += chunk; });
    req.on('end', () => {
      if (req.method === 'DELETE') { res.writeHead(200, { 'content-type': 'application/json' }); res.end('{}'); return; }
      if (req.url !== '/mcp' || req.headers['x-test-header'] !== 'yes') { res.writeHead(404, { 'content-type': 'text/plain' }); res.end('bad'); return; }
      const body = raw ? JSON.parse(raw) : {};
      calls.push({ method: body.method, id: body.id, session: req.headers['mcp-session-id'] || '', version: req.headers['mcp-protocol-version'] || '' });
      if (body.method === 'initialize') {
        res.writeHead(200, { 'content-type': 'application/json', 'mcp-session-id': 'sess-r143' });
        res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'mock-http', version: '1.0.0' } } }));
        return;
      }
      if (req.headers['mcp-session-id'] !== 'sess-r143') { res.writeHead(400, { 'content-type': 'application/json' }); res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, error: { code: -32000, message: 'missing session' } })); return; }
      if (body.method === 'notifications/initialized') { res.writeHead(202); res.end(); return; }
      if (body.method === 'tools/list') {
        const result = body.params && body.params.cursor === 'p2'
          ? { tools: [{ name: 'headers', description: 'show header', inputSchema: { type: 'object', properties: {} } }] }
          : { tools: [
              { name: 'echo', description: 'Echo input', inputSchema: { type: 'object', properties: { text: { type: 'string' } }, required: ['text'] } },
              { name: 'fail', description: 'Always fail', inputSchema: { type: 'object', properties: {} } },
            ], nextCursor: 'p2' };
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result }));
        return;
      }
      if (body.method === 'tools/call') {
        const name = body.params && body.params.name;
        if (name === 'fail') {
          res.writeHead(200, { 'content-type': 'text/event-stream' });
          res.end(`event: message\ndata: ${JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { isError: true, content: [{ type: 'text', text: 'mock failure' }] } })}\n\n`);
          return;
        }
        if (name === 'headers') {
          res.writeHead(200, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { content: [{ type: 'text', text: 'authorized' }] } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { content: [{ type: 'text', text: 'echo:' + JSON.stringify(body.params.arguments || {}) }], structuredContent: { echoed: true } } }));
        return;
      }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, error: { code: -32601, message: 'unknown method ' + body.method } }));
    });
  });
  await new Promise((resolve) => mock.listen(0, '127.0.0.1', resolve));
  const mockPort = mock.address().port;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-mcp-manager-'));
  const stdioScript = path.join(root, 'mock-mcp-stdio.mjs');
  fs.writeFileSync(stdioScript, `
import readline from 'node:readline';
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = (obj) => process.stdout.write(JSON.stringify(obj) + '\\n');
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') { send({ jsonrpc: '2.0', id: msg.id, result: { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'mock-stdio', version: '1.0.0' } } }); return; }
  if (msg.method === 'notifications/initialized') return;
  if (msg.method === 'tools/list') { send({ jsonrpc: '2.0', id: msg.id, result: { tools: [{ name: 'ping', description: 'Ping stdio server', inputSchema: { type: 'object', properties: { value: { type: 'string' } } } }] } }); return; }
  if (msg.method === 'tools/call') { send({ jsonrpc: '2.0', id: msg.id, result: { content: [{ type: 'text', text: 'pong:' + String((msg.params.arguments || {}).value || '') }] } }); return; }
  send({ jsonrpc: '2.0', id: msg.id, error: { code: -32601, message: 'unknown method' } });
});
`);
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-mcp-manager-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-mcp-manager-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'eta-mcp-manager-probe';
export const inject = ['mcpManager', 'tools'];
export function apply(ctx) {
  ctx.mcpManager.register('srv', { transport: 'streamable-http', url: 'http://127.0.0.1:${mockPort}/mcp', headers: { 'x-test-header': 'yes' } });
  ctx.mcpManager.register('local', { transport: 'stdio', command: ${JSON.stringify(process.execPath)}, args: [${JSON.stringify(stdioScript)}] });
  ctx.tools.register({
    name: 'mcp_probe',
    description: 'probe mcpManager',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      if (args && args.action === 'restart') {
        await ctx.mcpManager.restart('srv');
        return { names: ctx.mcpManager.list().map((row) => row.name).sort(), tools: ctx.tools.list().map((row) => row.name).sort() };
      }
      if (args && args.action === 'disposable') {
        const dispose = ctx.mcpManager.register('temp', { transport: 'streamable-http', url: 'http://127.0.0.1:${mockPort}/mcp', headers: { 'x-test-header': 'yes' } });
        const before = ctx.mcpManager.list().map((row) => row.name).sort();
        dispose();
        return { before, after: ctx.mcpManager.list().map((row) => row.name).sort() };
      }
      await ctx.mcpManager.whenSettled();
      const probe = await ctx.mcpManager.probe('srv');
      return { managerList: ctx.mcpManager.list(), probe, tools: ctx.tools.list().map((row) => row.name).sort() };
    },
  });
}
`);

  const port = await freePort();
  const token = 'mcp-token';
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
    const probe = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result.tools, ['mcp__local__ping', 'mcp__srv__echo', 'mcp__srv__fail', 'mcp__srv__headers', 'mcp_probe']);
    const srv = probe.result.managerList.find((row) => row.name === 'srv');
    assert.equal(srv.status.state, 'connected');
    assert.equal(srv.status.toolCount, 3);
    assert.equal(probe.result.probe.ok, true);
    assert.deepEqual(probe.result.probe.tools.sort(), ['echo', 'fail', 'headers']);
    assert.ok(calls.some((call) => call.method === 'notifications/initialized' && call.session === 'sess-r143' && call.version === '2025-03-26'));

    const echo = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp__srv__echo', args: { text: 'hi' } });
    assert.equal(echo.ok, true, JSON.stringify(echo));
    assert.deepEqual(echo.result.content, [{ type: 'text', text: 'echo:{"text":"hi"}' }]);
    assert.deepEqual(echo.result.structuredContent, { echoed: true });
    const headers = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp__srv__headers', args: {} });
    assert.equal(headers.ok, true, JSON.stringify(headers));
    assert.deepEqual(headers.result.content, [{ type: 'text', text: 'authorized' }]);
    const failed = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp__srv__fail', args: {} });
    assert.equal(failed.ok, false, JSON.stringify(failed));
    const ping = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp__local__ping', args: { value: 'x' } });
    assert.equal(ping.ok, true, JSON.stringify(ping));
    assert.deepEqual(ping.result.content, [{ type: 'text', text: 'pong:x' }]);

    const restarted = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp_probe', args: { action: 'restart' } });
    assert.equal(restarted.ok, true, JSON.stringify(restarted));
    assert.deepEqual(restarted.result.tools, ['mcp__local__ping', 'mcp__srv__echo', 'mcp__srv__fail', 'mcp__srv__headers', 'mcp_probe']);
    const disposable = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'mcp_probe', args: { action: 'disposable' } });
    assert.equal(disposable.ok, true, JSON.stringify(disposable));
    assert.deepEqual(disposable.result.before, ['local', 'srv', 'temp']);
    assert.deepEqual(disposable.result.after, ['local', 'srv']);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => mock.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
