#!/usr/bin/env node
// Eta 可选 Node 侧车辅内核：只监听本机回环地址，提供受控 RPC 与可插拔插件图。
// 主内核通过 EtaNodeSidecarKernel 调用 /rpc；插件图从 --plugins 目录按依赖顺序加载。
import http from 'node:http';
import vm from 'node:vm';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const args = process.argv.slice(2);
function argValue(name, fallback) {
  const index = args.indexOf(name);
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback;
}

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const port = Number(argValue('--port', '17890'));
const tokenFile = argValue('--token-file', '');
const pluginsDir = path.resolve(argValue('--plugins', path.join(scriptDir, 'plugins')));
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
const PLUGIN_LIMIT = 32;
const PLUGIN_MANIFEST_LIMIT = 64 * 1024;
const PLUGIN_ENTRY_LIMIT = 256 * 1024;
const PLUGIN_METHOD_LIMIT = 16;
const PLUGIN_SERVICE_LIMIT = 8;
const PLUGIN_ID_PATTERN = /^[a-z][a-z0-9._-]{1,63}$/;
const PLUGIN_ENTRY_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,59}(\/[a-zA-Z0-9][a-zA-Z0-9._-]{0,59}){0,4}\.(mjs|js)$/;
const SERVICE_ID_PATTERN = /^[a-z][a-z0-9._-]{1,79}$/;
const PLUGIN_METHOD_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;
const PLUGIN_TOOL_PATTERN = /^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$/;
const PLUGIN_COMPAT_VALUES = new Set(['eta', 'cordis']);
const CORDIS_SERVICES = new Set(['tools', 'systemPrompt', 'logger']);
const PLUGIN_CAPABILITIES = ['node.info', 'sidecar.echo', 'js.eval', 'plugins.list', 'plugins.invoke', 'plugins.invokeTool', 'plugins.reload'];

function codedError(code, message) {
  return Object.assign(new Error(message), { code });
}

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
  if (!code.trim()) throw codedError('SIDECAR_PARAMS_INVALID', 'code is required');
  if (code.length > 64 * 1024) throw codedError('SIDECAR_PARAMS_INVALID', 'code too long');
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

function withTimeout(promise, timeoutMs, code) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(codedError(code, `timed out after ${timeoutMs}ms`)), timeoutMs);
  });
  return Promise.race([Promise.resolve(promise), timeout]).finally(() => clearTimeout(timer));
}

function stringList(value, limit, pattern) {
  if (value === undefined) return [];
  if (!Array.isArray(value) || value.length > limit || value.some((item) => typeof item !== 'string' || !pattern.test(item))) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'invalid service list');
  }
  if (new Set(value).size !== value.length) throw codedError('PLUGIN_MANIFEST_INVALID', 'duplicate service');
  return value.slice();
}

const pluginStates = [];
const pluginRuntimes = new Map();
const pluginStats = new Map();
let moduleLoadEpoch = 0;

function statsFor(pluginId) {
  let stats = pluginStats.get(pluginId);
  if (!stats) {
    stats = { calls: 0, failures: 0, timeouts: 0, totalDurationMs: 0, lastDurationMs: 0, lastError: null, lastCalledAt: null };
    pluginStats.set(pluginId, stats);
  }
  return stats;
}

function beginPluginCall(pluginId) {
  const stats = statsFor(pluginId);
  stats.calls += 1;
  stats.lastCalledAt = Date.now();
  return Date.now();
}

function finishPluginCall(pluginId, startedAt, error) {
  const stats = statsFor(pluginId);
  const duration = Math.max(0, Date.now() - startedAt);
  stats.totalDurationMs += duration;
  stats.lastDurationMs = duration;
  if (error) {
    stats.failures += 1;
    const code = error && error.code ? String(error.code) : 'PLUGIN_EXECUTION_FAILED';
    if (code === 'PLUGIN_TIMEOUT') stats.timeouts += 1;
    stats.lastError = code.slice(0, 80);
  } else {
    stats.lastError = null;
  }
}

function snapshotStats(pluginId) {
  return { ...statsFor(pluginId) };
}

function listPlugins() {
  return pluginStates.map((state) => ({
    id: state.id,
    name: state.name,
    version: state.version,
    state: state.state,
    error: state.error || null,
    provides: state.provides.slice(),
    requires: state.requires.slice(),
    methods: state.methods.slice(),
    tools: (state.tools || []).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters })),
    compat: state.compat || 'eta',
    timeoutMs: state.timeoutMs,
    stats: snapshotStats(state.id),
  }));
}

