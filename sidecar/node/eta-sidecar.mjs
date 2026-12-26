#!/usr/bin/env node
// Eta 可选 Node 侧车辅内核：只监听本机回环地址，提供受控 RPC 与可插拔插件图。
// 主内核通过 EtaNodeSidecarKernel 调用 /rpc；插件图从 --plugins 目录按依赖顺序加载。
import http from 'node:http';
import vm from 'node:vm';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { spawnSync } from 'node:child_process';

const args = process.argv.slice(2);
function argValue(name, fallback) {
  const index = args.indexOf(name);
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback;
}

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const port = Number(argValue('--port', '17890'));
const tokenFile = argValue('--token-file', '');
const pluginsDir = path.resolve(argValue('--plugins', path.join(scriptDir, 'plugins')));
const dataDir = path.resolve(argValue('--data-dir', path.join(path.dirname(pluginsDir), 'plugin-data')));
let hostCallbackArg = argValue('--host-callback', process.env.ETA_SIDECAR_HOST_CALLBACK || '').trim();
const hostTokenFile = argValue('--host-token-file', process.env.ETA_SIDECAR_HOST_TOKEN_FILE || '').trim();
let hostCallbackToken = argValue('--host-token', process.env.ETA_SIDECAR_HOST_TOKEN || '');
if (!hostCallbackToken && hostTokenFile) {
  try {
    hostCallbackToken = fs.readFileSync(hostTokenFile, 'utf8').trim();
  } catch {
    console.warn('[eta-sidecar] 无法读取宿主回调 token 文件');
  }
}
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
const PLUGIN_MANIFEST_LIMIT = 128 * 1024;
const PLUGIN_ENTRY_LIMIT = 2 * 1024 * 1024;
const PLUGIN_METHOD_LIMIT = 16;
const PLUGIN_SERVICE_LIMIT = 8;
const PLUGIN_ID_PATTERN = /^[a-z][a-z0-9._-]{1,63}$/;
const PLUGIN_ENTRY_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9@._+-]{0,79}(\/[a-zA-Z0-9][a-zA-Z0-9@._+-]{0,79}){0,10}\.(mjs|js|cjs)$/;
const SERVICE_ID_PATTERN = /^[A-Za-z][A-Za-z0-9._-]{0,79}$/;
const PLUGIN_METHOD_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;
const PLUGIN_TOOL_PATTERN = /^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$/;
const PLUGIN_EVENT_PATTERN = /^[a-zA-Z][a-zA-Z0-9._:/-]{0,79}$/;
const PLUGIN_EVENT_LISTENER_LIMIT = 32;
const PLUGIN_EVENT_LISTENERS_PER_EVENT_LIMIT = 64;
const PLUGIN_EVENT_RECURSION_LIMIT = 8;
const PLUGIN_EVENT_RESERVED = new Set(['ready', 'dispose']);
const PLUGIN_STORAGE_KEY_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;
const PLUGIN_STORAGE_KEY_LIMIT = 128;
const PLUGIN_STORAGE_BYTES_LIMIT = 256 * 1024;
const PLUGIN_COMPAT_VALUES = new Set(['eta', 'cordis']);
const CORDIS_SERVICES = new Set(['tools', 'systemPrompt', 'logger', 'sessions', 'agents', 'subagents', 'skills', 'attachments', 'connectors', 'host']);
const PLUGIN_CAPABILITIES = ['node.info', 'node.diagnostics', 'node.logs', 'sidecar.echo', 'js.eval', 'plugins.list', 'plugins.invoke', 'plugins.invokeTool', 'plugins.reload'];

const nodeLogRing = [];
const NODE_LOG_LIMIT = 300;
const NODE_LOG_MESSAGE_LIMIT = 1600;
const nodeConsoleOriginal = {};
function formatNodeLogArgs(items) {
  return items.map((item) => {
    if (typeof item === 'string') return item;
    if (item instanceof Error) return `${item.name}: ${item.message}`;
    try { return JSON.stringify(item); } catch { return String(item); }
  }).join(' ');
}
function recordNodeLog(level, items) {
  try {
    const text = formatNodeLogArgs(items).slice(0, NODE_LOG_MESSAGE_LIMIT);
    const match = text.match(/\[eta-sidecar:([a-zA-Z0-9._-]+)\]/);
    nodeLogRing.push({ time: Date.now(), level, plugin: match ? match[1] : null, message: text });
    while (nodeLogRing.length > NODE_LOG_LIMIT) nodeLogRing.shift();
  } catch {}
}
for (const level of ['log', 'info', 'warn', 'error', 'debug']) {
  nodeConsoleOriginal[level] = console[level].bind(console);
  console[level] = (...items) => {
    recordNodeLog(level, items);
    nodeConsoleOriginal[level](...items);
  };
}
function readNodeLogs(limit, plugin) {
  const safeLimit = Math.max(1, Math.min(NODE_LOG_LIMIT, Number.isFinite(limit) ? Math.trunc(limit) : 100));
  const filter = typeof plugin === 'string' ? plugin.trim().slice(0, 80) : '';
  const entries = filter
    ? nodeLogRing.filter((entry) => entry.plugin === filter || (entry.message && entry.message.includes(filter)))
    : nodeLogRing;
  return entries.slice(-safeLimit);
}

function codedError(code, message) {
  return Object.assign(new Error(message), { code });
}

function commandPath(command) {
  try {
    const probe = process.platform === 'win32' ? 'where' : 'which';
    const result = spawnSync(probe, [command], { encoding: 'utf8', timeout: 1500, maxBuffer: 32 * 1024 });
    if (result.status !== 0) return null;
    return String(result.stdout || '').split(/\r?\n/).map((line) => line.trim()).find(Boolean) || null;
  } catch {
    return null;
  }
}

let runtimeInfoCache = null;
function runtimeDiagnostics() {
  if (runtimeInfoCache) return runtimeInfoCache;
  let libc = process.platform === 'linux' ? 'unknown' : process.platform;
  try {
    const header = process.report && typeof process.report.getReport === 'function' ? process.report.getReport().header : null;
    if (header && header.glibcVersionRuntime) libc = `glibc ${header.glibcVersionRuntime}`;
    else if (header && header.uv && process.platform === 'linux') libc = 'linux (musl or unknown libc)';
  } catch {}
  runtimeInfoCache = {
    node: process.version,
    platform: process.platform,
    arch: process.arch,
    libc,
    toolchain: {
      npm: commandPath(process.platform === 'win32' ? 'npm.cmd' : 'npm'),
      make: commandPath('make'),
      gxx: commandPath('g++'),
      gcc: commandPath('gcc'),
    },
  };
  return runtimeInfoCache;
}

function nativeLoadFailure(error) {
  const detail = String(error && error.message ? error.message : error);
  const code = String(error && error.code ? error.code : '');
  if (!/\.node\b|ERR_DLOPEN_FAILED|NODE_MODULE_VERSION|invalid ELF header|wrong ELF class|GLIBC_|libstdc\+\+|cannot open shared object/i.test(`${code}\n${detail}`)) {
    return null;
  }
  const info = runtimeDiagnostics();
  const toolchain = Object.entries(info.toolchain)
    .map(([name, value]) => `${name}=${value ? 'ok' : 'missing'}`)
    .join(',');
  return codedError(
    'PLUGIN_NATIVE_ABI_MISMATCH',
    `${detail.slice(0, 500)} (runtime ${info.platform}/${info.arch}, libc=${info.libc}, ${toolchain})`,
  );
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
let pluginEventBus = createPluginEventBus();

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
    owner: state.owner || null,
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
    promptSections: (state.promptSections || []).map((section) => ({ ...section })),
    configKeys: Array.isArray(state.configKeys) ? state.configKeys.slice() : [],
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
  const allowed = new Set(['id', 'name', 'version', 'description', 'entry', 'provides', 'requires', 'timeoutMs', 'compat', 'config', 'owner', 'installDependencies', 'allowInstallScripts']);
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
  if (!Number.isInteger(timeoutMs) || timeoutMs < 100 || timeoutMs > 300000) {
    throw codedError('PLUGIN_TIMEOUT_INVALID', 'timeoutMs must be 100..300000');
  }
  const compat = raw.compat === undefined ? 'eta' : raw.compat;
  if (typeof compat !== 'string' || !PLUGIN_COMPAT_VALUES.has(compat)) {
    throw codedError('PLUGIN_COMPAT_INVALID', 'compat must be eta or cordis');
  }
  let config = {};
  if (raw.config !== undefined) {
    if (!raw.config || typeof raw.config !== 'object' || Array.isArray(raw.config)) {
      throw codedError('PLUGIN_CONFIG_INVALID', 'config must be an object');
    }
    let configText;
    try {
      configText = JSON.stringify(raw.config);
    } catch {
      throw codedError('PLUGIN_CONFIG_INVALID', 'config is not JSON serializable');
    }
    if (!configText || Buffer.byteLength(configText, 'utf8') > 8192) {
      throw codedError('PLUGIN_CONFIG_INVALID', 'config is too large');
    }
    config = JSON.parse(configText);
  }
  let owner = null;
  if (raw.owner !== undefined) {
    if (typeof raw.owner !== 'string' || !raw.owner.trim() || raw.owner.length > 160) {
      throw codedError('PLUGIN_MANIFEST_INVALID', 'owner must be a short string');
    }
    owner = raw.owner.trim();
  }
  let installDependencies = false;
  if (raw.installDependencies !== undefined) {
    if (typeof raw.installDependencies !== 'boolean') throw codedError('PLUGIN_MANIFEST_INVALID', 'installDependencies must be boolean');
    installDependencies = raw.installDependencies;
  }
  let allowInstallScripts = false;
  if (raw.allowInstallScripts !== undefined) {
    if (typeof raw.allowInstallScripts !== 'boolean') throw codedError('PLUGIN_MANIFEST_INVALID', 'allowInstallScripts must be boolean');
    allowInstallScripts = raw.allowInstallScripts;
  }
  return {
    id,
    owner,
    name: typeof raw.name === 'string' && raw.name.trim() ? raw.name.trim().slice(0, 120) : id,
    version: typeof raw.version === 'string' && raw.version.trim() ? raw.version.trim().slice(0, 64) : '0.0.0',
    description: typeof raw.description === 'string' ? raw.description.slice(0, 240) : '',
    dir,
    entryPath,
    timeoutMs,
    compat,
    provides: stringList(raw.provides, PLUGIN_SERVICE_LIMIT, SERVICE_ID_PATTERN),
    requires: stringList(raw.requires, PLUGIN_SERVICE_LIMIT, SERVICE_ID_PATTERN),
    config,
    installDependencies,
    allowInstallScripts,
  };
}

function normalizeToolParameters(parameters) {
  if (!parameters || typeof parameters !== 'object' || Array.isArray(parameters)) return parameters;
  if (typeof parameters.type === 'string' && parameters.properties &&
      typeof parameters.properties === 'object' && !Array.isArray(parameters.properties)) {
    return parameters;
  }
  const entries = Object.entries(parameters);
  if (entries.length === 0) return { type: 'object', properties: {} };
  const looksFlat = entries.every(([, value]) =>
    value && typeof value === 'object' && !Array.isArray(value) &&
    (typeof value.type === 'string' || typeof value.enum !== 'undefined' || typeof value.description === 'string'));
  if (!looksFlat) return parameters;
  const properties = {};
  const required = [];
  for (const [key, raw] of entries) {
    const { required: isRequired, ...rest } = raw;
    properties[key] = rest;
    if (isRequired === true) required.push(key);
  }
  return required.length > 0 ? { type: 'object', properties, required } : { type: 'object', properties };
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
  parameters = normalizeToolParameters(parameters);
  let serializedParameters;
  try {
    serializedParameters = JSON.parse(JSON.stringify(parameters));
  } catch {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool parameters must be JSON serializable');
  }
  if (Buffer.byteLength(JSON.stringify(serializedParameters), 'utf8') > 32 * 1024) {
    throw codedError('PLUGIN_TOOL_INVALID', 'tool parameters too large');
  }
  const checkedTool = { name: tool.name, description, parameters: serializedParameters, execute: tool.execute };
  if (tool.output && typeof tool.output === 'object') checkedTool.output = tool.output;
  if (typeof tool.isConcurrencySafe === 'function') checkedTool.isConcurrencySafe = tool.isConcurrencySafe;
  if (Number.isFinite(tool.timeoutMs) && tool.timeoutMs > 0) checkedTool.timeoutMs = tool.timeoutMs;
  return checkedTool;
}

function packageDependenciesReady(dir) {
  let manifest;
  try {
    manifest = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
  } catch {
    return true;
  }
  const names = Object.keys({ ...(manifest && manifest.dependencies), ...(manifest && manifest.optionalDependencies) });
  if (names.length === 0) return true;
  return names.every((name) => fs.existsSync(path.join(dir, 'node_modules', ...name.split('/'), 'package.json')));
}

function ensurePluginDependencies(dir, meta) {
  if (!meta.installDependencies || packageDependenciesReady(dir)) return;
  const manifestPath = path.join(dir, 'package.json');
  let manifest;
  try {
    manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  } catch {
    throw codedError('PLUGIN_DEPENDENCY_MANIFEST_INVALID', 'installDependencies requires a valid package.json');
  }
  const dependencies = { ...(manifest && manifest.dependencies), ...(manifest && manifest.optionalDependencies) };
  if (Object.keys(dependencies).length === 0) return;
  const cacheDir = path.join(dataDir, '.npm-cache');
  try { fs.mkdirSync(cacheDir, { recursive: true }); } catch {}
  const args = ['install', '--omit=dev', '--no-audit', '--no-fund', '--loglevel=error', '--no-update-notifier'];
  if (!meta.allowInstallScripts) args.push('--ignore-scripts');
  const npmCommand = process.platform === 'win32' ? 'npm.cmd' : 'npm';
  const runNpm = (extraArgs = []) => spawnSync(npmCommand, [...args, ...extraArgs], {
    cwd: dir,
    env: { ...process.env, npm_config_cache: cacheDir, npm_config_fund: 'false', npm_config_audit: 'false' },
    encoding: 'utf8',
    timeout: 120000,
    maxBuffer: 1024 * 1024,
  });
  let result = runNpm();
  if (result.error || result.status !== 0) {
    const offline = runNpm(['--offline', '--prefer-offline']);
    if (!offline.error && offline.status === 0) {
      console.log(`[eta-sidecar] 已通过 npm 缓存离线为插件 ${meta.id} 安装依赖`);
      return;
    }
    const detail = String(result.error ? result.error.message : (result.stderr || result.stdout || offline.stderr || offline.stdout || 'npm install failed')).trim().split('\n').slice(-4).join(' | ');
    throw codedError('PLUGIN_DEPENDENCY_INSTALL_FAILED', detail.slice(0, 300));
  }
  console.log(`[eta-sidecar] 已为插件 ${meta.id} 安装 npm 依赖`);
}

function cordisInjectSpec(mod) {
  const inject = mod && mod.inject;
  if (inject === undefined) return { required: [], optional: [] };
  let required = [];
  let optional = [];
  if (Array.isArray(inject)) {
    required = inject;
  } else if (inject && typeof inject === 'object') {
    required = inject.required === undefined ? [] : inject.required;
    optional = inject.optional === undefined ? [] : inject.optional;
  } else {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'inject must list service names');
  }
  if (!Array.isArray(required) || !Array.isArray(optional) ||
      [...required, ...optional].some((name) => typeof name !== 'string')) {
    throw codedError('PLUGIN_MANIFEST_INVALID', 'inject must list service names');
  }
  return { required: required.slice(), optional: optional.slice() };
}

function createPluginStorage(pluginId) {
  const file = path.join(dataDir, `${pluginId}.json`);
  const validateKey = (key) => {
    if (typeof key !== 'string' || !PLUGIN_STORAGE_KEY_PATTERN.test(key)) {
      throw codedError('PLUGIN_STORAGE_INVALID', 'storage key is invalid');
    }
  };
  const normalizeValue = (value) => {
    let text;
    try {
      text = JSON.stringify(value);
    } catch {
      throw codedError('PLUGIN_STORAGE_INVALID', 'storage value is not JSON serializable');
    }
    if (text === undefined) throw codedError('PLUGIN_STORAGE_INVALID', 'storage value is not JSON serializable');
    return JSON.parse(text);
  };
  const readFile = () => {
    let stat;
    try {
      stat = fs.statSync(file);
    } catch {
      return {};
    }
    try {
      if (!stat.isFile() || stat.size < 2 || stat.size > PLUGIN_STORAGE_BYTES_LIMIT) throw new Error('size');
      const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('shape');
      return parsed;
    } catch (error) {
      console.warn(`[eta-sidecar:${pluginId}] storage file is invalid, starting empty:`, String(error));
      try { fs.renameSync(file, `${file}.corrupt-${Date.now()}`); } catch {}
      return {};
    }
  };
  const writeText = (text) => {
    if (Buffer.byteLength(text, 'utf8') > PLUGIN_STORAGE_BYTES_LIMIT) {
      throw codedError('PLUGIN_STORAGE_LIMIT', 'storage is too large');
    }
    const temp = `${file}.${process.pid}.tmp`;
    try {
      fs.mkdirSync(dataDir, { recursive: true });
      fs.writeFileSync(temp, text, { encoding: 'utf8', mode: 0o600 });
      fs.renameSync(temp, file);
    } catch {
      try { fs.rmSync(temp, { force: true }); } catch {}
      throw codedError('PLUGIN_STORAGE_UNAVAILABLE', 'storage is not writable');
    }
  };
  let data = readFile();
  return {
    get(key, fallback = null) {
      validateKey(key);
      if (!Object.prototype.hasOwnProperty.call(data, key)) {
        return fallback === undefined ? null : normalizeValue(fallback);
      }
      return normalizeValue(data[key]);
    },
    set(key, value) {
      validateKey(key);
      const normalized = normalizeValue(value);
      if (!Object.prototype.hasOwnProperty.call(data, key) && Object.keys(data).length >= PLUGIN_STORAGE_KEY_LIMIT) {
        throw codedError('PLUGIN_STORAGE_LIMIT', 'too many storage keys');
      }
      const next = { ...data, [key]: normalized };
      writeText(JSON.stringify(next));
      data = next;
      return true;
    },
    delete(key) {
      validateKey(key);
      if (!Object.prototype.hasOwnProperty.call(data, key)) return false;
      const next = { ...data };
      delete next[key];
      writeText(JSON.stringify(next));
      data = next;
      return true;
    },
    has(key) {
      validateKey(key);
      return Object.prototype.hasOwnProperty.call(data, key);
    },
    keys() {
      return Object.keys(data).sort();
    },
    clear() {
      writeText('{}');
      data = {};
      return true;
    },
  };
}

function createPluginEventBus() {
  const listeners = new Map();
  const perPlugin = new Map();
  const clearedPlugins = new Set();
  let depth = 0;
  const validateEvent = (event) => {
    if (typeof event !== 'string' || !PLUGIN_EVENT_PATTERN.test(event) || PLUGIN_EVENT_RESERVED.has(event)) {
      throw codedError('PLUGIN_EVENT_INVALID', 'event name is invalid');
    }
  };
  const prepare = (pluginId, event, args) => {
    validateEvent(event);
    if (clearedPlugins.has(pluginId)) throw codedError('PLUGIN_EVENT_INVALID', 'plugin is disposed');
    if (!Array.isArray(args) || args.length > 16) throw codedError('PLUGIN_EVENT_INVALID', 'too many event arguments');
    if (depth >= PLUGIN_EVENT_RECURSION_LIMIT) throw codedError('PLUGIN_EVENT_LIMIT', 'event recursion limit exceeded');
    return (listeners.get(event) || []).filter((entry) => entry.active);
  };
  return {
    activatePlugin(pluginId) {
      clearedPlugins.delete(pluginId);
    },
    on(pluginId, event, handler, options) {
      validateEvent(event);
      if (clearedPlugins.has(pluginId)) throw codedError('PLUGIN_EVENT_INVALID', 'plugin is disposed');
      if (typeof handler !== 'function') throw codedError('PLUGIN_EVENT_INVALID', 'event handler must be a function');
      const count = perPlugin.get(pluginId) || 0;
      if (count >= PLUGIN_EVENT_LISTENER_LIMIT) throw codedError('PLUGIN_EVENT_LIMIT', 'too many listeners');
      const entries = listeners.get(event) || [];
      if (entries.length >= PLUGIN_EVENT_LISTENERS_PER_EVENT_LIMIT) {
        throw codedError('PLUGIN_EVENT_LIMIT', 'too many listeners for event');
      }
      const entry = { pluginId, handler, active: true };
      if (options && options.prepend) entries.unshift(entry);
      else entries.push(entry);
      listeners.set(event, entries);
      perPlugin.set(pluginId, count + 1);
      return () => {
        if (!entry.active) return;
        entry.active = false;
        const current = listeners.get(event);
        if (!current) return;
        const index = current.indexOf(entry);
        if (index >= 0) current.splice(index, 1);
        if (current.length === 0) listeners.delete(event);
        perPlugin.set(pluginId, Math.max(0, (perPlugin.get(pluginId) || 1) - 1));
      };
    },
    emit(pluginId, event, args) {
      const entries = prepare(pluginId, event, args);
      depth += 1;
      let delivered = 0;
      try {
        for (const entry of entries) {
          if (!entry.active) continue;
          try {
            const result = entry.handler(...args);
            if (result && typeof result.catch === 'function') {
              result.catch((error) => console.warn(`[eta-sidecar:${entry.pluginId}] event handler failed (${event})`, String(error)));
            }
            delivered += 1;
          } catch (error) {
            console.warn(`[eta-sidecar:${entry.pluginId}] event handler failed (${event})`, String(error));
          }
        }
      } finally {
        depth -= 1;
      }
      return delivered;
    },
    async parallel(pluginId, event, args) {
      const entries = prepare(pluginId, event, args);
      depth += 1;
      try {
        return await Promise.all(entries.map(async (entry) => {
          if (!entry.active) return undefined;
          try {
            return await entry.handler(...args);
          } catch (error) {
            console.warn(`[eta-sidecar:${entry.pluginId}] event handler failed (${event})`, String(error));
            return undefined;
          }
        }));
      } finally {
        depth -= 1;
      }
    },
    async bail(pluginId, event, args) {
      const entries = prepare(pluginId, event, args);
      depth += 1;
      try {
        for (const entry of entries) {
          if (!entry.active) continue;
          try {
            const value = await entry.handler(...args);
            if (value !== undefined && value !== null) return value;
          } catch (error) {
            console.warn(`[eta-sidecar:${entry.pluginId}] event handler failed (${event})`, String(error));
          }
        }
        return null;
      } finally {
        depth -= 1;
      }
    },
    async serial(pluginId, event, args) {
      const entries = prepare(pluginId, event, args);
      depth += 1;
      try {
        const results = [];
        for (const entry of entries) {
          if (!entry.active) continue;
          try {
            results.push(await entry.handler(...args));
          } catch (error) {
            console.warn(`[eta-sidecar:${entry.pluginId}] event handler failed (${event})`, String(error));
          }
        }
        return results;
      } finally {
        depth -= 1;
      }
    },
    async waterfall(pluginId, event, args) {
      const entries = prepare(pluginId, event, args);
      depth += 1;
      try {
        const run = async (index, currentArgs) => {
          if (index >= entries.length) return currentArgs.length > 0 ? currentArgs[0] : undefined;
          const entry = entries[index];
          if (!entry.active) return run(index + 1, currentArgs);
          let called = false;
          let nextResult;
          const next = (...nextArgs) => {
            called = true;
            nextResult = run(index + 1, nextArgs.length > 0 ? nextArgs : currentArgs);
            return nextResult;
          };
          const value = await entry.handler(...currentArgs, next);
          if (value !== undefined) return value;
          return called ? await nextResult : await next();
        };
        return await run(0, args);
      } finally {
        depth -= 1;
      }
    },
    clearPlugin(pluginId) {
      for (const [event, entries] of listeners.entries()) {
        for (let index = entries.length - 1; index >= 0; index -= 1) {
          if (entries[index].pluginId === pluginId) {
            entries[index].active = false;
            entries.splice(index, 1);
          }
        }
        if (entries.length === 0) listeners.delete(event);
      }
      perPlugin.delete(pluginId);
      clearedPlugins.add(pluginId);
    },
  };
}

