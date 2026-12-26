// 运行：node --test sidecar/node/dsh-corpus.test.mjs
// 真实 DSH/Cordis 插件样本集端到端回归：ESM defineTool、CJS Service、Config/cordis.patch 配置、宿主适配与真实 dsh-eta-bridge。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const sidecarPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'eta-sidecar.mjs');
const corpusRoot = path.join(repoRoot, 'integrations', 'dsh-corpus');
const bridgeRoot = path.join(repoRoot, 'integrations', 'dsh-eta-bridge');

function copyTree(src, dest) {
  fs.mkdirSync(dest, { recursive: true });
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const from = path.join(src, entry.name);
    const to = path.join(dest, entry.name);
    if (entry.isDirectory()) copyTree(from, to);
    else if (entry.isFile()) fs.copyFileSync(from, to);
  }
}

function installPlugin(root, id, sourceDir, entry, config) {
  const dir = path.join(root, id);
  copyTree(sourceDir, dir);
  fs.writeFileSync(path.join(dir, 'plugin.json'), JSON.stringify({
    id,
    name: id,
    version: '0.1.0',
    entry,
    compat: 'cordis',
    config: config || {},
  }));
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
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 8000);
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

async function startFakeMcp() {
  const port = await freePort();
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk.toString('utf8'); });
    req.on('end', () => {
      let payload = {};
      try { payload = JSON.parse(body || '{}'); } catch { /* ignore */ }
      if (req.headers.authorization !== 'Bearer corpus-token') {
        res.writeHead(401, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'unauthorized' } }));
        return;
      }
      const headers = { 'content-type': 'application/json', 'mcp-session-id': 'corpus-session' };
      if (payload.method === 'initialize') {
        res.writeHead(200, headers);
        res.end(JSON.stringify({ jsonrpc: '2.0', id: payload.id, result: { protocolVersion: '2025-03-26', capabilities: {}, serverInfo: { name: 'fake-eta', version: '1.0' } } }));
        return;
      }
      if (payload.method === 'tools/list') {
        res.writeHead(200, headers);
        res.end(JSON.stringify({ jsonrpc: '2.0', id: payload.id, result: { tools: [{ name: 'echo', description: 'Echo from fake Eta MCP' }] } }));
        return;
      }
      if (payload.method === 'tools/call') {
        res.writeHead(200, headers);
        res.end(JSON.stringify({ jsonrpc: '2.0', id: payload.id, result: { content: [{ type: 'text', text: 'pong' }], isError: false } }));
        return;
      }
      res.writeHead(200, headers);
      res.end(JSON.stringify({ jsonrpc: '2.0', id: payload.id ?? null, result: {} }));
    });
  });
  await new Promise((resolve) => server.listen(port, '127.0.0.1', resolve));
  return { port, close: () => new Promise((resolve) => server.close(resolve)) };
}

test('real DSH corpus and dsh-eta-bridge load and run end to end', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-dsh-corpus-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  const mcp = await startFakeMcp();
  const token = 'dsh-corpus-token';
  installPlugin(pluginsDir, 'corpus.tool-esm', path.join(corpusRoot, 'tool-esm'), 'lib/index.js', {});
  installPlugin(pluginsDir, 'corpus.service-cjs', path.join(corpusRoot, 'service-cjs'), 'lib/index.cjs', {});
  installPlugin(pluginsDir, 'corpus.config-patch', path.join(corpusRoot, 'config-patch'), 'lib/index.js', {
    workspace: '/tmp/corpus-default',
    maxDepth: 5,
    mode: 'safe',
    tags: ['alpha', 'beta'],
  });
  installPlugin(pluginsDir, 'real.eta-bridge', bridgeRoot, 'lib/index.js', {
    url: `http://127.0.0.1:${mcp.port}/mcp`,
    token: 'corpus-token',
    timeoutMs: 5000,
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
    assert.equal(listed.ok, true, JSON.stringify(listed));
    const states = listed.result.plugins.map((plugin) => `${plugin.id}:${plugin.state}:${plugin.error || ''}`);
    assert.equal(listed.result.plugins.filter((plugin) => plugin.state === 'loaded').length, 4, states.join('\n'));

    const echo = await rpc('plugins.invokeTool', { plugin: 'corpus.tool-esm', tool: 'corpus_echo', args: { text: 'ab', count: 2 } });
    assert.equal(echo.ok, true, JSON.stringify(echo));
    assert.deepEqual(echo.result, { echoed: 'abab' });

    const count = await rpc('plugins.invokeTool', { plugin: 'corpus.service-cjs', tool: 'corpus_count', args: { by: 3 } });
    assert.equal(count.ok, true, JSON.stringify(count));
    assert.deepEqual(count.result, { count: 5 });

    const configResult = await rpc('plugins.invokeTool', { plugin: 'corpus.config-patch', tool: 'corpus_config', args: {} });
    assert.equal(configResult.ok, true, JSON.stringify(configResult));
    assert.equal(configResult.result.config.workspace, '/tmp/corpus-default');
    assert.equal(configResult.result.config.maxDepth, 5);
    assert.equal(configResult.result.config.enabled, true);
    assert.deepEqual(configResult.result.config.tags, ['alpha', 'beta']);
    assert.equal(configResult.result.sessionId, 'corpus-session');
    assert.equal(configResult.result.sessionEvents, 1);
    assert.equal(configResult.result.agentCount, 1);
    assert.equal(configResult.result.skillCount, 1);
    assert.equal(configResult.result.providerCount, 1);
    assert.deepEqual(configResult.result.subagent, { ok: true });

    const bridgeList = await rpc('plugins.invokeTool', { plugin: 'real.eta-bridge', tool: 'eta_mcp_list', args: {} });
    assert.equal(bridgeList.ok, true, JSON.stringify(bridgeList));
    assert.equal(bridgeList.result.count, 1);
    assert.deepEqual(bridgeList.result.tools, [{ name: 'echo', description: 'Echo from fake Eta MCP' }]);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await mcp.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});
