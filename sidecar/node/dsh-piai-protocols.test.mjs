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

function strHeader(name, value) {
  const nameBuf = Buffer.from(name, 'utf8');
  const valueBuf = Buffer.from(value, 'utf8');
  const out = Buffer.alloc(1 + nameBuf.length + 1 + 2 + valueBuf.length);
  let offset = 0;
  out[offset++] = nameBuf.length;
  nameBuf.copy(out, offset); offset += nameBuf.length;
  out[offset++] = 7;
  out.writeUInt16BE(valueBuf.length, offset); offset += 2;
  valueBuf.copy(out, offset);
  return out;
}

function eventFrame(eventType, payload) {
  const headers = Buffer.concat([
    strHeader(':event-type', eventType),
    strHeader(':content-type', 'application/json'),
    strHeader(':message-type', 'event'),
  ]);
  const payloadBuf = Buffer.from(JSON.stringify(payload), 'utf8');
  const total = 12 + headers.length + payloadBuf.length + 4;
  const prelude = Buffer.alloc(12);
  prelude.writeUInt32BE(total, 0);
  prelude.writeUInt32BE(headers.length, 4);
  return Buffer.concat([prelude, headers, payloadBuf, Buffer.alloc(4)]);
}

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

test('PiAiAdapter supports multimodal chat, Anthropic Messages, Google, Mistral, pi-messages, google-interactions and Bedrock streaming', async () => {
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
      if (url.pathname.includes('/publishers/google/models/mock-vertex:streamGenerateContent')) {
        if (url.pathname !== '/v1/projects/demo-proj/locations/us-central1/publishers/google/models/mock-vertex:streamGenerateContent' || req.headers.authorization !== 'Bearer sk-test-piai' || url.searchParams.get('key') !== null || url.searchParams.get('alt') !== 'sse') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad vertex project request ' + req.url + ' ' + req.headers.authorization } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        res.write(`data: ${JSON.stringify({ candidates: [{ content: { parts: [{ text: 'vertex' }] }, finishReason: 'STOP' }], usageMetadata: { promptTokenCount: 3, candidatesTokenCount: 1, totalTokenCount: 4 } })}\n\n`);
        res.end('data: [DONE]\n\n');
        return;
      }
      if (url.pathname.includes('/publishers/google/models/mock-vertex-express:streamGenerateContent')) {
        if (url.pathname !== '/v1/publishers/google/models/mock-vertex-express:streamGenerateContent' || req.headers.authorization !== undefined || url.searchParams.get('key') !== 'sk-test-piai' || url.searchParams.get('alt') !== 'sse') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad vertex express request ' + req.url } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        res.write(`data: ${JSON.stringify({ candidates: [{ content: { parts: [{ text: 'vertex-express' }] }, finishReason: 'STOP' }], usageMetadata: { promptTokenCount: 3, candidatesTokenCount: 1, totalTokenCount: 4 } })}\n\n`);
        res.end('data: [DONE]\n\n');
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
        if (body.model === 'mock-mistral') {
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: [{ type: 'thinking', thinking: [{ type: 'text', text: 'mthink ' }] }] }, finish_reason: null }] })}\n\n`);
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: [{ type: 'text', text: 'Hi ' }, 'mistral'] }, finish_reason: null }] })}\n\n`);
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: null, tool_calls: [{ id: 'AbCdEf123', index: 0, function: { name: 'lookup', arguments: '{"q":' } }] }, finish_reason: null }] })}\n\n`);
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: '"m"}' } }] }, finish_reason: 'tool_calls' }], usage: { prompt_tokens: 12, completion_tokens: 4, total_tokens: 16, prompt_tokens_details: { cached_tokens: 2 } } })}\n\n`);
          res.end('data: [DONE]\n\n');
          return;
        }
        res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: 'seen' }, finish_reason: 'stop' }], usage: { prompt_tokens: 5, completion_tokens: 1, total_tokens: 6 } })}\n\n`);
        res.end('data: [DONE]\n\n');
        return;
      }
      if (url.pathname === '/pi/messages') {
        if (req.headers.authorization !== 'Bearer sk-test-piai' || body.model !== 'mock-pi-messages') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad pi-messages auth/model' } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        const send = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
        send({ type: 'start' });
        send({ type: 'thinking_start', contentIndex: 0 });
        send({ type: 'thinking_delta', contentIndex: 0, delta: 'pthink ' });
        send({ type: 'thinking_end', contentIndex: 0, content: 'pthink ' });
        send({ type: 'text_start', contentIndex: 1 });
        send({ type: 'text_delta', contentIndex: 1, delta: 'Hi ' });
        send({ type: 'text_delta', contentIndex: 1, delta: 'pi' });
        send({ type: 'text_end', contentIndex: 1, content: 'Hi pi' });
        send({ type: 'toolcall_start', contentIndex: 2, id: 'pi_call_1', toolName: 'lookup' });
        send({ type: 'toolcall_delta', contentIndex: 2, delta: '{"q":' });
        send({ type: 'toolcall_delta', contentIndex: 2, delta: '"p"}' });
        send({ type: 'toolcall_end', contentIndex: 2, toolCall: { id: 'pi_call_1', name: 'lookup', arguments: { q: 'p' } } });
        send({ type: 'done', reason: 'toolUse', usage: { input: 20, output: 7, cacheRead: 3, cacheWrite: 1, totalTokens: 31 } });
        res.end();
        return;
      }
      if (url.pathname === '/google/interactions:createPerUserQuota') {
        if (req.headers.authorization !== 'Bearer sk-test-piai' || body.model !== 'mock-google-interactions') {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: { message: 'bad google interactions auth/model' } }));
          return;
        }
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        const send = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
        send({ event_type: 'step.start', index: 0, step: { type: 'thought' } });
        send({ event_type: 'step.delta', index: 0, delta: { type: 'thought_summary', content: { type: 'text', text: 'gthink ' } } });
        send({ event_type: 'step.delta', index: 0, delta: { type: 'thought_signature', signature: 'sig-1' } });
        send({ event_type: 'step.stop', index: 0 });
        send({ event_type: 'step.start', index: 1, step: { type: 'model_output' } });
        send({ event_type: 'step.delta', index: 1, delta: { type: 'text', text: 'Google ' } });
        send({ event_type: 'step.delta', index: 1, delta: { type: 'text', text: 'interactions' } });
        send({ event_type: 'step.stop', index: 1 });
        send({ event_type: 'step.start', index: 2, step: { type: 'function_call', id: 'gcall_1', name: 'lookup' } });
        send({ event_type: 'step.delta', index: 2, delta: { type: 'arguments_delta', arguments: '{"q":' } });
        send({ event_type: 'step.delta', index: 2, delta: { type: 'arguments_delta', arguments: '"g"}' } });
        send({ event_type: 'step.stop', index: 2 });
        send({ event_type: 'interaction.completed', interaction: { id: 'int_1', status: 'requires_action', usage: { total_input_tokens: 30, total_cached_tokens: 4, total_output_tokens: 8, total_thought_tokens: 2, total_tokens: 42 } } });
        res.end('data: [DONE]\n\n');
        return;
      }
      if (url.pathname === '/bedrock/model/mock-bedrock/converse-stream' || url.pathname === '/bedrock/model/mock-bedrock-sigv4/converse-stream') {
        const isSigv4 = url.pathname.includes('mock-bedrock-sigv4');
        const authOk = isSigv4
          ? String(req.headers.authorization || '').startsWith('AWS4-HMAC-SHA256 Credential=AKIATEST/') && req.headers['x-amz-date'] !== undefined && req.headers['x-amz-content-sha256'] !== undefined
          : req.headers.authorization === 'Bearer sk-test-piai';
        if (!authOk) {
          res.writeHead(401, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ message: 'bad bedrock auth ' + String(req.headers.authorization || '') }));
          return;
        }
        const frames = [
          eventFrame('messageStart', { role: 'assistant' }),
          eventFrame('contentBlockDelta', { contentBlockIndex: 0, delta: { reasoningContent: { text: 'bthink ' } } }),
          eventFrame('contentBlockStop', { contentBlockIndex: 0 }),
          eventFrame('contentBlockDelta', { contentBlockIndex: 1, delta: { text: 'Bedrock ' } }),
          eventFrame('contentBlockDelta', { contentBlockIndex: 1, delta: { text: 'ok' } }),
          eventFrame('contentBlockStop', { contentBlockIndex: 1 }),
          eventFrame('contentBlockStart', { contentBlockIndex: 2, start: { toolUse: { toolUseId: 'btool_1', name: 'lookup' } } }),
          eventFrame('contentBlockDelta', { contentBlockIndex: 2, delta: { toolUse: { input: '{"q":' } } }),
          eventFrame('contentBlockDelta', { contentBlockIndex: 2, delta: { toolUse: { input: '"b"}' } } }),
          eventFrame('contentBlockStop', { contentBlockIndex: 2 }),
          eventFrame('messageStop', { stopReason: 'tool_use' }),
          eventFrame('metadata', { usage: { inputTokens: 11, outputTokens: 6, cacheReadInputTokens: 2, cacheWriteInputTokens: 1, totalTokens: 17 } }),
        ];
        res.writeHead(200, { 'content-type': 'application/vnd.amazon.eventstream' });
        res.end(Buffer.concat(frames));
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
    { ...base, id: 'mock-mistral', name: 'Mock Mistral', api: 'mistral-conversations', baseUrl: 'http://127.0.0.1:${mockPort}' },
    { ...base, id: 'mock-pi-messages', name: 'Mock Pi Messages', api: 'pi-messages', baseUrl: 'http://127.0.0.1:${mockPort}/pi' },
    { ...base, id: 'mock-google-interactions', name: 'Mock Google Interactions', api: 'google-interactions', baseUrl: 'http://127.0.0.1:${mockPort}/google' },
    { ...base, id: 'mock-bedrock', name: 'Mock Bedrock', api: 'bedrock-converse-stream', baseUrl: 'http://127.0.0.1:${mockPort}/bedrock', reasoning: true, thinkingLevelMap: { high: 'high' } },
    { ...base, id: 'mock-bedrock-sigv4', name: 'Mock Bedrock SigV4', api: 'bedrock-converse-stream', baseUrl: 'http://127.0.0.1:${mockPort}/bedrock' },
    { ...base, id: 'mock-vertex', name: 'Mock Vertex', api: 'google-vertex', baseUrl: 'http://127.0.0.1:${mockPort}/v1', project: 'demo-proj', location: 'us-central1' },
    { ...base, id: 'mock-vertex-express', name: 'Mock Vertex Express', api: 'google-vertex', baseUrl: 'http://127.0.0.1:${mockPort}/v1' },
  ];
  const provider = Object.assign(createProvider({ id: 'piai-demo', name: 'PIAI Demo', models, api: {} }), { getModels: () => models });
  const awsProvider = Object.assign(createProvider({ id: 'piai-aws', name: 'PIAI AWS', models, api: {} }), { getModels: () => models });
  const profiles = new Map([
    ['piai-demo', { provider: 'piai-demo', displayName: 'PIAI Demo', piProvider: provider }],
    ['piai-aws', { provider: 'piai-aws', displayName: 'PIAI AWS', piProvider: awsProvider }],
  ]);
  const bytes = new Uint8Array([${PNG_BYTES.join(',')}]);
  const store = { async readImage(ref) { return { ref, data: bytes }; } };
  const adapter = new PiAiAdapter({ profiles: () => profiles, auth: {}, resolveApiKey: async (provider) => provider === 'piai-aws' ? '' : 'sk-test-piai', resolveAttachments: () => store });
  ctx.llm.registerAdapter(['piai-demo', 'piai-aws'], adapter);
  ctx.llm.registerConfigurableProviders([{ provider: 'piai-demo', displayName: 'PIAI Demo', settingsNs: 'piai.demo', settingsPath: [] }]);
}
`);
  const port = await freePort();
  const token = 'piai-protocol-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, AWS_ACCESS_KEY_ID: 'AKIATEST', AWS_SECRET_ACCESS_KEY: 'test-secret', AWS_REGION: 'us-east-1' } });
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

    const mistralLines = await callStream({
      provider: 'piai-demo', model: 'mock-mistral', system: 'Be brief.', maxTokens: 512, reasoningEffort: 'high', sessionId: 'sess-mistral-1',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-mistral' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_prev_long_id', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev_long_id' }, toolCallId: 'call_prev_long_id', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const mistralChunks = mistralLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(mistralChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'mthink '), JSON.stringify(mistralLines));
    assert.equal(mistralChunks.filter((chunk) => chunk.type === 'text-delta').map((chunk) => chunk.text).join(''), 'Hi mistral');
    assert.equal(mistralChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"m"}');
    assert.ok(mistralChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'AbCdEf123' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"m"}'));
    assert.ok(mistralChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 12 && chunk.usage.outputTokens === 4 && chunk.usage.cacheReadTokens === 2));
    assert.ok(mistralChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const mistralReq = requests.find((item) => item.body.model === 'mock-mistral');
    assert.equal(mistralReq.path, '/v1/chat/completions');
    assert.equal(mistralReq.headers.authorization, 'Bearer sk-test-piai');
    assert.equal(mistralReq.headers['x-affinity'], 'sess-mistral-1');
    assert.equal(mistralReq.body.prompt_mode, undefined);
    assert.equal(mistralReq.body.reasoning_effort, 'high');
    assert.deepEqual(mistralReq.body.messages[0], { role: 'system', content: 'Be brief.' });
    assert.deepEqual(mistralReq.body.messages[1], { role: 'user', content: [{ type: 'text', text: 'see' }, { type: 'image_url', image_url: 'data:image/png;base64,' + PNG_B64 }] });
    assert.equal(mistralReq.body.messages[2].role, 'assistant');
    assert.equal(mistralReq.body.messages[2].prefix, false);
    const mistralCallId = mistralReq.body.messages[2].tool_calls[0].id;
    assert.match(mistralCallId, /^[A-Za-z0-9]{9}$/);
    assert.equal(mistralReq.body.messages[3].tool_call_id, mistralCallId);
    assert.equal(mistralReq.body.tools[0].function.name, 'lookup');

    const piMessagesLines = await callStream({
      provider: 'piai-demo', model: 'mock-pi-messages', system: 'Be brief.', maxTokens: 512, reasoningEffort: 'high', sessionId: 'sess-pi-1',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-pi-messages' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev' }, toolCallId: 'call_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const piMessagesChunks = piMessagesLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(piMessagesChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'pthink '), JSON.stringify(piMessagesLines));
    assert.equal(piMessagesChunks.filter((chunk) => chunk.type === 'text-delta').map((chunk) => chunk.text).join(''), 'Hi pi');
    assert.equal(piMessagesChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"p"}');
    assert.ok(piMessagesChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'pi_call_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"p"}'));
    assert.ok(piMessagesChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 20 && chunk.usage.outputTokens === 7 && chunk.usage.cacheReadTokens === 3 && chunk.usage.cacheWriteTokens === 1));
    assert.ok(piMessagesChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const piMessagesReq = requests.find((item) => item.path === '/pi/messages');
    assert.equal(piMessagesReq.headers.authorization, 'Bearer sk-test-piai');
    assert.equal(piMessagesReq.body.model, 'mock-pi-messages');
    assert.equal(piMessagesReq.body.options.maxTokens, 512);
    assert.equal(piMessagesReq.body.options.reasoning, 'high');
    assert.equal(piMessagesReq.body.options.sessionId, 'sess-pi-1');
    assert.deepEqual(piMessagesReq.body.context.messages[0], { role: 'system', content: 'Be brief.', timestamp: piMessagesReq.body.context.messages[0].timestamp });
    assert.deepEqual(piMessagesReq.body.context.messages[1], { role: 'user', content: [{ type: 'text', text: 'see' }, { type: 'image', data: PNG_B64, mimeType: 'image/png' }], timestamp: piMessagesReq.body.context.messages[1].timestamp });
    assert.deepEqual(piMessagesReq.body.context.messages[2], { role: 'assistant', content: [{ type: 'text', text: 'calling' }, { type: 'toolCall', id: 'call_prev', name: 'lookup', arguments: { q: 'prev' } }], timestamp: piMessagesReq.body.context.messages[2].timestamp });
    assert.deepEqual(piMessagesReq.body.context.messages[3], { role: 'toolResult', toolCallId: 'call_prev', toolName: 'lookup', content: [{ type: 'text', text: 'prev-result' }] });
    assert.deepEqual(piMessagesReq.body.context.tools, [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }]);

    const googleInteractionsLines = await callStream({
      provider: 'piai-demo', model: 'mock-google-interactions', system: 'Be brief.', maxTokens: 768, reasoningEffort: 'high',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-google-interactions' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev' }, toolCallId: 'call_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const googleInteractionsChunks = googleInteractionsLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(googleInteractionsChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'gthink '), JSON.stringify(googleInteractionsLines));
    assert.equal(googleInteractionsChunks.filter((chunk) => chunk.type === 'text-delta').map((chunk) => chunk.text).join(''), 'Google interactions');
    assert.equal(googleInteractionsChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"g"}');
    assert.ok(googleInteractionsChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'gcall_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"g"}'));
    assert.ok(googleInteractionsChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 26 && chunk.usage.outputTokens === 10 && chunk.usage.cacheReadTokens === 4 && chunk.usage.totalTokens === 42));
    assert.ok(googleInteractionsChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const googleInteractionsReq = requests.find((item) => item.path === '/google/interactions:createPerUserQuota');
    assert.equal(googleInteractionsReq.headers.authorization, 'Bearer sk-test-piai');
    assert.equal(googleInteractionsReq.body.model, 'mock-google-interactions');
    assert.equal(googleInteractionsReq.body.store, false);
    assert.equal(googleInteractionsReq.body.stream, true);
    assert.equal(googleInteractionsReq.body.system_instruction, 'Be brief.');
    assert.deepEqual(googleInteractionsReq.body.generation_config, { thinking_level: 'high', thinking_summaries: 'auto', max_output_tokens: 768 });
    assert.deepEqual(googleInteractionsReq.body.tools, [{ type: 'function', name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }]);
    assert.deepEqual(googleInteractionsReq.body.input, [
      { type: 'user_input', content: [{ type: 'text', text: 'see' }, { type: 'image', mime_type: 'image/png', data: PNG_B64 }] },
      { type: 'model_output', content: [{ type: 'text', text: 'calling' }] },
      { type: 'thought', signature: 'skip_thought_signature_validator' },
      { type: 'function_call', id: 'call_prev', name: 'lookup', arguments: { q: 'prev' } },
      { type: 'function_result', call_id: 'call_prev', name: 'lookup', result: 'prev-result' },
    ]);

    const bedrockInput = {
      system: 'Be brief.', maxTokens: 320, temperature: 0.3,
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'see' }, imageBlock] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-bedrock' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev' }, toolCallId: 'call_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    };
    const bedrockLines = await callStream({ provider: 'piai-demo', model: 'mock-bedrock', ...bedrockInput });
    const bedrockChunks = bedrockLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(bedrockChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'bthink '), JSON.stringify(bedrockLines));
    assert.equal(bedrockChunks.filter((chunk) => chunk.type === 'text-delta').map((chunk) => chunk.text).join(''), 'Bedrock ok');
    assert.equal(bedrockChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"b"}');
    assert.ok(bedrockChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'btool_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"b"}'));
    assert.ok(bedrockChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 11 && chunk.usage.outputTokens === 6 && chunk.usage.cacheReadTokens === 2 && chunk.usage.cacheWriteTokens === 1 && chunk.usage.totalTokens === 17));
    assert.ok(bedrockChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const bedrockReq = requests.find((item) => item.path === '/bedrock/model/mock-bedrock/converse-stream');
    assert.equal(bedrockReq.headers.authorization, 'Bearer sk-test-piai');
    assert.equal(bedrockReq.body.system[0].text, 'Be brief.');
    assert.equal(bedrockReq.body.inferenceConfig.maxTokens, 320);
    assert.equal(bedrockReq.body.inferenceConfig.temperature, 0.3);
    assert.deepEqual(bedrockReq.body.toolConfig.tools, [{ toolSpec: { name: 'lookup', description: 'Lookup a thing', inputSchema: { json: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } } } }]);
    assert.deepEqual(bedrockReq.body.messages, [
      { role: 'user', content: [{ text: 'see' }, { image: { format: 'png', source: { bytes: PNG_B64 } } }] },
      { role: 'assistant', content: [{ text: 'calling' }, { toolUse: { toolUseId: 'call_prev', name: 'lookup', input: { q: 'prev' } } }] },
      { role: 'user', content: [{ toolResult: { toolUseId: 'call_prev', content: [{ text: 'prev-result' }], status: 'success' } }] },
    ]);

    const bedrockSigv4Lines = await callStream({
      provider: 'piai-aws', model: 'mock-bedrock-sigv4', system: 'Sig test',
      messages: [{ id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'hello' }] }],
    });
    const bedrockSigv4Chunks = bedrockSigv4Lines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(bedrockSigv4Chunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'), JSON.stringify(bedrockSigv4Lines));
    const bedrockSigv4Req = requests.find((item) => item.path === '/bedrock/model/mock-bedrock-sigv4/converse-stream');
    assert.match(String(bedrockSigv4Req.headers.authorization), /^AWS4-HMAC-SHA256 Credential=AKIATEST\/\d{8}\/us-east-1\/bedrock\/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=[0-9a-f]{64}$/);
    assert.match(String(bedrockSigv4Req.headers['x-amz-date']), /^\d{8}T\d{6}Z$/);
    assert.match(String(bedrockSigv4Req.headers['x-amz-content-sha256']), /^[0-9a-f]{64}$/);
    assert.equal(bedrockSigv4Req.body.system[0].text, 'Sig test');

    const vertexLines = await callStream({ provider: 'piai-demo', model: 'mock-vertex', messages: [{ id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'hi' }] }] });
    const vertexChunks = vertexLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(vertexChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'vertex'), JSON.stringify(vertexLines));
    assert.ok(vertexChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'stop'));

    const vertexExpressLines = await callStream({ provider: 'piai-demo', model: 'mock-vertex-express', messages: [{ id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'hi' }] }] });
    const vertexExpressChunks = vertexExpressLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(vertexExpressChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'vertex-express'), JSON.stringify(vertexExpressLines));
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => mock.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});