function readManifest(dir, directoryName) {
  if (!PLUGIN_ID_PATTERN.test(directoryName)) {
    throw codedError('PLUGIN_DIRECTORY_INVALID', 'plugin directory name is invalid');
  }
  const manifestPath = path.join(dir, 'plugin.json');
  let stat;
  try {
    stat = fs.statSync(manifestPath);
  } catch {
    throw codedError('PLUGIN_MANIFEST_MISSING', 'plugin.json is missing');
  }
  if (!stat.isFile() || stat.size < 2 || stat.size > PLUGIN_MANIFEST_LIMIT) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'plugin.json size is invalid');
  }
  let raw;
  try {
    raw = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  } catch {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'plugin.json is not valid JSON');
  }
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'manifest must be an object');
  }
  const allowed = new Set(['id', 'name', 'version', 'description', 'entry', 'provides', 'requires', 'timeoutMs', 'compat']);
  if (Object.keys(raw).some((key) => !allowed.has(key))) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'manifest contains an unknown field');
  }
  const id = raw.id;
  if (typeof id !== 'string' || !PLUGIN_ID_PATTERN.test(id)) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'invalid plugin id');
  }
  const entry = raw.entry;
  if (typeof entry !== 'string' || entry.length > 160 || !PLUGIN_ENTRY_PATTERN.test(entry)) {
    throw codedError('PLUGIN_ENTRY_INVALID', 'entry must be a relative module path');
  }
  const entryPath = path.resolve(dir, entry);
  if (!entryPath.startsWith(dir + path.sep)) {
    throw codedError('PLUGIN_ENTRY_INVALID', 'entry escapes plugin directory');
  }
  let entryStat;
  try {
    entryStat = fs.statSync(entryPath);
  } catch {
    throw codedError('PLUGIN_ENTRY_MISSING', 'entry file is missing');
  }
  if (!entryStat.isFile() || entryStat.size < 1 || entryStat.size > PLUGIN_ENTRY_LIMIT) {
    throw codedError('PLUGIN_ENTRY_INVALID', 'entry file size is invalid');
  }
  const timeoutMs = raw.timeoutMs === undefined ? 3000 : raw.timeoutMs;
  if (!Number.isInteger(timeoutMs) || timeoutMs < 100 || timeoutMs > 15000) {
    throw codedError('PLUGIN_TIMEOUT_INVALID', 'timeoutMs must be 100..15000');
  }
  const compat = raw.compat === undefined ? 'eta' : raw.compat;
  if (typeof compat !== 'string' || !PLUGIN_COMPAT_VALUES.has(compat)) {
    throw codedError('PLUGIN_COMPAT_INVALID', 'compat must be eta or cordis');
  }
  return {
    id,
    name: typeof raw.name === 'string' && raw.name.trim() ? raw.name.trim().slice(0, 120) : id,
    version: typeof raw.version === 'string' && raw.version.trim() ? raw.version.trim().slice(0, 64) : '0.0.0',
    description: typeof raw.description === 'string' ? raw.description.slice(0, 240) : '',
    entryPath,
    timeoutMs,
    compat,
    provides: stringList(raw.provides, PLUGIN_SERVICE_LIMIT, SERVICE_ID_PATTERN),
    requires: stringList(raw.requires, PLUGIN_SERVICE_LIMIT, SERVICE_ID_PATTERN),
  };
}

function validateCordisTool(tool) {
  if (!tool || typeof tool !== 'object' || Array.isArray(tool)) {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool must be an object');
  }
  if (typeof tool.name !== 'string' || !PLUGIN_TOOL_PATTERN.test(tool.name)) {
    throw codedError('PLUGIN_TOOL_INVALID', 'invalid tool name');
  }
  if (typeof tool.execute !== 'function') {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool.execute must be a function');
  }
  const description = typeof tool.description === 'string' ? tool.description.slice(0, 2000) : '';
  let parameters = tool.parameters;
  if (parameters === undefined || parameters === null) parameters = { type: 'object', properties: {} };
  if (typeof parameters !== 'object' || Array.isArray(parameters)) {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool parameters must be an object');
  }
  let serializedParameters;
  try {
    serializedParameters = JSON.parse(JSON.stringify(parameters));
  } catch {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool parameters must be JSON serializable');
  }
  if (Buffer.byteLength(JSON.stringify(serializedParameters), 'utf8') > 32 * 1024) {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool parameters too large');
  }
  return { name: tool.name, description, parameters: serializedParameters, execute: tool.execute };
}