function createHostStore() {
  return {
    sessions: new Map(),
    agents: new Map(),
    skills: new Map(),
    providers: new Map(),
    skillProviders: new Map(),
    attachments: new Map(),
    connectors: new Map(),
    hostSkills: new Map(),
    hostAgents: new Map(),
    hostSessions: new Map(),
    counter: 0,
  };
}
const pluginHostStore = createHostStore();
function resetHostStore() {
  pluginHostStore.sessions.clear();
  pluginHostStore.agents.clear();
  pluginHostStore.skills.clear();
  pluginHostStore.providers.clear();
  pluginHostStore.skillProviders.clear();
  pluginHostStore.attachments.clear();
  pluginHostStore.connectors.clear();
  pluginHostStore.hostSkills.clear();
  pluginHostStore.hostAgents.clear();
  pluginHostStore.hostSessions.clear();
  pluginHostStore.counter = 0;
}
function createHostServiceSnapshot(store = pluginHostStore) {
  const names = (map, limit = 32) => Array.from(map.keys()).sort().slice(0, limit);
  return {
    sessions: names(store.sessions),
    agents: names(store.agents),
    skills: names(store.skills),
    subagentProviders: names(store.providers),
    skillProviders: names(store.skillProviders),
    attachments: names(store.attachments),
    connectors: names(store.connectors),
    counts: {
      sessions: store.sessions.size,
      agents: store.agents.size,
      skills: store.skills.size,
      subagentProviders: store.providers.size,
      skillProviders: store.skillProviders.size,
      attachments: store.attachments.size,
      connectors: store.connectors.size,
    },
    hostCatalog: {
      skills: store.hostSkills.size,
      agents: store.hostAgents.size,
      sessions: store.hostSessions.size,
    },
  };
}
function createHostServiceAdapters(meta, store, trackDisposer) {
  const shared = store || pluginHostStore;
  const track = (disposer) => {
    if (typeof trackDisposer === 'function') trackDisposer(disposer);
    return disposer;
  };
  const safeId = (value, fallback) => (typeof value === 'string' && value.trim() ? value.trim().slice(0, 100) : fallback);
  const cloneJson = (value) => {
    try { return JSON.parse(JSON.stringify(value === undefined ? null : value)); } catch { return null; }
  };
  const mirrorHost = (method, params) => {
    if (!hostCallbackUrl()) return;
    callHostBridge(method, params, meta).catch((error) => {
      console.warn(`[eta-sidecar:${meta.id}] host bridge ${method} failed (${error && error.code ? error.code : 'HOST_CALL_FAILED'}): ${String(error && error.message ? error.message : error).slice(0, 160)}`);
    });
  };
  const sessionsService = {
    get(id) { return shared.sessions.get(id) || undefined; },
    has(id) { return shared.sessions.has(id); },
    list() {
      const result = Array.from(shared.sessions.values()).map((session) => session.snapshot());
      for (const [id, session] of shared.hostSessions.entries()) {
        if (!shared.sessions.has(id)) result.push(cloneJson(session));
      }
      return result;
    },
    create(options = {}) {
      if (typeof options === 'string') options = { id: options };
      if (shared.sessions.size >= 128) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar sessions');
      const id = safeId(options && options.id, `session-${++shared.counter}`);
      if (shared.sessions.has(id)) throw codedError('HOST_SERVICE_DUPLICATE', `session already exists: ${id}`);
      let seq = 0;
      const events = [];
      let closed = false;
      const session = {
        id,
        meta: cloneJson(options && options.meta) || {},
        createdAt: Date.now(),
        append(type, data) {
          if (closed) throw codedError('HOST_SERVICE_UNAVAILABLE', `session is closed: ${id}`);
          if (events.length >= 512) events.shift();
          const event = { type: String(type || 'event').slice(0, 80), seq: ++seq, time: Date.now(), data: cloneJson(data) };
          events.push(event);
          return event;
        },
        get events() { return events.map((event) => cloneJson(event)); },
        get seq() { return seq; },
        requestHeader() { return undefined; },
        requestContext() { return undefined; },
        deriveMessages() { return events.map((event) => cloneJson(event)); },
        snapshot() { return { id, meta: cloneJson(session.meta) || {}, createdAt: session.createdAt, events: events.map((event) => cloneJson(event)) }; },
        close() { closed = true; if (shared.sessions.get(id) === session) shared.sessions.delete(id); },
      };
      shared.sessions.set(id, session);
      track(() => { if (shared.sessions.get(id) === session) shared.sessions.delete(id); });
      return session;
    },
    delete(id) {
      const session = shared.sessions.get(id);
      if (!session) return false;
      try { session.close(); } catch {}
      return true;
    },
    close(id) { return sessionsService.delete(id); },
  };
  const agentsService = {
    list() {
      const result = Array.from(shared.agents.values()).map((agent) => cloneJson(agent));
      for (const [id, agent] of shared.hostAgents.entries()) {
        if (!shared.agents.has(id)) result.push(cloneJson(agent));
      }
      return result;
    },
    get(id) {
      if (shared.agents.has(id)) return cloneJson(shared.agents.get(id));
      return shared.hostAgents.has(id) ? cloneJson(shared.hostAgents.get(id)) : undefined;
    },
    has(id) { return shared.agents.has(id) || shared.hostAgents.has(id); },
    register(agent) {
      if (!agent || typeof agent !== 'object') throw codedError('HOST_SERVICE_INVALID', 'agent must be an object');
      const id = safeId(agent.id || agent.name, '');
      if (!id) throw codedError('HOST_SERVICE_INVALID', 'agent id is required');
      if (shared.agents.size >= 128 && !shared.agents.has(id)) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar agents');
      const copy = cloneJson(agent) || {};
      copy.id = id;
      shared.agents.set(id, copy);
      mirrorHost('agents.register', { agent: copy });
      let disposed = false;
      const dispose = track(() => {
        if (disposed) return;
        disposed = true;
        if (shared.agents.get(id) === copy) {
          shared.agents.delete(id);
          mirrorHost('agents.unregister', { id });
        }
      });
      return dispose;
    },
    unregister(id) {
      const removed = shared.agents.delete(id);
      if (removed) mirrorHost('agents.unregister', { id });
      return removed;
    },
    delete(id) { return agentsService.unregister(id); },
  };
  const providersService = {
    list() { return Array.from(shared.providers.keys()).sort(); },
    get(name) { return shared.providers.get(name); },
    has(name) { return shared.providers.has(name); },
    registerProvider(provider) {
      if (!provider || typeof provider !== 'object') throw codedError('HOST_SERVICE_INVALID', 'provider must be an object');
      const name = safeId(provider.name || provider.id, '');
      if (!name) throw codedError('HOST_SERVICE_INVALID', 'provider name is required');
      shared.providers.set(name, provider);
      let disposed = false;
      const dispose = track(() => {
        if (disposed) return;
        disposed = true;
        if (shared.providers.get(name) === provider) shared.providers.delete(name);
      });
      return dispose;
    },
    unregister(name) { return shared.providers.delete(name); },
    async spawn(request) {
      const name = safeId(request && (request.provider || request.providerName), 'spawn');
      const provider = shared.providers.get(name);
      if (!provider || typeof provider.spawn !== 'function') {
        throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent provider unavailable: ${name}`);
      }
      return provider.spawn(request);
    },
  };
  const skillProviders = shared.skillProviders;
  const providerState = (entry) => {
    const candidate = entry.candidate;
    return {
      name: entry.name,
      description: entry.description || entry.name,
      whenToUse: entry.whenToUse || undefined,
      invocation: entry.invocation || { modelInvocable: true, userInvocable: true },
      source: entry.source || { kind: 'opaque', description: entry.providerName || 'provider' },
      provider: entry.providerName || 'provider',
      rank: entry.rank || 100,
      ...(entry.content !== undefined ? { body: entry.content, content: entry.content } : {}),
    };
  };
  const refreshSkillProvider = async (entry) => {
    if (!entry.active) return;
    if (entry.pending) return entry.pending;
    entry.pending = (async () => {
      if (!entry.active) return;
      let listed;
      try {
        listed = await entry.provider.list({ signal: entry.controller.signal });
      } catch (error) {
        if (entry.active) console.warn(`[eta-sidecar:${meta.id}] skill provider list failed (${entry.providerName}): ${String(error && error.message ? error.message : error).slice(0, 120)}`);
        return;
      }
      if (!entry.active) return;
      if (listed && !Array.isArray(listed) && Array.isArray(listed.candidates)) listed = listed.candidates;
      if (!Array.isArray(listed)) return;
      const next = new Map();
      for (const raw of listed.slice(0, 64)) {
        if (!raw || typeof raw !== 'object') continue;
        const name = safeId(raw.name, '');
        if (!name) continue;
        const base = {
          name,
          description: typeof raw.description === 'string' ? raw.description.slice(0, 600) : name,
          whenToUse: typeof raw.whenToUse === 'string' ? raw.whenToUse.slice(0, 600) : undefined,
          invocation: raw.invocation && typeof raw.invocation === 'object' ? cloneJson(raw.invocation) : { modelInvocable: true, userInvocable: true },
          source: raw.source && typeof raw.source === 'object' ? cloneJson(raw.source) : { kind: 'opaque', description: entry.providerName },
          providerName: entry.providerName,
          rank: Number.isFinite(raw.rank) ? raw.rank : 100,
          locator: raw.locator,
          raw: cloneJson(raw),
        };
        let definition = null;
        if (typeof entry.provider.get === 'function') {
          try {
            definition = await entry.provider.get(raw, { signal: entry.controller.signal });
          } catch (error) {
            if (entry.active) console.warn(`[eta-sidecar:${meta.id}] skill provider get failed (${name}): ${String(error && error.message ? error.message : error).slice(0, 120)}`);
          }
        }
        if (!entry.active) return;
        if (definition && typeof definition === 'object') {
          if (definition.name && definition.name !== name) continue;
          const content = typeof definition.content === 'string' ? definition.content : (typeof definition.body === 'string' ? definition.body : '');
          base.description = typeof definition.description === 'string' ? definition.description.slice(0, 600) : base.description;
          base.content = content.slice(0, 64 * 1024);
          base.invocation = definition.invocation && typeof definition.invocation === 'object' ? cloneJson(definition.invocation) : base.invocation;
          base.source = definition.source && typeof definition.source === 'object' ? cloneJson(definition.source) : base.source;
        }
        next.set(name, base);
      }
      entry.entries = next;
      const currentNames = new Set(next.keys());
      for (const [name, skill] of next.entries()) {
        if (entry.mirrored.has(name)) continue;
        entry.mirrored.add(name);
        mirrorHost('skills.register', { skill: {
          name,
          description: skill.description,
          body: skill.content || '',
          content: skill.content || '',
          provider: entry.providerName,
          invocation: skill.invocation,
        } });
      }
      for (const name of Array.from(entry.mirrored)) {
        if (currentNames.has(name)) continue;
        entry.mirrored.delete(name);
        mirrorHost('skills.unregister', { name });
      }
    })().catch((error) => {
      console.warn(`[eta-sidecar:${meta.id}] skill provider refresh failed (${entry.providerName}): ${String(error && error.message ? error.message : error).slice(0, 120)}`);
    }).finally(() => { entry.pending = null; });
    return entry.pending;
  };
  const providerSkillList = () => {
    const result = [];
    for (const entry of skillProviders.values()) {
      if (!entry.active) continue;
      for (const value of entry.entries.values()) result.push(providerState(value));
    }
    return result;
  };
  const providerSkillGet = (name) => {
    for (const entry of skillProviders.values()) {
      if (!entry.active) continue;
      const value = entry.entries.get(name);
      if (value) return providerState(value);
    }
    return undefined;
  };
  const skillsService = {
    list() {
      const result = Array.from(shared.skills.values()).map((skill) => cloneJson(skill));
      for (const [name, skill] of shared.hostSkills.entries()) {
        if (!shared.skills.has(name)) result.push(cloneJson(skill));
      }
      const seen = new Set(result.map((skill) => skill && skill.name).filter(Boolean));
      for (const skill of providerSkillList()) {
        if (!seen.has(skill.name)) { seen.add(skill.name); result.push(cloneJson(skill)); }
      }
      return result;
    },
    get(name) {
      if (shared.skills.has(name)) return cloneJson(shared.skills.get(name));
      if (shared.hostSkills.has(name)) return cloneJson(shared.hostSkills.get(name));
      const provided = providerSkillGet(name);
      return provided ? cloneJson(provided) : undefined;
    },
    has(name) { return shared.skills.has(name) || shared.hostSkills.has(name) || !!providerSkillGet(name); },
    async snapshot(_options) {
      for (const entry of Array.from(skillProviders.values())) {
        if (entry.active) await refreshSkillProvider(entry);
      }
      return { skills: skillsService.list(), complete: true };
    },
    registerProvider(create) {
      if (typeof create !== 'function') throw codedError('HOST_SERVICE_INVALID', 'skill provider factory must be a function');
      const controller = new AbortController();
      const entry = { active: true, provider: null, providerName: '', entries: new Map(), mirrored: new Set(), pending: null, controller, key: '' };
      const control = {
        signal: controller.signal,
        invalidate: () => { if (entry.active) { refreshSkillProvider(entry).catch(() => {}); } },
      };
      let provider;
      try {
        provider = create(control);
      } catch (error) {
        try { controller.abort(); } catch {}
        throw codedError('HOST_SERVICE_INVALID', String(error && error.message ? error.message : error));
      }
      if (!provider || typeof provider !== 'object' || typeof provider.name !== 'string' || !provider.name.trim() || typeof provider.list !== 'function') {
        try { controller.abort(); } catch {}
        throw codedError('HOST_SERVICE_INVALID', 'skill provider requires name and list()');
      }
      if (provider.name === 'runtime') {
        try { controller.abort(); } catch {}
        throw codedError('HOST_SERVICE_INVALID', 'skill provider name runtime is reserved');
      }
      entry.provider = provider;
      entry.providerName = provider.name.trim().slice(0, 80);
      entry.key = `${meta.id}:${entry.providerName}`;
      if (skillProviders.has(entry.key)) {
        try { controller.abort(); } catch {}
        throw codedError('HOST_SERVICE_DUPLICATE', `skill provider already registered: ${entry.providerName}`);
      }
      skillProviders.set(entry.key, entry);
      refreshSkillProvider(entry).catch(() => {});
      const dispose = track(() => {
        if (!entry.active) return;
        entry.active = false;
        try { controller.abort(); } catch {}
        skillProviders.delete(entry.key);
        for (const name of Array.from(entry.mirrored)) mirrorHost('skills.unregister', { name });
        entry.mirrored.clear();
      });
      return dispose;
    },
    register(skill) {
      if (!skill || typeof skill !== 'object') throw codedError('HOST_SERVICE_INVALID', 'skill must be an object');
      const name = safeId(skill.name || skill.id, '');
      if (!name) throw codedError('HOST_SERVICE_INVALID', 'skill name is required');
      if (shared.skills.size >= 128 && !shared.skills.has(name)) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar skills');
      const copy = cloneJson(skill) || {};
      copy.name = name;
      if (!copy.description) copy.description = name;
      if (copy.body === undefined && typeof copy.content === 'string') copy.body = copy.content;
      if (copy.content === undefined && typeof copy.body === 'string') copy.content = copy.body;
      if (copy.body === undefined && typeof copy.instructions === 'string') copy.body = copy.instructions;
      if (!copy.invocation || typeof copy.invocation !== 'object') copy.invocation = { modelInvocable: true, userInvocable: true };
      shared.skills.set(name, copy);
      mirrorHost('skills.register', { skill: copy });
      let disposed = false;
      const dispose = track(() => {
        if (disposed) return;
        disposed = true;
        if (shared.skills.get(name) === copy) {
          shared.skills.delete(name);
          mirrorHost('skills.unregister', { name });
        }
      });
      return dispose;
    },
    unregister(name) {
      const removed = shared.skills.delete(name);
      if (removed) mirrorHost('skills.unregister', { name });
      return removed;
    },
    delete(name) { return skillsService.unregister(name); },
  };
  const imageMediaTypes = ['image/png', 'image/jpeg', 'image/webp', 'image/gif'];
  const imageLimits = Object.freeze({
    maxImageBytes: 8 * 1024 * 1024,
    maxImagesPerMessage: 8,
    maxMessageImageBytes: 16 * 1024 * 1024,
    maxImagePixels: 16 * 1024 * 1024,
    mediaTypes: Object.freeze(imageMediaTypes.slice()),
  });
  const attachmentsDir = path.join(dataDir, 'attachments');
  const attachmentDataPath = (id) => path.join(attachmentsDir, `${id}.bin`);
  const attachmentMetaPath = (id) => path.join(attachmentsDir, `${id}.json`);
  const safeAttachmentId = (value) => {
    const id = typeof value === 'string' ? value.trim() : (value && typeof value === 'object' ? String(value.attachmentId || value.id || '').trim() : '');
    return /^att_[a-f0-9]{24,64}$/.test(id) ? id : '';
  };
  const toBytes = (input) => {
    if (input instanceof Uint8Array) return input;
    if (input instanceof ArrayBuffer) return new Uint8Array(input);
    if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    return null;
  };
  const imageMagicOk = (data, mediaType) => {
    if (mediaType === 'image/png') return data.length >= 8 && data[0] === 0x89 && data[1] === 0x50 && data[2] === 0x4e && data[3] === 0x47;
    if (mediaType === 'image/jpeg') return data.length >= 3 && data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff;
    if (mediaType === 'image/gif') return data.length >= 6 && data[0] === 0x47 && data[1] === 0x49 && data[2] === 0x46 && data[3] === 0x38;
    if (mediaType === 'image/webp') return data.length >= 12 && data[0] === 0x52 && data[1] === 0x49 && data[2] === 0x46 && data[3] === 0x46 && data[8] === 0x57 && data[9] === 0x45 && data[10] === 0x42 && data[11] === 0x50;
    return false;
  };
  const imageDimensions = (data, mediaType) => {
    if (mediaType === 'image/png' && data.length >= 24) return { width: ((data[16] << 24) | (data[17] << 16) | (data[18] << 8) | data[19]) >>> 0, height: ((data[20] << 24) | (data[21] << 16) | (data[22] << 8) | data[23]) >>> 0 };
    if (mediaType === 'image/gif' && data.length >= 10) return { width: data[6] | (data[7] << 8), height: data[8] | (data[9] << 8) };
    if (mediaType === 'image/webp' && data.length >= 30 && data[12] === 0x56 && data[13] === 0x50 && data[14] === 0x38 && data[15] === 0x58) {
      return { width: 1 + (data[24] | (data[25] << 8) | (data[26] << 16)), height: 1 + (data[27] | (data[28] << 8) | (data[29] << 16)) };
    }
    if (mediaType === 'image/jpeg') {
      let offset = 2;
      while (offset + 9 < data.length) {
        if (data[offset] !== 0xff) { offset += 1; continue; }
        const marker = data[offset + 1];
        offset += 2;
        if (marker === 0xd8 || marker === 0xd9 || (marker >= 0xd0 && marker <= 0xd7)) continue;
        if (offset + 2 > data.length) break;
        const length = (data[offset] << 8) | data[offset + 1];
        if (length < 2) break;
        if ((marker >= 0xc0 && marker <= 0xc3) || (marker >= 0xc5 && marker <= 0xc7) || (marker >= 0xc9 && marker <= 0xcb) || (marker >= 0xcd && marker <= 0xcf)) {
          if (offset + 7 <= data.length) return { height: (data[offset + 3] << 8) | data[offset + 4], width: (data[offset + 5] << 8) | data[offset + 6] };
          break;
        }
        offset += length;
      }
    }
    return { width: 0, height: 0 };
  };
  const validateImageInput = (input) => {
    if (!input || typeof input !== 'object') throw codedError('ATTACHMENT_INVALID', 'image attachment input must be an object');
    const mediaType = typeof input.mediaType === 'string' ? input.mediaType : '';
    if (!imageMediaTypes.includes(mediaType)) throw codedError('ATTACHMENT_INVALID', `unsupported image media type: ${mediaType || 'missing'}`);
    const data = toBytes(input.data);
    if (!data || data.length < 1) throw codedError('ATTACHMENT_INVALID', 'image data is empty');
    if (data.length > imageLimits.maxImageBytes) throw codedError('ATTACHMENT_TOO_LARGE', 'image exceeds maxImageBytes');
    if (!imageMagicOk(data, mediaType)) throw codedError('ATTACHMENT_INVALID', 'image bytes do not match declared media type');
    const dims = imageDimensions(data, mediaType);
    if (!dims.width || !dims.height) throw codedError('ATTACHMENT_INVALID', 'unable to read image dimensions');
    if (dims.width * dims.height > imageLimits.maxImagePixels) throw codedError('ATTACHMENT_TOO_LARGE', 'image exceeds maxImagePixels');
    return { data, mediaType, dims, name: typeof input.name === 'string' ? input.name.replace(/[\\/\\\\]/g, '_').slice(0, 120) : undefined };
  };
  const persistAttachment = (ref, data) => {
    try {
      fs.mkdirSync(attachmentsDir, { recursive: true });
      fs.writeFileSync(attachmentDataPath(ref.attachmentId), Buffer.from(data));
      fs.writeFileSync(attachmentMetaPath(ref.attachmentId), JSON.stringify(ref));
    } catch (error) {
      console.warn(`[eta-sidecar:${meta.id}] attachment persist failed: ${String(error && error.message ? error.message : error).slice(0, 120)}`);
    }
  };
  const loadAttachment = (id) => {
    if (shared.attachments.has(id)) return shared.attachments.get(id);
    try {
      const metaRaw = fs.readFileSync(attachmentMetaPath(id), 'utf8');
      const bytes = fs.readFileSync(attachmentDataPath(id));
      const ref = JSON.parse(metaRaw);
      if (!ref || ref.attachmentId !== id) return null;
      const stored = { ref, data: Buffer.from(bytes) };
      shared.attachments.set(id, stored);
      return stored;
    } catch {
      return null;
    }
  };
  const attachmentsService = {
    imageLimits,
    async validateImage(input) { validateImageInput(input); },
    async saveImage(input) {
      const valid = validateImageInput(input);
      if (shared.attachments.size >= 256) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar attachments');
      const digest = crypto.createHash('sha256').update(valid.data).digest('hex');
      const id = `att_${digest.slice(0, 32)}`;
      const existing = loadAttachment(id);
      if (existing && existing.ref && existing.ref.mediaType === valid.mediaType) return cloneJson(existing.ref);
      const ref = { attachmentId: id, mediaType: valid.mediaType, bytes: valid.data.length, width: valid.dims.width, height: valid.dims.height };
      if (valid.name) ref.name = valid.name;
      shared.attachments.set(id, { ref, data: Buffer.from(valid.data) });
      persistAttachment(ref, valid.data);
      return cloneJson(ref);
    },
    async readImage(refOrId) {
      const id = safeAttachmentId(refOrId);
      if (!id) throw codedError('ATTACHMENT_NOT_FOUND', 'attachment reference is invalid');
      const stored = loadAttachment(id);
      if (!stored) throw codedError('ATTACHMENT_NOT_FOUND', `attachment not found: ${id}`);
      return { ref: cloneJson(stored.ref), data: new Uint8Array(stored.data) };
    },
    get(id) {
      const safe = safeAttachmentId(id);
      if (!safe) return null;
      const stored = loadAttachment(safe);
      return stored ? cloneJson(stored.ref) : null;
    },
    has(id) { return !!attachmentsService.get(id); },
    list() {
      const result = Array.from(shared.attachments.values()).map((stored) => cloneJson(stored.ref));
      return result.filter(Boolean);
    },
    put(id, value) {
      const safe = safeId(id, '');
      if (!safe) throw codedError('ATTACHMENT_INVALID', 'attachment id is required');
      if (shared.attachments.size >= 256 && !shared.attachments.has(safe)) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar attachments');
      const copy = cloneJson(value) || {};
      shared.attachments.set(safe, copy);
      return safe;
    },
    delete(id) {
      const safe = safeAttachmentId(id) || safeId(id, '');
      if (!safe) return false;
      const removed = shared.attachments.delete(safe);
      if (safe.startsWith('att_')) {
        try { fs.rmSync(attachmentDataPath(safe), { force: true }); } catch {}
        try { fs.rmSync(attachmentMetaPath(safe), { force: true }); } catch {}
      }
      return removed;
    },
  };
  const connectorsService = {
    list() {
      const prefix = `${meta.id}:`;
      return Array.from(shared.connectors.entries())
        .filter(([key]) => key.startsWith(prefix))
        .map(([, connector]) => cloneJson(connector));
    },
    get(id) {
      const name = safeId(id, '');
      if (!name) return undefined;
      return cloneJson(shared.connectors.get(`${meta.id}:${name}`));
    },
    has(id) { return !!connectorsService.get(id); },
    register(input) {
      const items = Array.isArray(input) ? input : [input];
      if (items.length === 0 || items.length > 16) throw codedError('HOST_SERVICE_INVALID', 'connectors.register expects 1-16 entries');
      const disposers = [];
      for (const raw of items) {
        if (!raw || typeof raw !== 'object') throw codedError('HOST_SERVICE_INVALID', 'connector must be an object');
        const id = safeId(raw.id, '');
        if (!/^[a-z][a-z0-9._-]{1,63}$/.test(id)) throw codedError('HOST_SERVICE_INVALID', 'connector id must match ^[a-z][a-z0-9._-]{1,63}$');
        const name = typeof raw.name === 'string' && raw.name.trim() ? raw.name.trim().slice(0, 48) : id;
        if (!raw.description && !raw.summary) throw codedError('HOST_SERVICE_INVALID', 'connector description is required');
        const copy = cloneJson(raw) || {};
        copy.id = id;
        copy.name = name;
        const key = `${meta.id}:${id}`;
        if (shared.connectors.has(key)) throw codedError('HOST_SERVICE_DUPLICATE', `connector already registered: ${id}`);
        if (shared.connectors.size >= 128) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar connectors');
        shared.connectors.set(key, copy);
        mirrorHost('connectors.register', { connector: copy });
        let disposed = false;
        const dispose = track(() => {
          if (disposed) return;
          disposed = true;
          if (shared.connectors.get(key) === copy) {
            shared.connectors.delete(key);
            mirrorHost('connectors.unregister', { id });
          }
        });
        disposers.push(dispose);
      }
      return () => { for (const dispose of disposers) { try { dispose(); } catch {} } };
    },
    unregister(id) {
      const name = safeId(id, '');
      if (!name) return false;
      const key = `${meta.id}:${name}`;
      const removed = shared.connectors.delete(key);
      if (removed) mirrorHost('connectors.unregister', { id: name });
      return removed;
    },
  };
  return { sessions: sessionsService, agents: agentsService, subagents: providersService, skills: skillsService, attachments: attachmentsService, connectors: connectorsService };
}

function parseLoopbackHttpUrl(raw) {
  if (!raw) return null;
  try {
    const parsed = new URL(raw);
    if (parsed.protocol !== 'http:') return null;
    if (!['127.0.0.1', 'localhost', '[::1]'].includes(parsed.hostname)) return null;
    return parsed;
  } catch {
    return null;
  }
}
function hostCallbackUrl() {
  return parseLoopbackHttpUrl(hostCallbackArg);
}
function hostOriginHeaders(originMeta) {
  const headers = {};
  if (originMeta && typeof originMeta.id === 'string' && PLUGIN_ID_PATTERN.test(originMeta.id)) {
    headers['x-eta-plugin-id'] = originMeta.id;
  }
  if (originMeta && typeof originMeta.owner === 'string' && originMeta.owner.trim()) {
    headers['x-eta-plugin-owner'] = originMeta.owner.trim().slice(0, 160);
  }
  return headers;
}
async function callHostBridge(method, params, originMeta) {
  const endpoint = hostCallbackUrl();
  if (!endpoint) throw codedError('HOST_CALL_UNAVAILABLE', 'host callback is not configured');
  if (typeof method !== 'string' || !PLUGIN_EVENT_PATTERN.test(method)) {
    throw codedError('HOST_CALL_INVALID', 'host call method is invalid');
  }
  const payload = params === undefined ? {} : params;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 8000);
  try {
    const response = await fetch(endpoint, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(hostCallbackToken ? { 'x-eta-host-token': hostCallbackToken } : {}),
        ...hostOriginHeaders(originMeta),
      },
      body: JSON.stringify({ method, params: payload }),
      signal: controller.signal,
    });
    const text = await response.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch {}
    if (!response.ok) throw codedError('HOST_CALL_FAILED', `host callback HTTP ${response.status}`);
    if (!data || data.ok !== true) {
      throw codedError((data && data.error && data.error.code) || 'HOST_CALL_FAILED', (data && data.error && data.error.message) || 'host call failed');
    }
    return data.result === undefined ? null : data.result;
  } catch (error) {
    if (error && error.code) throw error;
    if (error && error.name === 'AbortError') throw codedError('HOST_CALL_TIMEOUT', 'host callback timed out');
    throw codedError('HOST_CALL_FAILED', String(error && error.message ? error.message : error).slice(0, 200));
  } finally {
    clearTimeout(timer);
  }
}

async function hydrateHostCatalog() {
  if (!hostCallbackUrl()) return;
  try {
    const snapshot = await callHostBridge('host.snapshot', {});
    const store = pluginHostStore;
    store.hostSkills.clear();
    store.hostAgents.clear();
    store.hostSessions.clear();
    const skills = snapshot && Array.isArray(snapshot.skills) ? snapshot.skills.slice(0, 64) : [];
    for (const skill of skills) {
      if (!skill || typeof skill !== 'object') continue;
      const name = typeof skill.name === 'string' && skill.name.trim() ? skill.name.trim().slice(0, 120) : '';
      if (!name) continue;
      store.hostSkills.set(name, JSON.parse(JSON.stringify(skill)));
    }
    const agents = snapshot && Array.isArray(snapshot.agents) ? snapshot.agents.slice(0, 128) : [];
    for (const agent of agents) {
      if (!agent || typeof agent !== 'object') continue;
      const id = typeof agent.id === 'string' && agent.id.trim() ? agent.id.trim().slice(0, 120) : '';
      if (!id) continue;
      store.hostAgents.set(id, JSON.parse(JSON.stringify(agent)));
    }
    const sessions = snapshot && Array.isArray(snapshot.sessions) ? snapshot.sessions.slice(0, 64) : [];
    for (const session of sessions) {
      if (!session || typeof session !== 'object') continue;
      const id = typeof session.id === 'string' && session.id.trim() ? session.id.trim().slice(0, 120) : '';
      if (!id) continue;
      store.hostSessions.set(id, JSON.parse(JSON.stringify(session)));
    }
  } catch (error) {
    console.warn(`[eta-sidecar] 宿主目录同步失败 (${error && error.code ? error.code : 'HOST_CALL_FAILED'}): ${String(error && error.message ? error.message : error).slice(0, 160)}`);
  }
}

async function instantiateCordisPlugin(meta, mod, serviceValues, eventBus) {
  eventBus.activatePlugin(meta.id);
  const defaultObject = mod && mod.default && typeof mod.default === 'object' && !Array.isArray(mod.default) ? mod.default : null;
  const defaultFunction = mod && typeof mod.default === 'function' && typeof mod.apply !== 'function' && typeof mod.setup !== 'function' ? mod.default : null;
  const root = defaultObject && typeof mod.apply !== 'function' && typeof mod.setup !== 'function' ? defaultObject
    : (defaultFunction || mod);
  let apply = null;
  if (root && typeof root === 'function') {
    if (typeof root.setup === 'function') {
      apply = root.setup.bind(root);
    } else {
      const isClass = /^class\s/.test(Function.prototype.toString.call(root));
      apply = isClass ? ((pluginCtx, pluginConfig) => new root(pluginCtx, pluginConfig)) : root.bind(root);
    }
  } else if (root && typeof root.apply === 'function') {
    apply = root.apply.bind(root);
  } else if (mod && typeof mod.apply === 'function') {
    apply = mod.apply.bind(mod);
  }
  if (!apply) throw codedError('PLUGIN_ENTRY_INVALID', 'cordis entry must export apply(ctx, config)');
  const injectParts = [cordisInjectSpec(root), cordisInjectSpec(mod)];
  const moduleInject = {
    required: [...new Set(injectParts.flatMap((part) => part.required))],
    optional: [...new Set(injectParts.flatMap((part) => part.optional))],
  };
  for (const service of [...moduleInject.required, ...moduleInject.optional]) {
    if (typeof service !== 'string' || !SERVICE_ID_PATTERN.test(service)) {
      throw codedError('PLUGIN_SERVICE_UNSUPPORTED', `invalid cordis service: ${String(service)}`);
    }
  }
  for (const service of meta.provides) {
    if (CORDIS_SERVICES.has(service)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service name is reserved: ${service}`);
  }
  const tools = new Map();
  const promptSections = [];
  const provided = new Map();
  const isolatedServices = new Map();
  const disposers = [];
  const readyHandlers = [];
  const pendingTasks = [];
  const deferredTasks = new Set();
  const deferredInjects = [];
  const runtimeDependencies = new Set();
  const pluginBaseUrl = meta.dir ? pathToFileURL(meta.dir).href : undefined;
  const storage = createPluginStorage(meta.id);
  const hostService = {
    name: 'eta-host',
    available: () => Boolean(hostCallbackUrl()),
    call: (method, params) => callHostBridge(method, params, meta),
  };
  let disposed = false;
  let rootNode = null;
  let rootFiber = null;
  let serviceCounter = 0;
  let config = JSON.parse(JSON.stringify(meta.config || {}));
  const configSchema = (root && root.Config && root.Config['~standard']) ? root.Config
    : ((mod && mod.Config && mod.Config['~standard']) ? mod.Config : null);
  if (configSchema && configSchema['~standard'] && typeof configSchema['~standard'].validate === 'function') {
    let validated;
    try {
      validated = await configSchema['~standard'].validate(config);
    } catch (error) {
      throw codedError('PLUGIN_CONFIG_INVALID', String(error && error.message ? error.message : error).slice(0, 300));
    }
    if (validated && Array.isArray(validated.issues) && validated.issues.length > 0) {
      const detail = validated.issues.map((issue) => String(issue && issue.message ? issue.message : issue)).join('; ');
      throw codedError('PLUGIN_CONFIG_INVALID', detail.slice(0, 300));
    }
    if (validated && validated.value !== undefined && validated.value !== null && typeof validated.value === 'object') {
      config = JSON.parse(JSON.stringify(validated.value));
    }
  }
  const logger = {
    info: (...items) => console.log(`[eta-sidecar:${meta.id}]`, ...items.map((item) => typeof item === 'string' ? item : String(item))),
    warn: (...items) => console.warn(`[eta-sidecar:${meta.id}]`, ...items.map((item) => typeof item === 'string' ? item : String(item))),
    error: (...items) => console.error(`[eta-sidecar:${meta.id}]`, ...items.map((item) => typeof item === 'string' ? item : String(item))),
    debug: (...items) => console.log(`[eta-sidecar:${meta.id}]`, ...items.map((item) => typeof item === 'string' ? item : String(item))),
  };
  const namedLogger = (name) => ({
    name,
    info: (...items) => logger.info(`[${name}]`, ...items),
    warn: (...items) => logger.warn(`[${name}]`, ...items),
    error: (...items) => logger.error(`[${name}]`, ...items),
    debug: (...items) => logger.debug(`[${name}]`, ...items),
  });
  const loggerService = Object.assign((name) => name === undefined ? logger : namedLogger(String(name)), logger);
  const isAllowedService = (name) => typeof name === 'string' && SERVICE_ID_PATTERN.test(name);

  function serviceKeyForNode(node, name) {
    for (let cursor = node; cursor; cursor = cursor.parent) {
      if (cursor.isolateLabels.has(name)) return `${name}\u0000${cursor.isolateLabels.get(name)}`;
    }
    return name;
  }

  function getNodeToolsFacade(node) {
    if (!node.builtinFacades.tools) {
      const runGuards = (execution) => {
        for (const guard of node.guards.slice()) {
          let reason;
          try { reason = guard(execution); } catch (error) { reason = String(error && error.message ? error.message : error); }
          if (typeof reason === 'string' && reason) return reason;
        }
        return null;
      };
      const normalizeResult = (tool, value, args) => {
        let content;
        if (tool.output && typeof tool.output.render === 'function') {
          try { content = tool.output.render(args, value); } catch {}
        }
        if (!Array.isArray(content)) content = [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }];
        return { isError: false, value, content };
      };
      node.builtinFacades.tools = {
        register(tool) {
          const normalized = tool && typeof tool === 'object' && typeof tool.execute !== 'function' && typeof tool.handler === 'function'
            ? { ...tool, execute: tool.handler }
            : tool;
          const checked = validateCordisTool(normalized);
          if (tools.has(checked.name)) throw codedError('PLUGIN_TOOL_DUPLICATE', `tool already registered: ${checked.name}`);
          if (tools.size >= PLUGIN_METHOD_LIMIT) throw codedError('PLUGIN_TOOL_LIMIT', 'too many tools');
          tools.set(checked.name, checked);
          let active = true;
          const dispose = () => {
            if (!active) return;
            active = false;
            if (tools.get(checked.name) === checked) tools.delete(checked.name);
            const index = node.disposers.indexOf(dispose);
            if (index >= 0) node.disposers.splice(index, 1);
          };
          node.disposers.push(dispose);
          return dispose;
        },
        unregister(name) {
          const current = tools.get(name);
          if (!current) return false;
          tools.delete(name);
          return true;
        },
        get(name, _scope) { return tools.get(String(name)); },
        has(name) { return tools.has(String(name)); },
        list() {
          return Array.from(tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters }));
        },
        schemas(_scope) {
          return Array.from(tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters }));
        },
        guard(guard) {
          if (typeof guard !== 'function') throw codedError('PLUGIN_TOOL_INVALID', 'tool guard must be a function');
          let active = true;
          node.guards.push(guard);
          return () => {
            if (!active) return;
            active = false;
            const index = node.guards.indexOf(guard);
            if (index >= 0) node.guards.splice(index, 1);
          };
        },
        restrict(filter) {
          if (!filter || typeof filter !== 'object') throw codedError('PLUGIN_TOOL_INVALID', 'tool restriction must be an object');
          let active = true;
          return () => { active = false; };
        },
        presentAs(_mode) { return () => {}; },
        executionMode(input) {
          const tool = tools.get(String(input && input.name));
          if (!tool || typeof tool.isConcurrencySafe !== 'function') return { kind: 'exclusive' };
          try {
            return tool.isConcurrencySafe(input && input.arguments) === true ? { kind: 'parallel' } : { kind: 'exclusive' };
          } catch { return { kind: 'exclusive' }; }
        },
        async execute(input) {
          const request = input && typeof input === 'object' ? input : {};
          const name = String(request.name || '');
          const args = request.arguments === undefined ? {} : request.arguments;
          const tool = tools.get(name);
          if (!tool) {
            const message = `unknown tool: ${name}`;
            return { isError: true, error: { message, info: { name: 'ToolNotFoundError', code: 'UNKNOWN_TOOL' } }, content: [{ type: 'text', text: message }] };
          }
          const signal = request.signal || new AbortController().signal;
          const denied = runGuards({ callId: request.callId || 'sidecar-tool', name, arguments: args, signal });
          if (denied) {
            return { isError: true, error: { message: denied, info: { name: 'ToolGuardError', code: 'TOOL_DENIED' } }, content: [{ type: 'text', text: denied }] };
          }
          try {
            const value = await tool.execute(args, { ...request, name, arguments: args, signal, deferContext() {}, concludeTurn() {} });
            return normalizeResult(tool, value, args);
          } catch (error) {
            const message = String(error && error.message ? error.message : error);
            return { isError: true, error: { message, info: { name: error && error.name ? error.name : 'Error', code: error && error.code ? error.code : 'TOOL_FAILED' } }, content: [{ type: 'text', text: message }] };
          }
        },
      };
    }
    return node.builtinFacades.tools;
  }

  function getNodePromptFacade(node) {
    if (!node.builtinFacades.systemPrompt) {
      node.builtinFacades.systemPrompt = {
        section(section) {
          if (typeof section === 'string') section = { text: section };
          if (!section || typeof section !== 'object' || typeof section.text !== 'string') {
            throw codedError('PLUGIN_PROMPT_INVALID', 'systemPrompt.section requires text');
          }
          if (promptSections.length >= 8) throw codedError('PLUGIN_PROMPT_LIMIT', 'too many prompt sections');
          const entry = {
            name: typeof section.name === 'string' ? section.name.slice(0, 80) : node.meta.name || meta.id,
            order: Number.isFinite(Number(section.order)) ? Number(section.order) : 0,
            text: section.text.slice(0, 8000),
          };
          promptSections.push(entry);
          let active = true;
          const dispose = () => {
            if (!active) return;
            active = false;
            const index = promptSections.indexOf(entry);
            if (index >= 0) promptSections.splice(index, 1);
            const own = node.disposers.indexOf(dispose);
            if (own >= 0) node.disposers.splice(own, 1);
          };
          node.disposers.push(dispose);
          return dispose;
        },
        tools(provider) {
          if (typeof provider !== 'function') throw codedError('PLUGIN_PROMPT_INVALID', 'systemPrompt.tools requires a provider');
          let active = true;
          return () => { active = false; };
        },
        variable(name, provider) {
          if (typeof name !== 'string' || !PLUGIN_STORAGE_KEY_PATTERN.test(name) || typeof provider !== 'function') {
            throw codedError('PLUGIN_PROMPT_INVALID', 'systemPrompt.variable requires a name and provider');
          }
          let active = true;
          const entry = { name, provider, active: true };
          if (!node.variables) node.variables = [];
          node.variables.push(entry);
          const dispose = () => {
            if (!active) return;
            active = false;
            entry.active = false;
            if (node.variables) {
              const index = node.variables.indexOf(entry);
              if (index >= 0) node.variables.splice(index, 1);
            }
          };
          node.disposers.push(dispose);
          return dispose;
        },
        async assemble(context) {
          const variables = {};
          for (const entry of (node.variables || []).slice()) {
            if (!entry.active) continue;
            try { variables[entry.name] = entry.provider(context || {}); } catch { variables[entry.name] = undefined; }
          }
          const schemas = Array.from(tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters }));
          return {
            sections: promptSections.slice().sort((a, b) => a.order - b.order).map((section) => ({ name: section.name, order: section.order, text: section.text })),
            tools: schemas,
            variables,
          };
        },
        renderPrompt(assembly) {
          if (!assembly || !Array.isArray(assembly.sections)) return '';
          return assembly.sections.map((section) => String(section.text || '')).filter(Boolean).join('\n\n');
        },
      };
    }
    return node.builtinFacades.systemPrompt;
  }

  function getNodeHostServices(node) {
    if (!node.hostServices) {
      node.hostServices = createHostServiceAdapters(meta, pluginHostStore, (disposer) => {
        if (typeof disposer === 'function') node.disposers.push(disposer);
      });
    }
    return node.hostServices;
  }

  function applyIntercept(service, configValue) {
    if (service === null || service === undefined) return service;
    if (typeof service !== 'object' && typeof service !== 'function') return service;
    if (typeof configValue === 'function') return configValue(service);
    if (!configValue || typeof configValue !== 'object') return service;
    return new Proxy(service, {
      get(target, prop, receiver) {
        const base = Reflect.get(target, prop, receiver);
        const hook = configValue[prop];
        if (typeof base === 'function' && hook !== undefined) {
          if (typeof hook === 'function') {
            return (...args) => hook.call(target, (...nextArgs) => base.apply(target, nextArgs), ...args);
          }
          if (hook && typeof hook === 'object') {
            return (...args) => {
              if (typeof hook.before === 'function') hook.before.apply(target, args);
              let result = base.apply(target, args);
              if (result && typeof result.then === 'function') {
                let chained = result;
                if (typeof hook.after === 'function') {
                  chained = chained.then((resolved) => {
                    const out = hook.after.call(target, resolved, ...args);
                    return out === undefined ? resolved : out;
                  });
                }
                if (typeof hook.error === 'function') chained = chained.catch((error) => hook.error.call(target, error, ...args));
                return chained;
              }
              if (typeof hook.after === 'function') {
                const out = hook.after.call(target, result, ...args);
                return out === undefined ? result : out;
              }
              return result;
            };
          }
        }
        return base;
      },
      set(target, prop, value, receiver) {
        if (configValue && Object.prototype.hasOwnProperty.call(configValue, prop)) return true;
        return Reflect.set(target, prop, value, receiver);
      },
    });
  }

  function resolveServiceForNode(node, name, { strict = false } = {}) {
    if (!isAllowedService(name)) {
      if (strict) throw codedError('PLUGIN_SERVICE_UNDECLARED', `service not declared: ${name}`);
      return { found: false, value: undefined };
    }
    let value;
    let found = false;
    if (node.injectedValues.has(name)) {
      value = node.injectedValues.get(name);
      found = true;
    } else if (name === 'tools') {
      value = getNodeToolsFacade(node);
      found = true;
    } else if (name === 'systemPrompt') {
      value = getNodePromptFacade(node);
      found = true;
    } else if (name === 'logger') {
      value = logger;
      found = true;
    } else if (name === 'host') {
      value = hostService;
      found = true;
    } else if (['sessions', 'agents', 'subagents', 'skills', 'attachments', 'connectors'].includes(name)) {
      value = getNodeHostServices(node)[name];
      found = true;
    } else {
      const key = serviceKeyForNode(node, name);
      if (key === name) {
        if (provided.has(name)) { value = provided.get(name); found = true; }
        else if (serviceValues.has(name)) { value = serviceValues.get(name); found = true; }
      } else if (isolatedServices.has(key)) {
        value = isolatedServices.get(key);
        found = true;
      }
    }
    if (!found) {
      if (strict) throw codedError('PLUGIN_SERVICE_UNAVAILABLE', `service unavailable: ${name}`);
      return { found: false, value: undefined };
    }
    if (!CORDIS_SERVICES.has(name) && !node.injectedValues.has(name)) runtimeDependencies.add(name);
    let interceptConfig;
    for (let cursor = node; cursor; cursor = cursor.parent) {
      if (cursor.intercepts.has(name)) { interceptConfig = cursor.intercepts.get(name); break; }
    }
    if (interceptConfig !== undefined) value = applyIntercept(value, interceptConfig);
    return { found: true, value };
  }

  function canResolveServiceForNode(node, name) {
    return resolveServiceForNode(node, name, { strict: false }).found;
  }

  function createNode(parent, options = {}) {
    const node = {
      parent,
      children: new Set(),
      meta: Object.assign({}, parent ? parent.meta : {}, options.meta || {}),
      config: options.config !== undefined ? options.config : (parent ? parent.config : config),
      isolateLabels: new Map(parent ? parent.isolateLabels : []),
      intercepts: new Map(parent ? parent.intercepts : []),
      injectedValues: new Map(),
      providedRecords: [],
      disposers: [],
      readyHandlers: [],
      pendingTasks: [],
      guards: [],
      builtinFacades: {},
      hostServices: null,
      fiber: options.fiber || null,
      disposed: false,
      ctx: null,
    };
    if (options.isolate) node.isolateLabels.set(options.isolate.name, options.isolate.label);
    if (options.intercept) node.intercepts.set(options.intercept.name, options.intercept.config);
    if (options.useArrays) {
      node.disposers = disposers;
      node.readyHandlers = readyHandlers;
      node.pendingTasks = pendingTasks;
    }
    node.ctx = createContextProxy(node);
    if (parent) parent.children.add(node);
    return node;
  }

  function createFiberObject(node) {
    let resolveFn;
    let rejectFn;
    let settled = false;
    const promise = new Promise((resolve, reject) => { resolveFn = resolve; rejectFn = reject; });
    promise.catch(() => {});
    const fiber = {
      name: node.meta.name,
      config: node.config,
      ctx: node.ctx,
      status: 'pending',
      dispose: async () => {
        disposeNode(node);
        if (!settled) {
          settled = true;
          fiber.status = 'disposed';
          rejectFn(codedError('PLUGIN_DISPOSED', 'plugin fiber disposed'));
        }
      },
      then: (onFulfilled, onRejected) => promise.then(onFulfilled, onRejected),
      catch: (onRejected) => promise.catch(onRejected),
      finally: (onFinally) => promise.finally(onFinally),
      _resolve: () => {
        if (settled) return;
        settled = true;
        fiber.status = 'active';
        resolveFn({
          ctx: node.ctx,
          config: node.config,
          dispose: fiber.dispose,
          get name() { return fiber.name; },
          get status() { return fiber.status; },
          fiber,
        });
      },
      _reject: (error) => {
        if (settled) return;
        settled = true;
        fiber.status = 'failed';
        rejectFn(error);
      },
    };
    return fiber;
  }

  function disposeNode(node) {
    if (!node || node.disposed) return;
    node.disposed = true;
    node.guards.length = 0;
    for (const child of Array.from(node.children)) {
      try { disposeNode(child); } catch (error) { console.warn(`[eta-sidecar:${meta.id}] nested dispose failed`, String(error)); }
    }
    node.children.clear();
    for (const record of node.providedRecords.splice(0)) {
      if (record.isolated) {
        if (isolatedServices.get(record.key) === record.value) isolatedServices.delete(record.key);
      } else {
        if (provided.get(record.key) === record.value) provided.delete(record.key);
        if (serviceValues.get(record.key) === record.value) serviceValues.delete(record.key);
      }
    }
    for (const dispose of node.disposers.splice(0).reverse()) {
      try {
        const result = dispose();
        if (result && typeof result.catch === 'function') result.catch((error) => console.warn(`[eta-sidecar:${meta.id}] dispose failed`, String(error)));
      } catch (error) {
        console.warn(`[eta-sidecar:${meta.id}] dispose failed`, String(error));
      }
    }
    for (let index = deferredInjects.length - 1; index >= 0; index -= 1) {
      if (!deferredInjects[index].node || deferredInjects[index].node.disposed) deferredInjects.splice(index, 1);
    }
    if (node.fiber && node.fiber.status === 'pending') {
      node.fiber._reject(codedError('PLUGIN_DISPOSED', 'plugin fiber disposed'));
    }
  }

  function injectNamesOf(deps) {
    if (Array.isArray(deps)) return { required: deps, optional: [] };
    if (deps && typeof deps === 'object') {
      const required = deps.required === undefined ? [] : deps.required;
      const optional = deps.optional === undefined ? [] : deps.optional;
      if (!Array.isArray(required) || !Array.isArray(optional)) {
        throw codedError('PLUGIN_SERVICE_UNSUPPORTED', 'inject dependencies must be arrays of service names');
      }
      return { required, optional };
    }
    return { required: [], optional: [] };
  }

  function executeInject(parentNode, required, optional, callback, availableNames, deferred) {
    if (typeof callback !== 'function' || parentNode.disposed) return;
    const injectNode = createNode(parentNode, { meta: {}, config: parentNode.config });
    for (const name of availableNames) {
      try {
        const resolved = resolveServiceForNode(parentNode, name, { strict: true });
        injectNode.injectedValues.set(name, resolved.value);
      } catch (error) {
        if (!deferred) throw error;
        disposeNode(injectNode);
        return;
      }
    }
    try {
      const result = callback(injectNode.ctx);
      if (result && typeof result.then === 'function') {
        const tracked = Promise.resolve(result);
        if (deferred) {
          const safe = tracked.catch((error) => console.warn(`[eta-sidecar:${meta.id}] inject callback failed`, String(error)));
          deferredTasks.add(safe);
          safe.finally(() => deferredTasks.delete(safe));
        } else {
          pendingTasks.push(tracked);
        }
      }
    } catch (error) {
      if (deferred) {
        console.warn(`[eta-sidecar:${meta.id}] inject callback failed`, String(error));
        return;
      }
      throw error;
    }
  }

  async function launchNested(node, target, applyFn, depsSatisfied) {
    const injectSpec = cordisInjectSpec(target);
    const required = injectSpec.required;
    const optional = injectSpec.optional;
    for (const name of [...required, ...optional]) {
      if (!isAllowedService(name)) {
        const error = codedError('PLUGIN_SERVICE_UNSUPPORTED', `invalid cordis service: ${String(name)}`);
        node.fiber._reject(error);
        disposeNode(node);
        throw error;
      }
      if (!CORDIS_SERVICES.has(name)) runtimeDependencies.add(name);
    }
    if (!depsSatisfied) {
      const missing = required.filter((name) => !canResolveServiceForNode(node, name));
      if (missing.length > 0) {
        deferredInjects.push({ kind: 'plugin', node, target, applyFn, required, optional });
        return;
      }
    }
    try {
      await applyFn(node.ctx, node.config);
      for (const handler of node.readyHandlers.slice()) await Promise.resolve().then(() => handler());
      while (node.pendingTasks.length > 0) {
        const tasks = node.pendingTasks.splice(0);
        await Promise.all(tasks);
      }
      node.fiber._resolve(node.fiber);
      flushDeferred();
    } catch (error) {
      const normalized = error && error.code ? error
        : codedError('PLUGIN_SETUP_FAILED', String(error && error.message ? error.message : error));
      node.fiber._reject(normalized);
      disposeNode(node);
      console.warn(`[eta-sidecar:${meta.id}] nested plugin failed (${normalized.code || 'PLUGIN_SETUP_FAILED'}): ${String(normalized.message || normalized).slice(0, 200)}`);
    }
  }

  function launchNestedPlugin(node, target, applyFn) {
    launchNested(node, target, applyFn, false).catch(() => {});
  }

  function flushDeferred() {
    if (disposed) return;
    for (let index = 0; index < deferredInjects.length;) {
      const entry = deferredInjects[index];
      if (!entry.node || entry.node.disposed) {
        deferredInjects.splice(index, 1);
        continue;
      }
      const missing = (entry.required || []).filter((name) => !canResolveServiceForNode(entry.node, name));
      if (missing.length > 0) {
        index += 1;
        continue;
      }
      deferredInjects.splice(index, 1);
      if (entry.kind === 'plugin') {
        launchNested(entry.node, entry.target, entry.applyFn, true).catch(() => {});
      } else {
        const available = [...new Set([...(entry.required || []), ...(entry.optional || [])])].filter((name) => canResolveServiceForNode(entry.node, name));
        executeInject(entry.node, entry.required || [], entry.optional || [], entry.callback, available, true);
      }
    }
  }

  function createContextProxy(node) {
    const eventsFacade = {
      on: (event, handler, options) => node.ctx.on(event, handler, options),
      once: (event, handler, options) => node.ctx.once(event, handler, options),
      emit: (...args) => node.ctx.emit(...args),
      parallel: (...args) => node.ctx.parallel(...args),
      serial: (...args) => node.ctx.serial(...args),
      bail: (...args) => node.ctx.bail(...args),
      waterfall: (...args) => node.ctx.waterfall(...args),
      dispatch: () => [],
    };
    const reflectFacade = {
      get(name, strict) {
        if (!isAllowedService(name)) {
          if (strict === false) return undefined;
          throw codedError('PLUGIN_SERVICE_UNDECLARED', `service not declared: ${name}`);
        }
        const resolved = resolveServiceForNode(node, name, { strict: strict !== false });
        return resolved.found ? resolved.value : undefined;
      },
      set(name, value) { return node.ctx.provide(name, value); },
      provide(name, value) { return node.ctx.provide(name, value); },
      has(name) { return canResolveServiceForNode(node, name); },
      namespace(prefix) {
        return new Proxy({}, {
          get(_target, prop) {
            if (typeof prop !== 'string' || prop === 'then' || prop === 'toJSON') return undefined;
            const resolved = resolveServiceForNode(node, `${prefix}:${prop}`, { strict: false });
            return resolved.found ? resolved.value : undefined;
          },
          has(_target, prop) {
            return typeof prop === 'string' && canResolveServiceForNode(node, `${prefix}:${prop}`);
          },
        });
      },
    };
    const registryFacade = {
      plugin: (plugin, config) => node.ctx.plugin(plugin, config),
      inject: (deps, callback) => node.ctx.inject(deps, callback),
      get: (name) => node.ctx.get(name),
    };
    const target = {
      pluginId: meta.id,
      logger: loggerService,
      [Symbol.for('cordis.is')]: true,
      events: eventsFacade,
      reflect: reflectFacade,
      registry: registryFacade,
      storage,
      log(...items) { logger.info(...items); },
      inject(deps, callback) {
        const { required, optional } = injectNamesOf(deps);
        for (const name of [...required, ...optional]) {
          if (!isAllowedService(name)) throw codedError('PLUGIN_SERVICE_UNSUPPORTED', `invalid cordis service: ${String(name)}`);
          if (!CORDIS_SERVICES.has(name)) runtimeDependencies.add(name);
        }
        const missingRequired = required.filter((name) => !canResolveServiceForNode(node, name));
        if (missingRequired.length > 0) {
          if (typeof callback === 'function') deferredInjects.push({ kind: 'inject', node, required, optional, callback });
          return node.ctx;
        }
        const available = [...new Set([...required, ...optional])].filter((name) => canResolveServiceForNode(node, name));
        executeInject(node, required, optional, callback, available, false);
        return node.ctx;
      },
      provide(service, value) {
        if (!isAllowedService(service)) throw codedError('PLUGIN_SERVICE_UNDECLARED', `invalid service name: ${String(service)}`);
        if (CORDIS_SERVICES.has(service)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service name is reserved: ${service}`);
        const key = serviceKeyForNode(node, service);
        const isolated = key !== service;
        const map = isolated ? isolatedServices : provided;
        if (map.has(key)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service provided twice: ${service}`);
        const normalized = value === undefined ? null : value;
        map.set(key, normalized);
        node.providedRecords.push({ key, value: normalized, isolated });
        flushDeferred();
        return normalized;
      },
      set(service, value) { return node.ctx.provide(service, value); },
      service(service) { return resolveServiceForNode(node, service, { strict: true }).value; },
      get(service) { return resolveServiceForNode(node, service, { strict: true }).value; },
      extend(metaOverrides) {
        const child = createNode(node, { meta: metaOverrides && typeof metaOverrides === 'object' ? metaOverrides : {} });
        return child.ctx;
      },
      isolate(name, label) {
        if (!isAllowedService(name)) throw codedError('PLUGIN_SERVICE_UNDECLARED', `invalid service name: ${String(name)}`);
        const tag = label === undefined || label === null ? `isolate-${++serviceCounter}` : String(label).slice(0, 80);
        const child = createNode(node, { isolate: { name, label: tag } });
        return child.ctx;
      },
      intercept(name, interceptConfig) {
        if (!isAllowedService(name)) throw codedError('PLUGIN_SERVICE_UNDECLARED', `invalid service name: ${String(name)}`);
        if (typeof interceptConfig !== 'function' && (!interceptConfig || typeof interceptConfig !== 'object')) {
          throw codedError('PLUGIN_SERVICE_UNSUPPORTED', 'intercept config must be an object or function');
        }
        const child = createNode(node, { intercept: { name, config: interceptConfig } });
        return child.ctx;
      },
      plugin(plugin, nestedConfig) {
        let target = plugin;
        if (plugin && (typeof plugin === 'object') && typeof plugin.apply !== 'function' && typeof plugin.setup !== 'function' && plugin.default !== undefined) {
          target = plugin.default;
        }
        let applyFn;
        if (typeof target === 'function') {
          const isClass = /^class\s/.test(Function.prototype.toString.call(target));
          if (isClass) applyFn = (pluginCtx, pluginConfig) => new target(pluginCtx, pluginConfig);
          else if (typeof target.setup === 'function') applyFn = target.setup.bind(target);
          else applyFn = target.bind(target);
        } else if (target && typeof target.apply === 'function') {
          applyFn = target.apply.bind(target);
        } else if (target && typeof target.setup === 'function') {
          applyFn = target.setup.bind(target);
        }
        if (!applyFn) throw codedError('PLUGIN_ENTRY_INVALID', 'ctx.plugin requires a function or module with apply/setup');
        const childConfig = nestedConfig === undefined ? JSON.parse(JSON.stringify(config)) : JSON.parse(JSON.stringify(nestedConfig === null ? {} : nestedConfig));
        const childNode = createNode(node, {
          meta: { name: (target && typeof target.name === 'string' && target.name) ? target.name : node.meta.name },
          config: childConfig,
        });
        const fiber = createFiberObject(childNode);
        childNode.fiber = fiber;
        launchNestedPlugin(childNode, target, applyFn);
        return fiber;
      },
      setTimeout(callback, delay, ...args) {
        if (typeof callback !== 'function') throw codedError('PLUGIN_LIFECYCLE_INVALID', 'setTimeout requires a function');
        const timer = setTimeout(() => { try { callback(...args); } catch (error) { console.warn(`[eta-sidecar:${meta.id}] timer failed`, String(error)); } }, Math.max(0, Number(delay) || 0));
        let active = true;
        const dispose = () => {
          if (!active) return;
          active = false;
          clearTimeout(timer);
          const index = node.disposers.indexOf(dispose);
          if (index >= 0) node.disposers.splice(index, 1);
        };
        node.disposers.push(dispose);
        return dispose;
      },
      setInterval(callback, delay, ...args) {
        if (typeof callback !== 'function') throw codedError('PLUGIN_LIFECYCLE_INVALID', 'setInterval requires a function');
        const timer = setInterval(() => { try { callback(...args); } catch (error) { console.warn(`[eta-sidecar:${meta.id}] interval failed`, String(error)); } }, Math.max(10, Number(delay) || 10));
        let active = true;
        const dispose = () => {
          if (!active) return;
          active = false;
          clearInterval(timer);
          const index = node.disposers.indexOf(dispose);
          if (index >= 0) node.disposers.splice(index, 1);
        };
        node.disposers.push(dispose);
        return dispose;
      },
      clearTimeout(timer) { return clearTimeout(timer); },
      clearInterval(timer) { return clearInterval(timer); },
      effect(callback) {
        if (typeof callback !== 'function') throw codedError('PLUGIN_LIFECYCLE_INVALID', 'effect requires a function');
        const result = callback();
        let active = true;
        const cleanup = () => {
          if (!active) return;
          active = false;
          if (typeof result === 'function') return result();
          return undefined;
        };
        if (typeof result === 'function') node.disposers.push(cleanup);
        return () => {
          if (!active) return undefined;
          active = false;
          const index = node.disposers.indexOf(cleanup);
          if (index >= 0) node.disposers.splice(index, 1);
          if (typeof result === 'function') return result();
          return undefined;
        };
      },
      on(event, handler, options) {
        if (typeof event !== 'string' || typeof handler !== 'function') {
          throw codedError('PLUGIN_LIFECYCLE_INVALID', 'on requires an event name and handler');
        }
        if (event === 'dispose') {
          let active = true;
          const dispose = () => {
            if (!active) return;
            active = false;
            const index = node.disposers.indexOf(dispose);
            if (index >= 0) node.disposers.splice(index, 1);
            if (event === 'dispose') handler();
          };
          node.disposers.push(dispose);
          return () => {
            if (!active) return;
            active = false;
            const index = node.disposers.indexOf(dispose);
            if (index >= 0) node.disposers.splice(index, 1);
          };
        }
        if (event === 'ready') {
          let active = true;
          const dispose = () => {
            if (!active) return;
            active = false;
            const index = node.readyHandlers.indexOf(handler);
            if (index >= 0) node.readyHandlers.splice(index, 1);
          };
          node.readyHandlers.push(handler);
          return dispose;
        }
        const off = eventBus.on(meta.id, event, handler, options);
        let active = true;
        const dispose = () => {
          if (!active) return;
          active = false;
          off();
          const index = node.disposers.indexOf(dispose);
          if (index >= 0) node.disposers.splice(index, 1);
        };
        node.disposers.push(dispose);
        return dispose;
      },
      once(event, handler, options) {
        if (typeof event !== 'string' || typeof handler !== 'function') {
          throw codedError('PLUGIN_LIFECYCLE_INVALID', 'once requires an event name and handler');
        }
        let off = null;
        const wrapped = (...args) => {
          if (off) { const current = off; off = null; try { current(); } catch {} }
          return handler(...args);
        };
        off = node.ctx.on(event, wrapped, options);
        return () => { if (off) { const current = off; off = null; current(); } };
      },
      emit(event, ...args) { return eventBus.emit(meta.id, event, args); },
      parallel(event, ...args) { return eventBus.parallel(meta.id, event, args); },
      serial(event, ...args) { return eventBus.serial(meta.id, event, args); },
      bail(event, ...args) { return eventBus.bail(meta.id, event, args); },
      waterfall(event, ...args) { return eventBus.waterfall(meta.id, event, args); },
    };
    const proxy = new Proxy(target, {
      get(_target, prop, receiver) {
        if (typeof prop === 'symbol') return Reflect.get(_target, prop, receiver);
        if (prop === 'then' || prop === 'catch' || prop === 'finally' || prop === 'toJSON' || prop === 'constructor' || prop === 'inspect' || prop === 'valueOf' || prop === 'toString') {
          return Reflect.get(_target, prop, receiver);
        }
        if (prop === 'root') return rootNode.ctx;
        if (prop === 'fiber') return node.fiber || rootNode.fiber;
        if (prop === 'config') return node.config;
        if (prop === 'baseUrl') return node.meta.baseUrl;
        if (prop === 'name') return node.meta.name || meta.id;
        if (Object.prototype.hasOwnProperty.call(_target, prop)) return Reflect.get(_target, prop, receiver);
        if (node.meta && Object.prototype.hasOwnProperty.call(node.meta, prop) && !['isolateLabels', 'intercepts'].includes(prop)) {
          return node.meta[prop];
        }
        const resolved = resolveServiceForNode(node, String(prop), { strict: false });
        if (resolved.found) return resolved.value;
        return undefined;
      },
      set(_target, prop, value, receiver) {
        if (prop === 'config') { node.config = value; return true; }
        return Reflect.set(_target, prop, value, receiver);
      },
      has(_target, prop) {
        if (typeof prop === 'symbol') return prop in _target;
        if (prop in _target) return true;
        if (prop === 'root' || prop === 'fiber' || prop === 'config' || prop === 'baseUrl' || prop === 'name') return true;
        if (node.meta && Object.prototype.hasOwnProperty.call(node.meta, prop)) return true;
        return resolveServiceForNode(node, String(prop), { strict: false }).found;
      },
    });
    return proxy;
  }

  const pluginName = (root && typeof root.name === 'string' && root.name) || (mod && typeof mod.name === 'string' && mod.name) || meta.id;
  rootNode = createNode(null, {
    meta: { name: pluginName, baseUrl: pluginBaseUrl },
    config,
    useArrays: true,
  });
  rootFiber = createFiberObject(rootNode);
  rootNode.fiber = rootFiber;
  rootNode.ctx.fiber = rootFiber;
  for (const name of [...moduleInject.required, ...moduleInject.optional]) {
    if (!CORDIS_SERVICES.has(name)) runtimeDependencies.add(name);
  }
  const missingModule = moduleInject.required.filter((name) => !canResolveServiceForNode(rootNode, name));
  if (missingModule.length > 0) {
    disposeNode(rootNode);
    rootFiber._reject(codedError('PLUGIN_SERVICE_UNAVAILABLE', `required service unavailable: ${missingModule.join(',')}`));
    throw codedError('PLUGIN_SERVICE_UNAVAILABLE', `required service unavailable: ${missingModule.join(',')}`);
  }
  try {
    await withTimeout(Promise.resolve().then(() => apply(rootNode.ctx, config)).then(async () => {
      for (const handler of rootNode.readyHandlers.slice()) await Promise.resolve().then(() => handler());
      while (rootNode.pendingTasks.length > 0) {
        const tasks = rootNode.pendingTasks.splice(0);
        await Promise.all(tasks);
      }
    }), meta.timeoutMs, 'PLUGIN_SETUP_TIMEOUT');
  } catch (error) {
    const normalized = error && error.code ? error : codedError('PLUGIN_SETUP_FAILED', String(error && error.message ? error.message : error));
    rootFiber._reject(normalized);
    disposeNode(rootNode);
    eventBus.clearPlugin(meta.id);
    throw normalized;
  }
  for (const service of meta.provides) {
    if (!provided.has(service)) {
      const error = codedError('PLUGIN_SERVICE_NOT_PROVIDED', `service not provided: ${service}`);
      rootFiber._reject(error);
      disposeNode(rootNode);
      eventBus.clearPlugin(meta.id);
      throw error;
    }
  }
  rootFiber._resolve(rootFiber);
  return {
    meta,
    methods: new Map(),
    provided,
    tools,
    promptSections,
    compat: 'cordis',
    config,
    dependencies: runtimeDependencies,
    guards: rootNode.guards,
    resolvePromptText(text) {
      if (typeof text !== 'string' || text.indexOf('{{') < 0) return text;
      const entries = [];
      const visit = (current) => {
        if (!current) return;
        for (const entry of (current.variables || [])) if (entry && entry.active) entries.push(entry);
        if (current !== rootNode && current.parent) visit(current.parent);
      };
      visit(rootNode);
      return text.replace(/\{\{([A-Za-z][A-Za-z0-9_.-]{0,63})\}\}/g, (_match, name) => {
        let found = false;
        let value;
        for (const entry of entries) {
          if (entry.name !== name) continue;
          try { value = entry.provider({}); found = true; } catch { found = true; value = undefined; }
          break;
        }
        return found && value !== undefined && value !== null ? String(value) : '';
      });
    },
    pendingDeferredTasks: deferredTasks,
    retryPending: flushDeferred,
    shadowDir: null,
    dispose() {
      if (disposed) return;
      disposed = true;
      const moduleDispose = root && typeof root.dispose === 'function' ? root.dispose : (mod && typeof mod.dispose === 'function' ? mod.dispose : null);
      if (moduleDispose) {
        try { moduleDispose.call(root && typeof root.dispose === 'function' ? root : mod, rootNode.ctx); } catch (error) { console.warn(`[eta-sidecar:${meta.id}] module dispose failed`, String(error)); }
      }
      deferredInjects.length = 0;
      disposeNode(rootNode);
      eventBus.clearPlugin(meta.id);
    },
  };
}

