// 运行：node --test sidecar/node/dsh-piai-protocols.test.mjs
// r136 回归：pi-ai 桥接覆盖 chat completions 多模态图片、anthropic-messages、google-generative-ai。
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
const PNG_BYTES = [137, 80, 78, 71, 13, 10, 26, 10];
const PNG_B64 = Buffer.from(PNG_BYTES).toString('base64');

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

test('PiAiAdapter supports multimodal chat, Anthropic Messages and Google Gemini streaming', async () => {
  const requests = [];
  const mock = http.createServer((req, res) => {
    let raw = '';
    req.setEncoding('utf8');
    req.on('data', (chunk) => { raw += chunk; });
    req.on('end', () => {
      const url = new URL(req.url, 'http://127.0.0.1');
      const body = raw ? JSON.parse(raw) : {};
      requests.push({ path: url.pathname, search: url.search, headers: req.headers, body });
      if (url.pathname.endsWith('/v1/messages')) {
        if (req.headers['x-api-key'] !== 'sk-test-piai' || req.headers['anthropic-version'] !== '2023-06-01') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ type: 'error', error: { type: 'authentication_error', message: 'bad anthropic headers' } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        const send = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify(data)}\n\n`);
        send('message_start', { type: 'message_start', message: { usage: { input_tokens: 15, cache_read_input_tokens: 3, cache_creation_input_tokens: 1 } } });
        send('content_block_start', { type: 'content_block_start', index: 0, content_block: { type: 'thinking', thinking: '' } });
        send('content_block_delta', { type: 'content_block_delta', index: 0, delta: { type: 'thinking_delta', thinking: 'plan ' } });
        send('content_block_delta', { type: 'content_block_delta', index: 0, delta: { type: 'signature_delta', signature: 'sig' } });
        send('content_block_stop', { type: 'content_block_stop', index: 0 });
        send('content_block_start', { type: 'content_block_start', index: 1, content_block: { type: 'text', text: '' } });
        send('content_block_delta', { type: 'content_block_delta', index: 1, delta: { type: 'text_delta', text: 'Answer ' } });
        send('content_block_delta', { type: 'content_block_delta', index: 1, delta: { type: 'text_delta', text: 'ok' } });
        send('content_block_stop', { type: 'content_block_stop', index: 1 });
        send('content_block_start', { type: 'content_block_start', index: 2, content_block: { type: 'tool_use', id: 'toolu_1', name: 'lookup', input: {} } });
        send('content_block_delta', { type: 'content_block_delta', index: 2, delta: { type: 'input_json_delta', partial_json: '{"q":' } });
        send('content_block_delta', { type: 'content_block_delta', index: 2, delta: { type: 'input_json_delta', partial_json: '"a"}' } });
        send('content_block_stop', { type: 'content_block_stop', index: 2 });
        send('message_delta', { type: 'message_delta', delta: { stop_reason: 'tool_use' }, usage: { output_tokens: 9 } });
        send('message_stop', { type: 'message_stop' });
        res.end();
        return;
      }
      if (url.pathname.includes('/models/mock-google:streamGenerateContent')) {
        if (url.searchParams.get('key') !== 'sk-test-piai' || url.searchParams.get('alt') !== 'sse') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad google key' } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        const send = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
        send({ candidates: [{ content: { parts: [{ thought: true, text: 'think ' }] } }], usageMetadata: { promptTokenCount: 8, candidatesTokenCount: 2, totalTokenCount: 10 } });
        send({ candidates: [{ content: { parts: [{ text: 'Hello ' }] } }], usageMetadata: { promptTokenCount: 8, candidatesTokenCount: 3, totalTokenCount: 11 } });
        send({ candidates: [{ content: { parts: [{ text: 'google' }, { functionCall: { name: 'lookup', args: { q: 'g' } } }] }, finishReason: 'STOP' }], usageMetadata: { promptTokenCount: 8, candidatesTokenCount: 6, totalTokenCount: 14, cachedContentTokenCount: 2 } });
        res.end('data: [DONE]\n\n');
        return;
      }
      if (url.pathname.endsWith('/v1/chat/completions')) {
        if (req.headers.authorization !== 'Bearer sk-test-piai') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad bearer' } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: 'seen' }, finish_reason: 'stop' }], usage: { prompt_tokens: 5, completion_tokens: 1, total_tokens: 6 } })}\n\n`);
        res.end('data: [DONE]\n\n');
        return;
      }
      res.writeHead(404, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ error: { message: 'unexpected path ' + url.pathname } }));
    });
  });
  await new Promise((resolve) => mock.listen(0, '127.0.0.1', resolve));
  const mockPort = mock.address().port;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-piai-protocols-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-piai-protocols-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({ id: 'pkg01', name: 'eta-piai-protocols-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {} }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import { PiAiAdapter } from '@deepseek-ai/dsh-llm-pi-ai';
import { createProvider } from '@earendil-works/pi-ai';
export const name = 'eta-piai-protocols-probe';
export const inject = ['llm'];
export function apply(ctx) {
  const base = { provider: 'piai-demo', input: ['text', 'image'], contextWindow: 8192, maxTokens: 2048, reasoning: true, thinkingLevelMap: { high: 'high', low: 'low' }, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 } };
  const models = [
    { ...base, id: 'mock-chat', name: 'Mock Chat', api: 'openai-completions', baseUrl: 'http://127.0.0.1:${mockPort}/v1' },
    { ...base, id: 'mock-anthropic', name: 'Mock Anthropic', api: 'anthropic-messages', baseUrl: 'http://127.0.0.1:${mockPort}' },
    { ...base, id: 'mock-google', name: 'Mock Google', api: 'google-generative-ai', baseUrl: 'http://127.0.0.1:${mockPort}/v1beta' },
  ];
  const provider = Object.assign(createProvider({ id: 'piai-demo', name: 'PIAI Demo', models, api: {} }), { getModels: () => models });
  const profiles = new Map([['piai-demo', { provider: 'piai-demo', displayName: 'PIAI Demo', piProvider: provider }]]);
  const bytes = new Uint8Array([${PNG_BYTES.join(',')}]);
  const store = { async readImage(ref) { return { ref, data: bytes }; } };
  const adapter = new PiAiAdapter({ profiles: () => profiles, auth: {}, resolveApiKey: async () => 'sk-test-piai', resolveAttachments: () => store });
  ctx.llm.registerAdapter(['piai-demo'], adapter);
  ctx.llm.registerConfigurableProviders([{ provider: 'piai-demo', displayName: 'PIAI Demo', settingsNs: 'piai.demo', settingsPath: [] }]);
}
`);
  const port = await freePort();
  const token = 'piai-protocol-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
  const callStream = async (payload) => {
    const response = await fetch(`http://127.0.0.1:${port}/llm/stream`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify(payload) });
    assert.equal(response.status, 200);
    return (await response.text()).trim().split('\n').map((line) => JSON.parse(line));
  };
  const imageBlock = { type: 'image', attachment: { attachmentId: 'att_image', mediaType: 'image/png', bytes: PNG_BYTES.length, width: 1, height: 1 } };
  try {
    await waitForListening(child);
    const listResponse = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method: 'plugins.list', params: {} }) });
    const listJson = await listResponse.json();
    assert.equal(listJson.result.plugins[0].state, 'loaded', JSON.stringify(listJson.result.plugins[0]));

    const chatLines = await callStream({
      provider: 'piai-demo', model: 'mock-chat',
      messages: [{ id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'look' }, imageBlock] }],
    });
    const chatChunks = chatLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(chatChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'seen'), JSON.stringify(chatLines));
    const chatReq = requests.find((item) => item.path.endsWith('/v1/chat/completions'));
    assert.deepEqual(chatReq.body.messages, [{ role: 'user', content: [{ type: 'text', text: 'look' }, { type: 'image_url', image_url: { url: 'data:image/png;base64,' + PNG_B64 } }] }]);

    const anthLines = await callStream({
      provider: 'piai-demo', model: 'mock-anthropic', system: 'Be brief.', maxTokens: 4096, reasoningEffort: 'high',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-anthropic' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'toolu_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'toolu_prev' }, toolCallId: 'toolu_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const anthChunks = anthLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(anthChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'plan '));
    assert.ok(anthChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'Answer '));
    assert.ok(anthChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'ok'));
    assert.equal(anthChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"a"}');
    assert.ok(anthChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'toolu_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"a"}'));
    assert.ok(anthChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 15 && chunk.usage.outputTokens === 9 && chunk.usage.cacheReadTokens === 3 && chunk.usage.cacheWriteTokens === 1));
    assert.ok(anthChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const anthReq = requests.find((item) => item.path.endsWith('/v1/messages'));
    assert.equal(anthReq.headers['x-api-key'], 'sk-test-piai');
    assert.equal(anthReq.headers.authorization, undefined);
    assert.equal(anthReq.body.system, 'Be brief.');
    assert.deepEqual(anthReq.body.thinking, { type: 'enabled', budget_tokens: 3072 });
    assert.deepEqual(anthReq.body.messages, [
      { role: 'user', content: [{ type: 'text', text: 'see' }, { type: 'image', source: { type: 'base64', media_type: 'image/png', data: PNG_B64 } }] },
      { role: 'assistant', content: [{ type: 'text', text: 'calling' }, { type: 'tool_use', id: 'toolu_prev', name: 'lookup', input: { q: 'prev' } }] },
      { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_prev', content: [{ type: 'text', text: 'prev-result' }] }] },
    ]);
    assert.deepEqual(anthReq.body.tools, [{ name: 'lookup', description: 'Lookup a thing', input_schema: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }]);

    const googleLines = await callStream({
      provider: 'piai-demo', model: 'mock-google', system: 'Be brief.', maxTokens: 256, reasoningEffort: 'high',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-google' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev' }, toolCallId: 'call_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const googleChunks = googleLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(googleChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'think '));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'Hello '));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'google'));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'tool-call-delta' && chunk.name === 'lookup' && chunk.argumentsDelta === '{"q":"g"}'));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"g"}'));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 8 && chunk.usage.outputTokens === 6 && chunk.usage.cacheReadTokens === 2));
    assert.ok(googleChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const googleReq = requests.find((item) => item.path.includes('/models/mock-google:streamGenerateContent'));
    assert.deepEqual(googleReq.body.systemInstruction, { parts: [{ text: 'Be brief.' }] });
    assert.deepEqual(googleReq.body.contents, [
      { role: 'user', parts: [{ text: 'see' }, { inlineData: { mimeType: 'image/png', data: PNG_B64 } }] },
      { role: 'model', parts: [{ text: 'calling' }, { functionCall: { name: 'lookup', args: { q: 'prev' } } }] },
      { role: 'user', parts: [{ functionResponse: { name: 'lookup', response: { result: 'prev-result' } } }] },
    ]);
    assert.deepEqual(googleReq.body.tools, [{ functionDeclarations: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }] }]);
    assert.equal(googleReq.body.generationConfig.maxOutputTokens, 256);
    assert.deepEqual(googleReq.body.generationConfig.thinkingConfig, { thinkingBudget: 4096, includeThoughts: true });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => mock.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});