function cordisInjectNames(mod) {
  const inject = mod && mod.inject;
  if (inject === undefined) return [];
  const required = Array.isArray(inject) ? inject : (inject && Array.isArray(inject.required) ? inject.required : []);
  if (!Array.isArray(required) || required.some((name) => typeof name !== 'string')) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'inject must list service names');
  }
  return required;
}

async function instantiateCordisPlugin(meta, mod, serviceValues) {
  const apply = mod && typeof mod.apply === 'function' ? mod.apply : null;
  if (!apply) throw codedError('PLUGIN_ENTRY_INVALID', 'cordis entry must export apply(ctx, config)');
  for (const service of cordisInjectNames(mod)) {
    if (!CORDIS_SERVICES.has(service)) {
      throw codedError('PLUGIN_SERVICE_UNSUPPORTED', `unsupported cordis service: ${service}`);
    }
  }
  for (const service of meta.provides) serviceValues.set(service, service);
  const tools = new Map();
  const promptSections = [];
  const logger = {
    info: (...items) => console.log(`[eta-sidecar:${meta.id}]`, ...items.map(String)),
    warn: (...items) => console.warn(`[eta-sidecar:${meta.id}]`, ...items.map(String)),
    error: (...items) => console.error(`[eta-sidecar:${meta.id}]`, ...items.map(String)),
    debug: (...items) => console.log(`[eta-sidecar:${meta.id}]`, ...items.map(String)),
  };
  const ctx = {
    pluginId: meta.id,
    name: typeof mod.name === 'string' && mod.name ? mod.name : meta.id,
    logger,
    log: (...items) => logger.info(...items),
    inject(deps, callback) {
      const names = Array.isArray(deps) ? deps : (deps && Array.isArray(deps.required) ? deps.required : null);
      if (names && names.some((name) => typeof name !== 'string' || !CORDIS_SERVICES.has(name))) {
        throw codedError('PLUGIN_SERVICE_UNSUPPORTED', 'inject requested an unsupported cordis service');
      }
      if (typeof callback === 'function') callback(ctx);
      return ctx;
    },
    tools: {
      register(tool) {
        const checked = validateCordisTool(tool);
        if (tools.has(checked.name)) throw codedError('PLUGIN_TOOL_DUPLICATE', `tool already registered: ${checked.name}`);
        if (tools.size >= PLUGIN_METHOD_LIMIT) throw codedError('PLUGIN_TOOL_LIMIT', 'too many tools');
        tools.set(checked.name, checked);
      },
      list() {
        return Array.from(tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters }));
      },
    },
    systemPrompt: {
      section(section) {
        if (!section || typeof section !== 'object' || typeof section.text !== 'string') {
          throw codedError('PLUGIN_PROMPT_INVALID', 'systemPrompt.section requires text');
        }
        promptSections.push({
          name: typeof section.name === 'string' ? section.name.slice(0, 80) : meta.id,
          order: Number.isFinite(Number(section.order)) ? Number(section.order) : 0,
          text: section.text.slice(0, 8000),
        });
      },
    },
  };
  try {
    await withTimeout(Promise.resolve().then(() => apply(ctx, {})), meta.timeoutMs, 'PLUGIN_SETUP_TIMEOUT');
  } catch (error) {
    if (error && error.code) throw error;
    throw codedError('PLUGIN_SETUP_FAILED', String(error && error.message ? error.message : error));
  }
  return { meta, methods: new Map(), provided: new Map(), tools, promptSections, compat: 'cordis' };
}