const DSH_TOOLS_SHIM_ESM = "\nfunction etaDshPlain(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }\nfunction etaDshCopyAnnotations(spec, out) {\n  for (const key of ['description', 'title', 'default', 'examples']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshConvertParamMap(map, path) {\n  if (!etaDshPlain(map)) throw new Error(path + ' must be an object');\n  const properties = {};\n  const required = [];\n  for (const key of Object.keys(map)) {\n    const prop = map[key];\n    if (!etaDshPlain(prop)) throw new Error(path + '.' + key + ' must be an object');\n    const copy = Object.assign({}, prop);\n    const isRequired = copy.required === true;\n    delete copy.required;\n    properties[key] = etaDshConvertValue(copy, path + '.' + key);\n    if (isRequired) required.push(key);\n  }\n  const out = { type: 'object', properties };\n  if (required.length > 0) out.required = required;\n  out.additionalProperties = true;\n  return out;\n}\nfunction etaDshConvertValue(spec, path) {\n  if (!etaDshPlain(spec)) throw new Error(path + ' must be a schema object');\n  if (Array.isArray(spec.oneOf)) {\n    if (spec.oneOf.length < 2) throw new Error(path + '.oneOf requires at least two branches');\n    return etaDshCopyAnnotations(spec, { oneOf: spec.oneOf.map((branch, index) => etaDshConvertValue(branch, path + '.oneOf[' + index + ']')) });\n  }\n  let type = spec.type;\n  if (type === 'natural') type = 'integer';\n  if (type === 'float') type = 'number';\n  if (type === undefined || type === 'json') return etaDshCopyAnnotations(spec, {});\n  const out = etaDshCopyAnnotations(spec, { type });\n  if (type === 'object') {\n    const converted = spec.properties ? etaDshConvertParamMap(spec.properties, path + '.properties') : { type: 'object', properties: {}, additionalProperties: true };\n    out.properties = converted.properties;\n    if (converted.required) out.required = converted.required;\n    out.additionalProperties = spec.additionalProperties === false ? false : true;\n    return out;\n  }\n  if (type === 'array') {\n    if (spec.items !== undefined) out.items = etaDshConvertValue(spec.items, path + '[]');\n    return out;\n  }\n  for (const key of ['enum', 'const', 'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'minLength', 'maxLength', 'pattern', 'format', 'minItems', 'maxItems', 'uniqueItems']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshIsObjectJsonSchema(spec) {\n  return etaDshPlain(spec) && spec.type === 'object' && etaDshPlain(spec.properties) && !Object.prototype.hasOwnProperty.call(spec, 'requiredPerProperty');\n}\nfunction parameterSchemaSpecToJsonSchema(spec) {\n  if (spec === undefined || spec === null) return { type: 'object', properties: {}, additionalProperties: true };\n  if (!etaDshPlain(spec)) throw new Error('parameters must be an object');\n  if (etaDshIsObjectJsonSchema(spec)) return JSON.parse(JSON.stringify(spec));\n  return etaDshConvertParamMap(spec, 'parameters');\n}\nfunction valueSchemaSpecToJsonSchema(spec) {\n  return etaDshConvertValue(spec === undefined ? { type: 'json' } : spec, 'schema');\n}\nfunction assertSupportedJsonSchema(schema) {\n  if (!etaDshPlain(schema)) throw new Error('JSON schema must be an object');\n  return schema;\n}\nfunction assertObjectJsonSchema(schema) {\n  assertSupportedJsonSchema(schema);\n  if (schema.type !== 'object') throw new Error('JSON schema must be an object root');\n  return schema;\n}\nfunction etaDshJsonEqual(a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch { return a === b; } }\nfunction etaDshCheckType(type, value) {\n  if (type === 'string') return typeof value === 'string';\n  if (type === 'number') return typeof value === 'number' && Number.isFinite(value);\n  if (type === 'integer') return typeof value === 'number' && Number.isInteger(value);\n  if (type === 'boolean') return typeof value === 'boolean';\n  if (type === 'null') return value === null;\n  if (type === 'array') return Array.isArray(value);\n  if (type === 'object') return etaDshPlain(value);\n  return true;\n}\nfunction validateJsonSchemaValue(schema, value, path) {\n  const base = path === undefined ? '' : String(path);\n  const violations = [];\n  if (!etaDshPlain(schema)) return violations;\n  if (Array.isArray(schema.oneOf)) {\n    const matched = schema.oneOf.some((branch) => validateJsonSchemaValue(branch, value, base).length === 0);\n    if (!matched) violations.push((base || '$') + ': must match exactly one schema branch');\n    return violations;\n  }\n  if (Object.prototype.hasOwnProperty.call(schema, 'const') && !etaDshJsonEqual(value, schema.const)) {\n    violations.push((base || '$') + ': must equal declared const');\n  }\n  if (Array.isArray(schema.enum) && !schema.enum.some((item) => etaDshJsonEqual(value, item))) {\n    violations.push((base || '$') + ': must be one of the declared enum values');\n  }\n  if (typeof schema.type === 'string' && !etaDshCheckType(schema.type, value)) {\n    violations.push((base || '$') + ': expected ' + schema.type);\n    return violations;\n  }\n  if (typeof value === 'string') {\n    if (typeof schema.minLength === 'number' && value.length < schema.minLength) violations.push((base || '$') + ': string too short');\n    if (typeof schema.maxLength === 'number' && value.length > schema.maxLength) violations.push((base || '$') + ': string too long');\n    if (typeof schema.pattern === 'string') {\n      try { if (!(new RegExp(schema.pattern)).test(value)) violations.push((base || '$') + ': string does not match pattern'); } catch {}\n    }\n  }\n  if (typeof value === 'number') {\n    if (typeof schema.minimum === 'number' && value < schema.minimum) violations.push((base || '$') + ': number below minimum');\n    if (typeof schema.maximum === 'number' && value > schema.maximum) violations.push((base || '$') + ': number above maximum');\n  }\n  if (Array.isArray(value)) {\n    if (typeof schema.minItems === 'number' && value.length < schema.minItems) violations.push((base || '$') + ': array too short');\n    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) violations.push((base || '$') + ': array too long');\n    if (schema.items) value.forEach((item, index) => violations.push(...validateJsonSchemaValue(schema.items, item, (base || '$') + '[' + index + ']')));\n  }\n  if (etaDshPlain(value)) {\n    if (Array.isArray(schema.required)) {\n      for (const key of schema.required) if (!Object.prototype.hasOwnProperty.call(value, key)) violations.push((base ? base + '.' : '') + key + ': is required');\n    }\n    const props = etaDshPlain(schema.properties) ? schema.properties : {};\n    for (const key of Object.keys(value)) {\n      if (Object.prototype.hasOwnProperty.call(props, key)) {\n        violations.push(...validateJsonSchemaValue(props[key], value[key], base ? base + '.' + key : key));\n      } else if (schema.additionalProperties === false) {\n        violations.push((base ? base + '.' : '') + key + ': additional property is not allowed');\n      }\n    }\n  }\n  return violations;\n}\nfunction validateArgs(spec, args) {\n  return validateJsonSchemaValue(parameterSchemaSpecToJsonSchema(spec), args, '');\n}\nclass ToolArgsError extends Error {\n  constructor(violations) {\n    super('invalid arguments: ' + (Array.isArray(violations) ? violations.join('; ') : String(violations)));\n    this.name = 'ToolArgsError';\n    this.code = 'INVALID_ARGS';\n    this.violations = Array.isArray(violations) ? violations : [];\n  }\n}\nfunction defineTool(options) {\n  if (!etaDshPlain(options)) throw new TypeError('defineTool expects an object');\n  if (typeof options.name !== 'string' || !options.name.trim()) throw new TypeError('defineTool requires a non-empty name');\n  if (options.timeoutMs !== undefined && (!Number.isFinite(options.timeoutMs) || options.timeoutMs <= 0)) throw new Error('defineTool(' + options.name + '): timeoutMs must be a positive finite number');\n  const executeFn = typeof options.execute === 'function' ? options.execute : (typeof options.handler === 'function' ? options.handler : null);\n  if (!executeFn) throw new TypeError('defineTool(' + options.name + '): execute must be a function');\n  let outputSpec = options.output;\n  let outputSchema;\n  let render;\n  if (etaDshPlain(outputSpec) && outputSpec.schema !== undefined) {\n    outputSchema = etaDshConvertValue(outputSpec.schema, 'output.schema');\n    render = typeof outputSpec.render === 'function' ? outputSpec.render : function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  } else {\n    outputSchema = {};\n    render = function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  }\n  const parameters = parameterSchemaSpecToJsonSchema(options.parameters === undefined || options.parameters === null ? {} : options.parameters);\n  const tool = {\n    name: options.name,\n    description: typeof options.description === 'string' ? options.description : '',\n    parameters,\n    output: { schema: outputSchema, render },\n    async execute(args, exec) {\n      const violations = validateJsonSchemaValue(parameters, args, '');\n      if (violations.length > 0) throw new ToolArgsError(violations);\n      return executeFn(args, exec);\n    },\n  };\n  if (options.timeoutMs !== undefined) tool.timeoutMs = options.timeoutMs;\n  if (typeof options.finalizeContent === 'function') tool.finalizeContent = options.finalizeContent;\n  if (typeof options.presentCall === 'function') tool.presentCall = options.presentCall;\n  if (typeof options.presentResult === 'function') tool.presentResult = options.presentResult;\n  if (typeof options.isConcurrencySafe === 'function') tool.isConcurrencySafe = options.isConcurrencySafe;\n  if (etaDshPlain(outputSpec) && typeof outputSpec.presentationMeta === 'function') tool.output.presentationMeta = outputSpec.presentationMeta;\n  return tool;\n}\nfunction registerTool(options) { return defineTool(options); }\nfunction tool(options) { return defineTool(options); }\nfunction jsonSchemaToTs() { return ''; }\nfunction jsonSchemaToPy() { return ''; }\nfunction renderToolsSdk() { return ''; }\nfunction renderToolsSdkPy() { return ''; }\nclass JsonSchemaError extends Error { constructor(message) { super(message || 'invalid JSON schema'); this.name = 'JsonSchemaError'; } }\nclass CodeRunFailedError extends Error { constructor(message) { super(message || 'code run failed'); this.name = 'CodeRunFailedError'; this.code = 'CODE_RUN_FAILED'; } }\nconst RUN_CODE_NAME = 'run_code';\nconst TOOL_ABORTED = 'ABORTED';\nconst TOOL_ABORTED_BEFORE_DISPATCH = 'ABORTED_BEFORE_DISPATCH';\nconst TOOL_REGISTRY_SCHEDULER = Symbol.for('eta.dsh.tools.scheduler');\nfunction defineContentToolFixture(options) { return options && options.tool ? options.tool : defineTool(options); }\n\nexport { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs, validateJsonSchemaValue, assertSupportedJsonSchema, assertObjectJsonSchema, ToolArgsError, JsonSchemaError, CodeRunFailedError, RUN_CODE_NAME, TOOL_ABORTED, TOOL_ABORTED_BEFORE_DISPATCH, TOOL_REGISTRY_SCHEDULER, jsonSchemaToTs, jsonSchemaToPy, renderToolsSdk, renderToolsSdkPy, defineContentToolFixture };\nexport default { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs };\n";
const DSH_TOOLS_SHIM_CJS = "'use strict';\n\nfunction etaDshPlain(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }\nfunction etaDshCopyAnnotations(spec, out) {\n  for (const key of ['description', 'title', 'default', 'examples']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshConvertParamMap(map, path) {\n  if (!etaDshPlain(map)) throw new Error(path + ' must be an object');\n  const properties = {};\n  const required = [];\n  for (const key of Object.keys(map)) {\n    const prop = map[key];\n    if (!etaDshPlain(prop)) throw new Error(path + '.' + key + ' must be an object');\n    const copy = Object.assign({}, prop);\n    const isRequired = copy.required === true;\n    delete copy.required;\n    properties[key] = etaDshConvertValue(copy, path + '.' + key);\n    if (isRequired) required.push(key);\n  }\n  const out = { type: 'object', properties };\n  if (required.length > 0) out.required = required;\n  out.additionalProperties = true;\n  return out;\n}\nfunction etaDshConvertValue(spec, path) {\n  if (!etaDshPlain(spec)) throw new Error(path + ' must be a schema object');\n  if (Array.isArray(spec.oneOf)) {\n    if (spec.oneOf.length < 2) throw new Error(path + '.oneOf requires at least two branches');\n    return etaDshCopyAnnotations(spec, { oneOf: spec.oneOf.map((branch, index) => etaDshConvertValue(branch, path + '.oneOf[' + index + ']')) });\n  }\n  let type = spec.type;\n  if (type === 'natural') type = 'integer';\n  if (type === 'float') type = 'number';\n  if (type === undefined || type === 'json') return etaDshCopyAnnotations(spec, {});\n  const out = etaDshCopyAnnotations(spec, { type });\n  if (type === 'object') {\n    const converted = spec.properties ? etaDshConvertParamMap(spec.properties, path + '.properties') : { type: 'object', properties: {}, additionalProperties: true };\n    out.properties = converted.properties;\n    if (converted.required) out.required = converted.required;\n    out.additionalProperties = spec.additionalProperties === false ? false : true;\n    return out;\n  }\n  if (type === 'array') {\n    if (spec.items !== undefined) out.items = etaDshConvertValue(spec.items, path + '[]');\n    return out;\n  }\n  for (const key of ['enum', 'const', 'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'minLength', 'maxLength', 'pattern', 'format', 'minItems', 'maxItems', 'uniqueItems']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshIsObjectJsonSchema(spec) {\n  return etaDshPlain(spec) && spec.type === 'object' && etaDshPlain(spec.properties) && !Object.prototype.hasOwnProperty.call(spec, 'requiredPerProperty');\n}\nfunction parameterSchemaSpecToJsonSchema(spec) {\n  if (spec === undefined || spec === null) return { type: 'object', properties: {}, additionalProperties: true };\n  if (!etaDshPlain(spec)) throw new Error('parameters must be an object');\n  if (etaDshIsObjectJsonSchema(spec)) return JSON.parse(JSON.stringify(spec));\n  return etaDshConvertParamMap(spec, 'parameters');\n}\nfunction valueSchemaSpecToJsonSchema(spec) {\n  return etaDshConvertValue(spec === undefined ? { type: 'json' } : spec, 'schema');\n}\nfunction assertSupportedJsonSchema(schema) {\n  if (!etaDshPlain(schema)) throw new Error('JSON schema must be an object');\n  return schema;\n}\nfunction assertObjectJsonSchema(schema) {\n  assertSupportedJsonSchema(schema);\n  if (schema.type !== 'object') throw new Error('JSON schema must be an object root');\n  return schema;\n}\nfunction etaDshJsonEqual(a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch { return a === b; } }\nfunction etaDshCheckType(type, value) {\n  if (type === 'string') return typeof value === 'string';\n  if (type === 'number') return typeof value === 'number' && Number.isFinite(value);\n  if (type === 'integer') return typeof value === 'number' && Number.isInteger(value);\n  if (type === 'boolean') return typeof value === 'boolean';\n  if (type === 'null') return value === null;\n  if (type === 'array') return Array.isArray(value);\n  if (type === 'object') return etaDshPlain(value);\n  return true;\n}\nfunction validateJsonSchemaValue(schema, value, path) {\n  const base = path === undefined ? '' : String(path);\n  const violations = [];\n  if (!etaDshPlain(schema)) return violations;\n  if (Array.isArray(schema.oneOf)) {\n    const matched = schema.oneOf.some((branch) => validateJsonSchemaValue(branch, value, base).length === 0);\n    if (!matched) violations.push((base || '$') + ': must match exactly one schema branch');\n    return violations;\n  }\n  if (Object.prototype.hasOwnProperty.call(schema, 'const') && !etaDshJsonEqual(value, schema.const)) {\n    violations.push((base || '$') + ': must equal declared const');\n  }\n  if (Array.isArray(schema.enum) && !schema.enum.some((item) => etaDshJsonEqual(value, item))) {\n    violations.push((base || '$') + ': must be one of the declared enum values');\n  }\n  if (typeof schema.type === 'string' && !etaDshCheckType(schema.type, value)) {\n    violations.push((base || '$') + ': expected ' + schema.type);\n    return violations;\n  }\n  if (typeof value === 'string') {\n    if (typeof schema.minLength === 'number' && value.length < schema.minLength) violations.push((base || '$') + ': string too short');\n    if (typeof schema.maxLength === 'number' && value.length > schema.maxLength) violations.push((base || '$') + ': string too long');\n    if (typeof schema.pattern === 'string') {\n      try { if (!(new RegExp(schema.pattern)).test(value)) violations.push((base || '$') + ': string does not match pattern'); } catch {}\n    }\n  }\n  if (typeof value === 'number') {\n    if (typeof schema.minimum === 'number' && value < schema.minimum) violations.push((base || '$') + ': number below minimum');\n    if (typeof schema.maximum === 'number' && value > schema.maximum) violations.push((base || '$') + ': number above maximum');\n  }\n  if (Array.isArray(value)) {\n    if (typeof schema.minItems === 'number' && value.length < schema.minItems) violations.push((base || '$') + ': array too short');\n    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) violations.push((base || '$') + ': array too long');\n    if (schema.items) value.forEach((item, index) => violations.push(...validateJsonSchemaValue(schema.items, item, (base || '$') + '[' + index + ']')));\n  }\n  if (etaDshPlain(value)) {\n    if (Array.isArray(schema.required)) {\n      for (const key of schema.required) if (!Object.prototype.hasOwnProperty.call(value, key)) violations.push((base ? base + '.' : '') + key + ': is required');\n    }\n    const props = etaDshPlain(schema.properties) ? schema.properties : {};\n    for (const key of Object.keys(value)) {\n      if (Object.prototype.hasOwnProperty.call(props, key)) {\n        violations.push(...validateJsonSchemaValue(props[key], value[key], base ? base + '.' + key : key));\n      } else if (schema.additionalProperties === false) {\n        violations.push((base ? base + '.' : '') + key + ': additional property is not allowed');\n      }\n    }\n  }\n  return violations;\n}\nfunction validateArgs(spec, args) {\n  return validateJsonSchemaValue(parameterSchemaSpecToJsonSchema(spec), args, '');\n}\nclass ToolArgsError extends Error {\n  constructor(violations) {\n    super('invalid arguments: ' + (Array.isArray(violations) ? violations.join('; ') : String(violations)));\n    this.name = 'ToolArgsError';\n    this.code = 'INVALID_ARGS';\n    this.violations = Array.isArray(violations) ? violations : [];\n  }\n}\nfunction defineTool(options) {\n  if (!etaDshPlain(options)) throw new TypeError('defineTool expects an object');\n  if (typeof options.name !== 'string' || !options.name.trim()) throw new TypeError('defineTool requires a non-empty name');\n  if (options.timeoutMs !== undefined && (!Number.isFinite(options.timeoutMs) || options.timeoutMs <= 0)) throw new Error('defineTool(' + options.name + '): timeoutMs must be a positive finite number');\n  const executeFn = typeof options.execute === 'function' ? options.execute : (typeof options.handler === 'function' ? options.handler : null);\n  if (!executeFn) throw new TypeError('defineTool(' + options.name + '): execute must be a function');\n  let outputSpec = options.output;\n  let outputSchema;\n  let render;\n  if (etaDshPlain(outputSpec) && outputSpec.schema !== undefined) {\n    outputSchema = etaDshConvertValue(outputSpec.schema, 'output.schema');\n    render = typeof outputSpec.render === 'function' ? outputSpec.render : function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  } else {\n    outputSchema = {};\n    render = function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  }\n  const parameters = parameterSchemaSpecToJsonSchema(options.parameters === undefined || options.parameters === null ? {} : options.parameters);\n  const tool = {\n    name: options.name,\n    description: typeof options.description === 'string' ? options.description : '',\n    parameters,\n    output: { schema: outputSchema, render },\n    async execute(args, exec) {\n      const violations = validateJsonSchemaValue(parameters, args, '');\n      if (violations.length > 0) throw new ToolArgsError(violations);\n      return executeFn(args, exec);\n    },\n  };\n  if (options.timeoutMs !== undefined) tool.timeoutMs = options.timeoutMs;\n  if (typeof options.finalizeContent === 'function') tool.finalizeContent = options.finalizeContent;\n  if (typeof options.presentCall === 'function') tool.presentCall = options.presentCall;\n  if (typeof options.presentResult === 'function') tool.presentResult = options.presentResult;\n  if (typeof options.isConcurrencySafe === 'function') tool.isConcurrencySafe = options.isConcurrencySafe;\n  if (etaDshPlain(outputSpec) && typeof outputSpec.presentationMeta === 'function') tool.output.presentationMeta = outputSpec.presentationMeta;\n  return tool;\n}\nfunction registerTool(options) { return defineTool(options); }\nfunction tool(options) { return defineTool(options); }\nfunction jsonSchemaToTs() { return ''; }\nfunction jsonSchemaToPy() { return ''; }\nfunction renderToolsSdk() { return ''; }\nfunction renderToolsSdkPy() { return ''; }\nclass JsonSchemaError extends Error { constructor(message) { super(message || 'invalid JSON schema'); this.name = 'JsonSchemaError'; } }\nclass CodeRunFailedError extends Error { constructor(message) { super(message || 'code run failed'); this.name = 'CodeRunFailedError'; this.code = 'CODE_RUN_FAILED'; } }\nconst RUN_CODE_NAME = 'run_code';\nconst TOOL_ABORTED = 'ABORTED';\nconst TOOL_ABORTED_BEFORE_DISPATCH = 'ABORTED_BEFORE_DISPATCH';\nconst TOOL_REGISTRY_SCHEDULER = Symbol.for('eta.dsh.tools.scheduler');\nfunction defineContentToolFixture(options) { return options && options.tool ? options.tool : defineTool(options); }\n\nmodule.exports = { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs, validateJsonSchemaValue, assertSupportedJsonSchema, assertObjectJsonSchema, ToolArgsError, JsonSchemaError, CodeRunFailedError, RUN_CODE_NAME, TOOL_ABORTED, TOOL_ABORTED_BEFORE_DISPATCH, TOOL_REGISTRY_SCHEDULER, jsonSchemaToTs, jsonSchemaToPy, renderToolsSdk, renderToolsSdkPy, defineContentToolFixture };\n";

