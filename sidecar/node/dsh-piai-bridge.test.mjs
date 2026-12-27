// 运行：node --test sidecar/node/dsh-piai-bridge.test.mjs
// r135 回归：PiAiAdapter 通过 OpenAI-compatible loopback shim 真正发出聊天请求，
// 转换 DSH 消息/工具调用，并把 SSE（reasoning/content/tool_calls/usage）映射为 DSH StreamChunk。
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

test('PiAiAdapter bridges OpenAI-compatible chat completions into DSH chunks', async () => {
  const requests = [];
  const mock = http.createServer((req, res) => {
    let raw = '';
    req.setEncoding('utf8');
    req.on('data', (chunk) => { raw += chunk; });
    req.on('end', () => {
      const body = JSON.parse(raw);
      requests.push({ url: req.url, auth: req.headers.authorization, body });
      if (req.headers.authorization !== 'Bearer sk-test-piai') {
        res.writeHead(401, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'bad bearer' } }));
        return;
      }
      if (req.url.endsWith('/responses')) {
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        const sendEvent = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
        sendEvent({ type: 'response.reasoning_summary_text.delta', delta: 'r-' });
        sendEvent({ type: 'response.output_text.delta', delta: 'Hi ' });
        sendEvent({ type: 'response.output_item.added', item: { id: 'fc_item_1', type: 'function_call', call_id: 'call_resp_1', name: 'lookup', arguments: '' } });
        sendEvent({ type: 'response.function_call_arguments.delta', item_id: 'fc_item_1', delta: '{"q":' });
        sendEvent({ type: 'response.function_call_arguments.delta', item_id: 'fc_item_1', delta: '"resp"}' });
        sendEvent({ type: 'response.output_item.done', item: { id: 'fc_item_1', type: 'function_call', call_id: 'call_resp_1', name: 'lookup', arguments: '{"q":"resp"}' } });
        sendEvent({ type: 'response.completed', response: { usage: { input_tokens: 11, output_tokens: 6, total_tokens: 17, input_tokens_details: { cached_tokens: 1 } }, output: [{ type: 'function_call', id: 'fc_item_1', call_id: 'call_resp_1', name: 'lookup', arguments: '{"q":"resp"}' }] } });
        res.end('data: [DONE]\n\n');
        return;
      }
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      const send = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
      const hasTool = body.messages.some((message) => String(message && message.content).includes('TOOL_CALL'));
      if (hasTool) {
        send({ choices: [{ delta: { role: 'assistant', tool_calls: [{ index: 0, id: 'call_1', type: 'function', function: { name: 'lookup', arguments: '{"q":' } }] } }] });
        send({ choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: '"x"}' } }] } }] });
        send({ choices: [{ delta: {}, finish_reason: 'tool_calls' }] });
        send({ choices: [], usage: { prompt_tokens: 20, completion_tokens: 7, total_tokens: 27 } });
      } else {
        send({ choices: [{ delta: { reasoning_content: 'think-' } }] });
        send({ choices: [{ delta: { reasoning_content: 'done' } }] });
        send({ choices: [{ delta: { content: 'Hello ' } }] });
        send({ choices: [{ delta: { content: 'bridge' } }] });
        send({ choices: [{ delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 12, completion_tokens: 4, total_tokens: 16, prompt_tokens_details: { cached_tokens: 2 } } });
      }
      res.end('data: [DONE]\n\n');
    });
  });
  await new Promise((resolve) => mock.listen(0, '127.0.0.1', resolve));
  const mockPort = mock.address().port;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-piai-bridge-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-piai-bridge-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-piai-bridge-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import { PiAiAdapter } from '@deepseek-ai/dsh-llm-pi-ai';
