#!/usr/bin/env node
// Eta 可选 Node 侧车辅内核参考实现（PoC）。
// 只监听本机回环地址；Android 主内核通过 EtaNodeSidecarKernel 调用 /rpc。
import http from 'node:http';
import vm from 'node:vm';
import crypto from 'node:crypto';
import fs from 'node:fs';

const args = process.argv.slice(2);
function argValue(name, fallback) {
  const index = args.indexOf(name);
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback;
}

const port = Number(argValue('--port', '17890'));
const tokenFile = argValue('--token-file', '');
let token = argValue('--token', process.env.ETA_SIDECAR_TOKEN || '');
if (!token && tokenFile) {
  try {
    token = fs.readFileSync(tokenFile, 'utf8').trim();
  } catch (error) {
    console.error('[eta-sidecar] 无法读取 token 文件');
    process.exit(1);
  }
  if (!token) {
    console.error('[eta-sidecar] token 文件为空');
    process.exit(1);
  }
}
if (!token) {
  token = crypto.randomBytes(16).toString('hex');
  console.log('[eta-sidecar] 未指定 --token，已生成临时 token（值不写入日志）');
}
if (!Number.isInteger(port) || port < 1 || port > 65535) {
  console.error('[eta-sidecar] 端口无效');
  process.exit(1);
}

const MAX_REQUEST = 256 * 1024;
const MAX_RESPONSE = 512 * 1024;
const METHOD_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$/;

function send(res, status, payload) {
  const text = JSON.stringify(payload);
  if (Buffer.byteLength(text, 'utf8') > MAX_RESPONSE) {
    send(res, 500, { ok: false, error: { code: 'SIDECAR_RESPONSE_TOO_LARGE', message: 'response too large' } });
    return;
  }
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
  });
  res.end(text);
}

function fail(res, code, message) {
  send(res, 200, { ok: false, error: { code, message } });
}

function runEval(params) {
  const code = params && typeof params.code === 'string' ? params.code : '';
  if (!code.trim()) throw Object.assign(new Error('code is required'), { code: 'SIDECAR_PARAMS_INVALID' });
  if (code.length > 64 * 1024) throw Object.assign(new Error('code too long'), { code: 'SIDECAR_PARAMS_INVALID' });
  const timeout = Math.min(Math.max(Number(params.timeoutMs) || 2000, 50), 5000);
  const logs = [];
  const sandbox = {
    console: {
      log: (...items) => logs.push(items.map(String).join(' ')),
      error: (...items) => logs.push(items.map(String).join(' ')),
    },
  };
  let result;
  try {
    result = vm.runInNewContext(`'use strict';(${code}\n)`, sandbox, { timeout });
  } catch {
    result = vm.runInNewContext(`(function(){'use strict';${code}\n})()`, sandbox, { timeout });
  }
  let serialized = null;
  try {
    serialized = JSON.parse(JSON.stringify(result === undefined ? null : result));
  } catch {
    serialized = String(result);
  }
  return { result: serialized, logs };
}

const server = http.createServer((req, res) => {
  const path = (req.url || '').split('?')[0];
  if (req.method === 'GET' && path === '/health') {
    send(res, 200, { ok: true, name: 'eta-node-sidecar', version: process.version, protocol: 1 });
    return;
  }
  if (req.method !== 'POST' || path !== '/rpc') {
    send(res, 404, { ok: false, error: { code: 'SIDECAR_NOT_FOUND', message: 'not found' } });
    return;
  }
  if ((req.headers['x-eta-sidecar-token'] || '') !== token) {
    send(res, 401, { ok: false, error: { code: 'SIDECAR_UNAUTHORIZED', message: 'invalid token' } });
    return;
  }
  let size = 0;
  const chunks = [];
  req.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_REQUEST) {
      send(res, 413, { ok: false, error: { code: 'SIDECAR_REQUEST_TOO_LARGE', message: 'request too large' } });
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });
  req.on('end', () => {
    if (res.writableEnded) return;
    let message;
    try {
      message = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
      fail(res, 'SIDECAR_REQUEST_INVALID', 'request must be JSON');
      return;
    }
    const method = message && typeof message.method === 'string' ? message.method : '';
    const params = message && message.params && typeof message.params === 'object' ? message.params : {};
    if (!METHOD_PATTERN.test(method)) {
      fail(res, 'SIDECAR_METHOD_INVALID', 'invalid method');
      return;
    }
    try {
      if (method === 'node.info') {
        send(res, 200, {
          ok: true,
          result: { version: process.version, protocol: 1, platform: process.platform, arch: process.arch, capabilities: ['node.info', 'sidecar.echo', 'js.eval'] },
        });
      } else if (method === 'sidecar.echo') {
        send(res, 200, { ok: true, result: params });
      } else if (method === 'js.eval') {
        send(res, 200, { ok: true, result: runEval(params) });
      } else {
        fail(res, 'SIDECAR_METHOD_UNKNOWN', `unknown method: ${method}`);
      }
    } catch (error) {
      fail(res, error && error.code ? error.code : 'SIDECAR_EXECUTION_FAILED', String(error && error.message ? error.message : error));
    }
  });
});

server.listen(port, '127.0.0.1', () => {
  console.log(`[eta-sidecar] listening on http://127.0.0.1:${port} (protocol 1)`);
});