const CORDIS_SHIM_ESM = "\nfunction etaCordisNormalizeName(name) { return typeof name === 'string' ? name.replace(/:/g, '.') : name; }\nclass Service {\n  constructor(ctx, name) {\n    name = name === undefined || name === null ? this.constructor.provide : name;\n    this.ctx = ctx;\n    if (typeof name === 'string' && name) {\n      this.name = etaCordisNormalizeName(name);\n      if (ctx && ctx.reflect && typeof ctx.reflect.provide === 'function') {\n        ctx.reflect.provide(this.name, this, this.constructor.check, ctx);\n      } else if (ctx && typeof ctx.provide === 'function') {\n        try { ctx.provide(this.name, this); } catch (error) { if (!error || error.code !== 'PLUGIN_SERVICE_DUPLICATE') throw error; }\n      }\n    }\n  }\n}\nService.init = Symbol.for('cordis.init');\nService.check = Symbol.for('cordis.check');\nService.invoke = Symbol.for('cordis.invoke');\nService.metadata = Symbol.for('cordis.metadata');\nService.extend = Symbol.for('cordis.extend');\nService.tracker = Symbol.for('cordis.tracker');\nService.mergeIntercept = Symbol.for('cordis.mergeIntercept');\nService.resolveIntercept = Symbol.for('cordis.resolveIntercept');\nclass Context {\n  static is(value) { return !!value && value[Context.is] === true; }\n  static extend(meta) { return this && typeof this.extend === 'function' ? this.extend(meta) : this; }\n}\nContext.root = Symbol.for('cordis.root');\nContext.effect = Symbol.for('cordis.effect');\nContext.filter = Symbol.for('cordis.filter');\nContext.isolate = Symbol.for('cordis.isolate');\nContext.intercept = Symbol.for('cordis.intercept');\nContext.is[Symbol.toPrimitive] = () => Symbol.for('cordis.is');\nContext.prototype[Context.is] = true;\nfunction definePlugin(plugin) { return plugin; }\nclass Inject {}\nclass Fiber {}\nclass CordisError extends Error {}\nclass ValidationError extends CordisError {}\nconst symbols = { root: Context.root, effect: Context.effect, filter: Context.filter, isolate: Context.isolate, intercept: Context.intercept, init: Service.init, check: Service.check, invoke: Service.invoke, metadata: Service.metadata, extend: Service.extend, tracker: Service.tracker, mergeIntercept: Service.mergeIntercept, resolveIntercept: Service.resolveIntercept };\nfunction normalizeServiceName(name) { return etaCordisNormalizeName(name); }\nfunction isBailed(value) { return value !== undefined && value !== null && value !== false; }\nfunction isConstructor(value) { return typeof value === 'function' && /^class\\s/.test(Function.prototype.toString.call(value)); }\nfunction isObject(value) { return !!value && (typeof value === 'object' || typeof value === 'function'); }\nfunction resolveConfig(_runtime, config) { return config; }\nfunction getTraceable(value) { return value; }\nfunction getPropertyDescriptor() { return undefined; }\nfunction joinPrototype() { return undefined; }\nfunction createCallable() { return function() {}; }\nfunction withProps(fn) { return fn; }\nfunction composeError() { return new Error('cordis error'); }\nfunction buildOuterStack() { return ''; }\nconst c16 = 16, c256 = 256;\nconst noop = function() {};\nclass DisposableList { constructor() { this.items = []; } push(item) { this.items.push(item); return () => { const i = this.items.indexOf(item); if (i >= 0) this.items.splice(i, 1); }; } clear() { this.items.length = 0; } dispose() { this.clear(); } }\nclass EventsService {\n  constructor(ctx) { this.ctx = ctx; }\n  on(name, listener, options) { return this.ctx.on(name, listener, options); }\n  once(name, listener, options) { return this.ctx.once(name, listener, options); }\n  emit(...args) { return this.ctx.emit(...args); }\n  parallel(...args) { return this.ctx.parallel(...args); }\n  serial(...args) { return this.ctx.serial(...args); }\n  bail(...args) { return this.ctx.bail(...args); }\n  waterfall(...args) { return this.ctx.waterfall(...args); }\n  dispatch() { return []; }\n}\nclass LoggerService {\n  constructor(ctx) { this.ctx = ctx; }\n  info(...items) { return this.ctx.logger.info(...items); }\n  warn(...items) { return this.ctx.logger.warn(...items); }\n  error(...items) { return this.ctx.logger.error(...items); }\n  debug(...items) { return this.ctx.logger.debug(...items); }\n}\nclass ReflectService { constructor(ctx) { this.ctx = ctx; } get(name, strict) { return this.ctx.reflect.get(name, strict); } provide(name, value, check, owner) { return this.ctx.reflect.provide(name, value, check, owner); } namespace(name) { return this.ctx.reflect.namespace(name); } }\nclass RegistryService { constructor(ctx) { this.ctx = ctx; } plugin(plugin, config) { return this.ctx.plugin(plugin, config); } inject(deps, callback) { return this.ctx.inject(deps, callback); } }\nclass Logger { constructor(name, base) { this.name = name; this.base = base || console; } info(...a) { return this.base.info(...a); } warn(...a) { return this.base.warn(...a); } error(...a) { return this.base.error(...a); } debug(...a) { return this.base.debug(...a); } }\nconst defaultFormatters = {};\n\nexport { Service, Context, definePlugin, Inject, Fiber, CordisError, ValidationError, symbols, normalizeServiceName, isBailed, isConstructor, isObject, resolveConfig, getTraceable, getPropertyDescriptor, joinPrototype, createCallable, withProps, composeError, buildOuterStack, c16, c256, EventsService, LoggerService, ReflectService, RegistryService, Logger, defaultFormatters, DisposableList };\nexport default { Service, Context, definePlugin, symbols };\n";
const CORDIS_SHIM_CJS = "'use strict';\n\nfunction etaCordisNormalizeName(name) { return typeof name === 'string' ? name.replace(/:/g, '.') : name; }\nclass Service {\n  constructor(ctx, name) {\n    name = name === undefined || name === null ? this.constructor.provide : name;\n    this.ctx = ctx;\n    if (typeof name === 'string' && name) {\n      this.name = etaCordisNormalizeName(name);\n      if (ctx && ctx.reflect && typeof ctx.reflect.provide === 'function') {\n        ctx.reflect.provide(this.name, this, this.constructor.check, ctx);\n      } else if (ctx && typeof ctx.provide === 'function') {\n        try { ctx.provide(this.name, this); } catch (error) { if (!error || error.code !== 'PLUGIN_SERVICE_DUPLICATE') throw error; }\n      }\n    }\n  }\n}\nService.init = Symbol.for('cordis.init');\nService.check = Symbol.for('cordis.check');\nService.invoke = Symbol.for('cordis.invoke');\nService.metadata = Symbol.for('cordis.metadata');\nService.extend = Symbol.for('cordis.extend');\nService.tracker = Symbol.for('cordis.tracker');\nService.mergeIntercept = Symbol.for('cordis.mergeIntercept');\nService.resolveIntercept = Symbol.for('cordis.resolveIntercept');\nclass Context {\n  static is(value) { return !!value && value[Context.is] === true; }\n  static extend(meta) { return this && typeof this.extend === 'function' ? this.extend(meta) : this; }\n}\nContext.root = Symbol.for('cordis.root');\nContext.effect = Symbol.for('cordis.effect');\nContext.filter = Symbol.for('cordis.filter');\nContext.isolate = Symbol.for('cordis.isolate');\nContext.intercept = Symbol.for('cordis.intercept');\nContext.is[Symbol.toPrimitive] = () => Symbol.for('cordis.is');\nContext.prototype[Context.is] = true;\nfunction definePlugin(plugin) { return plugin; }\nclass Inject {}\nclass Fiber {}\nclass CordisError extends Error {}\nclass ValidationError extends CordisError {}\nconst symbols = { root: Context.root, effect: Context.effect, filter: Context.filter, isolate: Context.isolate, intercept: Context.intercept, init: Service.init, check: Service.check, invoke: Service.invoke, metadata: Service.metadata, extend: Service.extend, tracker: Service.tracker, mergeIntercept: Service.mergeIntercept, resolveIntercept: Service.resolveIntercept };\nfunction normalizeServiceName(name) { return etaCordisNormalizeName(name); }\nfunction isBailed(value) { return value !== undefined && value !== null && value !== false; }\nfunction isConstructor(value) { return typeof value === 'function' && /^class\\s/.test(Function.prototype.toString.call(value)); }\nfunction isObject(value) { return !!value && (typeof value === 'object' || typeof value === 'function'); }\nfunction resolveConfig(_runtime, config) { return config; }\nfunction getTraceable(value) { return value; }\nfunction getPropertyDescriptor() { return undefined; }\nfunction joinPrototype() { return undefined; }\nfunction createCallable() { return function() {}; }\nfunction withProps(fn) { return fn; }\nfunction composeError() { return new Error('cordis error'); }\nfunction buildOuterStack() { return ''; }\nconst c16 = 16, c256 = 256;\nconst noop = function() {};\nclass DisposableList { constructor() { this.items = []; } push(item) { this.items.push(item); return () => { const i = this.items.indexOf(item); if (i >= 0) this.items.splice(i, 1); }; } clear() { this.items.length = 0; } dispose() { this.clear(); } }\nclass EventsService {\n  constructor(ctx) { this.ctx = ctx; }\n  on(name, listener, options) { return this.ctx.on(name, listener, options); }\n  once(name, listener, options) { return this.ctx.once(name, listener, options); }\n  emit(...args) { return this.ctx.emit(...args); }\n  parallel(...args) { return this.ctx.parallel(...args); }\n  serial(...args) { return this.ctx.serial(...args); }\n  bail(...args) { return this.ctx.bail(...args); }\n  waterfall(...args) { return this.ctx.waterfall(...args); }\n  dispatch() { return []; }\n}\nclass LoggerService {\n  constructor(ctx) { this.ctx = ctx; }\n  info(...items) { return this.ctx.logger.info(...items); }\n  warn(...items) { return this.ctx.logger.warn(...items); }\n  error(...items) { return this.ctx.logger.error(...items); }\n  debug(...items) { return this.ctx.logger.debug(...items); }\n}\nclass ReflectService { constructor(ctx) { this.ctx = ctx; } get(name, strict) { return this.ctx.reflect.get(name, strict); } provide(name, value, check, owner) { return this.ctx.reflect.provide(name, value, check, owner); } namespace(name) { return this.ctx.reflect.namespace(name); } }\nclass RegistryService { constructor(ctx) { this.ctx = ctx; } plugin(plugin, config) { return this.ctx.plugin(plugin, config); } inject(deps, callback) { return this.ctx.inject(deps, callback); } }\nclass Logger { constructor(name, base) { this.name = name; this.base = base || console; } info(...a) { return this.base.info(...a); } warn(...a) { return this.base.warn(...a); } error(...a) { return this.base.error(...a); } debug(...a) { return this.base.debug(...a); } }\nconst defaultFormatters = {};\n\nmodule.exports = { Service, Context, definePlugin, Inject, Fiber, CordisError, ValidationError, symbols, normalizeServiceName, isBailed, isConstructor, isObject, resolveConfig, getTraceable, getPropertyDescriptor, joinPrototype, createCallable, withProps, composeError, buildOuterStack, c16, c256, EventsService, LoggerService, ReflectService, RegistryService, Logger, defaultFormatters, DisposableList };\n";

