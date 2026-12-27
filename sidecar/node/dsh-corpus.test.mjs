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

test('modern DSH schema DSL, registry execution, guards and Cordis context work end to end', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-dsh-modern-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  installPlugin(pluginsDir, 'corpus.tool-modern', path.join(corpusRoot, 'tool-modern'), 'lib/index.js', {});
  const vendor = path.join(pluginsDir, 'corpus.tool-modern', 'node_modules', '@deepseek-ai', 'dsh-tools');
  fs.mkdirSync(vendor, { recursive: true });
  fs.writeFileSync(path.join(vendor, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh-tools', version: '9.9.9-vendor', main: 'index.js', type: 'module' }));
  fs.writeFileSync(path.join(vendor, 'index.js'), 'throw new Error("vendor DSH package must be replaced by Eta compatibility shim");\n');
  const port = await freePort();
  const token = 'dsh-modern-token';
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
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const modern = listed.result.plugins[0].tools.find((tool) => tool.name === 'corpus_modern');
    assert.ok(modern, 'modern tool should be listed');
    assert.equal(modern.parameters.properties.target.type, 'object');
    assert.equal(modern.parameters.properties.target.additionalProperties, false);
    assert.deepEqual(modern.parameters.properties.target.required, ['pattern']);
    assert.equal(modern.parameters.properties.options.items.oneOf.length, 2);
    const promptSections = listed.result.plugins[0].promptSections;
    assert.equal(promptSections.some((section) => section.text === 'modern prompt dsh'), true, JSON.stringify(promptSections));

    const ok = await rpc('plugins.invokeTool', {
      plugin: 'corpus.tool-modern',
      tool: 'corpus_modern',
      args: { target: { pattern: 'ok', recursive: false }, options: ['x', 1], payload: { nested: [1, 2] } },
    });
    assert.equal(ok.ok, true, JSON.stringify(ok));
    assert.deepEqual(ok.result, { matched: ['ok', 'flat', '2', 'signal'] });

    const invalid = await rpc('plugins.invokeTool', {
      plugin: 'corpus.tool-modern',
      tool: 'corpus_modern',
      args: { target: {} },
    });
    assert.equal(invalid.ok, false, JSON.stringify(invalid));
    assert.equal(invalid.error.code, 'INVALID_ARGS');
    assert.match(invalid.error.message, /pattern.*required/);

    const denied = await rpc('plugins.invokeTool', { plugin: 'corpus.tool-modern', tool: 'corpus_guarded', args: {} });
    assert.equal(denied.ok, false, JSON.stringify(denied));
    assert.equal(denied.error.code, 'PLUGIN_TOOL_DENIED');

    const dshError = await rpc('plugins.invokeTool', { plugin: 'corpus.tool-modern', tool: 'corpus_error', args: {} });
    assert.equal(dshError.ok, false, JSON.stringify(dshError));
    assert.equal(dshError.error.code, 'CORPUS_DENIED');

    const probe = await rpc('plugins.invokeTool', { plugin: 'corpus.tool-modern', tool: 'corpus_modern_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.equal(probe.result.service, 42);
    assert.equal(probe.result.contextIs, true);
    assert.equal(probe.result.reflectValue, 41);
    assert.deepEqual(probe.result.compiledRequired, ['text']);
    assert.equal(probe.result.outputClosed, false);
    assert.ok(probe.result.invalidCount >= 1);
    assert.equal(probe.result.argsErrorClass, 'INVALID_ARGS');
    assert.equal(probe.result.direct.isError, false);
    assert.deepEqual(probe.result.direct.value, { matched: ['nested', 'flat', '2', 'signal'] });
    assert.equal(probe.result.direct.content[0].text, 'nested,flat,2,signal');
    assert.equal(probe.result.guardMode, 'exclusive');
    assert.ok(probe.result.schemaCount >= 4);
    assert.equal(probe.result.renderedPrompt, 'hello eta');
    assert.equal(probe.result.skillInvocable, true);
    assert.match(probe.result.skillRendered, /<skill_content name="x&amp;y">/);
    assert.equal(probe.result.attachmentErrorCode, 'BAD_IMAGE');
    assert.equal(probe.result.shimSessionId, 'fixed');
    assert.equal(probe.result.shimSessionVersion, 1);
    assert.equal(probe.result.shimInbox, 0);
    assert.equal(probe.result.shimScopeKey, true);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('modern DSH skill providers, session ids and durable image attachments survive restart', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-dsh-hosts-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  installPlugin(pluginsDir, 'corpus.tool-modern', path.join(corpusRoot, 'tool-modern'), 'lib/index.js', {});
  const token = 'dsh-host-token';
  const start = async () => {
    const port = await freePort();
    const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir], {
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    await waitForListening(child);
    return { child, port };
  };
  const rpcFor = (port) => async (method, params) => {
    const response = await fetch(`http://127.0.0.1:${port}/rpc`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token },
      body: JSON.stringify({ method, params }),
    });
    return await response.json();
  };
  let first;
  let second;
  try {
    first = await start();
    const rpc1 = rpcFor(first.port);
    const services = await rpc1('plugins.invokeTool', { plugin: 'corpus.tool-modern', tool: 'corpus_host_services', args: {} });
    assert.equal(services.ok, true, JSON.stringify(services));
    assert.equal(services.result.snapshotCount, 1);
    assert.equal(services.result.providerSkill.name, 'modern-provider-skill');
    assert.equal(services.result.providerSkill.content, 'provider skill body');
    assert.equal(services.result.providerSkill.body, 'provider skill body');
    assert.equal(services.result.sessionId, 'modern-session-id');
    assert.equal(services.result.sessionSeq, 1);
    assert.equal(services.result.connectorId, 'modern-conn');
    assert.equal(services.result.connectorCount, 1);
    assert.match(services.result.attachmentId, /^att_[a-f0-9]{32}$/);
    assert.equal(services.result.attachmentDedup, true);
    assert.equal(services.result.attachmentSize, 68);
    assert.deepEqual(services.result.attachmentDims, [1, 1]);
    assert.equal(services.result.attachmentName, '.._unit.png');
    assert.equal(services.result.attachmentBytes, 68);
    assert.equal(fs.existsSync(path.join(root, 'plugin-data', 'attachments', `${services.result.attachmentId}.bin`)), true);

    const listed = await rpc1('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.equal(listed.result.hostServices.counts.skillProviders, 1);
    const logs = await rpc1('node.logs', { plugin: 'corpus.tool-modern', limit: 20 });
    assert.equal(logs.ok, true, JSON.stringify(logs));
    assert.equal(logs.result.logs.some((entry) => entry.level === 'log' && entry.message.includes('modern plugin apply marker') && entry.plugin === 'corpus.tool-modern'), true, JSON.stringify(logs.result));
    assert.equal(listed.result.hostServices.counts.connectors, 1);
    assert.ok(listed.result.hostServices.counts.attachments >= 1);
    assert.equal(listed.result.hostServices.skillProviders.includes('corpus.tool-modern:modern-provider'), true);

    first.child.kill('SIGTERM');
    await new Promise((resolve) => first.child.once('exit', resolve));
    first = null;

    second = await start();
    const rpc2 = rpcFor(second.port);
    const restored = await rpc2('plugins.invokeTool', {
      plugin: 'corpus.tool-modern',
      tool: 'corpus_attachment_read',
      args: { id: services.result.attachmentId },
    });
    assert.equal(restored.ok, true, JSON.stringify(restored));
    assert.equal(restored.result.id, services.result.attachmentId);
    assert.equal(restored.result.bytes, 68);
    assert.equal(restored.result.mediaType, 'image/png');
  } finally {
    if (first) { first.child.kill('SIGTERM'); await new Promise((resolve) => first.child.once('exit', resolve)); }
    if (second) { second.child.kill('SIGTERM'); await new Promise((resolve) => second.child.once('exit', resolve)); }
    fs.rmSync(root, { recursive: true, force: true });
  }
});


test('official 0.4.0-rc.1 package surface, schemastery, subpaths and new host services work end to end', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-dsh-official-rc-'));
  const pluginsDir = path.join(root, 'plugins');
  fs.mkdirSync(pluginsDir, { recursive: true });
  installPlugin(pluginsDir, 'corpus.official-rc', path.join(corpusRoot, 'official-rc'), 'lib/index.js', {});
  const port = await freePort();
  const token = 'dsh-official-rc-token';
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
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins[0]));
    const invoked = await rpc('plugins.invokeTool', { plugin: 'corpus.official-rc', tool: 'official_rc_probe', args: {} });
    assert.equal(invoked.ok, true, JSON.stringify(invoked));
    const r = invoked.result;
    assert.equal(r.contextIs, true);
    assert.equal(r.fiberActive, 2);
    assert.equal(r.serviceClass, 'function');
    assert.deepEqual(r.configAccepted, { mode: 'fast', retries: 3, tags: ['a'] });
    assert.equal(r.invalidRetriesRejected, true);
    assert.equal(r.patternRejected, true);
    assert.deepEqual(r.toolNames, ['alpha', 'beta']);
    assert.deepEqual(r.pipelineTypes, ['function', 'function']);
    assert.equal(r.defaultParallel, 8);
    assert.equal(r.projected, 2);
    assert.equal(r.reader, 2);
    assert.equal(r.awaitedHandle, true);
    assert.equal(r.projectionCount, 0);
    assert.deepEqual(r.commandResult, { kind: 'success', text: 'ran: hello ' });
    assert.equal(r.commandListed, true);
    assert.equal(r.commandsAfterDispose, 0);
    assert.equal(r.cwdAfter, '/tmp/eta-official-rc');
    assert.equal(r.cwdEvent, 1);
    assert.deepEqual(r.parsed, { name: 'plan', rawInput: ' do it' });
    assert.equal(r.rootAgentName, 'root-agent');
    assert.equal(r.depth, 2);
    assert.deepEqual(r.subagentDepthProbes, [0, 1]);
    assert.equal(r.maxDepthCode, 'MAX_DEPTH');
    assert.equal(r.subagentErrorCode, 'SUB_TEST');
    assert.equal(r.foldOutput, 'done');
    assert.equal(r.timedSchema, true);
    assert.equal(r.userQuestionCode, 'Q_TEST');
    assert.deepEqual([r.projectionClass, r.commandsClass, r.workdirClass], ['function', 'function', 'function']);
    assert.deepEqual(r.llm, { systemRole: 'system', subpathRole: 'system', text: 'a, b', failureCodes: 22, service: 'function' });
    assert.equal(r.session.seq, 3);
    assert.equal(r.session.knownUserMessage, true);
    assert.deepEqual(r.session.ranges, [1, 2, 4]);
    assert.equal(r.session.forkSeed, 'session/end-seed');
    assert.equal(r.attachment.variant.startsWith('imgv-'), true);
    assert.deepEqual(r.attachment.dims, { width: 100, height: 50 });
    assert.equal(r.skill.rank, 600);
    assert.equal(r.promptConstant, 'deployment:persona-prefix');
    assert.equal(r.errorCode, 'E_BOOM');
    assert.equal(r.errorText, 'readable');
    assert.equal(r.brand, 'brand-value');
    assert.deepEqual(r.json, { plain: true, equal: true, snapshot: 1, isJson: true });
    assert.equal(r.schema.schemaAlias, true);
    assert.equal(r.schema.projectedName, 'p');
    assert.equal(r.schema.notFound, 'UNKNOWN_TOOL');
    assert.equal(r.schema.jsonTypes, 'array');
    assert.deepEqual(r.time.parts, { days: 1, hours: 1, minutes: 1, seconds: 1, milliseconds: 1 });
    assert.equal(r.time.zone, 'UTC');
    assert.deepEqual(r.cjs, { error: 'cjs-boom', pipeline: 'function', schema: 2, commands: 'function', llmMessage: 'function' });
    assert.equal(r.cjsSchemaRejected, true);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
