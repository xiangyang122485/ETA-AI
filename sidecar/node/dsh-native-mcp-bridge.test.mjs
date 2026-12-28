// 运行：node --test sidecar/node/dsh-native-mcp-bridge.test.mjs
// r150 回归：DSH mcpManager 的 config.servers/list/probe 读取 Eta 原生 MCP 配置与运行时，而不是另存一份服务器表。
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
    name: 'eta-native-mcp-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(root, 'plugins', id, 'plugin.json'), JSON.stringify({
    id, name: 'eta-native-mcp-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(dir, 'index.js'), `
export const name = 'eta-native-mcp-probe';
export const inject = ['mcpManager'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'native_mcp_probe',
    description: 'probe host-backed mcpManager',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const config = ctx.mcpManager.config.servers.get();
      const list = ctx.mcpManager.list();
      let duplicate = null;
      try {
        ctx.mcpManager.register('native-mcp', { transport: 'streamable-http', url: 'https://example.com/mcp' });
      } catch (error) { duplicate = error.code || error.message; }
      const probe = await ctx.mcpManager.probe('native-mcp');
      const refreshed = ctx.mcpManager.get('native-mcp');
      const nativeTool = ctx.tools.get('mcp__native-mcp__echo');
      const called = nativeTool ? await nativeTool.execute({ text: 'hi' }, {}) : null;
      const saved = await ctx.mcpManager.saveServer('native-mcp', {
        transport: 'streamable-http', url: 'https://example.com/mcp-v2',
        headers: { Authorization: 'Bearer secret-token' }, enabled: true,
      });
      const afterSave = ctx.mcpManager.get('native-mcp');
      const savedConfig = ctx.mcpManager.config.servers.get()['native-mcp'];
      const removed = await ctx.mcpManager.removeServer('native-mcp');
      const afterRemove = ctx.mcpManager.get('native-mcp');
      const remoteConnectors = ctx.remote && ctx.remote.connectors;
      const abort = new AbortController();
      const watchIter = remoteConnectors ? remoteConnectors.watchServers(abort.signal) : null;
      const firstList = watchIter ? (await watchIter.next()).value : null;
      abort.abort();
      const scanImports = remoteConnectors ? await remoteConnectors.scanImports() : null;
      let oauthRefusal = null;
      if (remoteConnectors && firstList && firstList.available) {
        try {
          await remoteConnectors.saveServer({ name: 'oauth-mcp', transport: 'streamable-http', url: 'https://example.com/mcp', auth: 'oauth', headers: [], env: [] }, firstList.revision);
        } catch (error) { oauthRefusal = error && error.code ? error.code : String(error && error.message ? error.message : error); }
      }
      return {
        remoteConnectors: !!remoteConnectors,
        firstList,
        scanImports,
        oauthRefusal,
        saved,
        afterSaveState: afterSave && afterSave.status && afterSave.status.state,
        savedUrl: savedConfig && savedConfig.url,
        savedHeaders: savedConfig && savedConfig.headers,
        removed,
        afterRemove: !!afterRemove,
        nativeTool: nativeTool ? nativeTool.name : null,
        called,
        keys: Object.keys(config),
        entry: config['native-mcp'],
        list: list.map((item) => ({ name: item.name, configured: item.configured, state: item.status && item.status.state })),
        duplicate,
        probe,
        afterState: refreshed && refreshed.status && refreshed.status.state,
      };
    },
  });
}
`);
}

test('DSH mcpManager reads native Eta MCP servers and probes through host bridge', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-native-mcp-'));
  writePlugin(root, 'pkg01');
  const calls = [];
  const hostPort = await freePort();
  const host = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk.toString('utf8'); });
    req.on('end', () => {
      const request = JSON.parse(body || '{}');
      calls.push({ method: request.method, params: request.params || {} });
      let envelope = { ok: true, result: {} };
      if (request.method === 'host.snapshot') {
        envelope = {
          ok: true,
          result: {
            host: { applicationId: 'io.github.mangi.eta' },
            skills: [], agents: [], sessions: [],
            mcpServers: [{
              key: 'native-mcp', id: 'mcp-1', name: 'native-mcp', native: true, toolCount: 0,
              entry: {
                transport: 'streamable-http', url: 'https://example.com/mcp', enabled: true,
                headers: { Authorization: '***' }, startupTimeoutMs: 30000, toolLoading: 'eager',
              },
              status: { state: 'closed', result: { closeConfirmed: true } },
            }],
          },
        };
      } else if (request.method === 'mcp.servers.refresh') {
        envelope = {
          ok: true,
          result: {
            id: 'mcp-1', name: 'native-mcp', toolCount: 2,
            tools: [
              { name: 'echo', description: 'echo input', parameters: { type: 'object', properties: { text: { type: 'string' } } } },
              { name: 'sum', description: 'add numbers', parameters: { type: 'object', properties: {} } },
            ],
          },
        };
      } else if (request.method === 'mcp.servers.callTool') {
        envelope = {
          ok: true,
          result: { content: [{ type: 'text', text: 'echo:' + String((request.params && request.params.args && request.params.args.text) || '') }], isError: false },
        };
      } else if (request.method === 'mcp.servers.save') {
        const server = request.params && request.params.server ? request.params.server : {};
        envelope = {
          ok: true,
          result: {
            key: server.name, id: server.id || 'mcp-1', name: server.name, native: true, toolCount: 0,
            entry: { transport: server.transport, url: server.url, enabled: true, headers: { Authorization: '***' }, startupTimeoutMs: 30000, toolLoading: 'eager' },
            status: { state: 'closed', result: { closeConfirmed: true } },
          },
        };
      } else if (request.method === 'mcp.servers.remove') {
        envelope = { ok: true, result: true };
      } else {
        envelope = { ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: request.method } };
      }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(envelope));
    });
  });
  await new Promise((resolve) => host.listen(hostPort, '127.0.0.1', resolve));
  const port = await freePort();
  const token = 'native-mcp-token';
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
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'native_mcp_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    const out = result.result;
    assert.deepEqual(out.keys, ['native-mcp']);
    assert.equal(out.entry.transport, 'streamable-http');
    assert.equal(out.entry.url, 'https://example.com/mcp');
    assert.deepEqual(out.list, [{ name: 'native-mcp', configured: true, state: 'closed' }]);
    assert.equal(out.duplicate, 'MCP_SERVER_DUPLICATE');
    assert.deepEqual(out.probe, { ok: true, serverInfo: { name: 'native-mcp' }, tools: ['echo', 'sum'] });
    assert.equal(out.afterState, 'closed');
    assert.equal(out.nativeTool, 'mcp__native-mcp__echo');
    assert.equal(out.called.content[0].text, 'echo:hi');
    const callToolCalls = calls.filter((call) => call.method === 'mcp.servers.callTool');
    assert.equal(callToolCalls.length, 1);
    assert.equal(callToolCalls[0].params.id, 'mcp-1');
    assert.equal(callToolCalls[0].params.tool, 'echo');
    assert.deepEqual(callToolCalls[0].params.args, { text: 'hi' });
    assert.equal(out.afterSaveState, 'closed');
    assert.equal(out.savedUrl, 'https://example.com/mcp-v2');
    assert.deepEqual(out.savedHeaders, { Authorization: '***' });
    assert.equal(out.removed, true);
    assert.equal(out.afterRemove, false);
    assert.equal(out.remoteConnectors, true);
    assert.equal(out.firstList.available, true);
    assert.deepEqual(out.scanImports, []);
    assert.equal(out.oauthRefusal, 'connectors/refused');
    const saveCall = calls.find((call) => call.method === 'mcp.servers.save');
    assert.equal(saveCall.params.server.id, 'mcp-1');
    assert.equal(saveCall.params.server.name, 'native-mcp');
    assert.deepEqual(saveCall.params.server.headers, { Authorization: 'Bearer secret-token' });
    const removeCall = calls.find((call) => call.method === 'mcp.servers.remove');
    assert.equal(removeCall.params.id, 'mcp-1');
    const refreshCalls = calls.filter((call) => call.method === 'mcp.servers.refresh');
    assert.equal(refreshCalls.length, 1);
    assert.equal(refreshCalls[0].params.id, 'mcp-1');
    assert.equal(calls.some((call) => call.method === 'mcp.servers.setEnabled'), false);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => host.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