const SCHEMASTERY_SHIM_ESM = `function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
const FACTORY_METHODS = new Set(['string', 'number', 'natural', 'percent', 'boolean', 'date', 'regExp', 'array', 'dict', 'tuple', 'object', 'union', 'intersect', 'transform', 'lazy', 'const', 'from', 'is', 'any', 'never', 'extend']);
function validateSchema(spec, value, path) {
  path = path || '$';
  if (value === undefined) {
    if (spec && Object.prototype.hasOwnProperty.call(spec, 'default')) {
      const dv = spec.default;
      return { value: typeof dv === 'function' ? dv() : dv };
    }
    if (spec && spec.required) return { issues: [{ message: path + ' is required' }] };
    return { value: undefined };
  }
  if (spec && spec.kind === 'object' && spec.shape) {
    if (!isPlainObject(value)) return { issues: [{ message: path + ' expected object' }] };
    const out = Object.assign({}, value);
    const issues = [];
    for (const key of Object.keys(spec.shape)) {
      const sub = spec.shape[key];
      const subSpec = sub && typeof sub.__etaSpec === 'function' ? sub.__etaSpec() : { kind: 'any' };
      const res = validateSchema(subSpec, value[key], path + '.' + key);
      if (res.issues) issues.push.apply(issues, res.issues);
      if (res.value === undefined) delete out[key]; else out[key] = res.value;
    }
    if (issues.length) return { issues };
    return { value: out };
  }
  if (spec && spec.kind === 'array') {
    if (!Array.isArray(value)) return { issues: [{ message: path + ' expected array' }] };
    const innerSpec = spec.inner && typeof spec.inner.__etaSpec === 'function' ? spec.inner.__etaSpec() : { kind: 'any' };
    const out = [];
    const issues = [];
    value.forEach(function(item, idx) {
      const res = validateSchema(innerSpec, item, path + '[' + idx + ']');
      if (res.issues) issues.push.apply(issues, res.issues); else out.push(res.value);
    });
    if (issues.length) return { issues };
    return { value: out };
  }
  if (spec && spec.kind === 'dict') {
    if (!isPlainObject(value)) return { issues: [{ message: path + ' expected object' }] };
    return { value: Object.assign({}, value) };
  }
  if (spec && spec.kind === 'const') {
    if (value !== spec.constValue) return { issues: [{ message: path + ' expected constant' }] };
    return { value: value };
  }
  if (spec && (spec.kind === 'number' || spec.kind === 'natural' || spec.kind === 'percent')) {
    const n = typeof value === 'number' ? value : Number(value);
    if (!Number.isFinite(n)) return { issues: [{ message: path + ' expected number' }] };
    if (spec.kind === 'natural' && (!Number.isInteger(n) || n < 0)) return { issues: [{ message: path + ' expected natural number' }] };
    return { value: n };
  }
  if (spec && spec.kind === 'string') {
    if (typeof value !== 'string') return { issues: [{ message: path + ' expected string' }] };
    return { value: value };
  }
  if (spec && spec.kind === 'boolean') {
    if (typeof value !== 'boolean') return { issues: [{ message: path + ' expected boolean' }] };
    return { value: value };
  }
  if (spec && spec.kind === 'date') {
    const d = value instanceof Date ? value : new Date(value);
    if (Number.isNaN(d.getTime())) return { issues: [{ message: path + ' expected date' }] };
    return { value: d };
  }
  if (spec && spec.kind === 'regExp') {
    if (!(value instanceof RegExp)) return { issues: [{ message: path + ' expected RegExp' }] };
    return { value: value };
  }
  return { value: value };
}
function makeSchema(kind, spec) {
  spec = Object.assign({ kind: kind || 'any' }, spec || {});
  function callable(value) {
    const result = validateSchema(spec, value, '$');
    if (result.issues) {
      const error = new Error(result.issues.map(function(i) { return i.message; }).join('; '));
      error.name = 'SchemaValidationError';
      throw error;
    }
    return result.value;
  }
  const chain = {
    required: function() { return makeSchema(kind, Object.assign({}, spec, { required: true })); },
    default: function(v) { return makeSchema(kind, Object.assign({}, spec, { default: v })); },
    description: function() { return this; },
    comment: function() { return this; },
    pattern: function() { return this; },
    before: function() { return this; },
    min: function() { return this; },
    max: function() { return this; },
    step: function() { return this; },
    hidden: function() { return this; },
    disabled: function() { return this; },
    role: function() { return this; },
    link: function() { return this; },
    set: function() { return this; },
    push: function() { return this; },
    i18n: function() { return this; },
    extra: function() { return this; },
    toString: function() { return 'eta-schema:' + spec.kind; },
    __etaSpec: function() { return spec; },
    '~standard': {
      version: 1,
      vendor: 'eta-schemastery-shim',
      validate: function(value) { return validateSchema(spec, value, '$'); },
    },
  };
  let self;
  self = new Proxy(callable, {
    get: function(target, prop) {
      if (prop === 'Schema') return self;
      if (prop === '~standard') return chain['~standard'];
      if (prop === '__etaSpec') return chain.__etaSpec;
      if (prop in chain) return chain[prop];
      if (prop === 'then' || prop === 'catch' || prop === 'finally') return undefined;
      if (typeof prop === 'string' && FACTORY_METHODS.has(prop)) {
        return function() { return makeFactory(prop, Array.prototype.slice.call(arguments)); };
      }
      return undefined;
    },
    apply: function(target, thisArg, args) {
      if (args.length === 0) return {};
      return target(args[0]);
    },
  });
  return self;
}
function makeFactory(name, args) {
  if (name === 'object') return makeSchema('object', { shape: args[0] || {} });
  if (name === 'array') return makeSchema('array', { inner: args[0] });
  if (name === 'dict') return makeSchema('dict', { inner: args[0] });
  if (name === 'tuple') return makeSchema('array', { items: args[0] || [] });
  if (name === 'const') return makeSchema('const', { constValue: args[0] });
  if (name === 'from') return makeSchema('any', { from: args[0] });
  if (name === 'transform') return makeSchema('any', { transform: args[1] });
  if (name === 'lazy') {
    try { return args[0](); } catch (error) { return makeSchema('any'); }
  }
  if (name === 'union' || name === 'intersect' || name === 'is' || name === 'any' || name === 'extend') return makeSchema('any');
  if (name === 'never') return makeSchema('const', { constValue: undefined, required: true });
  return makeSchema(name);
}
const Schema = makeSchema('any');
export default Schema;
export { Schema };
`;
const SCHEMASTERY_SHIM_CJS = `'use strict';
function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
const FACTORY_METHODS = new Set(['string', 'number', 'natural', 'percent', 'boolean', 'date', 'regExp', 'array', 'dict', 'tuple', 'object', 'union', 'intersect', 'transform', 'lazy', 'const', 'from', 'is', 'any', 'never', 'extend']);
function validateSchema(spec, value, path) {
  path = path || '$';
  if (value === undefined) {
    if (spec && Object.prototype.hasOwnProperty.call(spec, 'default')) {
      const dv = spec.default;
      return { value: typeof dv === 'function' ? dv() : dv };
    }
    if (spec && spec.required) return { issues: [{ message: path + ' is required' }] };
    return { value: undefined };
  }
  if (spec && spec.kind === 'object' && spec.shape) {
    if (!isPlainObject(value)) return { issues: [{ message: path + ' expected object' }] };
    const out = Object.assign({}, value);
    const issues = [];
    for (const key of Object.keys(spec.shape)) {
      const sub = spec.shape[key];
      const subSpec = sub && typeof sub.__etaSpec === 'function' ? sub.__etaSpec() : { kind: 'any' };
      const res = validateSchema(subSpec, value[key], path + '.' + key);
      if (res.issues) issues.push.apply(issues, res.issues);
      if (res.value === undefined) delete out[key]; else out[key] = res.value;
    }
    if (issues.length) return { issues };
    return { value: out };
  }
  if (spec && spec.kind === 'array') {
    if (!Array.isArray(value)) return { issues: [{ message: path + ' expected array' }] };
    const innerSpec = spec.inner && typeof spec.inner.__etaSpec === 'function' ? spec.inner.__etaSpec() : { kind: 'any' };
    const out = [];
    const issues = [];
    value.forEach(function(item, idx) {
      const res = validateSchema(innerSpec, item, path + '[' + idx + ']');
      if (res.issues) issues.push.apply(issues, res.issues); else out.push(res.value);
    });
    if (issues.length) return { issues };
    return { value: out };
  }
  if (spec && spec.kind === 'dict') {
    if (!isPlainObject(value)) return { issues: [{ message: path + ' expected object' }] };
    return { value: Object.assign({}, value) };
  }
  if (spec && spec.kind === 'const') {
    if (value !== spec.constValue) return { issues: [{ message: path + ' expected constant' }] };
    return { value: value };
  }
  if (spec && (spec.kind === 'number' || spec.kind === 'natural' || spec.kind === 'percent')) {
    const n = typeof value === 'number' ? value : Number(value);
    if (!Number.isFinite(n)) return { issues: [{ message: path + ' expected number' }] };
    if (spec.kind === 'natural' && (!Number.isInteger(n) || n < 0)) return { issues: [{ message: path + ' expected natural number' }] };
    return { value: n };
  }
  if (spec && spec.kind === 'string') {
    if (typeof value !== 'string') return { issues: [{ message: path + ' expected string' }] };
    return { value: value };
  }
  if (spec && spec.kind === 'boolean') {
    if (typeof value !== 'boolean') return { issues: [{ message: path + ' expected boolean' }] };
    return { value: value };
  }
  if (spec && spec.kind === 'date') {
    const d = value instanceof Date ? value : new Date(value);
    if (Number.isNaN(d.getTime())) return { issues: [{ message: path + ' expected date' }] };
    return { value: d };
  }
  if (spec && spec.kind === 'regExp') {
    if (!(value instanceof RegExp)) return { issues: [{ message: path + ' expected RegExp' }] };
    return { value: value };
  }
  return { value: value };
}
function makeSchema(kind, spec) {
  spec = Object.assign({ kind: kind || 'any' }, spec || {});
  function callable(value) {
    const result = validateSchema(spec, value, '$');
    if (result.issues) {
      const error = new Error(result.issues.map(function(i) { return i.message; }).join('; '));
      error.name = 'SchemaValidationError';
      throw error;
    }
    return result.value;
  }
  const chain = {
    required: function() { return makeSchema(kind, Object.assign({}, spec, { required: true })); },
    default: function(v) { return makeSchema(kind, Object.assign({}, spec, { default: v })); },
    description: function() { return this; },
    comment: function() { return this; },
    pattern: function() { return this; },
    before: function() { return this; },
    min: function() { return this; },
    max: function() { return this; },
    step: function() { return this; },
    hidden: function() { return this; },
    disabled: function() { return this; },
    role: function() { return this; },
    link: function() { return this; },
    set: function() { return this; },
    push: function() { return this; },
    i18n: function() { return this; },
    extra: function() { return this; },
    toString: function() { return 'eta-schema:' + spec.kind; },
    __etaSpec: function() { return spec; },
    '~standard': {
      version: 1,
      vendor: 'eta-schemastery-shim',
      validate: function(value) { return validateSchema(spec, value, '$'); },
    },
  };
  let self;
  self = new Proxy(callable, {
    get: function(target, prop) {
      if (prop === 'Schema') return self;
      if (prop === '~standard') return chain['~standard'];
      if (prop === '__etaSpec') return chain.__etaSpec;
      if (prop in chain) return chain[prop];
      if (prop === 'then' || prop === 'catch' || prop === 'finally') return undefined;
      if (typeof prop === 'string' && FACTORY_METHODS.has(prop)) {
        return function() { return makeFactory(prop, Array.prototype.slice.call(arguments)); };
      }
      return undefined;
    },
    apply: function(target, thisArg, args) {
      if (args.length === 0) return {};
      return target(args[0]);
    },
  });
  return self;
}
function makeFactory(name, args) {
  if (name === 'object') return makeSchema('object', { shape: args[0] || {} });
  if (name === 'array') return makeSchema('array', { inner: args[0] });
  if (name === 'dict') return makeSchema('dict', { inner: args[0] });
  if (name === 'tuple') return makeSchema('array', { items: args[0] || [] });
  if (name === 'const') return makeSchema('const', { constValue: args[0] });
  if (name === 'from') return makeSchema('any', { from: args[0] });
  if (name === 'transform') return makeSchema('any', { transform: args[1] });
  if (name === 'lazy') {
    try { return args[0](); } catch (error) { return makeSchema('any'); }
  }
  if (name === 'union' || name === 'intersect' || name === 'is' || name === 'any' || name === 'extend') return makeSchema('any');
  if (name === 'never') return makeSchema('const', { constValue: undefined, required: true });
  return makeSchema(name);
}
const Schema = makeSchema('any');
module.exports = Schema;
`;
const DSH_LLM_SHIM_ESM = "\nlet etaDshIdCounter = 0;\nfunction etaDshNextId(prefix) { etaDshIdCounter += 1; return prefix + '-' + Date.now().toString(36) + '-' + etaDshIdCounter; }\nclass HarnessError extends Error {\n  constructor(message, code) { super(message || 'harness error'); this.name = 'HarnessError'; this.code = code || 'HARNESS_ERROR'; }\n}\nclass LlmError extends HarnessError {\n  constructor(message, code) { super(message || 'llm error', code || 'LLM_ERROR'); this.name = 'LlmError'; }\n}\nfunction isHarnessError(error) { return !!error && typeof error === 'object' && typeof error.code === 'string' && (error instanceof HarnessError || error.name === 'HarnessError' || error.name === 'LlmError'); }\nfunction createMessage(input) { return Object.freeze(Object.assign({ id: etaDshNextId('msg') }, input || {})); }\nfunction createUserMessage(input) { return createMessage(Object.assign({ role: 'user' }, input || {})); }\nfunction createAssistantMessage(input) { return createMessage(Object.assign({ role: 'assistant' }, input || {})); }\nfunction createToolResultMessage(input) {\n  const source = input && input.source ? input.source : { kind: 'tool', callId: input && input.callId };\n  return createUserMessage({ source, content: input && input.content ? input.content : [] });\n}\nfunction freezeMessage(message) { return Object.freeze(message); }\nfunction deepFreeze(value) { return value; }\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction errorChain(error) { return [error]; }\nfunction isContextWindowExceededError(error) { return !!error && error.code === 'CONTEXT_WINDOW_EXCEEDED'; }\nfunction isQuotaExceededError(error) { return !!error && error.code === 'QUOTA_EXCEEDED'; }\nfunction contentHasImage(content) { return Array.isArray(content) && content.some((item) => item && (item.type === 'image' || item.type === 'image_url')); }\nfunction normalizeApiKey(value) { return typeof value === 'string' ? value.trim() : ''; }\nfunction assertUsableApiKey(value) { const key = normalizeApiKey(value); if (!key) throw new LlmError('API key is required', 'INVALID_CREDENTIAL'); return key; }\nfunction resolveRetryPolicy(value) { return value || {}; }\n\nexport { HarnessError, LlmError, isHarnessError, createMessage, createUserMessage, createAssistantMessage, createToolResultMessage, freezeMessage, deepFreeze, assertNever, errorChain, isContextWindowExceededError, isQuotaExceededError, contentHasImage, normalizeApiKey, assertUsableApiKey, resolveRetryPolicy };\nexport const APP_IDENTITY = 'eta';\nexport const CallId = (value) => value || etaDshNextId('call');\nexport const MessageId = (value) => value || etaDshNextId('msg');\nexport const SessionId = (value) => value || etaDshNextId('session');\nexport const ProviderRequestId = (value) => value || etaDshNextId('req');\nexport const ReasoningEffortId = (value) => value || etaDshNextId('effort');\nexport class LlmAdapter {}\nexport class LlmService {}\nexport const BlockAssembler = class BlockAssembler {};\nexport const RetryPolicySchema = {};\nexport const CONTEXT_SUMMARY_MAX_CHARS = 12000;\nexport const CONTEXT_WINDOW_EXCEEDED_CODE = 'CONTEXT_WINDOW_EXCEEDED';\nexport const EMPTY_RESPONSE_CODE = 'EMPTY_RESPONSE';\nexport const INVALID_CREDENTIAL_CODE = 'INVALID_CREDENTIAL';\nexport const QUOTA_EXCEEDED_CODE = 'QUOTA_EXCEEDED';\nexport const attributionHeaders = () => ({});\nexport const userAgent = 'eta-dsh-compat';\nexport const boundContextSummary = (value) => value;\nexport const callConfigEquals = () => false;\nexport const isAgentLoopRequest = () => false;\nexport const markAgentLoopRequest = (value) => value;\nexport default { HarnessError, LlmError, createUserMessage, createAssistantMessage, createToolResultMessage };\n";
const DSH_LLM_SHIM_CJS = "'use strict';\n\nlet etaDshIdCounter = 0;\nfunction etaDshNextId(prefix) { etaDshIdCounter += 1; return prefix + '-' + Date.now().toString(36) + '-' + etaDshIdCounter; }\nclass HarnessError extends Error {\n  constructor(message, code) { super(message || 'harness error'); this.name = 'HarnessError'; this.code = code || 'HARNESS_ERROR'; }\n}\nclass LlmError extends HarnessError {\n  constructor(message, code) { super(message || 'llm error', code || 'LLM_ERROR'); this.name = 'LlmError'; }\n}\nfunction isHarnessError(error) { return !!error && typeof error === 'object' && typeof error.code === 'string' && (error instanceof HarnessError || error.name === 'HarnessError' || error.name === 'LlmError'); }\nfunction createMessage(input) { return Object.freeze(Object.assign({ id: etaDshNextId('msg') }, input || {})); }\nfunction createUserMessage(input) { return createMessage(Object.assign({ role: 'user' }, input || {})); }\nfunction createAssistantMessage(input) { return createMessage(Object.assign({ role: 'assistant' }, input || {})); }\nfunction createToolResultMessage(input) {\n  const source = input && input.source ? input.source : { kind: 'tool', callId: input && input.callId };\n  return createUserMessage({ source, content: input && input.content ? input.content : [] });\n}\nfunction freezeMessage(message) { return Object.freeze(message); }\nfunction deepFreeze(value) { return value; }\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction errorChain(error) { return [error]; }\nfunction isContextWindowExceededError(error) { return !!error && error.code === 'CONTEXT_WINDOW_EXCEEDED'; }\nfunction isQuotaExceededError(error) { return !!error && error.code === 'QUOTA_EXCEEDED'; }\nfunction contentHasImage(content) { return Array.isArray(content) && content.some((item) => item && (item.type === 'image' || item.type === 'image_url')); }\nfunction normalizeApiKey(value) { return typeof value === 'string' ? value.trim() : ''; }\nfunction assertUsableApiKey(value) { const key = normalizeApiKey(value); if (!key) throw new LlmError('API key is required', 'INVALID_CREDENTIAL'); return key; }\nfunction resolveRetryPolicy(value) { return value || {}; }\n\nconst api = { HarnessError, LlmError, isHarnessError, createMessage, createUserMessage, createAssistantMessage, createToolResultMessage, freezeMessage, deepFreeze, assertNever, errorChain, isContextWindowExceededError, isQuotaExceededError, contentHasImage, normalizeApiKey, assertUsableApiKey, resolveRetryPolicy, APP_IDENTITY: 'eta', CallId: (v) => v || etaDshNextId('call'), MessageId: (v) => v || etaDshNextId('msg'), SessionId: (v) => v || etaDshNextId('session'), ProviderRequestId: (v) => v || etaDshNextId('req'), ReasoningEffortId: (v) => v || etaDshNextId('effort'), LlmAdapter: class LlmAdapter {}, LlmService: class LlmService {}, BlockAssembler: class BlockAssembler {}, RetryPolicySchema: {}, CONTEXT_SUMMARY_MAX_CHARS: 12000, CONTEXT_WINDOW_EXCEEDED_CODE: 'CONTEXT_WINDOW_EXCEEDED', EMPTY_RESPONSE_CODE: 'EMPTY_RESPONSE', INVALID_CREDENTIAL_CODE: 'INVALID_CREDENTIAL', QUOTA_EXCEEDED_CODE: 'QUOTA_EXCEEDED', attributionHeaders: () => ({}), userAgent: 'eta-dsh-compat', boundContextSummary: (v) => v, callConfigEquals: () => false, isAgentLoopRequest: () => false, markAgentLoopRequest: (v) => v };\napi.default = { HarnessError, LlmError, createUserMessage, createAssistantMessage, createToolResultMessage };\nmodule.exports = api;\n";
const DSH_SYSTEM_PROMPT_SHIM_ESM = "\nconst PERSONA_ORDER = 0;\nconst PERSONA_SECTION = 'deployment:persona';\nconst TOOL_ORDER_REST = '<unlisted-tools>';\nclass SystemPrompt {\n  constructor(ctx) { this.ctx = ctx; }\n  section(value) { return this.ctx.systemPrompt.section(value); }\n  tools(provider) { return this.ctx.systemPrompt.tools(provider); }\n  variable(name, provider) { return this.ctx.systemPrompt.variable(name, provider); }\n  assemble(context) { return this.ctx.systemPrompt.assemble(context); }\n  renderPrompt(assembly) { return this.ctx.systemPrompt.renderPrompt(assembly); }\n}\nfunction renderPrompt(assembly) {\n  if (!assembly || !Array.isArray(assembly.sections)) return '';\n  const variables = assembly.variables && typeof assembly.variables === 'object' ? assembly.variables : {};\n  return assembly.sections.map((section) => {\n    let text = String(section && section.text !== undefined ? section.text : '');\n    text = text.replace(/\\{\\{([A-Za-z][A-Za-z0-9_.-]{0,63})\\}\\}/g, (match, name) => {\n      if (!Object.prototype.hasOwnProperty.call(variables, name) || variables[name] === undefined) return '';\n      return String(variables[name]);\n    });\n    return text;\n  }).filter(Boolean).join('\\n\\n');\n}\nfunction joinContextSections(sections) { return Array.isArray(sections) ? sections.join('\\n\\n') : ''; }\nfunction renderContextSections(sections) { return joinContextSections(sections); }\nfunction renderContextSnapshot(snapshot) { return snapshot ? String(snapshot) : ''; }\n\nexport { SystemPrompt, renderPrompt, PERSONA_ORDER, PERSONA_SECTION, TOOL_ORDER_REST, joinContextSections, renderContextSections, renderContextSnapshot };\nexport default SystemPrompt;\n";
const DSH_SYSTEM_PROMPT_SHIM_CJS = "'use strict';\n\nconst PERSONA_ORDER = 0;\nconst PERSONA_SECTION = 'deployment:persona';\nconst TOOL_ORDER_REST = '<unlisted-tools>';\nclass SystemPrompt {\n  constructor(ctx) { this.ctx = ctx; }\n  section(value) { return this.ctx.systemPrompt.section(value); }\n  tools(provider) { return this.ctx.systemPrompt.tools(provider); }\n  variable(name, provider) { return this.ctx.systemPrompt.variable(name, provider); }\n  assemble(context) { return this.ctx.systemPrompt.assemble(context); }\n  renderPrompt(assembly) { return this.ctx.systemPrompt.renderPrompt(assembly); }\n}\nfunction renderPrompt(assembly) {\n  if (!assembly || !Array.isArray(assembly.sections)) return '';\n  const variables = assembly.variables && typeof assembly.variables === 'object' ? assembly.variables : {};\n  return assembly.sections.map((section) => {\n    let text = String(section && section.text !== undefined ? section.text : '');\n    text = text.replace(/\\{\\{([A-Za-z][A-Za-z0-9_.-]{0,63})\\}\\}/g, (match, name) => {\n      if (!Object.prototype.hasOwnProperty.call(variables, name) || variables[name] === undefined) return '';\n      return String(variables[name]);\n    });\n    return text;\n  }).filter(Boolean).join('\\n\\n');\n}\nfunction joinContextSections(sections) { return Array.isArray(sections) ? sections.join('\\n\\n') : ''; }\nfunction renderContextSections(sections) { return joinContextSections(sections); }\nfunction renderContextSnapshot(snapshot) { return snapshot ? String(snapshot) : ''; }\n\nmodule.exports = { SystemPrompt, renderPrompt, PERSONA_ORDER, PERSONA_SECTION, TOOL_ORDER_REST, joinContextSections, renderContextSections, renderContextSnapshot };\nmodule.exports.default = SystemPrompt;\n";
const DSH_APPROVAL_SHIM_ESM = "\nconst APPROVAL_POLICIES = ['ask', 'allow-once', 'always-allow', 'deny'];\nclass ApprovalService {\n  constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('approval', this); } catch {} } }\n  async request() { return 'denied'; }\n  async ask() { return 'denied'; }\n}\nconst ApprovalRequestId = (value) => value || ('approval-' + Date.now().toString(36));\nfunction effectiveApprovalPolicy(value) { return value || 'ask'; }\nfunction setApprovalPolicy(_ctx, value) { return value || 'ask'; }\n\nexport { ApprovalService, APPROVAL_POLICIES, ApprovalRequestId, effectiveApprovalPolicy, setApprovalPolicy };\nexport default ApprovalService;\n";
const DSH_APPROVAL_SHIM_CJS = "'use strict';\n\nconst APPROVAL_POLICIES = ['ask', 'allow-once', 'always-allow', 'deny'];\nclass ApprovalService {\n  constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('approval', this); } catch {} } }\n  async request() { return 'denied'; }\n  async ask() { return 'denied'; }\n}\nconst ApprovalRequestId = (value) => value || ('approval-' + Date.now().toString(36));\nfunction effectiveApprovalPolicy(value) { return value || 'ask'; }\nfunction setApprovalPolicy(_ctx, value) { return value || 'ask'; }\n\nmodule.exports = { ApprovalService, APPROVAL_POLICIES, ApprovalRequestId, effectiveApprovalPolicy, setApprovalPolicy };\nmodule.exports.default = ApprovalService;\n";
const DSH_INVARIANTS_SHIM_ESM = "\nclass InvariantError extends Error { constructor(message, code) { super(message || 'invariant violation'); this.name = 'InvariantError'; this.code = code || 'INVARIANT_VIOLATION'; } }\nclass InvariantService { constructor(ctx) { this.ctx = ctx; } check(condition, message) { if (!condition) throw new InvariantError(message); return true; } }\n\nexport { InvariantError, InvariantService };\nexport default InvariantService;\n";
const DSH_INVARIANTS_SHIM_CJS = "'use strict';\n\nclass InvariantError extends Error { constructor(message, code) { super(message || 'invariant violation'); this.name = 'InvariantError'; this.code = code || 'INVARIANT_VIOLATION'; } }\nclass InvariantService { constructor(ctx) { this.ctx = ctx; } check(condition, message) { if (!condition) throw new InvariantError(message); return true; } }\n\nmodule.exports = { InvariantError, InvariantService };\nmodule.exports.default = InvariantService;\n";