async function instantiatePlugin(meta, serviceValues) {
  let mod;
  try {
    mod = await import(`${pathToFileURL(meta.entryPath).href}?v=${++moduleLoadEpoch}`);
  } catch (error) {
    throw codedError('PLUGIN_IMPORT_FAILED', String(error && error.message ? error.message : error));
  }
  const setup = typeof mod.default === 'function' ? mod.default : (typeof mod.setup === 'function' ? mod.setup : null);
  if (meta.compat === 'cordis' || (!setup && typeof mod.apply === 'function')) {
    return instantiateCordisPlugin(meta, mod, serviceValues);
  }
  if (typeof setup !== 'function') {
    throw codedError('PLUGIN_ENTRY_INVALID', 'entry must export a setup function');
  }
  const methods = new Map();
  const provided = new Map();
  const ctx = Object.freeze({
    pluginId: meta.id,
    registerMethod(name, handler) {
      if (typeof name !== 'string' || !PLUGIN_METHOD_PATTERN.test(name)) {
        throw codedError('PLUGIN_METHOD_INVALID', 'invalid method name');
      }
      if (typeof handler !== 'function') throw codedError('PLUGIN_METHOD_INVALID', 'method handler must be a function');
      if (methods.has(name)) throw codedError('PLUGIN_METHOD_DUPLICATE', `method already registered: ${name}`);
      if (methods.size >= PLUGIN_METHOD_LIMIT) throw codedError('PLUGIN_METHOD_LIMIT', 'too many methods');
      methods.set(name, handler);
    },
    provide(service, value) {
      if (!meta.provides.includes(service)) throw codedError('PLUGIN_SERVICE_UNDECLARED', `service not declared: ${service}`);
      if (provided.has(service)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service provided twice: ${service}`);
      provided.set(service, value === undefined ? null : value);
    },
    service(service) {
      if (!meta.requires.includes(service) && !meta.provides.includes(service)) {
        throw codedError('PLUGIN_SERVICE_UNDECLARED', `service not declared: ${service}`);
      }
      if (!serviceValues.has(service)) throw codedError('PLUGIN_SERVICE_UNAVAILABLE', `service unavailable: ${service}`);
      return serviceValues.get(service);
    },
    log(...items) {
      console.log(`[eta-sidecar:${meta.id}]`, ...items.map(String));
    },
  });
  try {
    await withTimeout(Promise.resolve().then(() => setup(ctx)), meta.timeoutMs, 'PLUGIN_SETUP_TIMEOUT');
  } catch (error) {
    if (error && error.code) throw error;
    throw codedError('PLUGIN_SETUP_FAILED', String(error && error.message ? error.message : error));
  }
  for (const service of meta.provides) {
    if (!provided.has(service)) throw codedError('PLUGIN_SERVICE_NOT_PROVIDED', `service not provided: ${service}`);
  }
  return { meta, methods, provided, tools: new Map(), promptSections: [], compat: 'eta' };
}

async function loadPlugins(root) {
  if (!fs.existsSync(root)) {
    console.log('[eta-sidecar] 插件目录不存在，跳过加载');
    return;
  }
  let rootStat;
  try {
    rootStat = fs.statSync(root);
  } catch {
    return;
  }
  if (!rootStat.isDirectory()) {
    console.log('[eta-sidecar] 插件路径不是目录，跳过加载');
    return;
  }
  const directories = fs.readdirSync(root, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => entry.name)
    .sort()
    .slice(0, PLUGIN_LIMIT);

  const candidates = [];
  const usedIds = new Set();
  const serviceProviders = new Map();
  for (const directoryName of directories) {
    const dir = path.join(root, directoryName);
    let meta = null;
    try {
      meta = readManifest(dir, directoryName);
      if (usedIds.has(meta.id)) throw codedError('PLUGIN_ID_DUPLICATE', `duplicate plugin id: ${meta.id}`);
      for (const service of meta.provides) {
        if (serviceProviders.has(service)) {
          throw codedError('PLUGIN_SERVICE_DUPLICATE', `service ${service} already provided by ${serviceProviders.get(service)}`);
        }
      }
      usedIds.add(meta.id);
      for (const service of meta.provides) serviceProviders.set(service, meta.id);
      candidates.push({ dir, meta });
    } catch (error) {
      pluginStates.push({
        id: meta ? meta.id : directoryName,
        name: meta ? meta.name : directoryName,
        version: meta ? meta.version : '0.0.0',
        state: 'failed',
        error: String(error && error.code ? error.code : 'PLUGIN_MANIFEST_INVALID').slice(0, 240),
        provides: [],
        requires: meta ? meta.requires.slice() : [],
        methods: [],
        tools: [],
        compat: meta ? meta.compat : 'eta',
        timeoutMs: meta ? meta.timeoutMs : 3000,
      });
    }
  }

  const pending = candidates.slice();
  const loadedServices = new Map();
  const failedIds = new Set(pluginStates.filter((state) => state.state === 'failed').map((state) => state.id));
  let progressed = true;
  while (progressed && pending.length > 0) {
    progressed = false;
    for (let index = 0; index < pending.length;) {
      const candidate = pending[index];
      const missing = candidate.meta.requires.filter((service) => !loadedServices.has(service));
      if (missing.length > 0) {
        index += 1;
        continue;
      }
      pending.splice(index, 1);
      progressed = true;
      try {
        const runtime = await instantiatePlugin(candidate.meta, loadedServices);
        pluginRuntimes.set(candidate.meta.id, runtime);
        runtime.provided.forEach((value, service) => loadedServices.set(service, value));
        pluginStates.push({
          id: candidate.meta.id,
          name: candidate.meta.name,
          version: candidate.meta.version,
          state: 'loaded',
          error: null,
          provides: candidate.meta.provides.slice(),
          requires: candidate.meta.requires.slice(),
          methods: Array.from(runtime.methods.keys()).sort(),
          tools: Array.from(runtime.tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters })),
          compat: runtime.compat,
          timeoutMs: candidate.meta.timeoutMs,
        });
      } catch (error) {
        const code = error && error.code ? error.code : 'PLUGIN_LOAD_FAILED';
        failedIds.add(candidate.meta.id);
        pluginStates.push({
          id: candidate.meta.id,
          name: candidate.meta.name,
          version: candidate.meta.version,
          state: 'failed',
          error: String(code).slice(0, 240),
          provides: [],
          requires: candidate.meta.requires.slice(),
          methods: [],
          tools: [],
          compat: candidate.meta.compat,
          timeoutMs: candidate.meta.timeoutMs,
        });
      }
    }
  }

  for (const candidate of pending) {
    const missing = candidate.meta.requires.filter((service) => !serviceProviders.has(service));
    const failedDeps = candidate.meta.requires
      .map((service) => serviceProviders.get(service))
      .filter((provider) => provider && failedIds.has(provider));
    const code = missing.length > 0
      ? `PLUGIN_SERVICE_MISSING: ${missing.join(',')}`
      : failedDeps.length > 0
        ? `PLUGIN_DEPENDENCY_FAILED: ${[...new Set(failedDeps)].join(',')}`
        : 'PLUGIN_DEPENDENCY_CYCLE';
    pluginStates.push({
      id: candidate.meta.id,
      name: candidate.meta.name,
      version: candidate.meta.version,
      state: 'failed',
      error: code.slice(0, 240),
      provides: [],
      requires: candidate.meta.requires.slice(),
      methods: [],
      tools: [],
      compat: candidate.meta.compat,
      timeoutMs: candidate.meta.timeoutMs,
    });
  }
  pluginStates.sort((left, right) => left.id.localeCompare(right.id));
  const loaded = pluginStates.filter((state) => state.state === 'loaded').length;
  console.log(`[eta-sidecar] 侧车插件图：已加载 ${loaded} 个，失败 ${pluginStates.length - loaded} 个`);
}

async function invokePlugin(params) {
  const pluginId = params && typeof params.plugin === 'string' ? params.plugin : '';
  const method = params && typeof params.method === 'string' ? params.method : '';
  const callParams = params && params.params !== undefined ? params.params : {};
  if (!PLUGIN_ID_PATTERN.test(pluginId)) throw codedError('SIDECAR_PARAMS_INVALID', 'plugin id is invalid');
  if (!PLUGIN_METHOD_PATTERN.test(method)) throw codedError('SIDECAR_PARAMS_INVALID', 'method is invalid');
  if (callParams === null || typeof callParams !== 'object' || Array.isArray(callParams)) {
    throw codedError('SIDECAR_PARAMS_INVALID', 'params must be an object');
  }
  const runtime = pluginRuntimes.get(pluginId);
  if (!runtime) {
    const state = pluginStates.find((item) => item.id === pluginId);
    if (state && state.state === 'failed') {
      throw codedError('PLUGIN_UNAVAILABLE', `plugin is not loaded: ${state.error || 'failed'}`);
    }
    throw codedError('PLUGIN_NOT_FOUND', `plugin not found: ${pluginId}`);
  }
  const handler = runtime.methods.get(method);
  if (!handler) throw codedError('PLUGIN_METHOD_UNKNOWN', `plugin method not found: ${method}`);
  const startedAt = beginPluginCall(pluginId);
  try {
    const result = await withTimeout(
      Promise.resolve().then(() => handler(callParams, { pluginId, method })),
      runtime.meta.timeoutMs,
      'PLUGIN_TIMEOUT',
    );
    let serialized;
    try {
      serialized = JSON.parse(JSON.stringify(result === undefined ? null : result));
    } catch {
      throw codedError('PLUGIN_RESULT_INVALID', 'plugin result is not JSON serializable');
    }
    finishPluginCall(pluginId, startedAt, null);
    return serialized;
  } catch (error) {
    finishPluginCall(pluginId, startedAt, error);
    throw error;
  }
}

async function invokePluginTool(params) {
  const pluginId = params && typeof params.plugin === 'string' ? params.plugin : '';
  const toolName = params && typeof params.tool === 'string' ? params.tool : '';
  const args = params && params.args !== undefined ? params.args : {};
  if (!PLUGIN_ID_PATTERN.test(pluginId)) throw codedError('SIDECAR_PARAMS_INVALID', 'plugin id is invalid');
  if (!PLUGIN_TOOL_PATTERN.test(toolName)) throw codedError('SIDECAR_PARAMS_INVALID', 'tool name is invalid');
  if (args === null || typeof args !== 'object' || Array.isArray(args)) {
    throw codedError('SIDECAR_PARAMS_INVALID', 'args must be an object');
  }
  const runtime = pluginRuntimes.get(pluginId);
  if (!runtime) {
    const state = pluginStates.find((item) => item.id === pluginId);
    if (state && state.state === 'failed') {
      throw codedError('PLUGIN_UNAVAILABLE', `plugin is not loaded: ${state.error || 'failed'}`);
    }
    throw codedError('PLUGIN_NOT_FOUND', `plugin not found: ${pluginId}`);
  }
  const tool = runtime.tools.get(toolName);
  if (!tool) throw codedError('PLUGIN_TOOL_NOT_FOUND', `plugin tool not found: ${toolName}`);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), runtime.meta.timeoutMs);
  const startedAt = beginPluginCall(pluginId);
  try {
    const result = await withTimeout(
      Promise.resolve().then(() => tool.execute(args, { signal: controller.signal, pluginId, tool: toolName })),
      runtime.meta.timeoutMs,
      'PLUGIN_TIMEOUT',
    );
    let serialized;
    try {
      serialized = JSON.parse(JSON.stringify(result === undefined ? null : result));
    } catch {
      throw codedError('PLUGIN_RESULT_INVALID', 'plugin tool result is not JSON serializable');
    }
    finishPluginCall(pluginId, startedAt, null);
    return serialized;
  } catch (error) {
    const normalized = error && error.code
      ? error
      : codedError('PLUGIN_EXECUTION_FAILED', String(error && error.message ? error.message : error));
    finishPluginCall(pluginId, startedAt, normalized);
    throw normalized;
  } finally {
    clearTimeout(timer);
    controller.abort();
  }
}

async function reloadPlugins() {
  pluginRuntimes.clear();
  pluginStates.length = 0;
  pluginStats.clear();
  await loadPlugins(pluginsDir);
  return { plugins: listPlugins(), count: pluginStates.length };
}

await loadPlugins(pluginsDir);

const server = http.createServer((req, res) => {
  const pathname = (req.url || '').split('?')[0];
  if (req.method === 'GET' && pathname === '/health') {
    send(res, 200, {
      ok: true,
      name: 'eta-node-sidecar',
      version: process.version,
      protocol: 1,
      plugins: pluginStates.filter((state) => state.state === 'loaded').length,
    });
    return;
  }
  if (req.method !== 'POST' || pathname !== '/rpc') {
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
  req.on('end', async () => {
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
          result: {
            version: process.version,
            protocol: 1,
            platform: process.platform,
            arch: process.arch,
            capabilities: PLUGIN_CAPABILITIES.slice(),
            plugins: pluginStates.filter((state) => state.state === 'loaded').length,
          },
        });
      } else if (method === 'sidecar.echo') {
        send(res, 200, { ok: true, result: params });
      } else if (method === 'js.eval') {
        send(res, 200, { ok: true, result: runEval(params) });
      } else if (method === 'plugins.list') {
        send(res, 200, { ok: true, result: { plugins: listPlugins(), count: pluginStates.length } });
      } else if (method === 'plugins.invoke') {
        send(res, 200, { ok: true, result: await invokePlugin(params) });
      } else if (method === 'plugins.invokeTool') {
        send(res, 200, { ok: true, result: await invokePluginTool(params) });
      } else if (method === 'plugins.reload') {
        send(res, 200, { ok: true, result: await reloadPlugins() });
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