import { createProvider } from '@earendil-works/pi-ai';
export const name = 'eta-piai-bridge-probe';
export const inject = ['llm'];
export function apply(ctx) {
  const models = [
    { id: 'mock-text', name: 'Mock Text', api: 'openai-completions', provider: 'piai-demo', baseUrl: 'http://127.0.0.1:${mockPort}/v1', input: ['text'], contextWindow: 8192, maxTokens: 512, reasoning: true, thinkingLevelMap: { high: 'high', low: 'low' }, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 } },
    { id: 'mock-responses', name: 'Mock Responses', api: 'openai-responses', provider: 'piai-demo', baseUrl: 'http://127.0.0.1:${mockPort}/v1', input: ['text'], contextWindow: 8192, maxTokens: 512, reasoning: true, thinkingLevelMap: { high: 'high', low: 'low' }, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 } },
  ];
  const provider = Object.assign(createProvider({ id: 'piai-demo', name: 'PIAI Demo', models, api: {} }), { getModels: () => models });
  const profiles = new Map([['piai-demo', { provider: 'piai-demo', displayName: 'PIAI Demo', piProvider: provider }]]);
  const adapter = new PiAiAdapter({ profiles: () => profiles, auth: {}, resolveApiKey: async () => 'sk-test-piai' });
  ctx.llm.registerAdapter(['piai-demo'], adapter);
  ctx.llm.registerConfigurableProviders([{ provider: 'piai-demo', displayName: 'PIAI Demo', settingsNs: 'piai.demo', settingsPath: [] }]);
}
`);
  const port = await freePort();
  const token = 'piai-bridge-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], {
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  const callStream = async (payload) => {
    const response = await fetch(`http://127.0.0.1:${port}/llm/stream`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token },
      body: JSON.stringify(payload),
    });
    assert.equal(response.status, 200);
    return (await response.text()).trim().split('\n').map((line) => JSON.parse(line));
  };
  try {
    await waitForListening(child);
    const modelsResponse = await fetch(`http://127.0.0.1:${port}/rpc`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token },
      body: JSON.stringify({ method: 'llm.models', params: { provider: 'piai-demo' } }),
    });
    const modelsJson = await modelsResponse.json();
    assert.equal(modelsJson.ok, true, JSON.stringify(modelsJson));
    assert.equal(modelsJson.result.models[0].id, 'mock-text');
    assert.equal(modelsJson.result.models[0].reasoning.efforts.length, 2);
    assert.ok(modelsJson.result.models.some((model) => model.id === 'mock-responses'));

    const textLines = await callStream({
      provider: 'piai-demo', model: 'mock-text', reasoningEffort: 'high', maxTokens: 256,
      messages: [
        { id: 's1', role: 'system', source: { kind: 'system-prompt' }, content: [{ type: 'text', text: 'You are terse.' }] },
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'say hi' }] },
      ],
    });
    const textChunks = textLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(textChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'think-'));
    assert.ok(textChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'done'));
    assert.ok(textChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'Hello '));
    assert.ok(textChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'bridge'));
    assert.ok(textChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.totalTokens === 16 && chunk.usage.cacheReadTokens === 2));
    assert.ok(textChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'stop'));
    const req0 = requests[0];
    assert.equal(req0.url, '/v1/chat/completions');
    assert.equal(req0.auth, 'Bearer sk-test-piai');
    assert.equal(req0.body.model, 'mock-text');
    assert.equal(req0.body.stream, true);
    assert.equal(req0.body.reasoning_effort, 'high');
    assert.equal(req0.body.max_tokens, 256);
    assert.deepEqual(req0.body.messages, [
      { role: 'system', content: 'You are terse.' },
      { role: 'user', content: 'say hi' },
    ]);

    const toolLines = await callStream({
      provider: 'piai-demo', model: 'mock-text',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'TOOL_CALL please' }] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-text' }, content: [{ type: 'text', text: 'calling' }, { type: 'tool-call', id: 'call_0', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_0' }, toolCallId: 'call_0', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const toolChunks = toolLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    const toolDelta = toolChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join('');
    assert.equal(toolDelta, '{"q":"x"}');
    assert.ok(toolChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'call_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"x"}'));
    assert.ok(toolChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const req1 = requests[1];
    assert.deepEqual(req1.body.tools, [{ type: 'function', function: { name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } } }]);
    assert.deepEqual(req1.body.messages, [
      { role: 'user', content: 'TOOL_CALL please' },
      { role: 'assistant', content: 'calling', tool_calls: [{ id: 'call_0', type: 'function', function: { name: 'lookup', arguments: '{"q":"prev"}' } }] },
      { role: 'tool', tool_call_id: 'call_0', content: 'prev-result' },
    ]);

    const responsesLines = await callStream({
      provider: 'piai-demo', model: 'mock-responses', reasoningEffort: 'high', maxTokens: 128,
      system: 'Be brief.',
      messages: [
        { id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'use tool' }] },
        { id: 'a1', role: 'assistant', source: { kind: 'model', provider: 'piai-demo', model: 'mock-responses' }, content: [{ type: 'tool-call', id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' }] },
        { id: 't1', role: 'tool', source: { kind: 'tool', callId: 'call_prev' }, toolCallId: 'call_prev', content: [{ type: 'text', text: 'prev-result' }] },
      ],
      tools: [{ name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }],
    });
    const responsesChunks = responsesLines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(responsesChunks.some((chunk) => chunk.type === 'reasoning-delta' && chunk.text === 'r-'));
    assert.ok(responsesChunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'Hi '));
    assert.equal(responsesChunks.filter((chunk) => chunk.type === 'tool-call-delta').map((chunk) => chunk.argumentsDelta).join(''), '{"q":"resp"}');
    assert.ok(responsesChunks.some((chunk) => chunk.type === 'block-end' && chunk.block.type === 'tool-call' && chunk.block.id === 'call_resp_1' && chunk.block.name === 'lookup' && chunk.block.arguments === '{"q":"resp"}'));
    assert.ok(responsesChunks.some((chunk) => chunk.type === 'usage' && chunk.usage.inputTokens === 11 && chunk.usage.outputTokens === 6 && chunk.usage.cacheReadTokens === 1));
    assert.ok(responsesChunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'tool-calls'));
    const req2 = requests[2];
    assert.equal(req2.url, '/v1/responses');
    assert.equal(req2.body.max_output_tokens, 128);
    assert.deepEqual(req2.body.reasoning, { effort: 'high' });
    assert.deepEqual(req2.body.input, [
      { role: 'system', content: 'Be brief.' },
      { role: 'user', content: 'use tool' },
      { type: 'function_call', call_id: 'call_prev', name: 'lookup', arguments: '{"q":"prev"}' },
      { type: 'function_call_output', call_id: 'call_prev', output: 'prev-result' },
    ]);
    assert.deepEqual(req2.body.tools, [{ type: 'function', name: 'lookup', description: 'Lookup a thing', parameters: { type: 'object', properties: { q: { type: 'string' } }, required: ['q'] } }]);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    await new Promise((resolve) => mock.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});