const DSH_SKILL_SHIM_ESM = "\nfunction isModelInvocable(skill) { return !skill || !skill.invocation || skill.invocation.modelInvocable !== false; }\nfunction isUserInvocable(skill) { return !skill || !skill.invocation || skill.invocation.userInvocable !== false; }\nfunction escapeText(value) { return String(value === undefined || value === null ? '' : value).replace(/&/g, '&amp;').replace(/\"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }\nfunction renderSkillContent(skill) {\n  const name = escapeText(skill && skill.name ? skill.name : 'skill');\n  const body = String(skill && skill.content !== undefined ? skill.content : '');\n  return '<skill_content name=\"' + name + '\">\\n' + body + '\\n</skill_content>';\n}\nclass SkillService {\n  constructor(ctx) { this.ctx = ctx; }\n  register(skill) { return this.ctx.skills.register(skill); }\n  registerProvider(create) { return this.ctx.skills.registerProvider ? this.ctx.skills.registerProvider(create) : () => {}; }\n  list(options) { return Promise.resolve(this.ctx.skills.list(options)); }\n  snapshot(options) { return this.ctx.skills.snapshot ? this.ctx.skills.snapshot(options) : Promise.resolve({ skills: this.ctx.skills.list(options), complete: true }); }\n  get(name, options) { return Promise.resolve(this.ctx.skills.get(name, options)); }\n}\n\nexport { SkillService, isModelInvocable, isUserInvocable, renderSkillContent, escapeText };\nexport default SkillService;\n";
const DSH_SKILL_SHIM_CJS = "'use strict';\n\nfunction isModelInvocable(skill) { return !skill || !skill.invocation || skill.invocation.modelInvocable !== false; }\nfunction isUserInvocable(skill) { return !skill || !skill.invocation || skill.invocation.userInvocable !== false; }\nfunction escapeText(value) { return String(value === undefined || value === null ? '' : value).replace(/&/g, '&amp;').replace(/\"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }\nfunction renderSkillContent(skill) {\n  const name = escapeText(skill && skill.name ? skill.name : 'skill');\n  const body = String(skill && skill.content !== undefined ? skill.content : '');\n  return '<skill_content name=\"' + name + '\">\\n' + body + '\\n</skill_content>';\n}\nclass SkillService {\n  constructor(ctx) { this.ctx = ctx; }\n  register(skill) { return this.ctx.skills.register(skill); }\n  registerProvider(create) { return this.ctx.skills.registerProvider ? this.ctx.skills.registerProvider(create) : () => {}; }\n  list(options) { return Promise.resolve(this.ctx.skills.list(options)); }\n  snapshot(options) { return this.ctx.skills.snapshot ? this.ctx.skills.snapshot(options) : Promise.resolve({ skills: this.ctx.skills.list(options), complete: true }); }\n  get(name, options) { return Promise.resolve(this.ctx.skills.get(name, options)); }\n}\n\nmodule.exports = { SkillService, isModelInvocable, isUserInvocable, renderSkillContent, escapeText };\nmodule.exports.default = SkillService;\n";
const DSH_ATTACHMENT_SHIM_ESM = "\nclass AttachmentError extends Error {\n  constructor(message, code) { super(message || 'attachment error'); this.name = 'AttachmentError'; this.code = code || 'ATTACHMENT_ERROR'; }\n}\nconst AttachmentId = (value) => value || ('attachment-' + Date.now().toString(36));\nclass AttachmentStore {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'attachments'; this.imageLimits = { maxImageBytes: 8 * 1024 * 1024, maxImagesPerMessage: 8, maxMessageImageBytes: 16 * 1024 * 1024, maxImagePixels: 16000000, mediaTypes: ['image/png', 'image/jpeg', 'image/webp', 'image/gif'] }; }\n  async validateImage() {}\n  async saveImage(input) { throw new AttachmentError('attachment saving is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n  async readImage() { throw new AttachmentError('attachment reading is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n}\n\nexport { AttachmentStore, AttachmentError, AttachmentId };\nexport default AttachmentStore;\n";
const DSH_ATTACHMENT_SHIM_CJS = "'use strict';\n\nclass AttachmentError extends Error {\n  constructor(message, code) { super(message || 'attachment error'); this.name = 'AttachmentError'; this.code = code || 'ATTACHMENT_ERROR'; }\n}\nconst AttachmentId = (value) => value || ('attachment-' + Date.now().toString(36));\nclass AttachmentStore {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'attachments'; this.imageLimits = { maxImageBytes: 8 * 1024 * 1024, maxImagesPerMessage: 8, maxMessageImageBytes: 16 * 1024 * 1024, maxImagePixels: 16000000, mediaTypes: ['image/png', 'image/jpeg', 'image/webp', 'image/gif'] }; }\n  async validateImage() {}\n  async saveImage(input) { throw new AttachmentError('attachment saving is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n  async readImage() { throw new AttachmentError('attachment reading is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n}\n\nmodule.exports = { AttachmentStore, AttachmentError, AttachmentId };\nmodule.exports.default = AttachmentStore;\n";

