// 运行：node --test sidecar/node/dsh-webserver.test.mjs
// r138 回归：webServer 宿主服务真实承载插件 HTTP exact/prefix/resource 路由与 WebSocket upgrade，并随插件卸载释放。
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
    const onData = (chunk) => { output += chunk.toString('utf8'); if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); } };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}
function startSidecar(port, token, pluginsDir, dataDir) {
  return spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, '--data-dir', dataDir], { stdio: ['ignore', 'pipe', 'pipe'] });
}
function makeRpc(port, token) {
  return async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
    return await response.json();
  };
}
function upgradeRequest(port, pathname) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(port, '127.0.0.1', () => {
      socket.write(`GET ${pathname} HTTP/1.1\r\nHost: 127.0.0.1:${port}\r\nConnection: Upgrade\r\nUpgrade: probe\r\n\r\n`);
    });
    let buffer = Buffer.alloc(0);
    let sent = false;
    const timer = setTimeout(() => { socket.destroy(); reject(new Error('upgrade timeout: ' + JSON.stringify(buffer.toString('utf8')))); }, 5000);
    socket.on('data', (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      const text = buffer.toString('utf8');
      if (!sent && text.includes('101 Switching Protocols') && text.includes('UPGRADED:')) { sent = true; socket.write('ping'); }
      if (text.includes('UPGRADED:ping')) { clearTimeout(timer); socket.destroy(); resolve(text); }
    });
    socket.on('error', (error) => { clearTimeout(timer); reject(error); });
  });
}

test('webServer routes exact, prefix, resource, upgrade and disposes routes', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-webserver-'));
  const pluginsDir = path.join(root, 'plugins');
  const dataDir = path.join(root, 'data');
  const pluginDir = path.join(pluginsDir, 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({ name: '@probe/webserver', version: '1.0.0', type: 'module', main: 'lib/index.js', peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' } }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({ id: 'pkg01', name: 'WebServer Probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {} }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
export const name = 'webserver-probe';
export const inject = ['tools', 'webServer'];
export function apply(ctx) {
  let dropPrefix = null;
  ctx.effect(() => ctx.webServer.register({ kind: 'exact', path: '/probe/hello', auth: 'anonymous', handler(req, res, peer) {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, url: req.url, method: req.method, marker: req.headers['x-probe'], peer: peer && peer.id }));
  } }));
  ctx.effect(() => ctx.webServer.register({ kind: 'exact', path: '/probe/echo', auth: 'anonymous', handler(req, res) {
    const chunks = [];
    req.on('data', (chunk) => chunks.push(chunk));
    req.on('end', () => {
      const body = Buffer.concat(chunks).toString('utf8');
      res.writeHead(201, { 'content-type': 'text/plain' });
      res.end('echo:' + req.method + ':' + body);
    });
  } }));
  dropPrefix = ctx.webServer.register({ kind: 'prefix', path: '/probe/api/v1/items', auth: 'anonymous', handler(req, res) {
    res.writeHead(200, { 'content-type': 'text/plain' });
    res.end('item:' + req.url.split('?')[0]);
  } });
  ctx.effect(() => ctx.webServer.register({ kind: 'prefix', path: '/probe/pair', handler(req, res) { res.writeHead(200); res.end('prefix:' + req.url); } }));
  ctx.effect(() => ctx.webServer.register({ kind: 'exact', path: '/probe/pair', handler(req, res) { res.writeHead(200); res.end('exact-no-slash'); } }));
  ctx.effect(() => ctx.webServer.register({ kind: 'exact', path: '/probe/pair/', handler(req, res) { res.writeHead(200); res.end('exact-slash'); } }));
  ctx.effect(() => ctx.webServer.register({ kind: 'exact', path: '/probe/resource', auth: 'anonymous', resource: async (request) => new Response('resource-ok:' + new URL(request.url).pathname, { status: 202, headers: { 'x-resource': 'yes' } }) }));
  ctx.effect(() => ctx.webServer.registerUpgrade({ path: '/probe/upgrade', handler(req, socket) {
    socket.write('HTTP/1.1 101 Switching Protocols\\r\\nUpgrade: probe\\r\\nConnection: Upgrade\\r\\n\\r\\n');
    socket.write('UPGRADED:');
    socket.on('data', (chunk) => socket.write(chunk.toString('utf8')));
  } }));
  ctx.tools.register({
    name: 'web_probe', description: 'probe', parameters: { type: 'object', properties: { action: { type: 'string' } } },
    async execute(args) {
      if (args && args.action === 'drop') { dropPrefix?.(); dropPrefix = null; return { dropped: true }; }
      let duplicate = null;
      try { ctx.webServer.register({ kind: 'exact', path: '/probe/hello', handler() {} }); duplicate = 'no-error'; } catch (error) { duplicate = String(error && error.message || error); }
      return { origin: ctx.webServer.getOrigin(), port: ctx.webServer.port, duplicate };
    },
  });
}
`);
  const token = 'ws-token';
  const port = await freePort();
  const child = startSidecar(port, token, pluginsDir, dataDir);
  const rpc = makeRpc(port, token);
  try {
    await waitForListening(child);
    const listed = await rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed));
    const probe = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'web_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.equal(probe.result.origin, `http://127.0.0.1:${port}`);
    assert.match(probe.result.duplicate, /duplicate exact route/);

    const hello = await fetch(`http://127.0.0.1:${port}/probe/hello?x=1`, { headers: { 'x-probe': 'yes' } });
    assert.equal(hello.status, 200);
    assert.deepEqual(await hello.json(), { ok: true, url: '/probe/hello?x=1', method: 'GET', marker: 'yes', peer: 'local' });

    const echo = await fetch(`http://127.0.0.1:${port}/probe/echo`, { method: 'POST', body: 'payload', headers: { 'content-type': 'text/plain' } });
    assert.equal(echo.status, 201);
    assert.equal(await echo.text(), 'echo:POST:payload');

    const item = await fetch(`http://127.0.0.1:${port}/probe/api/v1/items/42?detail=1`);
    assert.equal(item.status, 200);
    assert.equal(await item.text(), 'item:/probe/api/v1/items/42');
    const notBoundary = await fetch(`http://127.0.0.1:${port}/probe/api/v10/items`);
    assert.equal(notBoundary.status, 404);

    assert.equal(await (await fetch(`http://127.0.0.1:${port}/probe/pair`)).text(), 'exact-no-slash');
    assert.equal(await (await fetch(`http://127.0.0.1:${port}/probe/pair/`)).text(), 'exact-slash');
    assert.equal(await (await fetch(`http://127.0.0.1:${port}/probe/pair/file.txt`)).text(), 'prefix:/probe/pair/file.txt');

    const resource = await fetch(`http://127.0.0.1:${port}/probe/resource`);
    assert.equal(resource.status, 202);
    assert.equal(resource.headers.get('x-resource'), 'yes');
    assert.equal(await resource.text(), 'resource-ok:/probe/resource');

    const upgraded = await upgradeRequest(port, '/probe/upgrade');
    assert.match(upgraded, /UPGRADED:ping/);

    const dropped = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'web_probe', args: { action: 'drop' } });
    assert.equal(dropped.ok, true, JSON.stringify(dropped));
    const afterDrop = await fetch(`http://127.0.0.1:${port}/probe/api/v1/items/42`);
    assert.equal(afterDrop.status, 404);
    const stillHello = await fetch(`http://127.0.0.1:${port}/probe/hello`);
    assert.equal(stillHello.status, 200);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