const DSH_SESSION_SHIM_ESM = "\nclass SessionForkError extends Error { constructor(message, code) { super(message || 'session fork failed'); this.name = 'SessionForkError'; this.code = code || 'SESSION_FORK_FAILED'; } }\nclass Session {\n  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }\n  static create(id, seed, header) { return new Session(id, seed, header); }\n  static fromRestore(id, seed, header) { return new Session(id, seed, header); }\n  get events() { return this._events.slice(); }\n  get seq() { return this._events.length; }\n  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }\n  requestHeader() { return undefined; }\n  requestContext() { return undefined; }\n  deriveMessages() { return this._events.slice(); }\n}\nclass SessionStore {\n  constructor(ctx) { this.ctx = ctx; }\n  create(id, options) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.create(typeof id === 'string' ? Object.assign({ id }, options || {}) : id || {}) : new Session(id && id.id); }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  delete(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.delete(id) : false; }\n}\nclass SessionPreparation {}\nfunction canonicalHeader(header) { return header || {}; }\nfunction headerEquals(a, b) { return JSON.stringify(a) === JSON.stringify(b); }\nfunction isJsonValue(value) { return value === null || ['string', 'number', 'boolean'].includes(typeof value) || Array.isArray(value) || (typeof value === 'object' && !value || (!!value && typeof value === 'object')); }\nfunction snapshotJsonValue(value) { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } }\nfunction snapshotSessionEvent(event) { return snapshotJsonValue(event); }\nfunction adoptSessionEvent(event) { return event; }\nfunction foldRequestHeader() { return undefined; }\nfunction foldSurface() { return []; }\nfunction deriveEventMessage(event) { return event; }\nfunction findLastMessageTurnEnd() { return -1; }\nfunction interruptedTurnClosers() { return []; }\nfunction isAppendSurfaceEvent() { return false; }\nfunction isReplacementSurfaceEvent() { return false; }\nfunction isSurfaceEligibleType() { return true; }\nfunction isSurfaceEvent() { return false; }\nfunction lastActivityTime(session) { return session && session.events && session.events.length ? session.events[session.events.length - 1].time : 0; }\nfunction packChunkRuns(events) { return events; }\nconst SESSION_FORMAT_VERSION = 1;\nconst TOOL_NOT_STARTED = 'not-started';\nconst TOOL_OUTCOME_UNKNOWN = 'unknown';\nconst SessionId = (value) => value || ('session-' + Date.now().toString(36));\n\nexport { Session, SessionStore, SessionForkError, SessionPreparation, SESSION_FORMAT_VERSION, TOOL_NOT_STARTED, TOOL_OUTCOME_UNKNOWN, SessionId, canonicalHeader, headerEquals, isJsonValue, snapshotJsonValue, snapshotSessionEvent, adoptSessionEvent, foldRequestHeader, foldSurface, deriveEventMessage, findLastMessageTurnEnd, interruptedTurnClosers, isAppendSurfaceEvent, isReplacementSurfaceEvent, isSurfaceEligibleType, isSurfaceEvent, lastActivityTime, packChunkRuns };\nexport default SessionStore;\n";
const DSH_SESSION_SHIM_CJS = "'use strict';\n\nclass SessionForkError extends Error { constructor(message, code) { super(message || 'session fork failed'); this.name = 'SessionForkError'; this.code = code || 'SESSION_FORK_FAILED'; } }\nclass Session {\n  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }\n  static create(id, seed, header) { return new Session(id, seed, header); }\n  static fromRestore(id, seed, header) { return new Session(id, seed, header); }\n  get events() { return this._events.slice(); }\n  get seq() { return this._events.length; }\n  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }\n  requestHeader() { return undefined; }\n  requestContext() { return undefined; }\n  deriveMessages() { return this._events.slice(); }\n}\nclass SessionStore {\n  constructor(ctx) { this.ctx = ctx; }\n  create(id, options) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.create(typeof id === 'string' ? Object.assign({ id }, options || {}) : id || {}) : new Session(id && id.id); }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  delete(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.delete(id) : false; }\n}\nclass SessionPreparation {}\nfunction canonicalHeader(header) { return header || {}; }\nfunction headerEquals(a, b) { return JSON.stringify(a) === JSON.stringify(b); }\nfunction isJsonValue(value) { return value === null || ['string', 'number', 'boolean'].includes(typeof value) || Array.isArray(value) || (typeof value === 'object' && !value || (!!value && typeof value === 'object')); }\nfunction snapshotJsonValue(value) { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } }\nfunction snapshotSessionEvent(event) { return snapshotJsonValue(event); }\nfunction adoptSessionEvent(event) { return event; }\nfunction foldRequestHeader() { return undefined; }\nfunction foldSurface() { return []; }\nfunction deriveEventMessage(event) { return event; }\nfunction findLastMessageTurnEnd() { return -1; }\nfunction interruptedTurnClosers() { return []; }\nfunction isAppendSurfaceEvent() { return false; }\nfunction isReplacementSurfaceEvent() { return false; }\nfunction isSurfaceEligibleType() { return true; }\nfunction isSurfaceEvent() { return false; }\nfunction lastActivityTime(session) { return session && session.events && session.events.length ? session.events[session.events.length - 1].time : 0; }\nfunction packChunkRuns(events) { return events; }\nconst SESSION_FORMAT_VERSION = 1;\nconst TOOL_NOT_STARTED = 'not-started';\nconst TOOL_OUTCOME_UNKNOWN = 'unknown';\nconst SessionId = (value) => value || ('session-' + Date.now().toString(36));\n\nmodule.exports = { Session, SessionStore, SessionForkError, SessionPreparation, SESSION_FORMAT_VERSION, TOOL_NOT_STARTED, TOOL_OUTCOME_UNKNOWN, SessionId, canonicalHeader, headerEquals, isJsonValue, snapshotJsonValue, snapshotSessionEvent, adoptSessionEvent, foldRequestHeader, foldSurface, deriveEventMessage, findLastMessageTurnEnd, interruptedTurnClosers, isAppendSurfaceEvent, isReplacementSurfaceEvent, isSurfaceEligibleType, isSurfaceEvent, lastActivityTime, packChunkRuns };\nmodule.exports.default = SessionStore;\n";
const DSH_AGENT_SHIM_ESM = "\nclass AgentRegistry {\n  constructor(ctx) { this.ctx = ctx; }\n  register(agent) { return this.ctx.agents.register(agent); }\n  get(id) { return this.ctx.agents.get(id); }\n  list() { return this.ctx.agents.list(); }\n}\nclass Inbox { constructor() { this.items = []; } push(item) { this.items.push(item); return item; } take() { return this.items.shift(); } get size() { return this.items.length; } }\nfunction agentCarrier(agent) { return agent; }\nfunction agentEvents(agent) { return agent && agent.events ? agent.events : []; }\nfunction assembleContextFor(agent) { return agent; }\nfunction emitAgentEvent() {}\nfunction foldConsumedWork(events) { return events; }\nfunction installModelSelection(agent, selection) { return Object.assign({}, agent || {}, { model: selection }); }\n\nexport { AgentRegistry, Inbox, agentCarrier, agentEvents, assembleContextFor, emitAgentEvent, foldConsumedWork, installModelSelection };\nexport default AgentRegistry;\n";
const DSH_AGENT_SHIM_CJS = "'use strict';\n\nclass AgentRegistry {\n  constructor(ctx) { this.ctx = ctx; }\n  register(agent) { return this.ctx.agents.register(agent); }\n  get(id) { return this.ctx.agents.get(id); }\n  list() { return this.ctx.agents.list(); }\n}\nclass Inbox { constructor() { this.items = []; } push(item) { this.items.push(item); return item; } take() { return this.items.shift(); } get size() { return this.items.length; } }\nfunction agentCarrier(agent) { return agent; }\nfunction agentEvents(agent) { return agent && agent.events ? agent.events : []; }\nfunction assembleContextFor(agent) { return agent; }\nfunction emitAgentEvent() {}\nfunction foldConsumedWork(events) { return events; }\nfunction installModelSelection(agent, selection) { return Object.assign({}, agent || {}, { model: selection }); }\n\nmodule.exports = { AgentRegistry, Inbox, agentCarrier, agentEvents, assembleContextFor, emitAgentEvent, foldConsumedWork, installModelSelection };\nmodule.exports.default = AgentRegistry;\n";
const DSH_SCOPE_SHIM_ESM = "\nclass NamedEntries { constructor(entries) { this.entries = entries || {}; } get(key) { return this.entries[key]; } set(key, value) { this.entries[key] = value; return this; } }\nclass AnonymousEntries { constructor(items) { this.items = items || []; } }\nclass ScopedLayers { constructor() { this.layers = []; } }\nconst ScopeKey = Symbol.for('eta.dsh.scope.key');\nfunction createScope(key) { return { key, parent: null }; }\nfunction isScopeCarrier(value) { return !!value && typeof value === 'object' && !!value[ScopeKey]; }\nfunction scopeOf(value) { return value && value.scope ? value.scope : undefined; }\nfunction scopeParentOf(scope) { return scope && scope.parent ? scope.parent : undefined; }\nfunction scopeChainOf(scope) { const chain = []; let current = scope; while (current) { chain.push(current); current = current.parent; } return chain; }\nfunction scopeTarget(value) { return value; }\nfunction bindScopeParent(child, parent) { if (child && typeof child === 'object') child.parent = parent; return child; }\nfunction carrierKeyOf(key) { return key; }\n\nexport { NamedEntries, AnonymousEntries, ScopedLayers, ScopeKey, createScope, isScopeCarrier, scopeOf, scopeParentOf, scopeChainOf, scopeTarget, bindScopeParent, carrierKeyOf };\n";
const DSH_SCOPE_SHIM_CJS = "'use strict';\n\nclass NamedEntries { constructor(entries) { this.entries = entries || {}; } get(key) { return this.entries[key]; } set(key, value) { this.entries[key] = value; return this; } }\nclass AnonymousEntries { constructor(items) { this.items = items || []; } }\nclass ScopedLayers { constructor() { this.layers = []; } }\nconst ScopeKey = Symbol.for('eta.dsh.scope.key');\nfunction createScope(key) { return { key, parent: null }; }\nfunction isScopeCarrier(value) { return !!value && typeof value === 'object' && !!value[ScopeKey]; }\nfunction scopeOf(value) { return value && value.scope ? value.scope : undefined; }\nfunction scopeParentOf(scope) { return scope && scope.parent ? scope.parent : undefined; }\nfunction scopeChainOf(scope) { const chain = []; let current = scope; while (current) { chain.push(current); current = current.parent; } return chain; }\nfunction scopeTarget(value) { return value; }\nfunction bindScopeParent(child, parent) { if (child && typeof child === 'object') child.parent = parent; return child; }\nfunction carrierKeyOf(key) { return key; }\n\nmodule.exports = { NamedEntries, AnonymousEntries, ScopedLayers, ScopeKey, createScope, isScopeCarrier, scopeOf, scopeParentOf, scopeChainOf, scopeTarget, bindScopeParent, carrierKeyOf };\n";

const DSH_SHIM_PACKAGES = [
  { name: '@deepseek-ai/dsh-tools', esm: DSH_TOOLS_SHIM_ESM, cjs: DSH_TOOLS_SHIM_CJS, force: true },
  { name: '@deepseek-ai/cordis', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true },
  { name: 'cordis', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true },
  { name: '@cordisjs/core', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true },
  { name: 'schemastery', esm: SCHEMASTERY_SHIM_ESM, cjs: SCHEMASTERY_SHIM_CJS, force: true },
  { name: '@deepseek-ai/schemastery', esm: SCHEMASTERY_SHIM_ESM, cjs: SCHEMASTERY_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-llm', esm: DSH_LLM_SHIM_ESM, cjs: DSH_LLM_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-system-prompt', esm: DSH_SYSTEM_PROMPT_SHIM_ESM, cjs: DSH_SYSTEM_PROMPT_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-user-approval', esm: DSH_APPROVAL_SHIM_ESM, cjs: DSH_APPROVAL_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-invariants', esm: DSH_INVARIANTS_SHIM_ESM, cjs: DSH_INVARIANTS_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-skill', esm: DSH_SKILL_SHIM_ESM, cjs: DSH_SKILL_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-attachment', esm: DSH_ATTACHMENT_SHIM_ESM, cjs: DSH_ATTACHMENT_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-session', esm: DSH_SESSION_SHIM_ESM, cjs: DSH_SESSION_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-agent', esm: DSH_AGENT_SHIM_ESM, cjs: DSH_AGENT_SHIM_CJS, force: true },
  { name: '@deepseek-ai/dsh-scope', esm: DSH_SCOPE_SHIM_ESM, cjs: DSH_SCOPE_SHIM_CJS, force: true },
];

function installShimPackages(shadowDir) {
  const modulesDir = path.join(shadowDir, 'node_modules');
  for (const shim of DSH_SHIM_PACKAGES) {
    const dir = path.join(modulesDir, ...shim.name.split('/'));
    if (!shim.force && fs.existsSync(path.join(dir, 'package.json'))) continue;
    fs.mkdirSync(dir, { recursive: true });
    const packageJson = {
      name: shim.name,
      version: '0.0.0-eta-shim',
      type: 'module',
      main: './index.cjs',
      module: './index.mjs',
      exports: {
        '.': { import: './index.mjs', require: './index.cjs', default: './index.mjs' },
        './package.json': './package.json',
      },
    };
    fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify(packageJson));
    fs.writeFileSync(path.join(dir, 'index.mjs'), shim.esm);
    fs.writeFileSync(path.join(dir, 'index.cjs'), shim.cjs);
  }
}

function createPluginShadow(meta) {
  const sourceDir = meta.dir || path.dirname(meta.entryPath);
  const shadowRoot = path.join(dataDir, '.reload');
  fs.mkdirSync(shadowRoot, { recursive: true });
  const shadowDir = fs.mkdtempSync(path.join(shadowRoot, 'p-'));
  const copyTree = (fromDir, toDir) => {
    fs.mkdirSync(toDir, { recursive: true });
    for (const entry of fs.readdirSync(fromDir, { withFileTypes: true })) {
      if (entry.name === '.git') continue;
      const from = path.join(fromDir, entry.name);
      const to = path.join(toDir, entry.name);
      if (entry.isDirectory()) {
        copyTree(from, to);
      } else if (entry.isSymbolicLink()) {
        const linkTarget = fs.readlinkSync(from);
        fs.symlinkSync(linkTarget, to);
      } else if (entry.isFile()) {
        try { fs.linkSync(from, to); } catch { fs.copyFileSync(from, to); }
      }
    }
  };
  try {
    copyTree(sourceDir, shadowDir);
    installShimPackages(shadowDir);
  } catch (error) {
    try { fs.rmSync(shadowDir, { recursive: true, force: true }); } catch {}
    throw codedError('PLUGIN_SHADOW_FAILED', String(error && error.message ? error.message : error));
  }
  return shadowDir;
}

function removeShadow(shadowDir) {
  if (!shadowDir) return;
  try { fs.rmSync(shadowDir, { recursive: true, force: true }); } catch {}
}

async function instantiatePlugin(meta, serviceValues, eventBus) {
  ensurePluginDependencies(meta.dir || path.dirname(meta.entryPath), meta);
  const shadowDir = createPluginShadow(meta);
  const relativeEntry = path.relative(meta.dir || path.dirname(meta.entryPath), meta.entryPath).split(path.sep).join('/');
  const shadowEntry = path.join(shadowDir, ...relativeEntry.split('/'));
  let mod;
  try {
    mod = await import(`${pathToFileURL(shadowEntry).href}?v=${++moduleLoadEpoch}`);
  } catch (error) {
    removeShadow(shadowDir);
    const nativeFailure = nativeLoadFailure(error);
    if (nativeFailure) throw nativeFailure;
    throw codedError('PLUGIN_IMPORT_FAILED', String(error && error.message ? error.message : error));
  }
  try {
    const defaultObject = mod && mod.default && typeof mod.default === 'object' ? mod.default : null;
    const setup = typeof mod.default === 'function' ? mod.default
      : (typeof mod.setup === 'function' ? mod.setup
        : (defaultObject && typeof defaultObject.setup === 'function' ? defaultObject.setup.bind(defaultObject) : null));
    const hasCordisApply = typeof mod.apply === 'function' || (defaultObject && typeof defaultObject.apply === 'function');
    let runtime;
    if (meta.compat === 'cordis' || (!setup && hasCordisApply)) {
      runtime = await instantiateCordisPlugin(meta, mod, serviceValues, eventBus);
    } else {
      if (typeof setup !== 'function') {
        throw codedError('PLUGIN_ENTRY_INVALID', 'entry must export a setup function');
      }
      const methods = new Map();
      const provided = new Map();
      const config = JSON.parse(JSON.stringify(meta.config || {}));
      const storage = createPluginStorage(meta.id);
      const ctx = Object.freeze({
        pluginId: meta.id,
        config,
        storage,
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
        await withTimeout(Promise.resolve().then(() => setup(ctx, config)), meta.timeoutMs, 'PLUGIN_SETUP_TIMEOUT');
      } catch (error) {
        if (error && error.code) throw error;
        throw codedError('PLUGIN_SETUP_FAILED', String(error && error.message ? error.message : error));
      }
      for (const service of meta.provides) {
        if (!provided.has(service)) throw codedError('PLUGIN_SERVICE_NOT_PROVIDED', `service not provided: ${service}`);
      }
      runtime = {
        meta,
        methods,
        provided,
        tools: new Map(),
        promptSections: [],
        compat: 'eta',
        config,
        dependencies: new Set(meta.requires),
        retryPending: () => {},
        shadowDir,
        dispose() {},
      };
    }
    if (!runtime.shadowDir) runtime.shadowDir = shadowDir;
    const originalDispose = runtime.dispose.bind(runtime);
    runtime.dispose = async () => {
      try {
        await originalDispose();
      } finally {
        removeShadow(shadowDir);
      }
    };
    return runtime;
  } catch (error) {
    removeShadow(shadowDir);
    throw error;
  }
}

function stateFromRuntime(meta, runtime) {
  return {
    id: meta.id,
    owner: meta.owner,
    name: meta.name,
    version: meta.version,
    state: 'loaded',
    error: null,
    provides: Array.from(new Set([...meta.provides, ...runtime.provided.keys()])).sort(),
    requires: meta.requires.slice(),
    methods: Array.from(runtime.methods.keys()).sort(),
    tools: Array.from(runtime.tools.values()).map((tool) => ({ name: tool.name, description: tool.description, parameters: tool.parameters })),
    compat: runtime.compat,
    timeoutMs: meta.timeoutMs,
    promptSections: runtime.promptSections.map((section) => ({
      ...section,
      text: typeof runtime.resolvePromptText === 'function' ? runtime.resolvePromptText(section.text) : section.text,
    })),
    configKeys: Object.keys(meta.config || {}),
  };
}

function failedState(meta, code, fallbackId = null) {
  return {
    id: meta ? meta.id : fallbackId,
    owner: meta ? meta.owner : null,
    name: meta ? meta.name : fallbackId,
    version: meta ? meta.version : '0.0.0',
    state: 'failed',
    error: String(code || 'PLUGIN_MANIFEST_INVALID').slice(0, 240),
    provides: [],
    requires: meta ? meta.requires.slice() : [],
    methods: [],
    tools: [],
    compat: meta ? meta.compat : 'eta',
    timeoutMs: meta ? meta.timeoutMs : 3000,
    promptSections: [],
    configKeys: [],
  };
}

async function disposeRuntime(pluginId) {
  const runtime = pluginRuntimes.get(pluginId);
  if (!runtime) return;
  pluginRuntimes.delete(pluginId);
  try {
    if (typeof runtime.dispose === 'function') await runtime.dispose();
  } catch (error) {
    console.warn('[eta-sidecar] plugin dispose failed', String(error));
  }
}

async function disposeAllRuntimes() {
  for (const pluginId of Array.from(pluginRuntimes.keys())) {
    await disposeRuntime(pluginId);
  }
}

function scanPluginGraph(root) {
  const candidates = [];
  const manifestFailures = [];
  const serviceProviders = new Map();
  if (!fs.existsSync(root)) return { candidates, manifestFailures, serviceProviders };
  let rootStat;
  try { rootStat = fs.statSync(root); } catch { return { candidates, manifestFailures, serviceProviders }; }
  if (!rootStat.isDirectory()) return { candidates, manifestFailures, serviceProviders };
  const directories = fs.readdirSync(root, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => entry.name)
    .sort()
    .slice(0, PLUGIN_LIMIT);
  const usedIds = new Set();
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
      const code = error && error.code ? error.code : 'PLUGIN_MANIFEST_INVALID';
      manifestFailures.push(failedState(meta, code, directoryName));
    }
  }
  return { candidates, manifestFailures, serviceProviders };
}

async function rebuildPluginGraph(root) {
  const { candidates, manifestFailures, serviceProviders } = scanPluginGraph(root);
  const candidateIds = new Set(candidates.map((candidate) => candidate.meta.id));
  for (const pluginId of Array.from(pluginRuntimes.keys())) {
    if (!candidateIds.has(pluginId)) await disposeRuntime(pluginId);
  }
  const loadedServices = new Map();
  for (const runtime of pluginRuntimes.values()) {
    runtime.provided.forEach((value, service) => loadedServices.set(service, value));
  }
  const pending = candidates.filter((candidate) => !pluginRuntimes.has(candidate.meta.id));
  const loadFailures = new Map();
  const failedIds = new Set(manifestFailures.map((state) => state.id));
  let progressed = true;
  while (progressed && pending.length > 0) {
    progressed = false;
    for (let index = 0; index < pending.length;) {
      const candidate = pending[index];
      const missing = candidate.meta.requires.filter((service) => !loadedServices.has(service) && !CORDIS_SERVICES.has(service));
      if (missing.length > 0) {
        index += 1;
        continue;
      }
      pending.splice(index, 1);
      progressed = true;
      try {
        const runtime = await instantiatePlugin(candidate.meta, loadedServices, pluginEventBus);
        pluginRuntimes.set(candidate.meta.id, runtime);
        runtime.provided.forEach((value, service) => loadedServices.set(service, value));
        // 通知已加载插件：等待中的 ctx.inject 可能刚刚可以满足。
        for (const existing of pluginRuntimes.values()) {
          try {
            if (typeof existing.retryPending === 'function') existing.retryPending();
          } catch (error) {
            console.warn(`[eta-sidecar:${existing.meta.id}] inject retry failed`, String(error));
          }
        }
      } catch (error) {
        const code = error && error.code ? error.code : 'PLUGIN_LOAD_FAILED';
        console.warn(`[eta-sidecar] plugin ${candidate.meta.id} failed (${code}): ${String(error && error.message ? error.message : error).slice(0, 240)}`);
        failedIds.add(candidate.meta.id);
        loadFailures.set(candidate.meta.id, { candidate, code });
      }
    }
  }

  pluginStates.length = 0;
  for (const candidate of candidates) {
    const runtime = pluginRuntimes.get(candidate.meta.id);
    if (runtime) pluginStates.push(stateFromRuntime(candidate.meta, runtime));
  }
  for (const state of manifestFailures) pluginStates.push(state);
  for (const failure of loadFailures.values()) {
    pluginStates.push(failedState(failure.candidate.meta, failure.code));
  }
  for (const candidate of pending) {
    if (loadFailures.has(candidate.meta.id) || pluginRuntimes.has(candidate.meta.id)) continue;
    const missing = candidate.meta.requires.filter((service) => !serviceProviders.has(service) && !CORDIS_SERVICES.has(service));
    const failedDeps = candidate.meta.requires
      .map((service) => serviceProviders.get(service))
      .filter((provider) => provider && failedIds.has(provider));
    const code = missing.length > 0
      ? `PLUGIN_SERVICE_MISSING: ${missing.join(',')}`
      : failedDeps.length > 0
        ? `PLUGIN_DEPENDENCY_FAILED: ${[...new Set(failedDeps)].join(',')}`
        : 'PLUGIN_DEPENDENCY_CYCLE';
    pluginStates.push(failedState(candidate.meta, code));
  }
  pluginStates.sort((left, right) => left.id.localeCompare(right.id));
}

async function loadPlugins(root, { reset = true } = {}) {
  if (!root || !fs.existsSync(root)) {
    if (reset) {
      await disposeAllRuntimes();
      pluginEventBus = createPluginEventBus();
      pluginStats.clear();
    }
    pluginStates.length = 0;
    console.log('[eta-sidecar] 插件目录不存在，跳过加载');
    return;
  }
  let rootStat;
  try {
    rootStat = fs.statSync(root);
  } catch {
    if (reset) {
      await disposeAllRuntimes();
      pluginEventBus = createPluginEventBus();
      pluginStats.clear();
    }
    pluginStates.length = 0;
    return;
  }
  if (!rootStat.isDirectory()) {
    if (reset) {
      await disposeAllRuntimes();
      pluginEventBus = createPluginEventBus();
      pluginStats.clear();
    }
    pluginStates.length = 0;
    console.log('[eta-sidecar] 插件路径不是目录，跳过加载');
    return;
  }
  if (reset) {
    await disposeAllRuntimes();
    resetHostStore();
    await hydrateHostCatalog();
    pluginEventBus = createPluginEventBus();
    pluginStats.clear();
  }
  await rebuildPluginGraph(root);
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
    for (const guard of (runtime.guards || []).slice()) {
      let reason = null;
      try { reason = guard({ callId: `sidecar-${Date.now()}`, name: toolName, arguments: args, signal: controller.signal }); } catch (error) { reason = String(error && error.message ? error.message : error); }
      if (typeof reason === 'string' && reason) throw codedError('PLUGIN_TOOL_DENIED', reason.slice(0, 300));
    }
    const result = await withTimeout(
      Promise.resolve().then(() => tool.execute(args, { signal: controller.signal, pluginId, tool: toolName, callId: `sidecar-${Date.now()}`, deferContext() {}, concludeTurn() {} })),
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

function parseReloadTargets(params) {
  const raw = params && params.plugins;
  if (raw === undefined || raw === null || (Array.isArray(raw) && raw.length === 0)) return null;
  if (!Array.isArray(raw) || raw.length > PLUGIN_LIMIT) {
    throw codedError('SIDECAR_PARAMS_INVALID', 'plugins must be an array of plugin ids');
  }
  const targets = [];
  for (const id of raw) {
    if (typeof id !== 'string' || !PLUGIN_ID_PATTERN.test(id)) {
      throw codedError('SIDECAR_PARAMS_INVALID', 'plugin id is invalid');
    }
    if (!targets.includes(id)) targets.push(id);
  }
  return targets;
}

async function reloadPlugins(params) {
  const targets = parseReloadTargets(params);
  if (!targets) {
    await loadPlugins(pluginsDir, { reset: true });
    return { plugins: listPlugins(), count: pluginStates.length, mode: 'full', reloaded: [] };
  }
  const affected = new Set(targets);
  const affectedServices = new Set();
  for (const pluginId of targets) {
    const runtime = pluginRuntimes.get(pluginId);
    if (!runtime) continue;
    for (const service of runtime.provided.keys()) affectedServices.add(service);
    for (const service of runtime.meta.provides || []) affectedServices.add(service);
  }
  let changed = true;
  while (changed) {
    changed = false;
    for (const [pluginId, runtime] of pluginRuntimes.entries()) {
      if (affected.has(pluginId)) continue;
      const dependencies = new Set([...(runtime.meta.requires || []), ...(runtime.dependencies || [])]);
      if (![...dependencies].some((service) => affectedServices.has(service))) continue;
      affected.add(pluginId);
      for (const service of runtime.provided.keys()) affectedServices.add(service);
      for (const service of runtime.meta.provides || []) affectedServices.add(service);
      changed = true;
    }
  }
  const reloaded = Array.from(affected).sort();
  for (const pluginId of reloaded) await disposeRuntime(pluginId);
  await rebuildPluginGraph(pluginsDir);
  return { plugins: listPlugins(), count: pluginStates.length, mode: 'incremental', reloaded };
}

let reloadQueue = Promise.resolve();
function enqueueReload(task) {
  const next = reloadQueue.then(task, task);
  reloadQueue = next.then(() => undefined, () => undefined);
  return next;
}

try { fs.rmSync(path.join(dataDir, '.reload'), { recursive: true, force: true }); } catch {}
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
        send(res, 200, { ok: true, result: { plugins: listPlugins(), count: pluginStates.length, hostServices: createHostServiceSnapshot() } });
      } else if (method === 'plugins.invoke') {
        send(res, 200, { ok: true, result: await invokePlugin(params) });
      } else if (method === 'plugins.invokeTool') {
        send(res, 200, { ok: true, result: await invokePluginTool(params) });
      } else if (method === 'plugins.reload') {
        send(res, 200, { ok: true, result: await enqueueReload(() => reloadPlugins(params)) });
      } else if (method === 'node.diagnostics') {
        send(res, 200, { ok: true, result: { runtime: runtimeDiagnostics(), plugins: pluginStates.filter((state) => state.state === 'loaded').length } });
      } else if (method === 'node.logs') {
        const logs = readNodeLogs(params.limit, params.plugin);
        send(res, 200, { ok: true, result: { logs, count: logs.length } });
      } else if (method === 'host.configure') {
        const callbackUrl = typeof params.callbackUrl === 'string' ? params.callbackUrl.trim() : '';
        if (!parseLoopbackHttpUrl(callbackUrl)) {
          fail(res, 'HOST_CALLBACK_INVALID', 'host callback must be a loopback http URL');
          return;
        }
        hostCallbackArg = callbackUrl;
        hostCallbackToken = typeof params.token === 'string' ? params.token.trim().slice(0, 256) : '';
        await hydrateHostCatalog();
        send(res, 200, { ok: true, result: { configured: true, hostCatalog: createHostServiceSnapshot().hostCatalog } });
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