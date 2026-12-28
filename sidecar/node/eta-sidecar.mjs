#!/usr/bin/env node
// Eta 可选 Node 侧车辅内核：只监听本机回环地址，提供受控 RPC 与可插拔插件图。
// 主内核通过 EtaNodeSidecarKernel 调用 /rpc；插件图从 --plugins 目录按依赖顺序加载。
import http from 'node:http';
import vm from 'node:vm';
import crypto from 'node:crypto';
import fs from 'node:fs';
import zlib from 'node:zlib';
import path from 'node:path';
import os from 'node:os';
import Module from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { spawn, spawnSync } from 'node:child_process';

const args = process.argv.slice(2);
process.on('uncaughtException', (error) => { console.warn('[eta-sidecar] 未捕获异常（已隔离）:', String(error && error.stack ? error.stack : error).split('\n').slice(0, 4).join(' | ').slice(0, 600)); });
process.on('unhandledRejection', (error) => { console.warn('[eta-sidecar] 未处理异步拒绝（已隔离）:', String(error && error.stack ? error.stack : error).split('\n').slice(0, 4).join(' | ').slice(0, 600)); });
function argValue(name, fallback) {
  const index = args.indexOf(name);
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback;
}

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const port = Number(argValue('--port', '17890'));
const tokenFile = argValue('--token-file', '');
const pluginsDir = path.resolve(argValue('--plugins', path.join(scriptDir, 'plugins')));
const dataDir = path.resolve(argValue('--data-dir', path.join(path.dirname(pluginsDir), 'plugin-data')));
if (!process.env.DSH_HOME) { process.env.DSH_HOME = path.join(dataDir, 'dsh-home'); try { fs.mkdirSync(process.env.DSH_HOME, { recursive: true }); } catch {} }
function prepareEtaCompatHostModules() {
  try {
    const hostDir = path.join(dataDir, '.eta-host-node-modules');
    const markers = [
      ['@deepseek-ai/dsh-llm', '0.4.0'], ['@deepseek-ai/dsh-llm-pi-ai', '0.4.0'], ['@deepseek-ai/dsh-settings', '0.4.0'],
      ['@deepseek-ai/schemastery', '0.4.0'], ['@earendil-works/pi-ai', '1.3.0'],
    ];
    for (const [name, version] of markers) {
      const dir = path.join(hostDir, ...name.split('/'));
      if (!fs.existsSync(path.join(dir, 'package.json'))) {
        fs.mkdirSync(dir, { recursive: true });
        fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify({ name, version, type: 'module', main: './index.mjs' }));
        fs.writeFileSync(path.join(dir, 'index.mjs'), 'export default {};\n');
      }
    }
    const validHost = (candidate) => Boolean(candidate) && fs.existsSync(path.join(candidate, '@deepseek-ai', 'dsh-llm')) && fs.existsSync(path.join(candidate, '@earendil-works', 'pi-ai'));
    if (!validHost(process.env.DSH_HOST_NODE_MODULES)) process.env.DSH_HOST_NODE_MODULES = hostDir;
  } catch {}
}
prepareEtaCompatHostModules();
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
const MAX_LLM_REQUEST = 4 * 1024 * 1024;
const MAX_RESPONSE = 512 * 1024;
const METHOD_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$/;
const PLUGIN_LIMIT = 128;
const PLUGIN_MANIFEST_LIMIT = 128 * 1024;
const PLUGIN_ENTRY_LIMIT = 2 * 1024 * 1024;
const PLUGIN_METHOD_LIMIT = 16;
const PLUGIN_TOOL_LIMIT = 96;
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
const CORDIS_SERVICES = new Set(['tools', 'systemPrompt', 'logger', 'sessions', 'agents', 'subagents', 'skills', 'attachments', 'connectors', 'sessionProjections', 'commands', 'workingDirectory', 'userInteraction', 'userQuestions', 'settings', 'tokenMeter', 'bash', 'bashEnv', 'fs', 'compact', 'jobs', 'tasks', 'subprocess', 'web', 'workspaceRegistry', 'sessionQuery', 'sessionController', 'pty', 'terminals', 'goals', 'agentTeams', 'llm', 'host', 'credentials', 'remote.credentials', 'locale', 'slots', 'webServer', 'connection', 'remote', 'remote.commands', 'dshGo', 'storageDomain', 'invariants', 'commandUi', 'approval', 'permissionPresets', 'sandboxPolicy', 'compaction', 'sessionTitle', 'typert', 'configForms', 'configEditor', 'cmdlineArgs', 'workspaces', 'mcpManager', 'pluginManager', 'storage', 'sessionPersistence', 'settingsSchema', 'resources', 'modules', 'loader', 'shell', 'timer', 'std:timer', 'compaction', 'sessionTitle', 'typert', 'workspaceController', 'settingsController', 'credentialsController', 'agentPresets', 'sessionData', 'deepseekAuth', 'connection.authentication', 'connection:authentication', 'agentDefaultModel']);
const PLUGIN_OVERRIDABLE_SERVICES = new Set(['mcpManager', 'pluginManager', 'sessionTitle', 'compaction', 'compact', 'storage', 'sessionPersistence', 'permissionPresets', 'sandboxPolicy', 'configForms', 'workspaceRegistry', 'workspaceController', 'settingsController', 'credentialsController', 'agentPresets', 'sessionData', 'deepseekAuth', 'connection.authentication', 'connection:authentication', 'settingsSchema', 'resources', 'modules', 'loader', 'shell']);
const PLUGIN_CAPABILITIES = ['node.info', 'node.diagnostics', 'node.logs', 'sidecar.echo', 'js.eval', 'plugins.list', 'plugins.invoke', 'plugins.invokeTool', 'plugins.reload', 'llm.providers', 'llm.models', 'llm.stream', 'dshgo.contributions', 'dshgo.view', 'dshgo.invoke', 'dshgo.hooks', 'dshgo.data', 'dshgo.pending', 'dshgo.client', 'dshgo.media', 'dshgo.mcpServers'];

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

function cloneJsonSafe(value, seen) {
  if (value === null || value === undefined) return value;
  const t = typeof value;
  if (t === 'string' || t === 'number' || t === 'boolean') return value;
  if (t === 'function' || t === 'symbol' || t === 'bigint') return undefined;
  if (value instanceof Date) return new Date(value.getTime());
  if (value instanceof Error) return { name: value.name, message: value.message };
  if (t !== 'object') return undefined;
  const visited = seen || new WeakSet();
  if (visited.has(value)) return undefined;
  visited.add(value);
  try {
    if (Array.isArray(value)) {
      const out = [];
      for (const item of value) { const c = cloneJsonSafe(item, visited); out.push(c === undefined ? null : c); }
      return out;
    }
    const out = {};
    let keys = [];
    try { keys = Object.keys(value); } catch { keys = []; }
    for (const key of keys) {
      let c;
      try { c = cloneJsonSafe(value[key], visited); } catch { c = undefined; }
      if (c !== undefined) out[key] = c;
    }
    return out;
  } finally {
    visited.delete(value);
  }
}
function clonePluginConfig(value, seen) {
  if (value === null || value === undefined) return value;
  const t = typeof value;
  if (t !== 'object') return value;
  const visited = seen || new WeakMap();
  if (visited.has(value)) return visited.get(value);
  if (value instanceof Date) return new Date(value.getTime());
  if (value instanceof Error) return value;
  const proto = Object.getPrototypeOf(value);
  if (proto !== Object.prototype && proto !== null && !Array.isArray(value)) return value;
  const out = Array.isArray(value) ? [] : {};
  visited.set(value, out);
  if (Array.isArray(value)) { for (let i = 0; i < value.length; i += 1) out[i] = clonePluginConfig(value[i], visited); return out; }
  let keys = [];
  try { keys = Object.keys(value); } catch { keys = []; }
  for (const key of keys) { try { out[key] = clonePluginConfig(value[key], visited); } catch {} }
  return out;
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

function dshPackageEntryRelative(dir, pkg) {
  const pick = (value) => {
    if (typeof value === 'string') return value;
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      for (const key of ['import', 'default', 'node', 'require', 'browser', 'module']) {
        if (value[key] !== undefined) {
          const picked = pick(value[key]);
          if (picked) return picked;
        }
      }
    }
    return '';
  };
  let relative = '';
  if (pkg.exports !== undefined) {
    if (typeof pkg.exports === 'string') relative = pkg.exports;
    else if (pkg.exports && typeof pkg.exports === 'object') {
      if (Object.prototype.hasOwnProperty.call(pkg.exports, '.')) relative = pick(pkg.exports['.']);
      else if (!Object.keys(pkg.exports).some((key) => key.startsWith('./'))) relative = pick(pkg.exports);
    }
  }
  if (!relative) relative = typeof pkg.module === 'string' ? pkg.module : (typeof pkg.main === 'string' ? pkg.main : '');
  if (!relative) {
    for (const candidate of ['lib/index.js', 'index.js', 'dist/index.js']) {
      if (fs.existsSync(path.join(dir, candidate))) { relative = candidate; break; }
    }
  }
  if (!relative) return '';
  const clean = String(relative).replace(/\\/g, '/').replace(/^\.\//, '');
  if (!clean || clean.startsWith('/') || clean.startsWith('../') || clean.split('/').includes('..')) return '';
  return clean;
}

/**
 * 原生 DeepSeek Harness（Cordis）插件包：没有 Eta 的 plugin.json 时直接读取 package.json。
 * 与 DSH 的 `dsh` 字段保持同构，只做根入口解析并把 apply/inject 交给 Cordis 运行时。
 */
function readDshPackageManifest(dir, directoryName) {
  const pkgPath = path.join(dir, 'package.json');
  let stat;
  try { stat = fs.statSync(pkgPath); } catch { return null; }
  if (!stat.isFile() || stat.size < 2 || stat.size > PLUGIN_MANIFEST_LIMIT) return null;
  let pkg;
  try { pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8')); } catch { return null; }
  if (!pkg || typeof pkg !== 'object' || Array.isArray(pkg)) return null;
  if (pkg.etaPlugin === true) return null;
  if (typeof pkg.name !== 'string' || !pkg.name.trim()) return null;
  const dshMeta = pkg.dsh && typeof pkg.dsh === 'object' && !Array.isArray(pkg.dsh) ? pkg.dsh : null;
  const dshGoMeta = pkg.dshGo && typeof pkg.dshGo === 'object' ? pkg.dshGo : null;
  // 只接收 DSH / Cordis 生态声明的包（dsh 或 dshGo 字段，或 exports["."] 且依赖 @deepseek-ai/cordis）。
  const deps = Object.assign({}, pkg.dependencies || {}, pkg.peerDependencies || {});
  const hasCordis = Object.prototype.hasOwnProperty.call(deps, '@deepseek-ai/cordis') || Object.prototype.hasOwnProperty.call(deps, 'cordis');
  if (!dshMeta && !dshGoMeta && !hasCordis) return null;
  const relative = dshPackageEntryRelative(dir, pkg);
  if (!relative) throw codedError('PLUGIN_ENTRY_MISSING', 'package.json has no loadable root entry');
  const entryPath = path.resolve(dir, relative);
  if (!entryPath.startsWith(path.resolve(dir) + path.sep)) throw codedError('PLUGIN_ENTRY_INVALID', 'entry escapes plugin directory');
  let entryStat;
  try { entryStat = fs.statSync(entryPath); } catch { throw codedError('PLUGIN_ENTRY_MISSING', 'entry file is missing'); }
  if (!entryStat.isFile() || entryStat.size < 1 || entryStat.size > PLUGIN_ENTRY_LIMIT) throw codedError('PLUGIN_ENTRY_INVALID', 'entry file size is invalid');
  const config = {};
  const rawConfig = dshMeta && dshMeta.config && typeof dshMeta.config === 'object' && !Array.isArray(dshMeta.config) ? dshMeta.config : null;
  if (rawConfig) {
    try {
      const text = JSON.stringify(rawConfig);
      if (text && Buffer.byteLength(text, 'utf8') <= 8192) Object.assign(config, JSON.parse(text));
    } catch {}
  }
  return {
    id: directoryName,
    owner: null,
    name: typeof pkg.name === 'string' && pkg.name.trim() ? pkg.name.trim().slice(0, 120) : directoryName,
    version: typeof pkg.version === 'string' && pkg.version.trim() ? pkg.version.trim().slice(0, 64) : '0.0.0',
    description: typeof pkg.description === 'string' ? pkg.description.slice(0, 240) : '',
    dir,
    entryPath,
    timeoutMs: 3000,
    compat: 'cordis',
    provides: [],
    requires: [],
    config,
    installDependencies: false,
    allowInstallScripts: false,
    dshPackage: {
      name: pkg.name.trim(),
      version: typeof pkg.version === 'string' ? pkg.version.trim() : '',
      hasBundlePatch: !!(dshMeta && dshMeta.bundle && dshMeta.bundle.patch),
      bundlePatchPaths: (() => {
        const rawPatch = dshMeta && dshMeta.bundle ? dshMeta.bundle.patch : null;
        const list = Array.isArray(rawPatch) ? rawPatch : (rawPatch ? [rawPatch] : []);
        return list.filter((item) => typeof item === 'string' && item.length <= 200).slice(0, 16);
      })(),
      hasClient: !!(pkg.exports && typeof pkg.exports === 'object' && Object.prototype.hasOwnProperty.call(pkg.exports, './client')) || !!(dshMeta && dshMeta.client && typeof dshMeta.client === 'object'),
      capabilities: dshMeta && Array.isArray(dshMeta.capabilities) ? dshMeta.capabilities.filter((item) => typeof item === 'string').slice(0, 16) : [],
    },
  };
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
    const dshManifest = readDshPackageManifest(dir, directoryName);
    if (dshManifest) return dshManifest;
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

function pluginReferencedPackages(dir) {
  const found = new Set();
  const importPattern = /(?:from\s+|import\s*\(\s*|require\s*\(\s*)['"]([^'"]+)['"]/g;
  const entryPattern = /import\s*['"]([^'"]+)['"]/g;
  let files = 0;
  let bytes = 0;
  const maxFiles = 160;
  const maxBytes = 3 * 1024 * 1024;
  const walk = (current, depth) => {
    if (files >= maxFiles || bytes >= maxBytes || depth > 5) return;
    let entries;
    try { entries = fs.readdirSync(current, { withFileTypes: true }); } catch { return; }
    for (const entry of entries) {
      if (files >= maxFiles || bytes >= maxBytes) return;
      if (entry.name === 'node_modules' || entry.name === '.git' || entry.name === '.reload') continue;
      const target = path.join(current, entry.name);
      if (entry.isDirectory()) { walk(target, depth + 1); continue; }
      if (!entry.isFile() || !/\.(?:m?js|cjs)$/.test(entry.name)) continue;
      let content;
      try {
        const stat = fs.statSync(target);
        if (stat.size > 512 * 1024) continue;
        bytes += stat.size;
        files += 1;
        content = fs.readFileSync(target, 'utf8');
      } catch { continue; }
      for (const pattern of [importPattern, entryPattern]) {
        pattern.lastIndex = 0;
        let match;
        while ((match = pattern.exec(content))) {
          const spec = match[1];
          if (!spec || spec.startsWith('.') || spec.startsWith('/') || spec.startsWith('node:')) continue;
          const parts = spec.split('/');
          found.add(spec.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0]);
        }
      }
    }
  };
  walk(dir, 0);
  return found;
}

function onlinePeerPackages(dir, manifest) {
  const peers = { ...(manifest && manifest.peerDependencies), ...(manifest && manifest.optionalDependencies) };
  const names = Object.keys(peers);
  if (names.length === 0) return [];
  const shimNames = new Set(DSH_SHIM_PACKAGES.map((shim) => shim.name));
  const referenced = pluginReferencedPackages(dir);
  return names.filter((name) => {
    if (shimNames.has(name) || referenced.has(name) === false) return false;
    if (fs.existsSync(path.join(dir, 'node_modules', ...name.split('/'), 'package.json'))) return false;
    return true;
  }).map((name) => `${name}@${String(peers[name] || '*')}`);
}

function splitPackageSpec(spec) {
  const text = String(spec || '').trim();
  if (text.startsWith('@')) {
    const index = text.indexOf('@', 1);
    return index < 0 ? [text, '*'] : [text.slice(0, index), text.slice(index + 1)];
  }
  const index = text.indexOf('@');
  return index < 0 ? [text, '*'] : [text.slice(0, index), text.slice(index + 1)];
}

function mergeNodeModulesInto(sourceModules, targetModules) {
  fs.mkdirSync(targetModules, { recursive: true });
  for (const entry of fs.readdirSync(sourceModules, { withFileTypes: true })) {
    if (entry.name.startsWith('.')) continue;
    const source = path.join(sourceModules, entry.name);
    if (entry.name.startsWith('@') && entry.isDirectory()) {
      for (const child of fs.readdirSync(source, { withFileTypes: true })) {
        const from = path.join(source, child.name);
        const to = path.join(targetModules, entry.name, child.name);
        if (fs.existsSync(to)) continue;
        fs.mkdirSync(path.dirname(to), { recursive: true });
        fs.cpSync(from, to, { recursive: true });
      }
      continue;
    }
    const to = path.join(targetModules, entry.name);
    if (fs.existsSync(to)) continue;
    fs.cpSync(source, to, { recursive: true });
  }
}


// ---- DSH 按需联网补全：仅拉取真实插件缺失的 npm 依赖与官方完整包文件，不安装 npm 二进制、不执行生命周期脚本 ----
const npmMetaCache = new Map();
let npmCacheHits = 0;

function unquoteYaml(value) {
  let text = String(value || '').trim();
  if ((text.startsWith('"') && text.endsWith('"')) || (text.startsWith("'") && text.endsWith("'"))) {
    text = text.slice(1, -1).replace(/''/g, "'").replace(/\\"/g, '"');
  }
  return text;
}

function parseMiniYamlScalar(raw) {
  const text = unquoteYaml(raw);
  if (text === 'true') return true;
  if (text === 'false') return false;
  if (text === 'null' || text === '~') return null;
  if (/^-?\d+(?:\.\d+)?$/.test(text)) return Number(text);
  if (text.startsWith('[') && text.endsWith(']')) {
    try { return JSON.parse(text.replace(/'/g, '"')); } catch { return text.slice(1, -1).split(',').map((item) => unquoteYaml(item)); }
  }
  return text;
}

function parseCordisPatchRows(text) {
  const lines = String(text || '').split(/\r?\n/);
  const rows = [];
  for (let i = 0; i < lines.length; i++) {
    const start = /^(\s*)-\s+id:\s*(.+?)\s*$/.exec(lines[i]);
    if (!start) continue;
    const rowIndent = start[1].length;
    const row = { id: unquoteYaml(start[2]), name: '', disabled: false, config: {} };
    let j = i + 1;
    for (; j < lines.length; j++) {
      const line = lines[j];
      if (!line.trim() || /^\s*#/.test(line)) continue;
      const indent = line.length - line.trimStart().length;
      if (indent <= rowIndent && /^\s*-/.test(line)) break;
      if (indent <= rowIndent && /^\s*[A-Za-z_]/.test(line)) break;
      const body = line.trim();
      const kv = /^([A-Za-z0-9_-]+):\s*(.*)$/.exec(body);
      if (!kv) continue;
      if (indent === rowIndent + 2 && kv[1] === 'name') row.name = unquoteYaml(kv[2]);
      else if (indent === rowIndent + 2 && kv[1] === 'disabled') row.disabled = parseMiniYamlScalar(kv[2]) === true;
      else if (indent === rowIndent + 2 && kv[1] === 'config' && kv[2] === '') {
        const configIndent = indent;
        let k = j + 1;
        for (; k < lines.length; k++) {
          const child = lines[k];
          if (!child.trim() || /^\s*#/.test(child)) continue;
          const childIndent = child.length - child.trimStart().length;
          if (childIndent <= configIndent) break;
          const ck = /^([A-Za-z0-9_.-]+):\s*(.*)$/.exec(child.trim());
          if (ck && ck[2] !== '' && ck[2] !== '|' && ck[2] !== '>') row.config[ck[1]] = parseMiniYamlScalar(ck[2]);
        }
      }
    }
    rows.push(row);
  }
  return rows;
}

function dshExportRelative(pkg, subpath) {
  const exportsField = pkg && pkg.exports;
  const pick = (value) => {
    if (typeof value === 'string') return value;
    if (Array.isArray(value)) { for (const item of value) { const found = pick(item); if (found) return found; } return ''; }
    if (value && typeof value === 'object') {
      for (const key of ['import', 'default', 'require', 'node', 'module']) if (value[key] !== undefined) { const found = pick(value[key]); if (found) return found; }
      for (const child of Object.values(value)) { const found = pick(child); if (found) return found; }
    }
    return '';
  };
  if (exportsField && typeof exportsField === 'object' && !Array.isArray(exportsField)) {
    if (Object.prototype.hasOwnProperty.call(exportsField, subpath)) return pick(exportsField[subpath]);
    const star = exportsField['./*'];
    if (star && subpath.startsWith('./')) {
      const replaced = pick(star);
      if (replaced) return replaced.replace(/\*/g, subpath.slice(2));
    }
  }
  if (exportsField && typeof exportsField === 'string' && subpath === '.') return exportsField;
  return '';
}

function resolveDshBundleEntries(dir, pkg, meta) {
  const packageName = pkg && typeof pkg.name === 'string' ? pkg.name.trim() : '';
  const rawPatch = pkg && pkg.dsh && pkg.dsh.bundle ? pkg.dsh.bundle.patch : null;
  const patchList = Array.isArray(rawPatch) ? rawPatch : (rawPatch ? [rawPatch] : []);
  const entries = [];
  const seen = new Set();
  for (const rawPath of patchList.slice(0, 16)) {
    if (typeof rawPath !== 'string' || rawPath.length > 200) continue;
    const patchFile = path.resolve(dir, rawPath);
    if (!patchFile.startsWith(path.resolve(dir) + path.sep)) continue;
    let stat;
    try { stat = fs.statSync(patchFile); } catch { continue; }
    if (!stat.isFile() || stat.size < 2 || stat.size > 128 * 1024) continue;
    let patchText;
    try { patchText = fs.readFileSync(patchFile, 'utf8'); } catch { continue; }
    for (const row of parseCordisPatchRows(patchText)) {
      if (row.disabled || !row.name || !packageName) continue;
      let subpath = null;
      if (row.name === packageName) subpath = '.';
      else if (row.name.startsWith(packageName + '/')) subpath = './' + row.name.slice(packageName.length + 1);
      else if (row.name.startsWith('.')) subpath = row.name.startsWith('./') ? row.name : './' + row.name.slice(1);
      if (!subpath) continue;
      let relative = dshExportRelative(pkg, subpath);
      if (!relative) {
        const guess = subpath === '.' ? (typeof pkg.main === 'string' ? pkg.main : 'index.js') : subpath.replace(/^\.\//, '');
        for (const candidate of [guess, guess + '.js', guess + '.mjs']) {
          if (fs.existsSync(path.resolve(dir, candidate))) { relative = candidate; break; }
        }
      }
      if (!relative) continue;
      const clean = String(relative).replace(/\\/g, '/').replace(/^\.\//, '');
      const entryPath = path.resolve(dir, clean);
      if (!entryPath.startsWith(path.resolve(dir) + path.sep) || seen.has(entryPath)) continue;
      let entryStat;
      try { entryStat = fs.statSync(entryPath); } catch { continue; }
      if (!entryStat.isFile() || entryStat.size < 1 || entryStat.size > PLUGIN_ENTRY_LIMIT) continue;
      seen.add(entryPath);
      entries.push({ id: row.id || path.basename(entryPath), entryPath, config: row.config || {} });
    }
  }
  return entries;
}

function parseSemverParts(version) {
  const match = /^v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?/.exec(String(version || '').trim());
  if (!match) return null;
  return { major: Number(match[1]), minor: Number(match[2] || 0), patch: Number(match[3] || 0), pre: match[4] || '' };
}

function compareSemver(a, b) {
  for (const key of ['major', 'minor', 'patch']) {
    if (a[key] !== b[key]) return a[key] - b[key];
  }
  if (a.pre === b.pre) return 0;
  if (!a.pre) return 1;
  if (!b.pre) return -1;
  return a.pre < b.pre ? -1 : 1;
}

function pickNpmVersion(packument, spec) {
  const versions = packument && packument.versions && typeof packument.versions === 'object' ? packument.versions : {};
  const wanted = String(spec || 'latest').trim() || 'latest';
  if (wanted === 'latest' || wanted === '*') return packument['dist-tags'] && packument['dist-tags'].latest ? packument['dist-tags'].latest : Object.keys(versions).pop();
  if (versions[wanted]) return wanted;
  let range = wanted;
  if (range.startsWith('npm:')) range = range.split('@').pop();
  if (range.startsWith('workspace:')) range = range.slice(10) || '*';
  const prefix = range[0] === '^' || range[0] === '~' ? range[0] : '';
  const baseText = prefix ? range.slice(1) : range.replace(/^>=?/, '');
  const base = parseSemverParts(baseText);
  if (!base) return packument['dist-tags'] && packument['dist-tags'].latest ? packument['dist-tags'].latest : Object.keys(versions).pop();
  let best = null;
  for (const [version, meta] of Object.entries(versions)) {
    if (meta && meta.deprecated && Object.keys(versions).length > 1) continue;
    const parsed = parseSemverParts(version);
    if (!parsed || compareSemver(parsed, base) < 0) continue;
    if (prefix === '^' && parsed.major !== base.major) continue;
    if (prefix === '~' && (parsed.major !== base.major || parsed.minor !== base.minor)) continue;
    if (!base.pre && parsed.pre) continue;
    if (!best || compareSemver(parsed, best.parsed) > 0) best = { version, parsed };
  }
  return best ? best.version : (packument['dist-tags'] && packument['dist-tags'].latest ? packument['dist-tags'].latest : Object.keys(versions).pop());
}

async function fetchBufferLimited(url, maxBytes, timeoutMs = 20000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(url, { signal: controller.signal, headers: { 'user-agent': 'eta-sidecar/4.0 (+lightweight-dsh-compat)' } });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const length = Number(response.headers.get('content-length') || '0');
    if (length > maxBytes) throw new Error(`response too large (${length})`);
    const chunks = [];
    let total = 0;
    const reader = response.body && response.body.getReader ? response.body.getReader() : null;
    if (reader) {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        total += value.byteLength;
        if (total > maxBytes) { try { await reader.cancel(); } catch {} throw new Error('response too large'); }
        chunks.push(Buffer.from(value));
      }
    } else {
      const buffer = Buffer.from(await response.arrayBuffer());
      if (buffer.length > maxBytes) throw new Error('response too large');
      return buffer;
    }
    return Buffer.concat(chunks, total);
  } finally {
    clearTimeout(timer);
  }
}

function npmRegistryBase() {
  const raw = String(process.env.ETA_NPM_REGISTRY || '').trim().replace(/\/+$/, '');
  if (!raw) return 'https://registry.npmjs.org';
  if (raw.startsWith('https://') || raw.startsWith('http://127.0.0.1:') || raw.startsWith('http://localhost:')) return raw;
  return 'https://registry.npmjs.org';
}
async function fetchNpmPackument(name) {
  const key = String(name || '');
  if (npmMetaCache.has(key)) return npmMetaCache.get(key);
  const url = `${npmRegistryBase()}/${encodeURIComponent(key).replace(/%40/g, '@').replace(/%2F/gi, '%2f')}`;
  const buffer = await fetchBufferLimited(url, 16 * 1024 * 1024, 20000);
  const packument = JSON.parse(buffer.toString('utf8'));
  if (npmMetaCache.size >= 80) npmMetaCache.delete(npmMetaCache.keys().next().value);
  npmMetaCache.set(key, packument);
  return packument;
}

function extractNpmTarball(tarballBuffer, destDir, options = {}) {
  const maxFiles = options.maxFiles || 600;
  const maxTotal = options.maxTotal || 32 * 1024 * 1024;
  let tar;
  try { tar = zlib.gunzipSync(tarballBuffer, { maxOutputLength: maxTotal + 4 * 1024 * 1024 }); }
  catch (error) { throw new Error(`invalid npm tarball: ${String(error && error.message ? error.message : error)}`); }
  const readString = (buffer, start, length) => {
    let end = start;
    while (end < start + length && buffer[end] !== 0) end++;
    return buffer.subarray(start, end).toString('utf8');
  };
  fs.mkdirSync(destDir, { recursive: true });
  let offset = 0;
  let files = 0;
  let total = 0;
  while (offset + 512 <= tar.length) {
    const header = tar.subarray(offset, offset + 512);
    let allZero = true;
    for (let i = 0; i < 512; i++) if (header[i] !== 0) { allZero = false; break; }
    if (allZero) break;
    const name = readString(header, 0, 100);
    const sizeText = readString(header, 124, 12).trim();
    const size = sizeText ? parseInt(sizeText, 8) : 0;
    if (!Number.isFinite(size) || size < 0 || size > 8 * 1024 * 1024) break;
    const type = String.fromCharCode(header[156] || 48);
    const prefix = readString(header, 345, 155);
    const fullName = prefix ? `${prefix}/${name}` : name;
    offset += 512;
    const data = tar.subarray(offset, offset + size);
    offset += Math.ceil(size / 512) * 512;
    if (type !== '0' && type !== '\0' && type !== '7') continue;
    const relative = fullName.replace(/^package\//, '').replace(/\\/g, '/');
    if (!relative || relative.startsWith('/') || relative.split('/').includes('..')) continue;
    if (relative === 'package.json' && !destDir.endsWith(path.sep + 'package') && options.metaOnly) { /* not used */ }
    files++;
    total += size;
    if (files > maxFiles || total > maxTotal) throw new Error('npm package exceeds safety limits');
    const target = path.join(destDir, ...relative.split('/'));
    if (!target.startsWith(path.resolve(destDir) + path.sep)) continue;
    if (options.missingOnly && fs.existsSync(target)) continue;
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.writeFileSync(target, data);
  }
  if (files === 0) throw new Error('npm package tarball is empty');
  return files;
}

async function fetchNpmPackageToDir(name, version, tmpDir, metaDoc) {
  const cacheDir = path.join(dataDir, '.npm-cache', 'tarballs');
  try { fs.mkdirSync(cacheDir, { recursive: true }); } catch {}
  const registryBase = npmRegistryBase();
  const cacheKey = crypto.createHash('sha1').update(`${registryBase}|${name}@${version}`).digest('hex') + '.tgz';
  const cacheFile = path.join(cacheDir, cacheKey);
  let tarball;
  try { tarball = fs.readFileSync(cacheFile); } catch { tarball = null; }
  const largeEffect = name === 'effect';
  const maxTarball = largeEffect ? 24 * 1024 * 1024 : 10 * 1024 * 1024;
  if (tarball && tarball.length > 0 && tarball.length <= maxTarball) {
    npmCacheHits++;
  } else {
    const dist = metaDoc && metaDoc.dist ? metaDoc.dist : {};
    const tarballUrl = typeof dist.tarball === 'string' ? dist.tarball : '';
    if (!tarballUrl.startsWith(registryBase + '/') && !tarballUrl.startsWith('https://registry.npmjs.org/')) throw new Error('unexpected npm tarball host');
    const expectedIntegrity = typeof dist.integrity === 'string' ? dist.integrity : '';
    tarball = await fetchBufferLimited(tarballUrl, largeEffect ? 24 * 1024 * 1024 : 12 * 1024 * 1024, 30000);
    if (expectedIntegrity.startsWith('sha512-')) {
      const actual = 'sha512-' + crypto.createHash('sha512').update(tarball).digest('base64');
      if (actual !== expectedIntegrity) throw new Error('npm tarball integrity mismatch');
    } else if (expectedIntegrity.startsWith('sha1-')) {
      const actual = 'sha1-' + crypto.createHash('sha1').update(tarball).digest('base64');
      if (actual !== expectedIntegrity) throw new Error('npm tarball integrity mismatch');
    }
    try {
      const entries = fs.existsSync(cacheDir) ? fs.readdirSync(cacheDir) : [];
      if (entries.length >= 80) {
        for (const entry of entries.slice(0, entries.length - 60)) { try { fs.unlinkSync(path.join(cacheDir, entry)); } catch {} }
      }
      fs.writeFileSync(cacheFile, tarball);
    } catch {}
  }
  if (largeEffect) return extractNpmTarball(tarball, tmpDir, { maxFiles: 4000, maxTotal: 72 * 1024 * 1024 });
  return extractNpmTarball(tarball, tmpDir, { maxFiles: 1600, maxTotal: 64 * 1024 * 1024 });
}

function isShimmedNpmPackage(name) {
  try {
    return Array.isArray(DSH_SHIM_PACKAGES) && DSH_SHIM_PACKAGES.some((shim) => shim && shim.name === name);
  } catch { return false; }
}

async function installNpmTree(pluginDir, rootName, rootSpec) {
  const modulesDir = path.join(pluginDir, 'node_modules');
  fs.mkdirSync(modulesDir, { recursive: true });
  const queue = [{ name: rootName, spec: rootSpec || 'latest', depth: 0 }];
  const seen = new Set();
  let installed = 0;
  const deadline = Date.now() + 45000;
  while (queue.length > 0 && installed < 45 && Date.now() < deadline) {
    const item = queue.shift();
    if (!item || !item.name || seen.has(item.name)) continue;
    seen.add(item.name);
    if (item.name.startsWith('@deepseek-ai/') || (isShimmedNpmPackage(item.name) && item.name !== 'zod')) continue;
    const target = path.join(modulesDir, ...item.name.split('/'));
    if (fs.existsSync(path.join(target, 'package.json'))) continue;
    let packument;
    try { packument = await fetchNpmPackument(item.name); } catch (error) { console.warn(`[eta-sidecar] npm 元数据获取失败 ${item.name}: ${String(error && error.message ? error.message : error).slice(0, 120)}`); continue; }
    const version = pickNpmVersion(packument, item.spec);
    const metaDoc = packument.versions && packument.versions[version];
    if (!metaDoc) continue;
    const tmp = fs.mkdtempSync(path.join(modulesDir, '.eta-npm-'));
    try {
      await fetchNpmPackageToDir(item.name, version, tmp, metaDoc);
      let extractedPkg = {};
      try { extractedPkg = JSON.parse(fs.readFileSync(path.join(tmp, 'package.json'), 'utf8')); } catch {}
      if (fs.existsSync(target)) fs.rmSync(target, { recursive: true, force: true });
      fs.mkdirSync(path.dirname(target), { recursive: true });
      try { fs.renameSync(tmp, target); }
      catch { fs.cpSync(tmp, target, { recursive: true }); fs.rmSync(tmp, { recursive: true, force: true }); }
      installed++;
      console.log(`[eta-sidecar] 按需联网补齐 npm 依赖：${item.name}@${version}`);
      if (item.depth < 3) {
        const deps = extractedPkg && extractedPkg.dependencies && typeof extractedPkg.dependencies === 'object' ? extractedPkg.dependencies : {};
        for (const [depName, depSpec] of Object.entries(deps).slice(0, 40)) {
          if (typeof depName === 'string' && typeof depSpec === 'string') queue.push({ name: depName, spec: depSpec, depth: item.depth + 1 });
        }
      }
    } catch (error) {
      try { fs.rmSync(tmp, { recursive: true, force: true }); } catch {}
      console.warn(`[eta-sidecar] npm 依赖安装失败 ${item.name}@${version}: ${String(error && error.message ? error.message : error).slice(0, 140)}`);
    }
  }
}

function declaredSpecForImporter(pluginDir, error, pkgName) {
  const message = String(error && error.message ? error.message : error);
  const match = /imported from\s+(\/[^\s:]+)/.exec(message);
  if (!match) return '';
  const mapped = String(match[1]);
  const starts = [path.dirname(mapped)];
  const nmIndex = mapped.lastIndexOf('/node_modules/');
  if (nmIndex >= 0) starts.push(path.dirname(path.join(pluginDir, 'node_modules', mapped.slice(nmIndex + '/node_modules/'.length))));
  for (const start of starts) {
    let dir = start;
    for (let depth = 0; depth < 12; depth++) {
      if (!dir) break;
      try {
        const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
        const spec = (pkg.dependencies && pkg.dependencies[pkgName]) || (pkg.optionalDependencies && pkg.optionalDependencies[pkgName]) || (pkg.peerDependencies && pkg.peerDependencies[pkgName]);
        if (typeof spec === 'string' && spec) return spec;
      } catch {}
      const parent = path.dirname(dir);
      if (parent === dir) break;
      dir = parent;
    }
  }
  return '';
}
function missingPackageFromImportError(error) {
  const message = String(error && error.message ? error.message : error);
  const patterns = [
    /Cannot find package ['"]([^'"]+)['"] imported from/i,
    /Cannot find module ['"]([^'"]+)['"] imported from/i,
    /Cannot find package ['"]([^'"]+)['"]/i,
    /Cannot find module ['"]([^'"]+)['"]/i,
  ];
  for (const pattern of patterns) {
    const match = pattern.exec(message);
    if (!match) continue;
    const spec = match[1];
    if (!spec || spec.startsWith('.') || spec.startsWith('/') || spec.startsWith('node:') || spec.startsWith('file:')) continue;
    if (spec.startsWith('@deepseek-ai/') || spec === 'cordis' || spec === 'schemastery') return null;
    const parts = spec.split('/');
    return parts[0].startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
  }
  return null;
}

async function ensureOnDemandNpmImport(pluginDir, error) {
  const pkgName = missingPackageFromImportError(error);
  if (!pkgName) return false;
  let manifest = {};
  try { manifest = JSON.parse(fs.readFileSync(path.join(pluginDir, 'package.json'), 'utf8')); } catch {}
  const declared = Object.assign({}, manifest.dependencies || {}, manifest.optionalDependencies || {});
  const spec = declaredSpecForImporter(pluginDir, error, pkgName) || declared[pkgName] || (pkgName === 'effect' ? '^4.1.0' : 'latest');
  await installNpmTree(pluginDir, pkgName, spec);
  return fs.existsSync(path.join(pluginDir, 'node_modules', ...pkgName.split('/'), 'package.json'));
}
const registeredGlobalNpmPaths = new Set();
function registerGlobalNpmPath(pluginDir) {
  try {
    const modules = path.join(pluginDir, 'node_modules');
    if (!fs.existsSync(modules) || registeredGlobalNpmPaths.has(modules)) return;
    if (registeredGlobalNpmPaths.size >= 48) return;
    registeredGlobalNpmPaths.add(modules);
    const current = String(process.env.NODE_PATH || '').split(path.delimiter).filter(Boolean);
    current.push(modules);
    process.env.NODE_PATH = Array.from(new Set(current)).join(path.delimiter);
    Module._initPaths();
  } catch {}
}

async function prepareDshPackage(meta) {
  if (!meta || meta.compat !== 'cordis' || !meta.dshPackage) return;
  const dir = meta.dir;
  const pkgPath = path.join(dir, 'package.json');
  let pkg;
  try { pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8')); } catch { return; }
  const rawPatch = pkg && pkg.dsh && pkg.dsh.bundle ? pkg.dsh.bundle.patch : null;
  const patchList = Array.isArray(rawPatch) ? rawPatch : (rawPatch ? [rawPatch] : []);
  const missingDeclaredFile = patchList.some((item) => {
    if (typeof item !== 'string' || item.length > 200) return false;
    const file = path.resolve(dir, item);
    return file.startsWith(path.resolve(dir) + path.sep) && !fs.existsSync(file);
  });
  if (missingDeclaredFile && typeof pkg.name === 'string' && typeof pkg.version === 'string' && /^\d+\.\d+\.\d+/.test(pkg.version) && !pkg.name.startsWith('eta-')) {
    try {
      console.log(`[eta-sidecar] 检测到不完整 DSH 包，联网补齐官方文件：${pkg.name}@${pkg.version}`);
      const packument = await fetchNpmPackument(pkg.name);
      const metaDoc = packument.versions && packument.versions[pkg.version];
      if (metaDoc) {
        const tmp = fs.mkdtempSync(path.join(dataDir, '.npm-repair-'));
        try {
          await fetchNpmPackageToDir(pkg.name, pkg.version, tmp, metaDoc);
          let copied = 0;
          const copyMissing = (fromDir, toDir) => {
            for (const entry of fs.readdirSync(fromDir, { withFileTypes: true })) {
              if (entry.name === 'package.json' && fromDir === tmp) continue;
              if (entry.name === 'node_modules' || entry.name === '.git') continue;
              const from = path.join(fromDir, entry.name);
              const to = path.join(toDir, entry.name);
              if (entry.isDirectory()) {
                if (copied > 500) return;
                fs.mkdirSync(to, { recursive: true });
                copyMissing(from, to);
              } else if (entry.isFile()) {
                if (copied > 500) return;
                if (!fs.existsSync(to)) { fs.copyFileSync(from, to); copied++; }
              }
            }
          };
          copyMissing(tmp, dir);
          if (copied > 0) console.log(`[eta-sidecar] 已补齐 ${copied} 个缺失文件：${pkg.name}@${pkg.version}`);
          try { pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8')); } catch {}
        } finally {
          try { fs.rmSync(tmp, { recursive: true, force: true }); } catch {}
        }
      }
    } catch (error) {
      console.warn(`[eta-sidecar] DSH 包联网补全失败 ${pkg.name}@${pkg.version}: ${String(error && error.message ? error.message : error).slice(0, 140)}`);
    }
  }
  meta.dshPackage.bundleEntries = resolveDshBundleEntries(dir, pkg, meta);
}

function ensurePluginDependencies(dir, meta) {
  if (!meta.installDependencies) return;
  const manifestPath = path.join(dir, 'package.json');
  let manifest;
  try {
    manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  } catch {
    throw codedError('PLUGIN_DEPENDENCY_MANIFEST_INVALID', 'installDependencies requires a valid package.json');
  }
  const dependencies = { ...(manifest && manifest.dependencies), ...(manifest && manifest.optionalDependencies) };
  const onlinePeers = onlinePeerPackages(dir, manifest);
  if (packageDependenciesReady(dir) && onlinePeers.length === 0) return;
  if (Object.keys(dependencies).length === 0 && onlinePeers.length === 0) return;
  const cacheDir = path.join(dataDir, '.npm-cache');
  try { fs.mkdirSync(cacheDir, { recursive: true }); } catch {}
  const args = ['install', '--omit=dev', '--omit=peer', '--legacy-peer-deps', '--no-package-lock', '--no-audit', '--no-fund', '--loglevel=error', '--no-update-notifier'];
  if (!meta.allowInstallScripts) args.push('--ignore-scripts');
  const npmCommand = process.platform === 'win32' ? 'npm.cmd' : 'npm';
  const runNpm = (cwd, extraArgs = []) => spawnSync(npmCommand, [...args, ...extraArgs], {
    cwd,
    env: { ...process.env, npm_config_cache: cacheDir, npm_config_fund: 'false', npm_config_audit: 'false' },
    encoding: 'utf8',
    timeout: 120000,
    maxBuffer: 1024 * 1024,
  });
  const runNpmChecked = (cwd, extraArgs, label) => {
    let result = runNpm(cwd, extraArgs);
    if (result.error || result.status !== 0) {
      const offline = runNpm(cwd, ['--offline', '--prefer-offline', ...extraArgs]);
      if (!offline.error && offline.status === 0) {
        console.log(`[eta-sidecar] 已通过 npm 缓存离线${label}`);
        return true;
      }
      const detail = String(result.error ? result.error.message : (result.stderr || result.stdout || offline.stderr || offline.stdout || 'npm install failed')).trim().split('\n').slice(-4).join(' | ');
      throw codedError('PLUGIN_DEPENDENCY_INSTALL_FAILED', detail.slice(0, 300));
    }
    return false;
  };
  if (!packageDependenciesReady(dir)) {
    const cached = runNpmChecked(dir, [], '为插件安装依赖');
    if (!cached) console.log(`[eta-sidecar] 已为插件 ${meta.id} 安装 npm 依赖`);
  }

  if (onlinePeers.length > 0) {
    const stageDir = fs.mkdtempSync(path.join(dataDir, '.peer-install-'));
    try {
      const stageManifest = { name: 'eta-peer-stage', private: true, dependencies: {} };
      for (const spec of onlinePeers) {
        const [name, range] = splitPackageSpec(spec);
        if (name) stageManifest.dependencies[name] = range || '*';
      }
      fs.writeFileSync(path.join(stageDir, 'package.json'), JSON.stringify(stageManifest));
      runNpmChecked(stageDir, [], `为插件 ${meta.id} 补齐宿主 peer 包`);
      mergeNodeModulesInto(path.join(stageDir, 'node_modules'), path.join(dir, 'node_modules'));
      console.log(`[eta-sidecar] 已联网为插件 ${meta.id} 补齐宿主 peer 包：${onlinePeers.join(', ')}`);
    } finally {
      try { fs.rmSync(stageDir, { recursive: true, force: true }); } catch {}
    }
  }}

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
      const outerArgs = Array.isArray(args) ? [...args] : [];
      const inner = typeof outerArgs[outerArgs.length - 1] === 'function' ? outerArgs.pop() : () => undefined;
      depth += 1;
      try {
        let index = 0;
        const dispatch = async () => {
          while (index < entries.length && !entries[index].active) index += 1;
          const entry = entries[index++];
          if (!entry) return await inner();
          let called = false;
          const next = () => {
            if (called) throw new Error('next() called multiple times');
            called = true;
            return dispatch();
          };
          return await entry.handler(...outerArgs, next);
        };
        return await dispatch();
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


function createSidecarJobRegistry() {
  const records = new Map();
  const completedListeners = new Set();
  const controllers = new Set();
  const RETAIN_BYTES = 256 * 1024;
  const SETTLED_RETAIN_BYTES = 64 * 1024;
  const MAX_JOBS = 64;
  const isTerminalStatus = (status) => status === 'completed' || status === 'killed' || status === 'failed';
  const ownerKey = (owner) => (owner && typeof owner === 'object' && owner.id !== undefined ? String(owner.id) : (owner === undefined || owner === null ? '' : String(owner)));
  const visibleTo = (job, caller) => !job.owner || (caller !== undefined && caller !== null && ownerKey(job.owner) === ownerKey(caller));
  const requireJob = (id) => {
    const key = typeof id === 'string' ? id : String(id || '');
    const job = records.get(key);
    if (!job) throw codedError('JOB_NOT_FOUND', `job not found: ${key}`);
    return job;
  };
  const assertAccess = (job, caller) => {
    if (!job.owner) return;
    if (caller === undefined || caller === null || ownerKey(job.owner) !== ownerKey(caller)) throw codedError('JOB_FOREIGN_SESSION', `job ${job.id} belongs to another session`);
  };
  const trimJob = (job, cap) => {
    while (job.chunks.length > 1) {
      const firstBytes = Buffer.byteLength(job.chunks[0].text, 'utf8');
      if (job.retainedBytes - firstBytes < cap) break;
      const dropped = job.chunks.shift();
      job.retainedBytes -= firstBytes;
      const nextAt = job.chunks.length ? job.chunks[0].at : job.totalBytes;
      job.earliest = nextAt;
      void dropped;
    }
    if (job.chunks.length === 1 && job.retainedBytes > cap) {
      const first = job.chunks[0];
      const buf = Buffer.from(first.text, 'utf8');
      const drop = buf.length - cap;
      const kept = buf.subarray(drop).toString('utf8');
      const keptBytes = Buffer.byteLength(kept, 'utf8');
      first.text = kept;
      first.at = first.at + (buf.length - keptBytes);
      job.retainedBytes = keptBytes;
      job.earliest = first.at;
    }
    if (job.chunks.length === 0) job.earliest = job.totalBytes;
  };
  const view = (job) => {
    const snapshot = {
      id: job.id,
      kind: job.kind,
      label: job.label,
      status: job.status,
      startedAt: job.startedAt,
      reported: job.reported === true,
      output: { total: job.totalBytes, earliest: job.earliest },
    };
    if (job.description !== undefined) snapshot.description = job.description;
    if (job.owner !== undefined) snapshot.owner = ownerKey(job.owner);
    if (job.outputLimitBytes !== undefined) snapshot.outputLimitBytes = job.outputLimitBytes;
    if (job.progress !== undefined) snapshot.progress = job.progress;
    if (job.detail !== undefined) snapshot.detail = job.detail;
    if (job.exitCode !== undefined && job.exitCode !== null) snapshot.exitCode = job.exitCode;
    if (job.finishedAt !== undefined) snapshot.finishedAt = job.finishedAt;
    return snapshot;
  };
  const appendText = (job, text, channel) => {
    if (typeof text !== 'string' || !text || isTerminalStatus(job.status)) return;
    const bytes = Buffer.byteLength(text, 'utf8');
    job.chunks.push({ at: job.totalBytes, text, ...(channel ? { channel: String(channel) } : {}) });
    job.totalBytes += bytes;
    job.retainedBytes += bytes;
    trimJob(job, RETAIN_BYTES);
    job.earliest = job.chunks.length ? job.chunks[0].at : job.totalBytes;
  };
  const refreshOutput = (job) => {
    if (!job.handle || typeof job.handle.readOutput !== 'function' || job.settled) return;
    try {
      const out = job.handle.readOutput();
      const text = typeof out === 'string' ? out : (out && typeof out.delta === 'string' ? out.delta : (out && typeof out.text === 'string' ? out.text : ''));
      if (text) appendText(job, text);
    } catch {}
  };
  const readJob = (job) => {
    refreshOutput(job);
    const from = job.modelCursor;
    const lossy = from < job.earliest;
    const chunks = [];
    for (const chunk of job.chunks) {
      const end = chunk.at + Buffer.byteLength(chunk.text, 'utf8');
      if (end > from) chunks.push({ at: chunk.at, text: chunk.text, ...(chunk.channel ? { channel: chunk.channel } : {}) });
    }
    const text = chunks.map((chunk) => chunk.text).join('');
    job.modelCursor = job.totalBytes;
    const result = job.resultDelivered ? undefined : job.result;
    if (result !== undefined) job.resultDelivered = true;
    if (isTerminalStatus(job.status)) job.reported = true;
    const snapshot = view(job);
    return { text, snapshot, chunks, lossy, ...(result !== undefined ? { result } : {}), job: snapshot };
  };
  const settleJob = (job, outcome, cause) => {
    if (job.settled) return;
    refreshOutput(job);
    const candidate = outcome && typeof outcome === 'object' ? outcome : {};
    let status = isTerminalStatus(candidate.status) ? candidate.status : (cause === 'kill' ? 'killed' : 'failed');
    if (job.status === 'stopping' && job.settleCause === 'kill' && status === 'completed') status = 'killed';
    let detail = candidate.detail !== undefined ? String(candidate.detail) : undefined;
    if (status === 'killed' && job.killReason) detail = detail ? `${detail}: ${job.killReason}` : job.killReason;
    if (candidate.exitCode !== undefined && candidate.exitCode !== null) job.exitCode = candidate.exitCode;
    if (typeof candidate.result === 'string') job.result = candidate.result;
    job.status = status;
    job.detail = detail;
    job.finishedAt = Date.now();
    job.settled = true;
    job.settleCause = job.settleCause || cause || 'producer';
    trimJob(job, SETTLED_RETAIN_BYTES);
    const snapshot = view(job);
    for (const resolve of Array.from(job.waiters)) {
      job.waiters.delete(resolve);
      try { resolve(snapshot); } catch {}
    }
    for (const listener of Array.from(completedListeners)) {
      try { listener(snapshot, job.owner); } catch (error) { console.warn('[eta-sidecar] jobs done listener failed', String(error)); }
    }
  };
  const startJob = (spec, legacy) => {
    const input = spec && typeof spec === 'object' ? spec : {};
    if (!controllers.size) throw codedError('JOB_CONTROLLER_UNAVAILABLE', 'background jobs unavailable: no job controller serves this owner (load @deepseek-ai/dsh-tool-jobs)');
    const kind = typeof input.kind === 'string' && input.kind.trim() ? input.kind.trim() : '';
    const label = typeof input.label === 'string' && input.label.trim() ? input.label.trim() : '';
    if (!kind) throw new Error('invalid job kind: expected a non-empty string');
    if (!label) throw new Error('invalid job label: expected a non-empty string');
    if (records.size >= MAX_JOBS) throw codedError('JOB_LIMIT_REACHED', `background job limit reached (limit: ${MAX_JOBS}); collect and kill unneeded jobs before retrying`);
    const prefix = kind.replace(/[^A-Za-z0-9_.-]/g, '_').slice(0, 40) || 'job';
    let id = '';
    do { id = `${prefix}-${crypto.randomUUID().replace(/-/g, '').slice(0, 16)}`; } while (records.has(id));
    const description = typeof input.description === 'string' && input.description.trim() ? input.description.trim() : undefined;
    const limit = Number.isSafeInteger(input.outputLimitBytes) && input.outputLimitBytes > 0 ? input.outputLimitBytes : undefined;
    const job = {
      id, kind, label, description, owner: input.owner, outputLimitBytes: limit,
      status: 'running', startedAt: Date.now(), chunks: [], retainedBytes: 0, totalBytes: 0, earliest: 0,
      modelCursor: 0, resultDelivered: false, reported: false, result: undefined, detail: undefined,
      exitCode: undefined, finishedAt: undefined, progress: undefined, killReason: undefined,
      settleCause: undefined, settled: false, waiters: new Set(), handle: null,
    };
    records.set(id, job);
    let hooks;
    try {
      if (legacy) {
        if (typeof input.run !== 'function') throw new Error('task run must be a function');
        hooks = input.run();
      } else {
        if (typeof input.run !== 'function') throw new Error('job run must be a function');
        const producer = {
          id,
          append: (text, options) => appendText(job, text, options && options.channel),
          updateProgress: (line) => { if (!isTerminalStatus(job.status)) job.progress = String(line); },
        };
        hooks = input.run(producer);
      }
      if (!hooks || typeof hooks !== 'object') throw new Error('job run must return hooks');
      const done = Promise.resolve(hooks.done).then(
        (outcome) => outcome || { status: 'completed' },
        (error) => ({ status: 'failed', detail: String(error && error.message ? error.message : error) }),
      );
      job.handle = {
        cancel: typeof hooks.cancel === 'function' ? hooks.cancel.bind(hooks) : () => {},
        done,
        ...(typeof hooks.readOutput === 'function' ? { readOutput: hooks.readOutput.bind(hooks) } : {}),
      };
    } catch (error) {
      records.delete(id);
      throw error;
    }
    job.handle.done.then((outcome) => settleJob(job, outcome, job.settleCause || 'producer'));
    return id;
  };
  const killJob = (job, reason) => {
    if (isTerminalStatus(job.status)) return 'already-finished';
    if (job.handle && typeof job.handle.cancel === 'function') job.handle.cancel(reason);
    job.status = 'stopping';
    if (reason !== undefined) job.killReason = String(reason);
    job.settleCause = 'kill';
    return 'requested';
  };
  const waitJob = (job, timeoutMs, signal) => {
    const ms = Number(timeoutMs);
    if (!Number.isFinite(ms) || ms <= 0) throw new Error(`invalid wait timeout: expected a positive number of milliseconds, got ${JSON.stringify(timeoutMs)}`);
    if (isTerminalStatus(job.status)) return Promise.resolve(view(job));
    if (signal && signal.aborted) {
      const error = new Error('wait aborted');
      error.name = 'AbortError';
      return Promise.reject(error);
    }
    return new Promise((resolve, reject) => {
      let done = false;
      const cleanup = () => {
        clearTimeout(timer);
        job.waiters.delete(onSettled);
        if (signal) signal.removeEventListener('abort', onAbort);
      };
      const onSettled = () => { if (done) return; done = true; cleanup(); resolve(view(job)); };
      const onAbort = () => { if (done) return; done = true; cleanup(); const error = new Error('wait aborted'); error.name = 'AbortError'; reject(error); };
      const timer = setTimeout(() => { if (done) return; done = true; cleanup(); resolve(view(job)); }, ms);
      job.waiters.add(onSettled);
      if (signal) signal.addEventListener('abort', onAbort, { once: true });
    });
  };
  const makeFacade = (trackDisposer, legacy) => {
    const facade = {
      get events() { return { subscribe: () => () => {} }; },
      start(spec) { return startJob(spec, legacy); },
      list(caller) { return Array.from(records.values()).filter((job) => visibleTo(job, caller)).map(view); },
      get(id, caller) { const job = requireJob(id); assertAccess(job, caller); return view(job); },
      read(id, caller) { const job = requireJob(id); assertAccess(job, caller); return readJob(job); },
      readAt(id, from, caller) {
        const job = requireJob(id); assertAccess(job, caller);
        refreshOutput(job);
        const offset = Number(from);
        if (!Number.isInteger(offset) || offset < 0) throw new Error(`invalid read offset: expected a non-negative integer, got ${JSON.stringify(from)}`);
        const lossy = offset < job.earliest;
        const chunks = job.chunks.filter((chunk) => chunk.at + Buffer.byteLength(chunk.text, 'utf8') > offset).map((chunk) => ({ at: chunk.at, text: chunk.text, ...(chunk.channel ? { channel: chunk.channel } : {}) }));
        return { chunks, next: job.totalBytes, lossy };
      },
      kill(id, caller, reason) { const job = requireJob(id); assertAccess(job, caller); return killJob(job, reason); },
      wait(id, timeoutMs, caller, signal) { const job = requireJob(id); assertAccess(job, caller); return waitJob(job, timeoutMs, signal); },
      detach() {},
      remove(id, caller) {
        const job = requireJob(id); assertAccess(job, caller);
        if (!isTerminalStatus(job.status)) throw codedError('JOB_STILL_RUNNING', `job ${id} is still running`);
        records.delete(id);
      },
      attachController(name) {
        const token = { name: typeof name === 'string' ? name : 'controller' };
        controllers.add(token);
        let active = true;
        const dispose = () => { if (!active) return; active = false; controllers.delete(token); };
        if (typeof trackDisposer === 'function') trackDisposer(dispose);
        return dispose;
      },
      onJobDone(listener) {
        if (typeof listener !== 'function') throw new Error('jobs.onJobDone requires a function');
        completedListeners.add(listener);
        let active = true;
        const dispose = () => { if (!active) return; active = false; completedListeners.delete(listener); };
        if (typeof trackDisposer === 'function') trackDisposer(dispose);
        return dispose;
      },
    };
    if (legacy) {
      facade.onTaskDone = facade.onJobDone;
    }
    return facade;
  };
  return {
    jobsFacade(trackDisposer) { return makeFacade(trackDisposer, false); },
    tasksFacade(trackDisposer) { return makeFacade(trackDisposer, true); },
    clear() {
      for (const job of Array.from(records.values())) {
        if (isTerminalStatus(job.status)) continue;
        try { if (job.handle && typeof job.handle.cancel === 'function') job.handle.cancel('sidecar reset'); } catch {}
        job.status = job.settleCause === 'kill' ? 'killed' : 'failed';
        job.detail = 'sidecar reset';
        job.finishedAt = Date.now();
        job.settled = true;
      }
      records.clear();
      completedListeners.clear();
      controllers.clear();
    },
  };
}

function createHostStore() {
  return {
    sessions: new Map(),
    agents: new Map(),
    skills: new Map(),
    providers: new Map(),
    subagentRuns: new Map(),
    skillProviders: new Map(),
    attachments: new Map(),
    connectors: new Map(),
    projections: new Map(),
    commands: new Map(),
    workingDirectory: new Map(),
    hostSkills: new Map(),
    hostAgents: new Map(),
    hostSessions: new Map(),
    jobs: null,
    subprocess: null,
    counter: 0,
  };
}
const pluginHostStore = createHostStore();
const pluginInvocationSessions = new Map();
const pluginInvocationAgents = new Map();
const sidecarPtyChildren = new Set();
const sidecarGoalStore = new Map();
const sidecarAgentTeamBoards = new Map();
const sidecarLlmAdapters = new Map();
const sidecarLlmConfigurableProviders = new Map();
const sidecarLlmDiscovery = new Map();
let sidecarLlmRevision = 0;
// DSH Go native-plugin bridge (protocol v1, host half only). Kept intentionally small:
// we expose ctx.dshGo so native plugins register and their host-side logic runs, while the
// Eta client reads contributions/views/invokes through explicit RPC instead of a React client.
const dshGoHostStore = new Map();
let dshGoRevision = 0;
const sidecarCredentialStore = new Map();
const sidecarLocaleDictionaries = new Map();
let sidecarCredentialGeneration = 0;
function resetHostStore() {
  pluginHostStore.sessions.clear();
  pluginInvocationSessions.clear();
  pluginInvocationAgents.clear();
  for (const child of sidecarPtyChildren) { try { child.kill('SIGKILL'); } catch {} }
  sidecarPtyChildren.clear();
  sidecarGoalStore.clear();
  sidecarAgentTeamBoards.clear();
  sidecarLlmAdapters.clear();
  sidecarLlmConfigurableProviders.clear();
  sidecarLlmDiscovery.clear();
  sidecarLlmRevision = 0;
  dshGoHostStore.clear();
  dshGoRevision = 0;
  sidecarCredentialStore.clear();
  sidecarLocaleDictionaries.clear();
  pluginHostStore.agents.clear();
  pluginHostStore.skills.clear();
  pluginHostStore.providers.clear();
  if (pluginHostStore.subagentRuns) pluginHostStore.subagentRuns.clear();
  pluginHostStore.skillProviders.clear();
  pluginHostStore.attachments.clear();
  pluginHostStore.connectors.clear();
  pluginHostStore.projections.clear();
  pluginHostStore.commands.clear();
  pluginHostStore.workingDirectory.clear();
  pluginHostStore.hostSkills.clear();
  pluginHostStore.hostAgents.clear();
  pluginHostStore.hostSessions.clear();
  if (pluginHostStore.jobs) pluginHostStore.jobs.clear();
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
    projections: names(store.projections),
    commands: names(store.commands),
    counts: {
      sessions: store.sessions.size,
      agents: store.agents.size,
      skills: store.skills.size,
      subagentProviders: store.providers.size,
      skillProviders: store.skillProviders.size,
      attachments: store.attachments.size,
      connectors: store.connectors.size,
      projections: store.projections.size,
      commands: store.commands.size,
    },
    hostCatalog: {
      skills: store.hostSkills.size,
      agents: store.hostAgents.size,
      sessions: store.hostSessions.size,
    },
  };
}

function createSidecarSubprocessService() {
  let rgAvailable = null;
  const RG_SENTINEL = '__eta_vscode_ripgrep__';
  function systemRgAvailable() {
    if (rgAvailable !== null) return rgAvailable;
    if (process.env.ETA_SIDECAR_DISABLE_SYSTEM_RG === '1') { rgAvailable = false; return false; }
    try {
      const result = spawnSync('rg', ['--version'], { stdio: 'ignore', timeout: 3000 });
      rgAvailable = result.status === 0;
    } catch { rgAvailable = false; }
    return rgAvailable;
  }
  function childEnvironment(extra) {
    const env = {};
    for (const [key, value] of Object.entries(process.env)) {
      if (value === undefined) continue;
      if (/KEY|PASSWORD|SECRET|TOKEN/i.test(key) || key.toUpperCase().startsWith('DSH_')) continue;
      env[key] = value;
    }
    if (extra && typeof extra === 'object') for (const [key, value] of Object.entries(extra)) if (value !== undefined) env[key] = String(value);
    return env;
  }
  function expandBraces(pattern) {
    const start = pattern.indexOf('{');
    if (start < 0) return [pattern];
    let depth = 0;
    let end = -1;
    for (let i = start; i < pattern.length; i += 1) {
      if (pattern[i] === '{') depth += 1;
      else if (pattern[i] === '}') { depth -= 1; if (depth === 0) { end = i; break; } }
    }
    if (end < 0) return [pattern];
    const before = pattern.slice(0, start);
    const inner = pattern.slice(start + 1, end);
    const after = pattern.slice(end + 1);
    const parts = [];
    let level = 0;
    let current = '';
    for (const ch of inner) {
      if (ch === '{') level += 1;
      if (ch === '}') level -= 1;
      if (ch === ',' && level === 0) { parts.push(current); current = ''; } else current += ch;
    }
    parts.push(current);
    if (parts.length === 1) return expandBraces(before + '{' + inner + '}' + after);
    return parts.flatMap((part) => expandBraces(before + part + after));
  }
  function compileGlobPart(pattern) {
    let regex = '';
    for (let i = 0; i < pattern.length; i += 1) {
      const ch = pattern[i];
      if (ch === '*') {
        if (pattern[i + 1] === '*') {
          i += 1;
          if (pattern[i + 1] === '/') { i += 1; regex += '(?:.*/)?'; } else regex += '.*';
        } else regex += '[^/]*';
      } else if (ch === '?') regex += '[^/]';
      else if (ch === '[') {
        let j = i + 1;
        if (pattern[j] === '!' || pattern[j] === '^') j += 1;
        if (pattern[j] === ']') j += 1;
        while (j < pattern.length && pattern[j] !== ']') j += 1;
        if (j < pattern.length) { regex += pattern.slice(i, j + 1).replace(/^\[!/, '[^'); i = j; } else regex += '\\[';
      } else if (ch === '\\' && i + 1 < pattern.length) {
        i += 1;
        regex += pattern[i].replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      } else regex += ch.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    }
    return new RegExp('^' + regex + '$');
  }
  function compileGlob(raw) {
    const expanded = expandBraces(raw).map(compileGlobPart);
    return (target) => expanded.some((regex) => regex.test(target));
  }
  function buildGlobRules(globs) {
    return (globs || []).map((raw) => {
      const neg = typeof raw === 'string' && raw.startsWith('!');
      const pattern = neg ? String(raw).slice(1) : String(raw || '');
      const basename = !pattern.includes('/');
      const match = compileGlob(pattern);
      return { neg, basename, test: (rel) => match(basename ? path.posix.basename(rel) : rel) };
    });
  }
  function shouldKeepByGlobs(rules, hasPositive, rel) {
    let state = !hasPositive;
    for (const rule of rules) if (rule.test(rel)) state = !rule.neg;
    return state;
  }
  function displayRel(cwd, abs) {
    const rel = path.relative(cwd, abs);
    return (rel || path.basename(abs)).split(path.sep).join('/');
  }
  async function walkFiles(root, options, onFile) {
    const entries = await fs.promises.readdir(root, { withFileTypes: true });
    entries.sort((a, b) => a.name.localeCompare(b.name));
    for (const entry of entries) {
      if (options.cancelled && options.cancelled()) throw Object.assign(new Error('aborted'), { etaAborted: true });
      if (entry.isSymbolicLink()) continue;
      const abs = path.join(root, entry.name);
      const rel = options.relativePath(abs);
      if (entry.isDirectory()) {
        if (!options.includeHidden && entry.name.startsWith('.')) continue;
        if (options.skipDir && options.skipDir(rel)) continue;
        await walkFiles(abs, options, onFile);
      } else if (entry.isFile()) {
        if (!options.includeHidden && entry.name.startsWith('.')) continue;
        await onFile(abs, rel);
      }
    }
  }
  async function runBuiltinRg(argv, cwd, signal, isCancelled) {
    const args = argv.slice(1);
    let filesMode = false;
    let jsonMode = false;
    let sortModified = false;
    let includeHidden = false;
    let pattern = '';
    const globs = [];
    const targets = [];
    let afterDash = false;
    for (let i = 0; i < args.length; i += 1) {
      const arg = args[i];
      if (arg === '--no-config') continue;
      if (!afterDash && arg === '--') { afterDash = true; continue; }
      if (afterDash || !arg.startsWith('-')) { targets.push(arg); continue; }
      if (arg === '--files') filesMode = true;
      else if (arg === '--json') jsonMode = true;
      else if (arg === '--sort=modified') sortModified = true;
      else if (arg === '--no-ignore') { /* filesystem search includes ignored files */ }
      else if (arg === '--hidden') includeHidden = true;
      else if (arg.startsWith('--regexp=')) pattern = arg.slice('--regexp='.length);
      else if (arg === '--regexp' && i + 1 < args.length) pattern = args[++i];
      else if (arg.startsWith('--glob=')) globs.push(arg.slice('--glob='.length));
      else if (arg === '--glob' && i + 1 < args.length) globs.push(args[++i]);
    }
    const cancelled = () => (isCancelled && isCancelled()) || Boolean(signal && signal.aborted);
    const rootTargets = targets.length > 0 ? targets : ['.'];
    const rules = buildGlobRules(globs);
    const hasPositive = rules.some((rule) => !rule.neg);
    if (filesMode) {
      const found = [];
      for (const target of rootTargets) {
        const absTarget = path.resolve(cwd, target);
        let stat;
        try { stat = await fs.promises.stat(absTarget); } catch (error) { return { exitCode: 2, signal: null, stdout: '', stderr: `rg: ${target}: ${error.code === 'ENOENT' ? 'No such file or directory' : error.message}\n` }; }
        if (stat.isFile()) {
          const rel = displayRel(cwd, absTarget);
          if (shouldKeepByGlobs(rules, hasPositive, rel)) found.push({ abs: absTarget, rel, mtimeMs: stat.mtimeMs });
        } else if (stat.isDirectory()) {
          await walkFiles(absTarget, {
            includeHidden: true,
            relativePath: (abs) => displayRel(cwd, abs),
            cancelled,
            skipDir: (rel) => rules.some((rule) => rule.neg && rule.test(rel)),
          }, async (abs, rel) => {
            if (shouldKeepByGlobs(rules, hasPositive, rel)) {
              let mtimeMs = 0;
              try { mtimeMs = (await fs.promises.stat(abs)).mtimeMs; } catch {}
              found.push({ abs, rel, mtimeMs });
            }
          });
        }
      }
      if (cancelled()) return { exitCode: null, signal: 'SIGTERM', stdout: '', stderr: '' };
      if (sortModified) found.sort((a, b) => a.mtimeMs - b.mtimeMs || a.rel.localeCompare(b.rel));
      const stdout = found.length ? found.map((item) => item.rel).join('\n') + '\n' : '';
      return { exitCode: found.length ? 0 : 1, signal: null, stdout, stderr: '' };
    }
    if (jsonMode) {
      if (!pattern) return { exitCode: 2, signal: null, stdout: '', stderr: 'regex parse error: empty pattern\n' };
      let regex;
      let source = pattern;
      let flags = '';
      if (source.startsWith('(?i)')) { source = source.slice(4); flags = 'i'; }
      try { regex = new RegExp(source, flags); } catch (error) { return { exitCode: 2, signal: null, stdout: '', stderr: `regex parse error: ${error.message}\n` }; }
      const includeRules = buildGlobRules(globs);
      const includePositive = includeRules.some((rule) => !rule.neg);
      let linesOut = '';
      let matchCount = 0;
      const searchFile = async (abs, rel) => {
        if (globs.length > 0 && !shouldKeepByGlobs(includeRules, includePositive, rel)) return;
        let buf;
        try { buf = await fs.promises.readFile(abs); } catch { return; }
        if (buf.length === 0 || buf.subarray(0, Math.min(buf.length, 8192)).includes(0)) return;
        const text = buf.toString('utf8');
        const lines = text.split(/\r?\n/);
        for (let index = 0; index < lines.length; index += 1) {
          if (cancelled()) return;
          const line = lines[index];
          regex.lastIndex = 0;
          if (!regex.test(line)) continue;
          matchCount += 1;
          linesOut += JSON.stringify({ type: 'match', data: { path: { text: rel }, lines: { text: line + '\n' }, line_number: index + 1 } }) + '\n';
        }
      };
      for (const target of rootTargets) {
        const absTarget = path.resolve(cwd, target);
        let stat;
        try { stat = await fs.promises.stat(absTarget); } catch (error) { return { exitCode: 2, signal: null, stdout: '', stderr: `rg: ${target}: ${error.code === 'ENOENT' ? 'No such file or directory' : error.message}\n` }; }
        if (stat.isFile()) await searchFile(absTarget, displayRel(cwd, absTarget));
        else if (stat.isDirectory()) {
          await walkFiles(absTarget, {
            includeHidden,
            relativePath: (abs) => displayRel(cwd, abs),
            cancelled,
            skipDir: (rel) => path.posix.basename(rel) === '.git',
          }, searchFile);
        }
      }
      if (cancelled()) return { exitCode: null, signal: 'SIGTERM', stdout: '', stderr: '' };
      return { exitCode: matchCount > 0 ? 0 : 1, signal: null, stdout: linesOut, stderr: '' };
    }
    return { exitCode: 2, signal: null, stdout: '', stderr: 'rg: unsupported builtin arguments\n' };
  }
  function spawnSubprocess(spec) {
    if (!spec || !Array.isArray(spec.argv) || typeof spec.argv[0] !== 'string' || !spec.argv[0]) throw new Error('subprocess spawn requires argv');
    if (spec.signal && spec.signal.aborted) { const error = new Error('subprocess aborted before spawn'); error.name = 'AbortError'; throw error; }
    const argv = spec.argv.slice();
    let builtin = false;
    if (argv[0] === RG_SENTINEL) {
      if (systemRgAvailable()) argv[0] = 'rg';
      else builtin = true;
    }
    const cwd = typeof spec.cwd === 'string' && spec.cwd ? spec.cwd : process.cwd();
    const stdio = spec.stdio && typeof spec.stdio === 'object' ? spec.stdio : {};
    const outMax = stdio.stdout && Number.isFinite(stdio.stdout.maxBytes) && stdio.stdout.maxBytes >= 0 ? stdio.stdout.maxBytes : 2 * 1024 * 1024;
    const errMax = stdio.stderr && Number.isFinite(stdio.stderr.maxBytes) && stdio.stderr.maxBytes >= 0 ? stdio.stderr.maxBytes : 64 * 1024;
    const makeCollector = (limit) => {
      const state = { buf: Buffer.alloc(0), lost: false };
      return {
        append(chunk) {
          const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk));
          const room = limit - state.buf.length;
          if (room > 0) state.buf = Buffer.concat([state.buf, buf.subarray(0, room)]);
          if (buf.length > Math.max(0, room)) state.lost = true;
        },
        readFrom(fromByte) {
          const offset = Math.max(0, Number.isFinite(Number(fromByte)) ? Math.trunc(Number(fromByte)) : 0);
          const slice = state.buf.subarray(Math.min(offset, state.buf.length));
          return { text: slice.toString('utf8'), nextOffset: state.buf.length, lossy: state.lost };
        },
        get total() { return state.buf.length; },
      };
    };
    const outCollector = makeCollector(outMax);
    const errCollector = makeCollector(errMax);
    let settled = false;
    let resolveDone;
    let rejectDone;
    let child = null;
    let killTimer = null;
    let cancelled = false;
    let abortHandler = null;
    const done = new Promise((resolve, reject) => { resolveDone = resolve; rejectDone = reject; });
    done.catch(() => {});
    const finishResolve = (outcome) => {
      if (settled) return;
      settled = true;
      if (abortHandler && spec.signal) spec.signal.removeEventListener('abort', abortHandler);
      if (killTimer) clearTimeout(killTimer);
      resolveDone(outcome);
    };
    const finishReject = (error) => {
      if (settled) return;
      settled = true;
      if (abortHandler && spec.signal) spec.signal.removeEventListener('abort', abortHandler);
      if (killTimer) clearTimeout(killTimer);
      rejectDone(error);
    };
    const graceMs = Number.isFinite(Number(spec.graceMs)) && Number(spec.graceMs) > 0 ? Math.min(Number(spec.graceMs), 30000) : 1000;
    const terminate = () => {
      if (settled) return;
      cancelled = true;
      if (!child) return;
      try { child.kill('SIGTERM'); } catch {}
      if (!killTimer) killTimer = setTimeout(() => { try { if (child) child.kill('SIGKILL'); } catch {} }, graceMs);
    };
    const handle = {
      pid: null,
      done,
      collected: { stdout: outCollector, stderr: errCollector },
      terminate,
      waitForExit() { return done.then(() => undefined, () => undefined); },
    };
    if (spec.signal) {
      abortHandler = () => terminate();
      spec.signal.addEventListener('abort', abortHandler, { once: true });
    }
    if (builtin) {
      Promise.resolve().then(() => runBuiltinRg(argv, cwd, spec.signal, () => cancelled)).then((result) => {
        outCollector.append(result.stdout || '');
        errCollector.append(result.stderr || '');
        finishResolve({ exitCode: result.exitCode, signal: result.signal });
      }, (error) => finishReject(error));
      return handle;
    }
    try {
      child = spawn(argv[0], argv.slice(1), { cwd, env: childEnvironment(spec.env), stdio: ['ignore', 'pipe', 'pipe'] });
    } catch (error) {
      finishReject(error);
      return handle;
    }
    handle.pid = child.pid || null;
    child.stdout.on('data', (chunk) => outCollector.append(chunk));
    child.stderr.on('data', (chunk) => errCollector.append(chunk));
    child.on('error', (error) => finishReject(error));
    child.on('close', (code, signal) => finishResolve({ exitCode: typeof code === 'number' ? code : null, signal: signal || null }));
    return handle;
  }
  return { spawn: spawnSubprocess };
}

function webClampInt(value, fallback, min, max) {
  const number = Number(value);
  if (!Number.isFinite(number)) return fallback;
  return Math.max(min, Math.min(max, Math.trunc(number)));
}

function webDecodeEntities(text) {
  return String(text || '').replace(/&(#x[0-9a-f]+|#\d+|nbsp|amp|lt|gt|quot|apos|#39);/gi, (match, entity) => {
    const key = String(entity).toLowerCase();
    if (key === 'nbsp') return ' ';
    if (key === 'amp') return '&';
    if (key === 'lt') return '<';
    if (key === 'gt') return '>';
    if (key === 'quot') return '"';
    if (key === 'apos' || key === '#39') return "'";
    if (key.startsWith('#x')) {
      const code = parseInt(key.slice(2), 16);
      return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match;
    }
    if (key.startsWith('#')) {
      const code = parseInt(key.slice(1), 10);
      return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match;
    }
    return match;
  });
}

function webStripHtml(html) {
  return webDecodeEntities(String(html || '').replace(/<script\b[^>]*>[\s\S]*?<\/script\s*>/gi, ' ').replace(/<style\b[^>]*>[\s\S]*?<\/style\s*>/gi, ' ').replace(/<[^>]*>/g, ' ')).replace(/\s+/g, ' ').trim();
}

function webAnchorHref(attrs) {
  const match = /\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i.exec(attrs || '');
  if (!match) return '';
  const raw = webDecodeEntities(match[1] !== undefined ? match[1] : (match[2] !== undefined ? match[2] : match[3] || '')).trim();
  if (!raw) return '';
  if (raw.startsWith('//')) return 'https:' + raw;
  if (/^https?:\/\//i.test(raw)) return raw;
  try {
    const parsed = new URL(raw, 'https://html.duckduckgo.com');
    const target = parsed.searchParams.get('uddg');
    if (target) return target;
    return parsed.toString();
  } catch { return raw; }
}

function webParseDuckDuckGoHtml(html, maxResults) {
  const sources = [];
  const titles = [];
  const snippets = [];
  const anchorRe = /<a\b([^>]*)>([\s\S]*?)<\/a\s*>/gi;
  let match;
  while ((match = anchorRe.exec(String(html || ''))) !== null) {
    const attrs = match[1] || '';
    const className = /\bclass\s*=\s*(?:"([^"]*)"|'([^']*)')/i.exec(attrs);
    const cls = className ? (className[1] !== undefined ? className[1] : className[2] || '') : '';
    if (/\bresult__a\b|\bresult-link\b/.test(cls)) {
      const url = webAnchorHref(attrs);
      const title = webStripHtml(match[2]);
      if (url && /^https?:\/\//i.test(url)) titles.push({ url, title });
    } else if (/\bresult__snippet\b|\bresult-snippet\b/.test(cls)) {
      snippets.push(webStripHtml(match[2]));
    }
  }
  const seen = new Set();
  for (let index = 0; index < titles.length && sources.length < maxResults; index += 1) {
    const item = titles[index];
    if (seen.has(item.url)) continue;
    seen.add(item.url);
    sources.push({ url: item.url, title: item.title || item.url, ...(snippets[index] ? { snippet: snippets[index] } : {}) });
  }
  return sources;
}

function webParseBingRss(xml, maxResults) {
  const sources = [];
  const itemRe = /<item\b[^>]*>([\s\S]*?)<\/item\s*>/gi;
  let match;
  while ((match = itemRe.exec(String(xml || ''))) !== null && sources.length < maxResults) {
    const body = match[1];
    const pick = (tag) => {
      const found = new RegExp('<' + tag + '\\b[^>]*>([\\s\\S]*?)<\\/' + tag + '\\s*>', 'i').exec(body);
      return found ? webDecodeEntities(found[1].replace(/^<!\[CDATA\[/, '').replace(/\]\]>$/, '').trim()) : '';
    };
    const url = pick('link');
    if (!/^https?:\/\//i.test(url)) continue;
    const title = webStripHtml(pick('title')) || url;
    const description = webStripHtml(pick('description'));
    sources.push({ url, title, ...(description ? { snippet: description } : {}) });
  }
  return sources;
}

async function webFetchLimitedText(rawUrl, options) {
  const timeoutMs = options && Number.isFinite(options.timeoutMs) ? options.timeoutMs : 20000;
  const maxBytes = options && Number.isFinite(options.maxBytes) ? options.maxBytes : 512 * 1024;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  const outerSignal = options && options.signal;
  const onOuterAbort = () => controller.abort();
  if (outerSignal) {
    if (outerSignal.aborted) controller.abort();
    else outerSignal.addEventListener('abort', onOuterAbort, { once: true });
  }
  try {
    const response = await fetch(String(rawUrl), {
      method: 'GET',
      redirect: 'follow',
      headers: {
        'user-agent': 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36 EtaSidecar/1.0',
        'accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.5',
        'accept-language': 'zh-CN,zh;q=0.9,en;q=0.7',
      },
      signal: controller.signal,
    });
    const contentType = response.headers.get('content-type') || '';
    const chunks = [];
    let total = 0;
    let truncated = false;
    const reader = response.body && typeof response.body.getReader === 'function' ? response.body.getReader() : null;
    if (reader) {
      while (true) {
        const part = await reader.read();
        if (part.done) break;
        const value = part.value;
        if (!value || value.length === 0) continue;
        const room = maxBytes - total;
        const take = Math.min(room, value.length);
        if (take > 0) {
          chunks.push(Buffer.from(value.subarray(0, take)));
          total += take;
        }
        if (take < value.length || total >= maxBytes) {
          truncated = true;
          try { await reader.cancel(); } catch {}
          break;
        }
      }
    } else {
      const buffer = Buffer.from(await response.arrayBuffer());
      truncated = buffer.length > maxBytes;
      chunks.push(buffer.subarray(0, maxBytes));
    }
    return {
      status: response.status,
      finalUrl: response.url || String(rawUrl),
      contentType,
      text: Buffer.concat(chunks).toString('utf8'),
      truncated,
    };
  } finally {
    clearTimeout(timer);
    if (outerSignal) outerSignal.removeEventListener('abort', onOuterAbort);
  }
}

async function sidecarWebSearch(request) {
  const query = String(request && request.query !== undefined ? request.query : '').trim();
  if (!query) throw codedError('INVALID_ARGUMENT', 'query must be a non-empty string');
  const maxResults = webClampInt(request && request.maxResults, 8, 1, 20);
  let lastError = null;
  try {
    const page = await webFetchLimitedText('https://html.duckduckgo.com/html/?q=' + encodeURIComponent(query), { timeoutMs: 15000, maxBytes: 512 * 1024 });
    if (page.status >= 200 && page.status < 300) {
      const sources = webParseDuckDuckGoHtml(page.text, maxResults);
      if (sources.length > 0) return { sources, truncated: page.truncated || sources.length >= maxResults };
      lastError = new Error('DuckDuckGo returned no parseable results');
    } else {
      lastError = new Error('DuckDuckGo HTTP ' + page.status);
    }
  } catch (error) {
    lastError = error;
  }
  try {
    const rss = await webFetchLimitedText('https://www.bing.com/search?format=rss&count=' + maxResults + '&q=' + encodeURIComponent(query), { timeoutMs: 15000, maxBytes: 512 * 1024 });
    if (rss.status >= 200 && rss.status < 300) {
      const sources = webParseBingRss(rss.text, maxResults);
      if (sources.length > 0) return { sources, truncated: rss.truncated || sources.length >= maxResults };
      lastError = new Error('Bing RSS returned no parseable results');
    } else {
      lastError = new Error('Bing RSS HTTP ' + rss.status);
    }
  } catch (error) {
    lastError = error;
  }
  throw codedError('WEB_SEARCH_FAILED', 'web search failed: ' + String(lastError && lastError.message ? lastError.message : 'no results').slice(0, 200));
}

async function sidecarWebFetch(request, signal) {
  const rawUrl = String(request && request.url !== undefined ? request.url : '').trim();
  let parsed;
  try { parsed = new URL(rawUrl); } catch { throw codedError('INVALID_ARGUMENT', 'url must be a valid HTTP(S) URL'); }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') throw codedError('INVALID_ARGUMENT', 'only HTTP(S) URLs are supported');
  const page = await webFetchLimitedText(parsed.toString(), { timeoutMs: 25000, maxBytes: 256 * 1024, signal });
  const kind = /html/i.test(page.contentType) ? 'html' : 'text';
  return {
    url: page.finalUrl,
    statusCode: page.status,
    body: { kind, content: page.text },
    truncated: page.truncated,
  };
}

function hostSearchResultToDsh(result, maxResults) {
  const list = Array.isArray(result && result.results) ? result.results : [];
  const sources = [];
  for (const item of list) {
    if (!item || typeof item !== 'object') continue;
    const url = typeof item.url === 'string' ? item.url.trim() : '';
    if (!url) continue;
    const source = { url };
    if (typeof item.title === 'string' && item.title.trim()) source.title = item.title.trim();
    const snippet = typeof item.summary === 'string' && item.summary.trim() ? item.summary.trim() : (typeof item.snippet === 'string' && item.snippet.trim() ? item.snippet.trim() : '');
    if (snippet) source.snippet = snippet;
    if (typeof item.date === 'string' && item.date.trim()) source.publishedAt = item.date.trim();
    sources.push(source);
    if (sources.length >= maxResults) break;
  }
  const out = { sources, truncated: Boolean(result && result.truncated === true) || list.length > maxResults };
  if (result && typeof result.content === 'string' && result.content.trim()) out.content = result.content.trim();
  return out;
}

function hostFetchResultToDsh(result) {
  const content = result && typeof result.text === 'string' ? result.text : '';
  const statusCode = result && Number.isInteger(result.http_status) ? result.http_status : (result && Number.isFinite(Number(result.http_status)) ? Math.trunc(Number(result.http_status)) : 200);
  const url = result && typeof result.final_url === 'string' && result.final_url.trim() ? result.final_url.trim()
    : (result && typeof result.requested_url === 'string' ? result.requested_url.trim() : '');
  return {
    url,
    statusCode,
    body: { kind: 'text', content },
    truncated: Boolean(result && result.truncated === true),
  };
}

function cloneLlmJson(value) { return value === undefined ? value : JSON.parse(JSON.stringify(value)); }

function llmEmitUpdated(senderId) {
  sidecarLlmRevision += 1;
  try { pluginHostStore.llmUpdatedAt = Date.now(); } catch {}
  try { pluginEventBus.emit(senderId, 'llm/adapters-updated', []); } catch {}
}

function llmRegistration(provider) {
  const registration = sidecarLlmAdapters.get(String(provider || ''));
  if (!registration) throw codedError('LLM_NO_ADAPTER', `no adapter registered for provider "${String(provider || '')}"`);
  return registration;
}

function prepareLlmRoutes(providers, adapter, owned) {
  const unique = new Set();
  const registrations = [];
  for (const provider of providers) {
    if (typeof provider !== 'string' || provider.length === 0) throw codedError('LLM_INVALID_ADAPTER', 'adapter provider names must be non-empty');
    if (unique.has(provider) || (sidecarLlmAdapters.has(provider) && !owned.has(provider))) {
      throw codedError('LLM_DUPLICATE_ADAPTER', `an adapter for provider "${provider}" is already registered`);
    }
    let info = { id: provider, name: provider };
    if (typeof adapter.providerInfo === 'function') {
      const raw = adapter.providerInfo(provider);
      if (!raw || raw.id !== provider || typeof raw.name !== 'string' || raw.name.length === 0) {
        throw codedError('LLM_INVALID_ADAPTER', `adapter metadata for provider "${provider}" must preserve its id and have a non-empty name`);
      }
      info = { id: raw.id, name: raw.name };
    }
    let retryPolicy;
    if (typeof adapter.providerRetryPolicy === 'function') {
      try { retryPolicy = adapter.providerRetryPolicy(provider) || undefined; } catch {}
    }
    unique.add(provider);
    registrations.push({ adapter, provider: info, retryPolicy });
  }
  return registrations;
}

async function llmResolveModelInfo(provider, model, signal) {
  const registration = llmRegistration(provider);
  let resolved;
  if (typeof registration.adapter.resolveModel === 'function') {
    resolved = await registration.adapter.resolveModel(provider, model, signal);
  } else {
    resolved = { provider, id: model, name: model };
  }
  return llmNormalizeModelInfo(registration, model, resolved, signal);
}

async function llmNormalizeModelInfo(registration, model, resolved, signal) {
  let value = resolved;
  if (!value || typeof value !== 'object') {
    const adapter = registration.adapter;
    if (typeof adapter.resolveModel === 'function') value = await adapter.resolveModel(registration.provider.id, model, signal);
    else value = { provider: registration.provider.id, id: model, name: model };
  }
  const provider = registration.provider.id;
  if (typeof value?.provider !== 'string' || value.provider !== provider || typeof value.id !== 'string' || value.id !== model
    || typeof value.name !== 'string' || value.name.length === 0) {
    throw codedError('LLM_INVALID_MODEL_INFO', `adapter returned invalid exact model metadata for provider "${provider}" model "${model}"`);
  }
  const info = { provider, id: model, name: value.name };
  if (typeof value.description === 'string') info.description = value.description;
  if (Array.isArray(value.inputModalities)) info.inputModalities = value.inputModalities.slice();
  if (value.context && Number.isInteger(value.context.contextWindow) && value.context.contextWindow > 0) info.context = { contextWindow: value.context.contextWindow };
  if (Number.isSafeInteger(value.defaultMaxTokens) && value.defaultMaxTokens > 0) info.defaultMaxTokens = value.defaultMaxTokens;
  if (value.systemPromptUpdate === 'in-history') info.systemPromptUpdate = value.systemPromptUpdate;
  if (value.toolUpdate === 'in-history' || value.toolUpdate === 'addition-only') info.toolUpdate = value.toolUpdate;
  if (value.reasoning && Array.isArray(value.reasoning.efforts) && value.reasoning.efforts.length > 0) {
    info.reasoning = {
      efforts: value.reasoning.efforts.map((effort) => ({
        id: String(effort.id),
        name: String(effort.name || effort.id),
        ...(typeof effort.description === 'string' ? { description: effort.description } : {}),
      })),
      ...(typeof value.reasoning.defaultEffort === 'string' ? { defaultEffort: value.reasoning.defaultEffort } : {}),
    };
  }
  return info;
}

async function llmListModels(provider) {
  const route = typeof provider === 'string' && provider ? provider : (sidecarLlmAdapters.keys().next().value || '');
  const registration = llmRegistration(route);
  if (typeof registration.adapter.listModels !== 'function') return [];
  const models = await registration.adapter.listModels(route);
  if (!Array.isArray(models)) throw codedError('LLM_INVALID_CATALOG', `adapter returned invalid model catalog for provider "${route}"`);
  const seen = new Set();
  const result = [];
  for (const model of models) {
    if (typeof model?.provider !== 'string' || model.provider !== route || typeof model.id !== 'string' || model.id.length === 0
      || typeof model.name !== 'string' || model.name.length === 0 || seen.has(model.id)) {
      throw codedError('LLM_INVALID_CATALOG', `adapter returned invalid or duplicate model metadata for provider "${route}"`);
    }
    seen.add(model.id);
    result.push(cloneLlmJson(model));
  }
  return result;
}

async function* streamSidecarLlm(options) {
  const provider = typeof options?.provider === 'string' ? options.provider : '';
  const model = typeof options?.model === 'string' ? options.model : '';
  if (!provider || !model || !Array.isArray(options?.messages)) {
    yield { type: 'finish', reason: { kind: 'error', failure: { code: 'LLM_INVALID_REQUEST', message: 'llm.stream needs provider, model, and messages[]' } } };
    return;
  }
  try {
    const registration = llmRegistration(provider);
    const adapter = registration.adapter;
    let stream;
    if (typeof adapter.prepareCall === 'function') {
      const prepared = await adapter.prepareCall(provider, model, options.signal);
      stream = prepared && typeof prepared.stream === 'function' ? prepared.stream(options) : null;
    } else if (typeof adapter.stream === 'function') {
      stream = adapter.stream(options);
    }
    if (!stream || typeof stream[Symbol.asyncIterator] !== 'function') throw codedError('LLM_STREAM_UNAVAILABLE', 'adapter did not return an async stream');
    for await (const chunk of stream) {
      if (options.signal?.aborted) return;
      yield chunk;
    }
  } catch (error) {
    const aborted = Boolean(options?.signal?.aborted);
    const code = (error && typeof error.code === 'string' && error.code) || (aborted ? 'ABORTED' : 'LLM_STREAM_FAILED');
    const message = error && error.message ? String(error.message) : String(error);
    yield { type: 'finish', reason: aborted ? { kind: 'aborted', failure: { code: 'ABORTED', message } } : { kind: 'error', failure: { code, message } } };
  }
}

function dshGoSafeId(value, fallback = '') {
  return typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9_.-]{0,79}$/.test(value) ? value : fallback;
}

function dshGoReadManifest(meta) {
  const dir = meta && meta.dir;
  if (!dir) return null;
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
    const spec = pkg && pkg.dshGo;
    if (!spec || typeof spec !== 'object' || Array.isArray(spec)) return null;
    if (spec.v !== undefined && spec.v !== 1) return null;
    const contributes = spec.contributes && typeof spec.contributes === 'object' && !Array.isArray(spec.contributes) ? spec.contributes : {};
    return {
      pkg: typeof pkg.name === 'string' && pkg.name ? pkg.name : (meta.name || meta.id),
      title: spec.title,
      icon: typeof spec.icon === 'string' ? spec.icon : undefined,
      capabilities: Array.isArray(spec.capabilities) ? spec.capabilities.filter((item) => typeof item === 'string').slice(0, 16) : [],
      wants: Array.isArray(spec.wants) ? spec.wants.filter((item) => typeof item === 'string').slice(0, 8) : [],
      contributes,
      assets: typeof spec.assets === 'string' && spec.assets ? spec.assets : undefined,
      raw: spec,
    };
  } catch {
    return null;
  }
}

function dshGoStorageFor(pluginId) {
  const safe = pluginId.replace(/[^A-Za-z0-9._-]+/g, '_').slice(0, 80) || 'plugin';
  const root = path.join(dataDir, 'dsh-go', 'plugin-storage', safe);
  const read = (file) => {
    try { return JSON.parse(fs.readFileSync(file, 'utf8')) || {}; } catch { return {}; }
  };
  const write = (file, value) => {
    try {
      fs.mkdirSync(path.dirname(file), { recursive: true });
      const temp = `${file}.${process.pid}.${Date.now()}.tmp`;
      fs.writeFileSync(temp, JSON.stringify(value), { mode: 0o600 });
      fs.renameSync(temp, file);
    } catch {}
  };
  const makeScope = (file) => ({
    get(key) {
      if (typeof key !== 'string' || !key) return undefined;
      const value = read(file)[key];
      return value === undefined ? undefined : JSON.parse(JSON.stringify(value));
    },
    set(key, value) {
      if (typeof key !== 'string' || !key) throw codedError('DSH_GO_STORAGE_KEY_INVALID', 'storage key must be a non-empty string');
      const serialized = JSON.stringify(value === undefined ? null : value);
      if (serialized.length > 64 * 1024) throw codedError('DSH_GO_STORAGE_VALUE_TOO_LARGE', 'storage value exceeds 64 KiB');
      const current = read(file);
      if (!(key in current) && Object.keys(current).length >= 256) throw codedError('DSH_GO_STORAGE_LIMIT', 'storage scope has too many keys');
      current[key] = JSON.parse(serialized);
      write(file, current);
      return true;
    },
    delete(key) {
      const current = read(file);
      if (!(key in current)) return false;
      delete current[key];
      write(file, current);
      return true;
    },
    list() {
      const current = read(file);
      return Object.keys(current).sort().map((key) => ({ key, value: current[key] }));
    },
    clear() {
      write(file, {});
      return true;
    },
  });
  const globalScope = makeScope(path.join(root, 'global.json'));
  return {
    ...globalScope,
    session(sessionId) {
      const id = typeof sessionId === 'string' ? sessionId : '';
      if (!id) throw codedError('DSH_GO_STORAGE_SESSION_INVALID', 'sessionId is required');
      const hash = crypto.createHash('sha256').update(id).digest('hex').slice(0, 40);
      return makeScope(path.join(root, 'sessions', `${hash}.json`));
    },
  };
}

function dshGoParseEventScope(scope) {
  const source = scope && typeof scope === 'object' ? scope : {};
  const out = {};
  for (const key of ['sessionId', 'turnId', 'messageId', 'callId', 'artifactId', 'hunk', 'cwd', 'backend']) {
    if (typeof source[key] === 'string' && source[key]) out[key] = source[key].slice(0, 512);
  }
  return out;
}

function createDshGoService(meta, track) {
  const manifest = dshGoReadManifest(meta);
  const record = {
    pluginId: meta.id,
    dir: meta.dir || '',
    pkg: manifest?.pkg || meta.name || meta.id,
    manifest,
    panels: new Map(),
    strips: new Map(),
    handlers: new Map(),
    turnNotes: new Map(),
    media: new Map(),
    micro: new Map(),
    onCapabilityHandlers: [],
    mcpServers: new Map(),
    eventHandlers: new Map(),
    beforeSendHandlers: [],
    attachments: new Map(),
    issues: [],
  };
  if (dshGoHostStore.size >= 128 && !dshGoHostStore.has(meta.id)) throw codedError('DSH_GO_PLUGIN_LIMIT', 'too many DSH Go native plugins');
  dshGoHostStore.set(meta.id, record);
  dshGoRevision += 1;
  track(() => {
    if (dshGoHostStore.get(meta.id) === record) {
      dshGoHostStore.delete(meta.id);
      dshGoRevision += 1;
    }
    for (const attachment of record.attachments.values()) attachment.body = null;
    record.attachments.clear();
    record.panels.clear();
    record.strips.clear();
    record.handlers.clear();
    record.turnNotes.clear();
    record.media.clear();
    record.micro.clear();
    record.eventHandlers.clear();
    record.mcpServers.clear();
  });
  const makeDisposer = (fn) => {
    let disposed = false;
    return track(() => {
      if (disposed) return;
      disposed = true;
      try { fn(); } catch {}
    });
  };
  const service = {
    v: 1,
    bridge: 'eta-sidecar-dshgo/1',
    panel(id, definition) {
      const key = dshGoSafeId(id, '');
      if (!key || !definition || typeof definition !== 'object') return () => {};
      record.panels.set(key, {
        view: definition.view,
        data: typeof definition.data === 'function' ? definition.data : undefined,
        actions: definition.actions && typeof definition.actions === 'object' ? definition.actions : undefined,
      });
      dshGoRevision += 1;
      return makeDisposer(() => { if (record.panels.delete(key)) dshGoRevision += 1; });
    },
    strip(id, definition) {
      const key = dshGoSafeId(id, '');
      if (!key) return () => {};
      const data = typeof definition === 'function' ? definition : (definition && typeof definition.data === 'function' ? definition.data : undefined);
      if (data) record.strips.set(key, { data });
      return makeDisposer(() => record.strips.delete(key));
    },
    on(id, handler) {
      const key = dshGoSafeId(id, '');
      if (!key || typeof handler !== 'function') return () => {};
      record.handlers.set(key, handler);
      return makeDisposer(() => { if (record.handlers.get(key) === handler) record.handlers.delete(key); });
    },
    refresh(id, _scope) {
      dshGoRevision += 1;
    },
    turnNote(id, dataFn) {
      const key = dshGoSafeId(id, '');
      if (!key || typeof dataFn !== 'function') return () => {};
      record.turnNotes.set(key, dataFn);
      return makeDisposer(() => { if (record.turnNotes.get(key) === dataFn) record.turnNotes.delete(key); });
    },
    media(id, factory) {
      const key = dshGoSafeId(id, '');
      if (!key || typeof factory !== 'function') return () => {};
      record.media.set(key, factory);
      return makeDisposer(() => { if (record.media.get(key) === factory) record.media.delete(key); });
    },
    micro(id, definition) {
      const key = dshGoSafeId(id, '');
      if (!key || !definition || typeof definition !== 'object') return () => {};
      const data = typeof definition.data === 'function' ? definition.data : undefined;
      if (data) record.micro.set(key, { data });
      return makeDisposer(() => record.micro.delete(key));
    },
    onCapability(handler) {
      if (typeof handler !== 'function') return () => {};
      record.onCapabilityHandlers.push(handler);
      return makeDisposer(() => {
        const index = record.onCapabilityHandlers.indexOf(handler);
        if (index >= 0) record.onCapabilityHandlers.splice(index, 1);
      });
    },
    mcpServer(id, spec) {
      const key = dshGoSafeId(id, '');
      if (!key || !spec || typeof spec !== 'object' || spec.env !== undefined) {
        record.issues.push({ code: 'invalid-field', message: 'mcpServer requires a safe id and no env' });
        return () => {};
      }
      const entry = { id: key, name: String(spec.name || key).slice(0, 80), command: process.execPath, args: Array.isArray(spec.args) ? spec.args.map(String) : [], trusted: false };
      record.mcpServers.set(key, entry);
      return makeDisposer(() => { if (record.mcpServers.get(key) === entry) record.mcpServers.delete(key); });
    },
    onEvent(eventName, handler) {
      if (typeof eventName !== 'string' || typeof handler !== 'function') return () => {};
      const list = record.eventHandlers.get(eventName) || [];
      list.push(handler);
      record.eventHandlers.set(eventName, list);
      return makeDisposer(() => {
        const current = record.eventHandlers.get(eventName);
        if (current) {
          const index = current.indexOf(handler);
          if (index >= 0) current.splice(index, 1);
          if (current.length === 0) record.eventHandlers.delete(eventName);
        }
      });
    },
    onBeforeSend(handler) {
      if (typeof handler !== 'function') return () => {};
      record.beforeSendHandlers.push(handler);
      return makeDisposer(() => {
        const index = record.beforeSendHandlers.indexOf(handler);
        if (index >= 0) record.beforeSendHandlers.splice(index, 1);
      });
    },
    readPickedFile(_handle) {
      throw codedError('DSH_GO_FILE_PICKER_UNAVAILABLE', 'Eta sidecar does not expose the DSH Go file picker yet');
    },
    stageAttachment(spec) {
      if (!spec || typeof spec !== 'object' || !spec.body) throw codedError('DSH_GO_ATTACHMENT_INVALID', 'attachment body is required');
      const body = Buffer.isBuffer(spec.body) ? spec.body : Buffer.from(spec.body);
      if (body.length < 1 || body.length > 8 * 1024 * 1024) throw codedError('DSH_GO_ATTACHMENT_TOO_LARGE', 'attachment exceeds 8 MiB');
      if (record.attachments.size >= 4) throw codedError('DSH_GO_ATTACHMENT_LIMIT', 'too many staged attachments');
      const token = crypto.randomBytes(16).toString('hex');
      record.attachments.set(token, { name: String(spec.name || 'attachment').slice(0, 128), body, mediaType: typeof spec.mediaType === 'string' ? spec.mediaType : 'application/octet-stream', expiresAt: Date.now() + 60_000 });
      return `stage:${token}`;
    },
    storage: dshGoStorageFor(meta.id),
  };
  return new Proxy(service, {
    get(target, prop, receiver) {
      if (prop in target) return Reflect.get(target, prop, receiver);
      if (prop === 'then') return undefined;
      return () => () => {};
    },
  });
}

function createDshGoCredentialsService() {
  const keyOf = (reference) => {
    if (typeof reference === 'string') return reference;
    if (reference && typeof reference === 'object') {
      if (typeof reference.id === 'string') return reference.id;
      if (typeof reference.reference === 'string') return reference.reference;
      if (typeof reference.key === 'string') return reference.key;
      try { return JSON.stringify(reference); } catch { return String(reference); }
    }
    return String(reference || '');
  };
  const resolve = async (reference) => {
    const key = keyOf(reference);
    if (!key || !sidecarCredentialStore.has(key)) return undefined;
    return { reference, value: sidecarCredentialStore.get(key) };
  };
  return {
    resolve,
    get(reference) { const key = keyOf(reference); return sidecarCredentialStore.has(key) ? { reference, value: sidecarCredentialStore.get(key) } : undefined; },
    set(reference, value) {
      const key = keyOf(reference);
      if (key) { sidecarCredentialStore.set(key, value); sidecarCredentialGeneration += 1; }
      return { ok: true };
    },
    unset(reference) { const key = keyOf(reference); if (key) { sidecarCredentialStore.delete(key); sidecarCredentialGeneration += 1; } return { ok: true }; },
    delete(reference) { return this.unset(reference); },
    remove(reference) { return this.unset(reference); },
    describe(references) {
      const list = Array.isArray(references) ? references : (references === undefined ? [] : [references]);
      return list.map((reference) => ({ reference, configured: sidecarCredentialStore.has(keyOf(reference)), present: sidecarCredentialStore.has(keyOf(reference)) }));
    },
    list() { return Array.from(sidecarCredentialStore.keys()).sort(); },
    keys() { return Array.from(sidecarCredentialStore.keys()).sort(); },
    generation() { return sidecarCredentialGeneration; },
  };
}

function createDshGoLocaleService() {
  const resolveDictionary = (ns) => sidecarLocaleDictionaries.get(ns) || {};
  const translate = (ns, key, params) => {
    const dict = resolveDictionary(ns || '');
    const table = dict && typeof dict === 'object' ? (dict['zh'] || dict['en'] || dict) : null;
    let text = table && typeof table[key] === 'string' ? table[key] : String(key);
    if (params && typeof params === 'object') {
      for (const [name, value] of Object.entries(params)) {
        text = text.replace(new RegExp(`\\{${name}\\}`, 'g'), String(value));
      }
    }
    return text;
  };
  return {
    current() { return 'zh-CN'; },
    get() { return 'zh-CN'; },
    locale() { return 'zh-CN'; },
    bind(ns) {
      const t = (key, params) => translate(ns || '', key, params);
      t.locale = () => 'zh-CN';
      t.setLocale = () => {};
      return t;
    },
    register(ns, dictionary) {
      if (typeof ns === 'string' && dictionary && typeof dictionary === 'object') sidecarLocaleDictionaries.set(ns, dictionary);
      return () => { sidecarLocaleDictionaries.delete(ns); };
    },
    t(ns, key, params) { return translate(ns, key, params); },
  };
}

function createDshGoLooseRemote(credentials) {
  const cache = new Map();
  const loose = (label) => {
    if (cache.has(label)) return cache.get(label);
    const fn = function () { return loose(`${label}()`); };
    const proxy = new Proxy(fn, {
      get(target, prop) {
        if (prop === 'then') return undefined;
        if (prop === 'credentials') return credentials;
        if (prop === '$on' || prop === 'on') return () => () => {};
        if (prop === '$mount') return async () => ({ dispose() {} });
        if (prop === 'pluginManager') return loose(`${label}.pluginManager`);
        if (prop === Symbol.toPrimitive || prop === 'toString') return () => label;
        if (prop === 'toJSON') return () => ({});
        return loose(`${label}.${String(prop)}`);
      },
      apply() { return loose(`${label}()`); },
      construct() { return loose(`new ${label}`); },
    });
    cache.set(label, proxy);
    return proxy;
  };
  const remote = loose('remote');
  return remote;
}

function createDshGoWebServer() {
  const exact = new Map();
  const prefixes = new Map();
  const upgrades = new Map();
  const indexTaps = [];
  let fallback = null;
  let listeningPort = 0;
  const localPeer = { id: 'local', name: 'Eta', role: 'owner', authenticated: true };
  const canonicalPath = (value) => { const trimmed = String(value).replace(/\/+$/, ''); return trimmed === '' ? '/' : trimmed; };
  const isPath = (value) => typeof value === 'string' && value.startsWith('/');
  const matchRoute = (rawPathname) => {
    const pathname = canonicalPath(rawPathname);
    const direct = exact.get(rawPathname) || (rawPathname !== pathname ? exact.get(pathname) : undefined);
    if (direct) return direct;
    let best = null;
    let bestLength = -1;
    for (const [prefix, route] of prefixes) {
      if (prefix === '/') { if (bestLength < 0) { best = route; bestLength = 0; } continue; }
      if ((pathname === prefix || pathname.startsWith(prefix + '/')) && prefix.length > bestLength) { best = route; bestLength = prefix.length; }
    }
    return best;
  };
  const writeFailure = (res, error) => {
    if (res.writableEnded) return;
    try {
      if (!res.headersSent) {
        res.writeHead(500, { 'content-type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ ok: false, error: { code: 'PLUGIN_ROUTE_FAILED', message: String(error && error.message ? error.message : error) } }));
      } else {
        res.end();
      }
    } catch {}
  };
  const invokeHandler = (handler, req, res) => {
    try {
      const result = handler(req, res, localPeer);
      if (result && typeof result.then === 'function') result.catch((error) => writeFailure(res, error));
    } catch (error) { writeFailure(res, error); }
  };
  const serveResource = async (resource, req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    let body;
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      body = Buffer.concat(chunks);
    }
    const request = new Request(url.href, { method: req.method, headers: req.headers, body });
    const response = await resource(request, localPeer);
    const headers = {};
    response.headers.forEach((value, key) => { headers[key] = value; });
    const setCookies = typeof response.headers.getSetCookie === 'function' ? response.headers.getSetCookie() : [];
    if (setCookies.length) headers['set-cookie'] = setCookies;
    res.writeHead(response.status, headers);
    if (req.method === 'HEAD' || response.body === null) { res.end(); return; }
    const buffer = Buffer.from(await response.arrayBuffer());
    res.end(buffer);
  };
  const dispatchRoute = (route, req, res) => {
    if (route.resource) serveResource(route.resource, req, res).catch((error) => writeFailure(res, error));
    else invokeHandler(route.handler, req, res);
  };
  return {
    get port() { return listeningPort || undefined; },
    get host() { return '127.0.0.1'; },
    get protocol() { return 'http:'; },
    getOrigin() { if (!listeningPort) throw new Error('webserver: origin read before the listener bound a port'); return `http://127.0.0.1:${listeningPort}`; },
    register(route) {
      if (!route || (route.kind !== 'exact' && route.kind !== 'prefix') || !isPath(route.path)) throw new Error('webserver: register requires kind exact|prefix and an absolute pathname');
      if (typeof route.handler !== 'function' && typeof route.resource !== 'function') throw new Error('webserver: route requires handler or resource');
      const table = route.kind === 'exact' ? exact : prefixes;
      const key = route.kind === 'exact' ? route.path : canonicalPath(route.path);
      if (table.has(key)) throw new Error(`webserver: duplicate ${route.kind} route "${route.path}"`);
      table.set(key, route);
      let disposed = false;
      return () => { if (disposed) return; disposed = true; if (table.get(key) === route) table.delete(key); };
    },
    registerUpgrade(route) {
      if (!route || !isPath(route.path) || typeof route.handler !== 'function') throw new Error('webserver: registerUpgrade requires an absolute pathname and handler');
      const key = route.path;
      if (upgrades.has(key)) throw new Error(`webserver: duplicate upgrade route "${route.path}"`);
      upgrades.set(key, route);
      let disposed = false;
      return () => { if (disposed) return; disposed = true; if (upgrades.get(key) === route) upgrades.delete(key); };
    },
    registerFallback(entry) {
      const value = typeof entry === 'function' ? { handler: entry } : entry;
      if (!value || (typeof value.handler !== 'function' && typeof value.resource !== 'function')) throw new Error('webserver: fallback requires handler or resource');
      fallback = value;
      let disposed = false;
      return () => { if (disposed) return; disposed = true; if (fallback === value) fallback = null; };
    },
    tapIndex(transform) {
      if (typeof transform !== 'function') return () => {};
      indexTaps.push(transform);
      return () => { const index = indexTaps.indexOf(transform); if (index >= 0) indexTaps.splice(index, 1); };
    },
    async readResource(request, _peer) {
      const route = matchRoute(new URL(request.url).pathname);
      if (!route || typeof route.resource !== 'function') return new Response('not found', { status: 404 });
      return await route.resource(request, localPeer);
    },
    handle(req, res) {
      const url = new URL(req.url || '/', 'http://127.0.0.1');
      if (url.pathname === '/rpc' || url.pathname === '/llm/stream' || url.pathname === '/health') return false;
      const route = matchRoute(url.pathname);
      if (route) { dispatchRoute(route, req, res); return true; }
      if (fallback) { dispatchRoute(fallback, req, res); return true; }
      return false;
    },
    handleUpgrade(req, socket, head) {
      const pathname = (req.url || '/').split('?')[0];
      const route = upgrades.get(pathname);
      if (!route) return false;
      try {
        const result = route.handler(req, socket, head, localPeer);
        if (result && typeof result.then === 'function') result.catch(() => { try { socket.destroy(); } catch {} });
      } catch { try { socket.destroy(); } catch {} }
      return true;
    },
    setListeningPort(value) { listeningPort = Number(value) || 0; },
    _routes() { return { exact: Array.from(exact.keys()), prefixes: Array.from(prefixes.keys()), upgrades: Array.from(upgrades.keys()) }; },
  };
}
const dshGoWebServer = createDshGoWebServer();

function createDshGoUiShims(meta) {
  const noop = () => () => {};
  const slots = {
    inject(_name, factory) {
      if (typeof factory === 'function') {
        try { const result = factory({ slots }); return typeof result === 'function' ? result : noop(); } catch { return noop(); }
      }
      return noop();
    },
    register() { return noop(); },
    provide() { return noop(); },
    get() { return undefined; },
    list() { return []; },
  };
  const webServer = dshGoWebServer;
  const connection = new Proxy({
    authentication: { required: false, token: 'eta-sidecar' },
    user: { id: 'local', name: 'Eta' },
    send() {}, broadcast() {}, subscriptions: new Map(),
  }, { get(target, prop) { if (prop in target) return target[prop]; if (prop === 'then') return undefined; return () => undefined; } });
  return { slots, webServer, connection };
}

function mcpPublicToolName(serverName, rawName) {
  const joined = 'mcp__' + serverName + '__' + rawName;
  const normalized = joined.replace(/[^A-Za-z0-9_-]/g, '_');
  if (normalized === joined && normalized.length <= 64) return normalized;
  const hash = crypto.createHash('sha256').update(serverName + '\0' + rawName).digest('hex').slice(0, 12);
  return normalized.slice(0, 64 - 12 - 1) + '_' + hash;
}
function mcpErrorFromRpc(error) {
  const message = error && typeof error === 'object' && typeof error.message === 'string' ? error.message : 'MCP request failed';
  const result = new Error(message);
  result.name = 'McpError';
  if (error && typeof error === 'object' && error.code !== undefined) result.code = String(error.code);
  return result;
}
function mcpCloseBody(response) {
  try { if (response && response.body && typeof response.body.cancel === 'function') void response.body.cancel().catch(() => {}); } catch {}
}
async function mcpReadHttpPayload(response, requestId) {
  const contentType = String(response.headers.get('content-type') || '').toLowerCase();
  if (contentType.indexOf('text/event-stream') >= 0) {
    const raw = await response.text();
    for (const block of raw.split(/\r?\n\r?\n/)) {
      const dataLines = [];
      for (const line of block.split(/\r?\n/)) if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
      if (!dataLines.length) continue;
      const data = dataLines.join('\n').trim();
      if (!data || data === '[DONE]') continue;
      let parsed;
      try { parsed = JSON.parse(data); } catch { continue; }
      const messages = Array.isArray(parsed) ? parsed : [parsed];
      for (const message of messages) {
        if (!message || typeof message !== 'object') continue;
        if (message.id === requestId || message.result !== undefined || message.error !== undefined) return message;
      }
    }
    throw new Error('MCP SSE stream ended before the response arrived');
  }
  const raw = await response.text();
  if (!raw.trim()) return null;
  let parsed;
  try { parsed = JSON.parse(raw); } catch { throw new Error('MCP server returned invalid JSON'); }
  if (Array.isArray(parsed)) return parsed.find((item) => item && item.id === requestId) || parsed[0] || null;
  return parsed;
}
function createMcpHttpClient(entry) {
  const baseUrl = String(entry.url || '').trim();
  if (!baseUrl) throw new Error('MCP streamable-http server requires url');
  const configuredHeaders = {};
  if (entry.headers && typeof entry.headers === 'object') for (const [key, value] of Object.entries(entry.headers)) if (typeof value === 'string' && value) configuredHeaders[key] = value;
  let sessionId = '';
  let protocolVersion = '';
  let nextId = 0;
  const request = async (method, params, options = {}) => {
    const timeoutMs = Number.isFinite(Number(options.timeoutMs)) && Number(options.timeoutMs) > 0 ? Number(options.timeoutMs) : (Number(entry.startupTimeoutMs) || 30000);
    const notification = options.notification === true;
    const controller = new AbortController();
    let timedOut = false;
    const timer = setTimeout(() => { timedOut = true; try { controller.abort(); } catch {} }, timeoutMs);
    const parentSignal = options.signal;
    const onAbort = () => { try { controller.abort(); } catch {} };
    if (parentSignal) { if (parentSignal.aborted) onAbort(); else parentSignal.addEventListener('abort', onAbort, { once: true }); }
    try {
      const body = { jsonrpc: '2.0', method, ...(notification ? {} : { id: ++nextId }) };
      if (params !== undefined) body.params = params;
      const headers = { ...configuredHeaders, 'content-type': 'application/json', accept: 'application/json, text/event-stream' };
      if (sessionId) headers['mcp-session-id'] = sessionId;
      if (protocolVersion) headers['mcp-protocol-version'] = protocolVersion;
      const response = await fetch(baseUrl, { method: 'POST', headers, body: JSON.stringify(body), signal: controller.signal });
      const receivedSession = response.headers.get('mcp-session-id');
      if (receivedSession) sessionId = receivedSession;
      if (!response.ok) {
        let detail = '';
        try { detail = (await response.text()).slice(0, 1200); } catch {}
        const error = new Error('MCP HTTP ' + response.status + (detail ? ': ' + detail : ''));
        error.name = 'McpHttpError';
        error.status = response.status;
        throw error;
      }
      if (notification) { mcpCloseBody(response); return null; }
      const payload = await mcpReadHttpPayload(response, body.id);
      if (payload && payload.error) throw mcpErrorFromRpc(payload.error);
      return payload && Object.prototype.hasOwnProperty.call(payload, 'result') ? payload.result : null;
    } catch (error) {
      if (timedOut && !(parentSignal && parentSignal.aborted)) { const timeoutError = new Error('MCP request timed out after ' + timeoutMs + 'ms'); timeoutError.name = 'McpTimeoutError'; throw timeoutError; }
      throw error;
    } finally {
      clearTimeout(timer);
      if (parentSignal) parentSignal.removeEventListener('abort', onAbort);
    }
  };
  return {
    async initialize(signal) {
      const result = await request('initialize', { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 'eta-sidecar', version: '4.0.0' } }, { signal });
      if (result && typeof result.protocolVersion === 'string' && result.protocolVersion) protocolVersion = result.protocolVersion;
      try { await request('notifications/initialized', undefined, { notification: true, signal, timeoutMs: 10000 }); } catch {}
      return result || {};
    },
    async listTools(signal) {
      const tools = [];
      let cursor;
      for (let page = 0; page < 20; page++) {
        const result = await request('tools/list', cursor === undefined ? {} : { cursor }, { signal });
        if (result && Array.isArray(result.tools)) tools.push(...result.tools);
        cursor = result && typeof result.nextCursor === 'string' && result.nextCursor ? result.nextCursor : undefined;
        if (cursor === undefined) break;
      }
      return tools;
    },
    async callTool(name, args, options = {}) {
      return await request('tools/call', { name, arguments: args && typeof args === 'object' ? args : {} }, { signal: options.signal, timeoutMs: options.timeoutMs || entry.toolCallTimeoutMs || 60000 });
    },
    async close() {
      if (!sessionId) return;
      try {
        const headers = { ...configuredHeaders, ...(protocolVersion ? { 'mcp-protocol-version': protocolVersion } : {}) };
        headers['mcp-session-id'] = sessionId;
        await fetch(baseUrl, { method: 'DELETE', headers, signal: AbortSignal.timeout(1500) });
      } catch {}
      sessionId = '';
    },
  };
}
function createMcpStdioClient(entry) {
  const command = String(entry.command || '').trim();
  if (!command) throw new Error('MCP stdio server requires command');
  const args = Array.isArray(entry.args) ? entry.args.map(String) : [];
  const env = { ...process.env };
  if (entry.env && typeof entry.env === 'object') for (const [key, value] of Object.entries(entry.env)) if (typeof value === 'string') env[key] = value;
  const child = spawn(command, args, { cwd: typeof entry.cwd === 'string' && entry.cwd ? entry.cwd : undefined, env, stdio: ['pipe', 'pipe', 'pipe'] });
  let buffer = '';
  let stderrTail = '';
  let nextId = 0;
  let closed = false;
  const pending = new Map();
  const failPending = (error) => { for (const item of pending.values()) { clearTimeout(item.timer); item.reject(error); } pending.clear(); };
  child.stderr.on('data', (chunk) => { stderrTail = (stderrTail + String(chunk)).slice(-1600); });
  child.on('error', (error) => { closed = true; failPending(error); });
  child.on('exit', (code, signal) => { closed = true; failPending(new Error('MCP stdio server exited (' + String(code === null ? signal : code) + ')' + (stderrTail ? ': ' + stderrTail.slice(-400) : ''))); });
  child.stdout.on('data', (chunk) => {
    buffer += String(chunk);
    for (;;) {
      const index = buffer.indexOf('\n');
      if (index < 0) break;
      const line = buffer.slice(0, index).trim();
      buffer = buffer.slice(index + 1);
      if (!line) continue;
      let message;
      try { message = JSON.parse(line); } catch { continue; }
      if (!message || message.id === undefined || message.id === null) continue;
      const item = pending.get(message.id);
      if (!item) continue;
      pending.delete(message.id);
      clearTimeout(item.timer);
      if (message.error) item.reject(mcpErrorFromRpc(message.error));
      else item.resolve(Object.prototype.hasOwnProperty.call(message, 'result') ? message.result : null);
    }
  });
  const writeMessage = (message) => { if (closed) throw new Error('MCP stdio server is closed'); child.stdin.write(JSON.stringify(message) + '\n'); };
  const request = async (method, params, options = {}) => {
    const id = ++nextId;
    const timeoutMs = Number.isFinite(Number(options.timeoutMs)) && Number(options.timeoutMs) > 0 ? Number(options.timeoutMs) : (Number(entry.startupTimeoutMs) || 30000);
    return await new Promise((resolve, reject) => {
      const timer = setTimeout(() => { pending.delete(id); const error = new Error('MCP stdio request timed out after ' + timeoutMs + 'ms'); error.name = 'McpTimeoutError'; reject(error); }, timeoutMs);
      pending.set(id, { resolve, reject, timer });
      const onAbort = () => { if (pending.delete(id)) { clearTimeout(timer); const error = new Error('MCP request aborted'); error.name = 'AbortError'; reject(error); } };
      if (options.signal) { if (options.signal.aborted) { onAbort(); return; } options.signal.addEventListener('abort', onAbort, { once: true }); }
      try { writeMessage({ jsonrpc: '2.0', id, method, ...(params === undefined ? {} : { params }) }); } catch (error) { pending.delete(id); clearTimeout(timer); reject(error); }
    });
  };
  const notify = async (method, params) => { try { writeMessage({ jsonrpc: '2.0', method, ...(params === undefined ? {} : { params }) }); } catch {} };
  return {
    async initialize(signal) {
      const result = await request('initialize', { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 'eta-sidecar', version: '4.0.0' } }, { signal });
      await notify('notifications/initialized');
      return result || {};
    },
    async listTools(signal) {
      const tools = [];
      let cursor;
      for (let page = 0; page < 20; page++) {
        const result = await request('tools/list', cursor === undefined ? {} : { cursor }, { signal });
        if (result && Array.isArray(result.tools)) tools.push(...result.tools);
        cursor = result && typeof result.nextCursor === 'string' && result.nextCursor ? result.nextCursor : undefined;
        if (cursor === undefined) break;
      }
      return tools;
    },
    async callTool(name, args, options = {}) {
      return await request('tools/call', { name, arguments: args && typeof args === 'object' ? args : {} }, { signal: options.signal, timeoutMs: options.timeoutMs || entry.toolCallTimeoutMs || 60000 });
    },
    async close() {
      if (closed) return;
      closed = true;
      failPending(new Error('MCP stdio server closed'));
      try { child.stdin.end(); } catch {}
      try { child.kill('SIGTERM'); } catch {}
    },
  };
}
function mcpResultText(result) {
  const content = result && Array.isArray(result.content) ? result.content : [];
  const text = content.map((item) => item && item.type === 'text' && typeof item.text === 'string' ? item.text : '').filter(Boolean).join('\n');
  if (text) return text;
  try { return JSON.stringify(result === undefined ? null : result); } catch { return String(result); }
}
function mcpRenderToolResult(_args, value) {
  const blocks = [];
  const content = value && Array.isArray(value.content) ? value.content : [];
  for (const item of content) {
    if (item && item.type === 'text' && typeof item.text === 'string') blocks.push({ type: 'text', text: item.text });
    else blocks.push({ type: 'text', text: JSON.stringify(item === undefined ? null : item) });
  }
  if (blocks.length === 0 && value && value.structuredContent !== undefined) blocks.push({ type: 'text', text: JSON.stringify(value.structuredContent) });
  if (blocks.length === 0) blocks.push({ type: 'text', text: mcpResultText(value) });
  return blocks;
}
function createDshMcpManagerService(toolsFacade, trackDisposer) {
  const records = new Map();
  const watchers = new Set();
  let disposed = false;
  const notify = () => { for (const wake of Array.from(watchers)) { try { wake(); } catch {} } };
  const snapshotList = () => Array.from(records.values()).map((record) => ({
    name: record.name,
    configured: true,
    status: { ...record.status },
    authorization: null,
  }));
  const setStatus = (record, status) => { record.status = status; notify(); };
  const clearTools = (record) => {
    for (const dispose of record.disposers.splice(0)) { try { dispose(); } catch {} }
  };
  const closeClient = (record) => {
    const client = record.client;
    record.client = null;
    if (client && typeof client.close === 'function') { try { Promise.resolve(client.close()).catch(() => {}); } catch {} }
  };
  const registerServerTools = (record, client, list) => {
    const tools = Array.isArray(list) ? list : [];
    const newly = [];
    for (const tool of tools) {
      if (!tool || typeof tool.name !== 'string' || !tool.name) continue;
      const publicName = mcpPublicToolName(record.name, tool.name);
      const rawName = tool.name;
      const definition = {
        name: publicName,
        description: typeof tool.description === 'string' ? tool.description : '',
        parameters: tool.inputSchema && typeof tool.inputSchema === 'object' ? tool.inputSchema : { type: 'object', properties: {} },
        output: { render: mcpRenderToolResult },
        async execute(args, exec) {
          const result = await client.callTool(rawName, args && typeof args === 'object' && !Array.isArray(args) ? args : {}, { signal: exec && exec.signal, timeoutMs: record.entry.toolCallTimeoutMs });
          if (result && result.isError === true) {
            const error = new Error(mcpResultText(result) || ('MCP tool failed: ' + rawName));
            error.name = 'McpToolError';
            error.code = 'MCP_TOOL_ERROR';
            throw error;
          }
          return result || { content: [] };
        },
      };
      newly.push({ publicName, dispose: toolsFacade.register(definition) });
    }
    for (const item of newly) record.disposers.push(item.dispose);
  };
  const connectRecord = async (record, signal) => {
    if (disposed || record.retired) throw new Error('MCP manager is disposed');
    const generation = ++record.generation;
    record.error = null;
    clearTools(record);
    closeClient(record);
    setStatus(record, { state: 'connecting', attempt: 0 });
    let client;
    try {
      if (!record.entry.transport) throw new Error('MCP server entry requires transport');
      if (record.entry.transport === 'streamable-http') client = createMcpHttpClient(record.entry);
      else if (record.entry.transport === 'stdio') client = createMcpStdioClient(record.entry);
      else throw new Error('MCP transport is not supported: ' + String(record.entry.transport));
      record.client = client;
      const serverInfo = await client.initialize(signal);
      const list = await client.listTools(signal);
      if (disposed || record.retired || record.generation !== generation) { try { await client.close(); } catch {} return; }
      registerServerTools(record, client, list);
      record.tools = list;
      record.serverInfo = serverInfo || {};
      setStatus(record, { state: 'connected', toolCount: record.disposers.length, connectedAt: Date.now() });
      return client;
    } catch (error) {
      if (client) { try { Promise.resolve(client.close()).catch(() => {}); } catch {} }
      if (record.generation === generation) {
        clearTools(record);
        record.client = null;
        record.tools = [];
        record.error = String(error && error.message ? error.message : error).slice(0, 800);
        setStatus(record, { state: 'failed', reason: 'load', lastError: record.error });
      }
      throw error;
    }
  };
  const startConnect = (record) => {
    if (record.connectPromise) return record.connectPromise;
    const promise = connectRecord(record).catch(() => {}).finally(() => { if (record.connectPromise === promise) record.connectPromise = null; });
    record.connectPromise = promise;
    return promise;
  };
  const disposeRecord = (name) => {
    const record = records.get(name);
    if (!record) return;
    record.retired = true;
    record.generation++;
    clearTools(record);
    closeClient(record);
    records.delete(name);
    notify();
  };
  const manager = {
    list() { return snapshotList(); },
    get(name) { const record = records.get(String(name || '')); return record ? { name: record.name, configured: true, status: { ...record.status }, authorization: null } : undefined; },
    servers() { return snapshotList(); },
    async whenSettled(signal) {
      const pending = [];
      for (const record of records.values()) if (record.connectPromise) pending.push(record.connectPromise);
      await Promise.all(pending);
      return Array.from(records.keys());
    },
    register(name, entry) {
      if (disposed) throw codedError('MCP_MANAGER_DISPOSED', 'mcp-manager: the manager is disposed');
      const serverName = String(name || '');
      if (!/^[A-Za-z0-9_-]{1,32}$/.test(serverName)) throw codedError('MCP_SERVER_NAME_INVALID', 'MCP server name must match [A-Za-z0-9_-]{1,32}: ' + serverName);
      if (records.has(serverName)) throw codedError('MCP_SERVER_DUPLICATE', 'mcp-manager: server "' + serverName + '" is already configured or registered');
      if (!entry || typeof entry !== 'object' || Array.isArray(entry)) throw codedError('MCP_SERVER_ENTRY_INVALID', 'MCP server entry must be an object');
      const copy = JSON.parse(JSON.stringify(entry));
      copy.enabled = true;
      if (!copy.transport) throw codedError('MCP_SERVER_ENTRY_INVALID', 'MCP server entry requires transport');
      const record = { name: serverName, entry: copy, status: { state: 'connecting', attempt: 0 }, tools: [], serverInfo: {}, disposers: [], client: null, generation: 0, connectPromise: null, retired: false, error: null };
      records.set(serverName, record);
      trackDisposer(() => disposeRecord(serverName));
      startConnect(record);
      notify();
      let removed = false;
      return () => { if (removed) return; removed = true; disposeRecord(serverName); };
    },
    async restart(name) {
      const record = records.get(String(name || ''));
      if (!record) throw codedError('MCP_SERVER_NOT_FOUND', 'unknown MCP server: ' + String(name || ''));
      record.connectPromise = null;
      record.generation++;
      clearTools(record);
      closeClient(record);
      await startConnect(record);
    },
    async probe(name, options = {}) {
      const record = records.get(String(name || ''));
      if (!record) return { ok: false, error: { message: 'unknown MCP server: ' + String(name || '') } };
      if (record.status && record.status.state === 'connected' && record.client) return { ok: true, serverInfo: record.serverInfo || {}, tools: record.tools.map((tool) => tool && tool.name).filter(Boolean) };
      try {
        if (record.connectPromise) await record.connectPromise;
        if (!record.client || !record.status || record.status.state !== 'connected') await connectRecord(record, options && options.signal);
        return { ok: true, serverInfo: record.serverInfo || {}, tools: record.tools.map((tool) => tool && tool.name).filter(Boolean) };
      } catch (error) {
        return { ok: false, error: { message: String(error && error.message ? error.message : error).slice(0, 800) } };
      }
    },
    async startAuthorization(name) { throw codedError('MCP_OAUTH_UNAVAILABLE', 'MCP OAuth authorization is not available in Eta sidecar'); },
    async cancelAuthorization(name, id) {},
    async signOut(name) {},
    async *watch(signal) {
      while (!disposed) {
        yield snapshotList();
        if (signal && signal.aborted) break;
        await new Promise((resolve) => {
          let done = false;
          const finish = () => { if (done) return; done = true; watchers.delete(finish); if (signal) signal.removeEventListener('abort', finish); resolve(); };
          watchers.add(finish);
          if (signal) signal.addEventListener('abort', finish, { once: true });
        });
      }
    },
  };
  manager.config = { servers: { get() { return {}; } } };
  trackDisposer(() => {
    disposed = true;
    for (const name of Array.from(records.keys())) disposeRecord(name);
    for (const wake of Array.from(watchers)) { try { wake(); } catch {} }
    watchers.clear();
  });
  return manager;
}

const DSH_SANDBOX_MODES = new Set(['read-only', 'workspace-write', 'danger-full-access']);
const DSH_APPROVAL_POLICIES = new Set(['ask', 'never']);
const DSH_DEFAULT_PERMISSION_PRESETS = {
  'workspace-write': {
    sandbox: 'workspace-write', approval: 'ask', name: 'workspace-write',
    description: 'Write inside the workspace and permitted temporary directories; wider retries require approval.',
  },
  'danger-full-access': {
    sandbox: 'danger-full-access', approval: 'never', name: 'danger-full-access',
    description: 'Full file access without approval prompts.',
  },
};

let dshPermissionStateInstance = null;
function getDshPermissionState() {
  if (dshPermissionStateInstance) return dshPermissionStateInstance;
  const file = path.join(dataDir, 'dshgo-permission-state.json');
  const presets = Object.fromEntries(Object.entries(DSH_DEFAULT_PERMISSION_PRESETS).map(([name, spec]) => [name, { ...spec }]));
  const sessions = new Map();
  let defaultPreset = 'workspace-write';
  let approvalDefaultPolicy = 'ask';
  const sessionKey = (session) => {
    if (typeof session === 'string' && session) return session;
    if (session && typeof session === 'object') {
      if (typeof session.id === 'string' && session.id) return session.id;
      if (typeof session.sessionId === 'string' && session.sessionId) return session.sessionId;
    }
    return '';
  };
  const cloneSpec = (spec) => {
    const out = { sandbox: spec.sandbox, approval: spec.approval };
    if (spec.name !== undefined) out.name = spec.name;
    if (spec.description !== undefined) out.description = spec.description;
    return out;
  };
  try {
    if (fs.existsSync(file)) {
      const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
      if (raw && typeof raw === 'object') {
        if (typeof raw.defaultPreset === 'string' && Object.prototype.hasOwnProperty.call(presets, raw.defaultPreset)) defaultPreset = raw.defaultPreset;
        if (DSH_APPROVAL_POLICIES.has(raw.approvalDefaultPolicy)) approvalDefaultPolicy = raw.approvalDefaultPolicy;
        if (raw.sessions && typeof raw.sessions === 'object' && !Array.isArray(raw.sessions)) {
          for (const [sid, value] of Object.entries(raw.sessions)) {
            if (!sid || !value || typeof value !== 'object') continue;
            const entry = {};
            if (typeof value.preset === 'string') entry.preset = value.preset;
            if (DSH_SANDBOX_MODES.has(value.mode)) entry.mode = value.mode;
            if (DSH_APPROVAL_POLICIES.has(value.approval)) entry.approval = value.approval;
            if (Object.keys(entry).length) sessions.set(sid.slice(0, 160), entry);
          }
        }
      }
    }
  } catch (error) {
    console.warn('[eta-sidecar] invalid permission state file, starting fresh:', String(error && error.message ? error.message : error));
  }
  const persist = () => {
    try {
      fs.mkdirSync(dataDir, { recursive: true });
      const temp = `${file}.${process.pid}.tmp`;
      fs.writeFileSync(temp, JSON.stringify({ version: 1, defaultPreset, approvalDefaultPolicy, sessions: Object.fromEntries(sessions) }), { encoding: 'utf8', mode: 0o600 });
      fs.renameSync(temp, file);
    } catch (error) {
      console.warn('[eta-sidecar] failed to persist permission state:', String(error && error.message ? error.message : error));
    }
  };
  const state = {
    get defaultPreset() { return defaultPreset; },
    get approvalDefaultPolicy() { return approvalDefaultPolicy; },
    setApprovalDefaultPolicy(policy) {
      if (!DSH_APPROVAL_POLICIES.has(policy)) throw new TypeError('approval policy must be one of "ask" or "never"');
      approvalDefaultPolicy = policy;
      persist();
    },
    sessionEntry(session, create = false) {
      const key = sessionKey(session);
      if (!key) return undefined;
      let entry = sessions.get(key);
      if (!entry && create) { entry = {}; sessions.set(key, entry); }
      return entry;
    },
    presetNames() { return Object.keys(presets); },
    presetSpec(name) { return presets[name]; },
    resolvePreset(name) {
      const spec = presets[name];
      if (!spec) throw new Error(`permission: unknown preset "${name}" (known: ${Object.keys(presets).join(', ')})`);
      return cloneSpec(spec);
    },
    catalog() {
      const options = Object.keys(presets).map((name) => {
        const spec = presets[name];
        const option = { value: name, name: spec.name || name };
        if (spec.description !== undefined) option.description = spec.description;
        return option;
      });
      return { options: options.map((item) => ({ ...item })), defaultOptions: options.map((item) => ({ ...item })), defaultPreset };
    },
    registerPreset(name, spec) {
      if (typeof name !== 'string' || !name || name === 'custom' || name === 'auto') throw new Error('permission: invalid preset name');
      if (!spec || !DSH_SANDBOX_MODES.has(spec.sandbox) || !DSH_APPROVAL_POLICIES.has(spec.approval)) throw new TypeError('permission: preset requires sandbox and approval');
      presets[name] = cloneSpec(spec);
      persist();
      return presets[name];
    },
    modeOf(session) {
      const entry = state.sessionEntry(session, false);
      return entry && entry.mode;
    },
    approvalOf(session) {
      const entry = state.sessionEntry(session, false);
      if (entry && entry.approval) return entry.approval;
      if (session && typeof session === 'object' && Array.isArray(session.events)) {
        for (let index = session.events.length - 1; index >= 0; index -= 1) {
          const event = session.events[index];
          if (event && event.type === 'approval/policy' && event.data && DSH_APPROVAL_POLICIES.has(event.data.policy)) return event.data.policy;
        }
      }
      return undefined;
    },
    effectiveApproval(session, fallback = approvalDefaultPolicy) {
      return state.approvalOf(session) || fallback;
    },
    currentPreset(session) {
      const entry = state.sessionEntry(session, false);
      const sandbox = (entry && entry.mode) || 'workspace-write';
      const approval = (entry && entry.approval) || approvalDefaultPolicy;
      const matches = (spec) => spec.sandbox === sandbox && spec.approval === approval;
      if (entry && typeof entry.preset === 'string') {
        const spec = presets[entry.preset];
        if (spec && matches(spec)) return entry.preset;
      }
      for (const [name, spec] of Object.entries(presets)) if (matches(spec)) return name;
      return 'custom';
    },
    setPreset(session, name) {
      const spec = state.resolvePreset(name);
      const key = sessionKey(session) || '__default__';
      const entry = sessions.get(key) || {};
      entry.preset = name;
      entry.mode = spec.sandbox;
      entry.approval = spec.approval;
      sessions.set(key, entry);
      if (session && typeof session === 'object') {
        if (!session.meta || typeof session.meta !== 'object') session.meta = {};
        session.meta.permissionPreset = name;
        try {
          if (typeof session.append === 'function') {
            session.append('permission/preset', { preset: name });
            session.append('sandbox/mode', { mode: spec.sandbox });
            session.append('approval/policy', { policy: spec.approval });
          }
        } catch {}
      }
      persist();
      return { currentValue: state.currentPreset(session) };
    },
    setMode(session, mode) {
      if (!DSH_SANDBOX_MODES.has(mode)) throw new TypeError('sandbox mode is invalid');
      const key = sessionKey(session) || '__default__';
      const entry = sessions.get(key) || {};
      entry.mode = mode;
      sessions.set(key, entry);
      persist();
    },
    setApproval(session, policy) {
      if (!DSH_APPROVAL_POLICIES.has(policy)) throw new TypeError('approval policy must be one of "ask" or "never"');
      const key = sessionKey(session) || '__default__';
      const entry = sessions.get(key) || {};
      entry.approval = policy;
      sessions.set(key, entry);
      persist();
    },
  };
  dshPermissionStateInstance = state;
  return state;
}

function createDshStorageHub() {
  const backends = new Map();
  const forms = new Map();
  const legacy = new Map();
  const storageError = (code, message) => {
    const error = new Error(message);
    error.name = 'StorageError';
    error.code = code;
    return error;
  };
  const hub = {
    backend: {
      register(name, backend) {
        if (typeof name !== 'string' || !name) throw storageError('duplicate-backend', 'storage backend name must be a non-empty string');
        if (backends.has(name)) throw storageError('duplicate-backend', `storage backend '${name}' is already registered`);
        backends.set(name, backend);
        return () => { if (backends.get(name) === backend) backends.delete(name); };
      },
      get(name) {
        if (!backends.has(name)) throw storageError('backend-not-found', `storage backend '${name}' is not registered (registered: ${[...backends.keys()].join(', ') || 'none'})`);
        return backends.get(name);
      },
      names() { return Array.from(backends.keys()); },
    },
    mount(form, facility) {
      if (forms.has(form)) throw storageError('duplicate-mount', `storage form '${String(form)}' is already mounted`);
      forms.set(form, facility);
      return () => { if (forms.get(form) === facility) forms.delete(form); };
    },
    form(form) {
      if (!forms.has(form)) throw storageError('form-not-mounted', `storage form '${String(form)}' is not mounted`);
      return forms.get(form);
    },
    get domain() { return hub.form('domain'); },
    get(key) { return legacy.get(key); },
    set(key, value) { legacy.set(key, value); },
    delete(key) { return legacy.delete(key); },
    list() { return Array.from(legacy.keys()); },
    clear() { legacy.clear(); },
  };
  return hub;
}

let dshStorageHubInstance = null;
function getDshStorageHub() {
  if (!dshStorageHubInstance) dshStorageHubInstance = createDshStorageHub();
  return dshStorageHubInstance;
}

function createHostServiceAdapters(meta, store, trackDisposer, toolsFacade) {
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
    create(options = {}, extraOptions = {}) {
      if (typeof options === 'string') options = Object.assign({}, extraOptions && typeof extraOptions === 'object' ? extraOptions : {}, { id: options });
      if (shared.sessions.size >= 128) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar sessions');
      const id = safeId(options && options.id, `session-${++shared.counter}`);
      if (shared.sessions.has(id)) throw codedError('HOST_SERVICE_DUPLICATE', `session already exists: ${id}`);
      let seq = 0;
      const events = [];
      let closed = false;
      const meta = cloneJson(options && options.meta) || {};
      const createdAt = Date.now();
      const cwd = typeof meta.cwd === 'string' && meta.cwd ? meta.cwd : process.cwd();
      const header = Object.freeze({
        id,
        createdAt,
        cwd,
        ...(Number.isSafeInteger(meta.delegationDepth) ? { delegationDepth: meta.delegationDepth } : {}),
        ...(typeof meta.origin === 'string' && meta.origin ? { origin: meta.origin } : {}),
        ...(typeof meta.parentSession === 'string' && meta.parentSession ? { parentSession: meta.parentSession } : {}),
      });
      const session = {
        id,
        header,
        meta,
        createdAt,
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
    currentInitiator() { return undefined; },
    roots() { return []; },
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
      try { pluginEventBus.emit(meta.id, 'subagent/provider-added', [provider]); } catch {}
      let disposed = false;
      const dispose = track(() => {
        if (disposed) return;
        disposed = true;
        if (shared.providers.get(name) === provider) {
          shared.providers.delete(name);
          try { pluginEventBus.emit(meta.id, 'subagent/provider-removed', [name]); } catch {}
        }
      });
      return dispose;
    },
    getProvider(name) { return shared.providers.get(safeId(name, '')); },
    unregister(name) {
      const removed = shared.providers.delete(safeId(name, ''));
      if (removed) { try { pluginEventBus.emit(meta.id, 'subagent/provider-removed', [safeId(name, '')]); } catch {} }
      return removed;
    },
    async start(providerName, request) {
      const name = safeId(providerName, '');
      const provider = shared.providers.get(name);
      if (!provider) throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent provider unavailable: ${name}`);
      const run = typeof provider.start === 'function' ? await provider.start(request)
        : (typeof provider.spawn === 'function' ? await provider.spawn(Object.assign({ provider: name }, request || {})) : null);
      if (run && typeof run === 'object') {
        for (const key of [run.sessionId, run.id, run.runId, run.subagentId]) {
          if (typeof key === 'string' && key) { shared.subagentRuns.set(key, { provider: name, handle: run }); break; }
        }
      }
      if (run) return run;
      throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent provider cannot start runs: ${name}`);
    },
    async startContinuable(options) {
      const name = safeId(options && options.provider, '');
      const provider = shared.providers.get(name);
      if (!provider) throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent provider unavailable: ${name}`);
      const run = typeof provider.startContinuable === 'function' ? await provider.startContinuable(options)
        : (typeof provider.prepareContinuable === 'function' ? await provider.prepareContinuable(options) : null);
      if (run && typeof run === 'object') {
        for (const key of [run.sessionId, run.id, run.runId, run.subagentId]) {
          if (typeof key === 'string' && key) { shared.subagentRuns.set(key, { provider: name, handle: run }); break; }
        }
      }
      if (run) return run;
      throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent provider does not support continuable runs: ${name}`);
    },
    async followup(parent, sessionId, message, options) {
      const id = typeof sessionId === 'string' ? sessionId : String(sessionId && sessionId.id ? sessionId.id : sessionId || '');
      if (!id) throw codedError('HOST_SERVICE_INVALID', 'subagent id is required');
      const entry = shared.subagentRuns.get(id);
      if (entry && entry.handle && typeof entry.handle.followup === 'function') {
        const result = await entry.handle.followup(parent, message, options);
        return typeof result === 'string' ? result : (result && (result.messageId || result.id) ? String(result.messageId || result.id) : 'msg-' + id);
      }
      for (const provider of shared.providers.values()) {
        if (provider && typeof provider.followup === 'function') {
          const result = await provider.followup(parent, id, message, options);
          return typeof result === 'string' ? result : (result && (result.messageId || result.id) ? String(result.messageId || result.id) : 'msg-' + id);
        }
      }
      throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent followup unavailable: ${id}`);
    },
    interrupt(sessionId, authority) {
      const id = typeof sessionId === 'string' ? sessionId : String(sessionId && sessionId.id ? sessionId.id : sessionId || '');
      const entry = shared.subagentRuns.get(id);
      if (entry && entry.handle) {
        const handler = entry.handle.interrupt || entry.handle.cancel || entry.handle.abort;
        if (typeof handler === 'function') { handler.call(entry.handle, authority); return true; }
      }
      for (const provider of shared.providers.values()) {
        if (provider && typeof provider.interrupt === 'function') { provider.interrupt(id, authority); return true; }
      }
      throw codedError('HOST_SERVICE_UNAVAILABLE', `subagent interrupt unavailable: ${id}`);
    },
    async resolveName(parent, name) { return name === undefined || name === null ? '' : String(name); },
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
      return result.map((skill) => skill && typeof skill === 'object' ? {
        provider: 'sidecar',
        invocation: { modelInvocable: true, userInvocable: true },
        ...skill,
      } : skill);
    },
    get(name) {
      const skill = shared.skills.has(name) ? cloneJson(shared.skills.get(name))
        : (shared.hostSkills.has(name) ? cloneJson(shared.hostSkills.get(name)) : providerSkillGet(name));
      return skill && typeof skill === 'object' ? {
        provider: 'sidecar',
        invocation: { modelInvocable: true, userInvocable: true },
        ...cloneJson(skill),
      } : skill;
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
    async readImageRequest(refOrId) {
      const rawRef = refOrId && typeof refOrId === 'object' && refOrId.attachment ? refOrId.attachment : refOrId;
      const id = safeAttachmentId(rawRef);
      if (!id) throw codedError('ATTACHMENT_NOT_FOUND', 'attachment reference is invalid');
      const stored = loadAttachment(id);
      if (!stored) throw codedError('ATTACHMENT_NOT_FOUND', `attachment not found: ${id}`);
      const ref = cloneJson(stored.ref);
      return { variantId: 'imgv_' + id.slice(4, 16), attachment: ref, data: new Uint8Array(stored.data), mediaType: ref.mediaType, bytes: ref.bytes, width: ref.width, height: ref.height, depth: 'uchar', space: 'srgb', hasAlpha: ref.mediaType === 'image/png' || ref.mediaType === 'image/webp' };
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

  const projectionsService = {
    register(definition) {
      if (!definition || typeof definition !== 'object') throw codedError('HOST_SERVICE_INVALID', 'projection definition must be an object');
      const key = safeId(definition.key, '');
      if (!key || !/^[A-Za-z][A-Za-z0-9._:-]{0,127}$/.test(key)) throw codedError('HOST_SERVICE_INVALID', 'projection key is invalid');
      if (typeof definition.apply !== 'function') throw codedError('HOST_SERVICE_INVALID', 'projection apply must be a function');
      if (typeof definition.init !== 'function') throw codedError('HOST_SERVICE_INVALID', 'projection init must be a function');
      if (shared.projections.has(key)) throw codedError('HOST_SERVICE_DUPLICATE', `projection already registered: ${key}`);
      if (shared.projections.size >= 128) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar projections');
      const entry = { key, owner: meta.id, definition };
      shared.projections.set(key, entry);
      const compute = (session) => {
        const events = session && Array.isArray(session.events) ? session.events : [];
        let state = definition.init(session && session.meta ? cloneJson(session.meta) : {}, 0);
        try {
          for (const event of events) state = definition.apply(state, event);
        } catch (error) {
          throw error;
        }
        return state;
      };
      const readerFor = (session) => () => compute(session);
      const handle = { stateOf: (session) => compute(session), readerFor, dispose: async () => { remove(); } };
      const remove = track(() => { if (shared.projections.get(key) === entry) shared.projections.delete(key); });
      const awaitable = Object.assign(function dispose() { remove(); }, {
        then: (onFulfilled, onRejected) => Promise.resolve(handle).then(onFulfilled, onRejected),
        catch: (onRejected) => Promise.resolve(handle).catch(onRejected),
        finally: (onFinally) => Promise.resolve(handle).finally(onFinally),
        stateOf: handle.stateOf,
        readerFor: handle.readerFor,
        dispose: handle.dispose,
      });
      return awaitable;
    },
    unregister(key) { const k = safeId(key, ''); const entry = shared.projections.get(k); if (!entry || entry.owner !== meta.id) return false; shared.projections.delete(k); return true; },
    onChanged() { return () => {}; },
    stateOf(session, key) {
      const k = safeId(key, '');
      const entry = shared.projections.get(k);
      if (entry) {
        const events = session && Array.isArray(session.events) ? session.events : [];
        let state = entry.definition.init(session && session.meta ? cloneJson(session.meta) : {}, 0);
        for (const event of events) state = entry.definition.apply(state, event);
        return state;
      }
      if (k === 'turnBoundary') {
        let state = { openTurnStartSeq: null, lastStepStartSeq: null, lastStepBoundary: null, lastTurn: 0 };
        const events = session && Array.isArray(session.events) ? session.events : [];
        for (const event of events) {
          if (!event) continue;
          if (event.type === 'turn/start') state = { ...state, openTurnStartSeq: event.seq, lastTurn: event.data && event.data.turn !== undefined ? event.data.turn : state.lastTurn + 1 };
          else if (event.type === 'turn/end') state = { ...state, openTurnStartSeq: null };
          else if (event.type === 'step/start') state = { ...state, lastStepStartSeq: event.seq, lastStepBoundary: { kind: 'start', seq: event.seq } };
          else if (event.type === 'step/end') state = { ...state, lastStepBoundary: { kind: 'end', seq: event.seq } };
        }
        return state;
      }
      return undefined;
    },
    readerFor(session, key) { const k = safeId(key, ''); const entry = shared.projections.get(k); if (entry) return () => projectionsService.stateOf(session, k); if (k === 'turnBoundary') return () => projectionsService.stateOf(session, k); return () => undefined; },
    snapshot(session, keys) {
      const values = {};
      const list = Array.isArray(keys) ? keys : [];
      for (const rawKey of list) {
        const k = safeId(rawKey, '');
        if (!k) continue;
        let value = projectionsService.stateOf(session, k);
        if (value === undefined && k === 'title') {
          value = session && session.meta && typeof session.meta.title === 'string' ? session.meta.title : undefined;
        }
        values[k] = value === undefined ? null : cloneJson(value);
      }
      return { values };
    },
    list() { return Array.from(shared.projections.values()).map((entry) => ({ key: entry.key, owner: entry.owner, stateVersion: entry.definition.stateVersion })); },
    get(key) { const entry = shared.projections.get(safeId(key, '')); return entry ? entry.definition : undefined; },
    has(key) { return shared.projections.has(safeId(key, '')); },
  };
  const commandsService = {
    register(definition) {
      if (!definition || typeof definition !== 'object') throw codedError('HOST_SERVICE_INVALID', 'command definition must be an object');
      const name = typeof definition.name === 'string' ? definition.name.trim() : '';
      if (!/^[a-z][a-z0-9_-]*$/.test(name)) throw codedError('HOST_SERVICE_INVALID', 'command name must match ^[a-z][a-z0-9_-]*$');
      if (typeof definition.description !== 'string' || !definition.description.trim()) throw codedError('HOST_SERVICE_INVALID', 'command description is required');
      if (typeof definition.handler !== 'function') throw codedError('HOST_SERVICE_INVALID', 'command handler must be a function');
      const key = `${meta.id}:${name}`;
      if (shared.commands.has(key)) throw codedError('HOST_SERVICE_DUPLICATE', `command already registered: ${name}`);
      if (shared.commands.size >= 128) throw codedError('HOST_SERVICE_LIMIT', 'too many sidecar commands');
      const entry = { name, owner: meta.id, definition: Object.assign({}, definition, { name }) };
      shared.commands.set(key, entry);
      return track(() => { if (shared.commands.get(key) === entry) shared.commands.delete(key); });
    },
    registerFileReceiptResolver() { return () => {}; },
    list() { return Array.from(shared.commands.values()).map((entry) => ({ name: entry.name, description: entry.definition.description, input: entry.definition.input })); },
    find(_agent, name) {
      const wanted = safeId(name, '');
      const own = shared.commands.get(`${meta.id}:${wanted}`);
      if (own) return own.definition;
      for (const entry of shared.commands.values()) if (entry.name === wanted) return entry.definition;
      return undefined;
    },
    execute(agent, name, rawInput, options) {
      const definition = commandsService.find(agent, name);
      if (!definition) throw codedError('HOST_SERVICE_NOT_FOUND', `unknown command: ${name}`);
      const opts = options || {};
      const commandId = String(opts.commandId || `cmd-${Date.now().toString(36)}`);
      return Promise.resolve(definition.handler({ commandId, agent, rawInput: rawInput || '', attachments: opts.attachments || [], signal: opts.signal || new AbortController().signal }));
    },
  };
  const workingDirectoryService = {
    get(session) {
      const id = session && typeof session === 'object' ? session.id : session;
      if (id && shared.workingDirectory.has(id)) return shared.workingDirectory.get(id);
      if (session && session.meta && typeof session.meta.cwd === 'string' && session.meta.cwd) return session.meta.cwd;
      return process.cwd();
    },
    host() { return undefined; },
    ensure(agent) { return Promise.resolve(workingDirectoryService.get(agent && (agent.session || agent))); },
    set(agent, targetPath, _signal, _host) {
      const session = agent && (agent.session || agent);
      const id = session && typeof session === 'object' ? session.id : session;
      const current = workingDirectoryService.get(session);
      const next = path.isAbsolute(String(targetPath)) ? path.normalize(String(targetPath)) : path.resolve(current, String(targetPath));
      if (id) shared.workingDirectory.set(id, next);
      if (session && typeof session === 'object') {
        if (!session.meta || typeof session.meta !== 'object') session.meta = {};
        session.meta.cwd = next;
        if (typeof session.append === 'function') session.append('workspace-root/change', { cwd: next });
      }
      return Promise.resolve(next);
    },
    setHost() { return Promise.resolve(); },
  };
  const userInteractionService = {
    async ask(request = {}) {
      const makeQuestionError = (message, code, legacyName) => {
        const error = new Error(message);
        error.name = legacyName ? 'UserInteractionError' : 'UserQuestionError';
        error.code = code;
        return error;
      };
      if (!hostCallbackUrl()) {
        throw makeQuestionError('user interaction is unavailable: no Eta host binding is connected for this plugin', 'ASK_UNAVAILABLE', true);
      }
      const signal = request && request.signal;
      if (signal && signal.aborted) throw makeQuestionError('user question aborted', 'ASK_ABORTED');
      const rawQuestions = Array.isArray(request && request.questions) ? request.questions : [];
      const questions = rawQuestions.slice(0, 8).map((item, index) => {
        const source = item && typeof item === 'object' ? item : {};
        const options = Array.isArray(source.options) ? source.options.slice(0, 8).map((option) => {
          if (typeof option === 'string') return { label: option.slice(0, 120) };
          const opt = option && typeof option === 'object' ? option : {};
          return {
            label: String(opt.label || '').slice(0, 120),
            ...(typeof opt.description === 'string' && opt.description ? { description: opt.description.slice(0, 400) } : {}),
          };
        }).filter((option) => option.label) : [];
        return {
          id: String(source.id || ('q' + (index + 1))).slice(0, 80),
          question: String(source.question || '').slice(0, 1200),
          ...(typeof source.detail === 'string' && source.detail ? { detail: source.detail.slice(0, 4000) } : {}),
          ...(typeof source.header === 'string' && source.header ? { header: source.header.slice(0, 120) } : {}),
          ...(options.length ? { options } : {}),
          ...(source.multiSelect ? { multiSelect: true } : {}),
        };
      }).filter((item) => item.question);
      if (questions.length === 0) throw makeQuestionError('ask_user_question requires at least one question', 'EMPTY_QUESTIONS');
      const requestId = 'uq-' + crypto.randomBytes(8).toString('hex');
      let abortResolve;
      const aborted = new Promise((resolve) => { abortResolve = resolve; });
      const onAbort = () => {
        abortResolve({ __aborted: true });
        callHostBridge('userInteraction.cancel', { id: requestId }, meta, 8000).catch(() => {});
      };
      if (signal) signal.addEventListener('abort', onAbort, { once: true });
      try {
        const bridgeCall = callHostBridge('userInteraction.ask', { id: requestId, questions }, meta, 600000);
        const raw = await Promise.race([bridgeCall, aborted]);
        if (raw && raw.__aborted) throw makeQuestionError('user question aborted', 'ASK_ABORTED');
        if (raw && raw.cancelled) throw makeQuestionError('user question cancelled', 'ASK_ABORTED');
        if (raw && raw.status === 'timeout') throw makeQuestionError('user question timed out before the user answered', 'ASK_TIMED_OUT');
        if (raw && raw.status === 'dismissed') return { answers: [] };
        const answers = Array.isArray(raw && raw.answers) ? raw.answers.slice(0, 8).map((item) => ({
          id: String(item && item.id !== undefined ? item.id : 'q1').slice(0, 80),
          selected: Array.isArray(item && item.selected) ? item.selected.slice(0, 8).map((label) => String(label).slice(0, 120)) : [],
          ...(typeof (item && item.custom) === 'string' && item.custom ? { custom: item.custom.slice(0, 1000) } : {}),
        })) : [];
        return { answers };
      } catch (error) {
        if (error && error.code === 'HOST_CALL_TIMEOUT') {
          callHostBridge('userInteraction.cancel', { id: requestId }, meta, 8000).catch(() => {});
          throw makeQuestionError('user question timed out', 'ASK_TIMED_OUT');
        }
        if (error && error.code === 'ASK_UNAVAILABLE') throw error;
        if (error && (error.code === 'ASK_ABORTED' || error.code === 'ASK_TIMED_OUT' || error.code === 'EMPTY_QUESTIONS')) throw error;
        if (error && error.code === 'HOST_METHOD_UNKNOWN') throw makeQuestionError('user interaction is unavailable', 'ASK_UNAVAILABLE');
        throw makeQuestionError('user interaction failed: ' + String(error && error.message ? error.message : error).slice(0, 160), (error && error.code) || 'PROVIDER_ERROR');
      } finally {
        if (signal) signal.removeEventListener('abort', onAbort);
      }
    },
    cancel() {},
  };
  const countTextChars = (value) => {
    if (typeof value === 'string') return value.length;
    if (Array.isArray(value)) return value.reduce((total, item) => total + countTextChars(item), 0);
    if (!value || typeof value !== 'object') return 0;
    if (typeof value.text === 'string') return value.text.length;
    let total = 0;
    for (const key of Object.keys(value)) {
      if (key === 'data' || key === 'source') continue;
      total += countTextChars(value[key]);
    }
    return total;
  };
  const makeFsError = (message, code) => {
    const error = new Error(message || 'filesystem error');
    error.name = 'FsError';
    error.code = code || 'FS_ERROR';
    return error;
  };
  const isPathInsideRoot = (targetPath, rootPath) => {
    const rel = path.relative(rootPath, targetPath);
    return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
  };
  const canonicalForContainment = async (targetPath) => {
    let current = path.resolve(String(targetPath || ''));
    const tail = [];
    for (;;) {
      try {
        const real = await fs.promises.realpath(current);
        return tail.length ? path.join(real, ...tail.reverse()) : real;
      } catch (error) {
        if (!error || (error.code !== 'ENOENT' && error.code !== 'ENOTDIR')) throw error;
        const parent = path.dirname(current);
        if (parent === current) return path.resolve(String(targetPath || ''));
        tail.push(path.basename(current));
        current = parent;
      }
    }
  };
  const effectiveFsSandboxPolicy = (policy) => {
    if (policy && typeof policy === 'object' && typeof policy.mode === 'string' && policy.mode) return policy;
    if (typeof sandboxPolicyService !== 'undefined') return sandboxPolicyService.resolve({});
    return { mode: permissionState.defaultPreset === 'danger-full-access' ? 'danger-full-access' : 'workspace-write', workspaceRoot: path.resolve(process.cwd()) };
  };
  const assertFsWritable = async (target, policy) => {
    const effective = effectiveFsSandboxPolicy(policy);
    const mode = effective.mode;
    if (mode === 'danger-full-access') return effective;
    const display = target && target.displayPath ? target.displayPath : (target && target.path ? target.path : 'file');
    if (mode === 'read-only') {
      throw makeFsError(`[sandbox: file access denied under read-only mode] cannot write "${display}": file access denied under read-only mode`, 'FS_SANDBOX_DENIED');
    }
    const roots = [effective.workspaceRoot, ...(Array.isArray(effective.additionalWritableRoots) ? effective.additionalWritableRoots : []), os.tmpdir()]
      .filter((root) => typeof root === 'string' && path.isAbsolute(root) && !root.includes('\0'));
    if (roots.length === 0) {
      throw makeFsError(`[sandbox: file access denied under workspace-write mode] cannot write "${display}": no writable workspace root`, 'FS_SANDBOX_DENIED');
    }
    const targetPath = target && target.path ? target.path : (typeof target === 'string' ? target : '');
    const realTarget = await canonicalForContainment(targetPath);
    for (const root of roots) {
      const realRoot = await canonicalForContainment(root);
      if (isPathInsideRoot(realTarget, realRoot)) return effective;
    }
    throw makeFsError(`[sandbox: file access denied under workspace-write mode] cannot write "${display}": file access denied under workspace-write mode`, 'FS_SANDBOX_DENIED');
  };
  const fsService = {
    get sandboxMode() { return permissionState.defaultPreset === 'danger-full-access' ? 'danger-full-access' : 'workspace-write'; },
    async resolve(inputPath, options) {
      const opts = options || {};
      const cwd = typeof opts.cwd === 'string' && opts.cwd ? opts.cwd : process.cwd();
      const raw = typeof inputPath === 'string' ? inputPath : '';
      if (!raw.trim()) throw makeFsError('file path is required', 'FS_INVALID_PATH');
      const absolute = path.resolve(cwd, raw);
      let real = absolute;
      try { real = await fs.promises.realpath(absolute); } catch {}
      const displayPath = raw && !path.isAbsolute(raw) ? path.normalize(raw) : absolute;
      return { path: real, key: real, displayPath };
    },
    processPath(target) { return target.path; },
    fileUrl(target) { return 'file://' + String(target.path).split('/').map(encodeURIComponent).join('/'); },
    contains(parent, child) {
      const rel = path.relative(parent.path, child.path);
      return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
    },
    async lstat(inputPath, options) {
      const opts = options || {};
      const raw = typeof inputPath === 'string' ? inputPath : String(inputPath && inputPath.path ? inputPath.path : '');
      const absolute = path.resolve(typeof opts.cwd === 'string' && opts.cwd ? opts.cwd : process.cwd(), raw);
      try {
        const info = await fs.promises.lstat(absolute);
        return {
          type: info.isSymbolicLink() ? 'symlink' : (info.isFile() ? 'file' : (info.isDirectory() ? 'directory' : 'other')),
          size: info.size,
          version: `${info.mtimeMs}:${info.size}`,
        };
      } catch (error) {
        if (error && error.code === 'ENOENT') return undefined;
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_GETATTR_FAILED');
      }
    },
    async listDir(target, signal) {
      let dirents;
      try { dirents = await fs.promises.readdir(target.path, { withFileTypes: true }); }
      catch (error) {
        if (error && error.code === 'ENOENT') throw makeFsError(`cannot list "${target.displayPath}": not found`, 'FS_NOT_FOUND');
        if (error && error.code === 'ENOTDIR') throw makeFsError(`cannot list "${target.displayPath}": not a directory`, 'FS_NOT_DIRECTORY');
        if (error && (error.code === 'EACCES' || error.code === 'EPERM')) throw makeFsError(`cannot list "${target.displayPath}": permission denied`, 'FS_PERMISSION_DENIED');
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_IO_ERROR');
      }
      const entries = [];
      for (const dirent of dirents.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))) {
        if (signal && signal.aborted) throw makeFsError('operation aborted', 'FS_ABORTED');
        const childPath = path.join(target.path, dirent.name);
        let real = childPath;
        try { real = await fs.promises.realpath(childPath); } catch {}
        const childTarget = { path: real, key: real, displayPath: path.join(target.displayPath, dirent.name) };
        let type = 'other';
        let version;
        let size;
        try {
          const info = await fs.promises.stat(real);
          type = info.isFile() ? 'file' : (info.isDirectory() ? 'directory' : 'other');
          if (type === 'file') size = info.size;
          version = `${info.mtimeMs}:${info.size}`;
        } catch {}
        entries.push({ name: dirent.name, type, target: childTarget, ...(version !== undefined ? { version } : {}), ...(size !== undefined ? { size } : {}) });
      }
      return entries;
    },
    async stat(target) {
      try {
        const info = await fs.promises.stat(target.path);
        return {
          type: info.isFile() ? 'file' : (info.isDirectory() ? 'directory' : 'other'),
          size: info.size,
          version: `${info.mtimeMs}:${info.size}`,
        };
      } catch (error) {
        if (error && error.code === 'ENOENT') return undefined;
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_STAT_FAILED');
      }
    },
    async readText(target, signal) {
      try {
        return await fs.promises.readFile(target.path, { encoding: 'utf8', signal });
      } catch (error) {
        if (error && error.code === 'ENOENT') throw makeFsError(`cannot read "${target.displayPath}": not found`, 'FS_NOT_FOUND');
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_READ_FAILED');
      }
    },
    async *streamText(target, signal) {
      const stream = fs.createReadStream(target.path, { encoding: 'utf8', signal });
      for await (const chunk of stream) yield chunk;
    },
    async writeText(target, content, intent, signal, sandboxPolicy) {
      await assertFsWritable(target, sandboxPolicy);
      let before = null;
      let currentVersion = null;
      try {
        const info = await fs.promises.stat(target.path);
        if (!info.isFile()) throw makeFsError(`cannot write "${target.displayPath}": not a regular file`, 'FS_NOT_REGULAR_FILE');
        currentVersion = `${info.mtimeMs}:${info.size}`;
        before = await fs.promises.readFile(target.path, { encoding: 'utf8' });
      } catch (error) {
        if (error && error.code !== 'ENOENT' && error.name !== 'FsError') {
          throw makeFsError(String(error && error.message ? error.message : error), 'FS_IO_ERROR');
        }
        if (error && error.name === 'FsError') throw error;
      }
      if (intent && intent.kind === 'createIfAbsent' && before !== null) throw makeFsError(`cannot create "${target.displayPath}": already exists`, 'FS_NOT_OBSERVED');
      if (intent && intent.kind === 'replaceIfVersion') {
        if (before === null || currentVersion !== intent.version) throw makeFsError(`cannot write "${target.displayPath}": stale version`, 'FS_STALE_VERSION');
      }
      try {
        await fs.promises.writeFile(target.path, content, { encoding: 'utf8', signal });
        const info = await fs.promises.stat(target.path);
        return { operation: before === null ? 'create' : 'update', before, after: content, version: `${info.mtimeMs}:${info.size}` };
      } catch (error) {
        if (error && error.code === 'ENOENT') throw makeFsError(`cannot write "${target.displayPath}": parent directory is missing`, 'FS_NOT_FOUND');
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_IO_ERROR');
      }
    },
    async editText(target, edit, expected, signal, sandboxPolicy) {
      await assertFsWritable(target, sandboxPolicy);
      let before;
      try { before = await fs.promises.readFile(target.path, { encoding: 'utf8', signal }); }
      catch (error) {
        if (error && error.code === 'ENOENT') throw makeFsError(`cannot edit "${target.displayPath}": ${expected ? 'stale version' : 'not found'}`, expected ? 'FS_STALE_VERSION' : 'FS_NOT_FOUND');
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_IO_ERROR');
      }
      if (expected && expected.version !== undefined) {
        const info = await fs.promises.stat(target.path);
        if (`${info.mtimeMs}:${info.size}` !== expected.version) throw makeFsError(`cannot edit "${target.displayPath}": stale version`, 'FS_STALE_VERSION');
      }
      const oldString = String(edit && edit.oldString !== undefined ? edit.oldString : '');
      const newString = String(edit && edit.newString !== undefined ? edit.newString : '');
      if (!oldString) throw makeFsError('old_string is required', 'FS_IO_ERROR');
      const first = before.indexOf(oldString);
      if (first < 0) throw makeFsError(`old_string was not found in "${target.displayPath}"`, 'FS_EDIT_NOT_FOUND');
      if (!edit.replaceAll) {
        if (before.indexOf(oldString, first + oldString.length) >= 0) throw makeFsError(`old_string is not unique in "${target.displayPath}"`, 'FS_AMBIGUOUS_EDIT');
      }
      const after = edit.replaceAll ? before.split(oldString).join(newString) : before.slice(0, first) + newString + before.slice(first + oldString.length);
      try {
        await fs.promises.writeFile(target.path, after, { encoding: 'utf8', signal });
        const info = await fs.promises.stat(target.path);
        return { before, after, version: `${info.mtimeMs}:${info.size}` };
      } catch (error) {
        throw makeFsError(String(error && error.message ? error.message : error), 'FS_IO_ERROR');
      }
    },
  };
  const compactService = {
    name: 'compaction',
    busy: false,
    async compactNow(agent, signal, commandId) {
      if (signal && signal.aborted) throw codedError('COMPACTION_CANCELLED', 'compaction cancelled');
      const session = agent && (agent.session || agent);
      if (!session || typeof session.append !== 'function') return null;
      const events = Array.isArray(session.events) ? session.events : [];
      const messageTypes = new Set(['user/message', 'assistant/message', 'developer/message', 'tool/result', 'message']);
      const compactable = events.filter((event) => event && messageTypes.has(event.type));
      if (compactable.length < 2) return null;
      const textOf = (event) => {
        const data = event.data;
        if (typeof data === 'string') return data;
        if (data && typeof data.text === 'string') return data.text;
        if (data && typeof data.message === 'string') return data.message;
        if (data && Array.isArray(data.content)) return data.content.map((block) => typeof block === 'string' ? block : (block && block.type === 'text' && typeof block.text === 'string' ? block.text : '')).filter(Boolean).join(' ');
        if (data && Array.isArray(data.messages)) return data.messages.map((item) => typeof item === 'string' ? item : (item && typeof item.text === 'string' ? item.text : '')).filter(Boolean).join(' ');
        try { return JSON.stringify(data); } catch { return ''; }
      };
      const parts = [];
      let chars = 0;
      for (const event of compactable) {
        const text = textOf(event).trim();
        if (!text) continue;
        parts.push(`[${event.type}] ${text}`.slice(0, 800));
        chars += text.length;
        if (chars >= 3000) break;
      }
      if (parts.length === 0) return null;
      const summary = ('Compacted history digest:\n' + parts.join('\n')).slice(0, 4000);
      const shadowedSeqs = compactable.map((event) => event.seq).filter((seq) => Number.isSafeInteger(seq));
      const shadowedTokenCount = Math.max(1, Math.ceil(chars / 4));
      const event = session.append('compaction/summary', { summary, shadowedSeqs, shadowedTokenCount, commandId: commandId || null });
      return { shadowedSeqs, shadowedTokenCount, summarySeq: event.seq };
    },
  };
  const bashService = {
    sandboxMode: undefined,
    resolve(request) {
      const req = request || {};
      let workdir = typeof req.workdir === 'string' && req.workdir ? req.workdir : process.cwd();
      if (!path.isAbsolute(workdir)) workdir = path.resolve(process.cwd(), workdir);
      return { ...req, workdir };
    },
    async run(request) {
      const req = request || {};
      const command = typeof req.command === 'string' ? req.command : '';
      if (!command.trim()) throw codedError('BASH_COMMAND_INVALID', 'command is required');
      const timeoutMs = Math.min(Math.max(1, Number(req.timeoutMs) || 120000), 300000);
      const workdir = typeof req.workdir === 'string' && req.workdir ? req.workdir : process.cwd();
      const env = { ...process.env };
      if (req.dshEnv && typeof req.dshEnv === 'object') {
        for (const [key, value] of Object.entries(req.dshEnv)) {
          if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') env[key] = String(value);
        }
      }
      return await new Promise((resolve, reject) => {
        let child;
        try {
          child = spawn('bash', ['-c', command], { cwd: workdir, env, stdio: ['ignore', 'pipe', 'pipe'] });
        } catch (error) { reject(error); return; }
        const MAX_BYTES = 256 * 1024;
        let outLen = 0, errLen = 0, outTruncated = false, errTruncated = false;
        const outChunks = [], errChunks = [];
        let timedOut = false, aborted = false, settled = false;
        const killChild = () => { try { child.kill('SIGKILL'); } catch {} };
        const timer = setTimeout(() => { timedOut = true; killChild(); }, timeoutMs);
        const onAbort = () => { aborted = true; killChild(); };
        if (req.signal) {
          if (req.signal.aborted) onAbort();
          else req.signal.addEventListener('abort', onAbort, { once: true });
        }
        const finish = () => { clearTimeout(timer); if (req.signal) req.signal.removeEventListener('abort', onAbort); };
        child.stdout.on('data', (chunk) => {
          const room = MAX_BYTES - outLen;
          if (room <= 0) { outTruncated = true; return; }
          if (chunk.length > room) { outChunks.push(chunk.subarray(0, room)); outLen += room; outTruncated = true; }
          else { outChunks.push(chunk); outLen += chunk.length; }
        });
        child.stderr.on('data', (chunk) => {
          const room = MAX_BYTES - errLen;
          if (room <= 0) { errTruncated = true; return; }
          if (chunk.length > room) { errChunks.push(chunk.subarray(0, room)); errLen += room; errTruncated = true; }
          else { errChunks.push(chunk); errLen += chunk.length; }
        });
        child.on('error', (error) => { if (settled) return; settled = true; finish(); reject(error); });
        child.on('close', (code, signal) => {
          if (settled) return; settled = true; finish();
          resolve({
            exitCode: typeof code === 'number' ? code : 0,
            signal: signal || null,
            timedOut,
            aborted,
            timeoutMs,
            stdout: { text: Buffer.concat(outChunks).toString('utf8'), truncated: outTruncated },
            stderr: { text: Buffer.concat(errChunks).toString('utf8'), truncated: errTruncated },
          });
        });
      });
    },
    start(request) {
      const req = request || {};
      const command = typeof req.command === 'string' ? req.command : '';
      if (!command.trim()) throw codedError('BASH_COMMAND_INVALID', 'command is required');
      const workdir = typeof req.workdir === 'string' && req.workdir ? req.workdir : process.cwd();
      const env = { ...process.env };
      if (req.dshEnv && typeof req.dshEnv === 'object') {
        for (const [key, value] of Object.entries(req.dshEnv)) {
          if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') env[key] = String(value);
        }
      }
      const MAX_BUFFER = 256 * 1024;
      const state = { status: 'running', exitCode: null, signal: null };
      let child = null;
      let outPending = '';
      let errPending = '';
      let lossy = false;
      let settled = false;
      let timedOut = false;
      let timer = null;
      let resolveDone;
      const done = new Promise((resolve) => { resolveDone = resolve; });
      const trimPending = (text) => {
        if (Buffer.byteLength(text, 'utf8') <= MAX_BUFFER) return text;
        const buf = Buffer.from(text, 'utf8');
        lossy = true;
        return buf.subarray(buf.length - MAX_BUFFER).toString('utf8');
      };
      const append = (which, text) => {
        if (!text) return;
        if (which === 'out') outPending = trimPending(outPending + text);
        else errPending = trimPending(errPending + text);
      };
      const finish = (code, signal, error) => {
        if (settled) return;
        settled = true;
        if (timer) clearTimeout(timer);
        if (error) {
          state.status = 'killed';
          state.exitCode = null;
          state.signal = null;
          append('err', `spawn error: ${String(error && error.message ? error.message : error)}\n`);
        } else {
          if (state.status === 'running') state.status = signal ? 'killed' : 'completed';
          state.exitCode = typeof code === 'number' ? code : null;
          state.signal = signal || null;
        }
        resolveDone();
      };
      try {
        child = spawn('bash', ['-c', command], { cwd: workdir, env, stdio: ['ignore', 'pipe', 'pipe'] });
        child.stdout.setEncoding('utf8');
        child.stderr.setEncoding('utf8');
        child.stdout.on('data', (chunk) => append('out', chunk));
        child.stderr.on('data', (chunk) => append('err', chunk));
        child.on('error', (error) => finish(null, null, error));
        child.on('close', (code, signal) => finish(code, signal, null));
        const explicitTimeout = Number(req.timeoutMs);
        if (Number.isFinite(explicitTimeout) && explicitTimeout > 0) {
          timer = setTimeout(() => {
            timedOut = true;
            if (state.status === 'running') state.status = 'killed';
            try { if (child) child.kill('SIGKILL'); } catch {}
          }, Math.min(explicitTimeout, 3600000));
        }
      } catch (error) {
        finish(null, null, error);
      }
      const proc = {
        get status() { return state.status; },
        get exitCode() { return state.exitCode; },
        get signal() { return state.signal; },
        get timedOut() { return timedOut; },
        get aborted() { return false; },
        sandbox: undefined,
        done,
        kill() {
          if (state.status !== 'running') return false;
          state.status = 'killed';
          try { if (child) child.kill('SIGKILL'); } catch {}
          return true;
        },
        readOutput() {
          const out = outPending;
          const err = errPending;
          outPending = '';
          errPending = '';
          const wasLossy = lossy;
          lossy = false;
          const separator = out.length > 0 && !out.endsWith('\n') ? '\n' : '';
          return {
            delta: out + (err.length > 0 ? `${separator}[stderr]\n${err}` : ''),
            lossy: wasLossy,
          };
        },
      };
      return proc;
    },
  };
  const bashEnvService = {
    collect(exec) {
      const cwd = exec && exec.agent && exec.agent.session && exec.agent.session.header ? exec.agent.session.header.cwd : undefined;
      return typeof cwd === 'string' && cwd ? { DSH_WORKING_DIRECTORY: cwd } : {};
    },
  };
  const tokenMeterService = {
    estimateText(text) { return Math.max(1, Math.ceil(String(text || '').length / 4)); },
    estimateMessage(message) {
      const chars = countTextChars(message && message.content);
      return Math.max(1, Math.ceil(chars / 4));
    },
    estimateContent(content) { return Math.max(1, Math.ceil(countTextChars(content) / 4)); },
  };

  const jobRegistry = shared.jobs || (shared.jobs = createSidecarJobRegistry());
  const jobsService = jobRegistry.jobsFacade(trackDisposer);
  const tasksService = jobRegistry.tasksFacade(trackDisposer);
  const subprocessService = shared.subprocess || (shared.subprocess = createSidecarSubprocessService());
  const sessionHeaderList = () => {
    const headers = [];
    for (const [id, session] of shared.sessions.entries()) {
      if (session && session.header) headers.push(cloneJson(session.header));
      else if (id) headers.push({ id, createdAt: session && Number.isFinite(session.createdAt) ? session.createdAt : Date.now(), cwd: process.cwd() });
    }
    for (const [id, session] of shared.hostSessions.entries()) {
      if (shared.sessions.has(id)) continue;
      const createdAt = session && Number.isFinite(session.createdAt) ? session.createdAt : Date.now();
      const cwd = session && session.meta && typeof session.meta.cwd === 'string' && session.meta.cwd ? session.meta.cwd : process.cwd();
      const header = { id, createdAt, cwd };
      if (session && session.meta && Number.isSafeInteger(session.meta.delegationDepth)) header.delegationDepth = session.meta.delegationDepth;
      if (session && session.meta && typeof session.meta.origin === 'string' && session.meta.origin) header.origin = session.meta.origin;
      headers.push(header);
    }
    return headers;
  };
  const workspaceState = shared.workspaceState || (shared.workspaceState = {
    extraWorkspaces: new Map(),
    titles: new Map(),
    removed: new Set(),
    archived: new Set(),
    pinned: new Set(),
    order: [],
    detached: new Map(),
    owners: new Map(),
    environments: new Map(),
  });
  const sidecarExtraWorkspaces = workspaceState.extraWorkspaces;
  const sidecarWorkspaceTitles = workspaceState.titles;
  const sidecarRemovedWorkspaces = workspaceState.removed;
  const sidecarArchivedSessions = workspaceState.archived;
  const sidecarPinnedSessions = workspaceState.pinned;
  const sidecarWorkspaceOrder = workspaceState.order;
  const sidecarWorkspaceDetached = workspaceState.detached;
  const sidecarWorkspaceOwners = workspaceState.owners;
  const sidecarEnvironments = workspaceState.environments;
  const workspaceEnvId = (cwd) => 'env:workspace:' + cwd;
  const isoTime = (value) => new Date(Number.isFinite(Number(value)) ? Number(value) : Date.now()).toISOString();
  const workspaceExtra = (cwd, create = false) => {
    let extra = sidecarExtraWorkspaces.get(cwd);
    if (!extra && create) {
      extra = { createdAt: Date.now(), attached: new Set(), order: [] };
      sidecarExtraWorkspaces.set(cwd, extra);
    }
    if (extra) {
      if (!(extra.attached instanceof Set)) extra.attached = new Set(Array.isArray(extra.attached) ? extra.attached : []);
      if (!Array.isArray(extra.order)) extra.order = [];
    }
    return extra;
  };
  const sidecarWorkspaceSessions = (cwd) => {
    const extra = workspaceExtra(cwd, false);
    const detached = sidecarWorkspaceDetached.get(cwd);
    const attached = extra && extra.attached instanceof Set ? extra.attached : null;
    const headers = sessionHeaderList().filter((header) => {
      const inWorkspace = (typeof header.cwd === 'string' && header.cwd ? header.cwd : process.cwd()) === cwd || Boolean(attached && attached.has(String(header.id)));
      return inWorkspace && !(detached && detached.has(String(header.id)));
    });
    if (extra && extra.order.length > 0) {
      const order = extra.order;
      headers.sort((left, right) => {
        const li = order.indexOf(String(left.id));
        const ri = order.indexOf(String(right.id));
        if (li === -1 && ri === -1) return 0;
        if (li === -1) return 1;
        if (ri === -1) return -1;
        return li - ri;
      });
    }
    return headers;
  };
  const sidecarWorkspaceRows = () => {
    const root = path.resolve(os.homedir());
    const groups = new Map();
    for (const header of sessionHeaderList()) {
      const cwd = typeof header.cwd === 'string' && header.cwd ? header.cwd : process.cwd();
      if (!groups.has(cwd)) groups.set(cwd, []);
      groups.get(cwd).push(header);
    }
    for (const [cwd, extra] of sidecarExtraWorkspaces.entries()) {
      if (!groups.has(cwd)) groups.set(cwd, []);
      if (!extra.createdAt) extra.createdAt = Date.now();
    }
    if (groups.size === 0) groups.set(root, []);
    const rows = Array.from(groups.entries()).map(([cwd, _headers]) => {
      const headers = sidecarWorkspaceSessions(cwd);
      const times = headers.map((header) => Number(header.createdAt)).filter((value) => Number.isFinite(value));
      const extra = workspaceExtra(cwd, false) || {};
      const createdAt = extra.createdAt || (times.length ? Math.min(...times) : Date.now());
      const updatedAt = extra.updatedAt || (times.length ? Math.max(...times) : createdAt);
      const row = {
        id: 'workspace:' + cwd,
        get defaultEnvironmentId() { return workspaceEnvId(cwd); },
        get title() { return sidecarWorkspaceTitles.get(cwd) || extra.title || path.basename(cwd) || cwd; },
        get path() { return cwd; },
        get sessionIds() { return sidecarWorkspaceSessions(cwd).map((header) => String(header.id)); },
        get createdAt() { return createdAt; },
        get updatedAt() { return extra.updatedAt || updatedAt; },
        getSessionHeaders() { return sidecarWorkspaceSessions(cwd); },
        async setTitle(title) {
          const next = String(title === undefined || title === null ? '' : title);
          sidecarWorkspaceTitles.set(cwd, next);
          const e = workspaceExtra(cwd, true);
          e.title = next;
          e.updatedAt = Date.now();
        },
        async attachSession(sessionId) {
          const id = String(sessionId === undefined || sessionId === null ? '' : sessionId);
          if (!id) throw codedError('WORKSPACE_SESSION_INVALID', 'session id is required');
          const known = shared.sessions.has(id) || shared.hostSessions.has(id) || sessionHeaderList().some((header) => String(header.id) === id);
          if (!known) throw codedError('WORKSPACE_SESSION_UNKNOWN', `unknown session: ${id}`);
          const owner = sidecarWorkspaceOwners.get(id);
          if (owner && owner !== cwd) throw codedError('WORKSPACE_SESSION_OWNED', `session ${id} is already attached to another workspace`);
          const e = workspaceExtra(cwd, true);
          sidecarWorkspaceOwners.set(id, cwd);
          e.attached.add(id);
          const detached = sidecarWorkspaceDetached.get(cwd);
          if (detached) detached.delete(id);
          if (!e.order.includes(id)) e.order.unshift(id);
          e.updatedAt = Date.now();
        },
        async insertSessionBefore(sessionId, beforeSessionId) {
          const id = String(sessionId === undefined || sessionId === null ? '' : sessionId);
          const before = beforeSessionId === undefined || beforeSessionId === null ? '' : String(beforeSessionId);
          const e = workspaceExtra(cwd, true);
          const ids = sidecarWorkspaceSessions(cwd).map((header) => String(header.id));
          if (!ids.includes(id)) throw codedError('WORKSPACE_SESSION_UNKNOWN', `session ${id} is not in this workspace`);
          if (before && !ids.includes(before)) throw codedError('WORKSPACE_SESSION_UNKNOWN', `anchor ${before} is not in this workspace`);
          const current = e.order.length ? e.order.filter((item) => ids.includes(item)) : ids.slice();
          for (const item of ids) if (!current.includes(item)) current.push(item);
          const from = current.indexOf(id);
          if (from >= 0) current.splice(from, 1);
          if (before) current.splice(current.indexOf(before), 0, id);
          else current.push(id);
          e.order = current;
          e.updatedAt = Date.now();
        },
        async detachSession(sessionId) {
          const id = String(sessionId === undefined || sessionId === null ? '' : sessionId);
          if (!id) return;
          const e = workspaceExtra(cwd, true);
          e.attached.delete(id);
          e.order = e.order.filter((item) => item !== id);
          let detached = sidecarWorkspaceDetached.get(cwd);
          if (!detached) { detached = new Set(); sidecarWorkspaceDetached.set(cwd, detached); }
          detached.add(id);
          if (sidecarWorkspaceOwners.get(id) === cwd) sidecarWorkspaceOwners.delete(id);
          e.updatedAt = Date.now();
        },
        async dispose() {
          sidecarRemovedWorkspaces.add(row.id);
          sidecarExtraWorkspaces.delete(cwd);
          return true;
        },
      };
      return row;
    }).filter((row) => !sidecarRemovedWorkspaces.has(row.id));
    if (sidecarWorkspaceOrder.length > 0) {
      rows.sort((left, right) => {
        const li = sidecarWorkspaceOrder.indexOf(String(left.id));
        const ri = sidecarWorkspaceOrder.indexOf(String(right.id));
        if (li === -1 && ri === -1) return 0;
        if (li === -1) return 1;
        if (ri === -1) return -1;
        return li - ri;
      });
    }
    return rows;
  };
  const sidecarWorkspaces = () => sidecarWorkspaceRows();
  const workspaceEnvironments = {
    get(id) {
      const key = String(id === undefined || id === null ? '' : id);
      const cwd = key.startsWith('env:workspace:') ? key.slice('env:workspace:'.length) : '';
      if (!cwd || !sidecarWorkspaces().some((row) => row.path === cwd)) return undefined;
      const extra = workspaceExtra(cwd, false) || {};
      const row = sidecarWorkspaces().find((item) => item.path === cwd);
      const stored = sidecarEnvironments.get(key);
      const resources = stored && Array.isArray(stored.resources) && stored.resources.length > 0 ? stored.resources : [{ kind: 'dir', path: cwd }];
      return { id: key, resources, createdAt: isoTime(extra.createdAt || (row && row.createdAt)), updatedAt: isoTime(stored && stored.updatedAt ? stored.updatedAt : (extra.updatedAt || extra.createdAt || Date.now())) };
    },
    require(id) {
      const value = workspaceEnvironments.get(id);
      if (!value) throw codedError('ENVIRONMENT_UNKNOWN', `unknown environment: ${id}`);
      return value;
    },
    mainDirectory(id) {
      const env = workspaceEnvironments.require(id);
      const first = env.resources.find((resource) => resource && resource.kind === 'dir' && typeof resource.path === 'string');
      if (!first) throw codedError('ENVIRONMENT_UNKNOWN', `environment has no main directory: ${id}`);
      return first.path;
    },
    async setResources(id, resources) {
      const env = workspaceEnvironments.require(id);
      if (!Array.isArray(resources) || resources.length === 0) throw codedError('ENVIRONMENT_RESOURCES_INVALID', 'environment requires at least one directory');
      const next = [];
      const seen = new Set();
      for (const resource of resources) {
        if (!resource || resource.kind !== 'dir' || typeof resource.path !== 'string' || !path.isAbsolute(resource.path) || resource.path.includes('\0')) throw codedError('ENVIRONMENT_RESOURCES_INVALID', 'environment resource must be an absolute directory');
        let canonical = resource.path;
        try {
          const existing = env.resources.some((item) => item && item.path === resource.path);
          if (!existing) canonical = fs.realpathSync(resource.path);
          if (!fs.statSync(canonical).isDirectory()) throw new Error('not directory');
        } catch { throw codedError('ENVIRONMENT_RESOURCES_INVALID', `directory is unavailable: ${resource.path}`); }
        if (seen.has(canonical)) throw codedError('ENVIRONMENT_RESOURCES_INVALID', `duplicate directory: ${canonical}`);
        seen.add(canonical);
        next.push({ kind: 'dir', path: canonical });
      }
      sidecarEnvironments.set(String(id), { resources: next, updatedAt: Date.now() });
      return workspaceEnvironments.require(id);
    },
    async unavailable(resources) {
      const bad = [];
      for (const resource of Array.isArray(resources) ? resources : []) {
        if (!resource || resource.kind !== 'dir' || typeof resource.path !== 'string') { bad.push(resource); continue; }
        try {
          const st = fs.statSync(resource.path);
          if (!st.isDirectory()) bad.push(resource);
        } catch { bad.push(resource); }
      }
      return bad;
    },
  };
  const workspaceRegistryService = {
    environments: workspaceEnvironments,
    get archivedSessionIds() { return [...sidecarArchivedSessions]; },
    get pinnedSessionIds() { return [...sidecarPinnedSessions].reverse(); },
    list() { return sidecarWorkspaces(); },
    get(id) {
      const key = typeof id === 'string' ? id : String(id === undefined || id === null ? '' : id);
      return sidecarWorkspaces().find((workspace) => workspace.id === key);
    },
    has(id) { return Boolean(workspaceRegistryService.get(id)); },
    async create(rawPath, title) {
      if (typeof rawPath !== 'string' || !rawPath.trim()) throw codedError('WORKSPACE_PATH_INVALID', 'workspace path is required');
      let canonical;
      try {
        const resolved = path.resolve(rawPath);
        const st = fs.statSync(resolved);
        if (!st.isDirectory()) throw new Error('not directory');
        canonical = fs.realpathSync(resolved);
      } catch {
        throw codedError('WORKSPACE_PATH_INVALID', `workspace directory is unavailable: ${rawPath}`);
      }
      const id = 'workspace:' + canonical;
      sidecarRemovedWorkspaces.delete(id);
      const extra = workspaceExtra(canonical, true);
      if (!sidecarWorkspaceOrder.includes(id)) sidecarWorkspaceOrder.unshift(id);
      if (typeof title === 'string' && title) { sidecarWorkspaceTitles.set(canonical, title); extra.title = title; }
      extra.updatedAt = Date.now();
      return workspaceRegistryService.get(id);
    },
    async initializeDefault(resolveDirectory) {
      if (sidecarWorkspaces().length > 0) return sidecarWorkspaces()[0];
      const directory = typeof resolveDirectory === 'function' ? await resolveDirectory() : os.homedir();
      return await workspaceRegistryService.create(directory);
    },
    async delete(id) {
      const key = String(id === undefined || id === null ? '' : id);
      const row = workspaceRegistryService.get(key) || sidecarWorkspaces().find((item) => item.path === key);
      if (!row) return false;
      sidecarRemovedWorkspaces.add(row.id);
      sidecarExtraWorkspaces.delete(row.path);
      const index = sidecarWorkspaceOrder.indexOf(row.id);
      if (index >= 0) sidecarWorkspaceOrder.splice(index, 1);
      return true;
    },
    async insertBefore(id, beforeId) {
      const key = String(id === undefined || id === null ? '' : id);
      const ids = sidecarWorkspaces().map((row) => String(row.id));
      if (!ids.includes(key)) throw codedError('WORKSPACE_NOT_FOUND', `unknown workspace: ${key}`);
      const before = beforeId === undefined || beforeId === null ? '' : String(beforeId);
      if (before && !ids.includes(before)) throw codedError('WORKSPACE_NOT_FOUND', `unknown workspace: ${before}`);
      const order = sidecarWorkspaceOrder.length ? sidecarWorkspaceOrder.filter((item) => ids.includes(item)) : ids.slice();
      for (const item of ids) if (!order.includes(item)) order.push(item);
      const at = order.indexOf(key);
      if (at >= 0) order.splice(at, 1);
      if (before) order.splice(order.indexOf(before), 0, key); else order.push(key);
      sidecarWorkspaceOrder.splice(0, sidecarWorkspaceOrder.length, ...order);
      return order;
    },
    async resolveByPath(rawPath) {
      if (typeof rawPath !== 'string' || !rawPath) return undefined;
      let canonical = path.resolve(rawPath);
      try { canonical = fs.realpathSync(canonical); } catch {}
      return sidecarWorkspaces().find((row) => row.path === canonical);
    },
    async findByMainDirectory(rawPath) {
      const row = await workspaceRegistryService.resolveByPath(rawPath);
      return row ? [row] : [];
    },
    resolveBySession(sessionId) {
      const id = String(sessionId === undefined || sessionId === null ? '' : sessionId);
      return sidecarWorkspaces().find((row) => row.sessionIds.includes(id));
    },
    async archiveSession(sessionId) { const id = String(sessionId || ''); if (id) sidecarArchivedSessions.add(id); },
    async unarchiveSession(sessionId) { const id = String(sessionId || ''); sidecarArchivedSessions.delete(id); },
    async pinSession(sessionId) { const id = String(sessionId || ''); if (id) { sidecarPinnedSessions.delete(id); sidecarPinnedSessions.add(id); } },
    async unpinSession(sessionId) { const id = String(sessionId || ''); sidecarPinnedSessions.delete(id); },
    async archiveAllSessions(workspaceId) {
      const row = workspaceRegistryService.get(workspaceId);
      if (!row) return undefined;
      const ids = row.sessionIds.slice();
      for (const id of ids) sidecarArchivedSessions.add(id);
      return ids;
    },
    async deleteSession(sessionId) {
      const id = String(sessionId || '');
      if (!id) return [];
      for (const row of sidecarWorkspaces()) { try { await row.detachSession?.(id); } catch {} }
      return [id];
    },
  };
  const sessionQueryEventText = (event) => {
    const data = event && event.data !== undefined ? event.data : event;
    if (typeof data === 'string') return data;
    if (!data || typeof data !== 'object') return '';
    const content = data.content !== undefined ? data.content : (data.message && data.message.content !== undefined ? data.message.content : data.text);
    if (typeof content === 'string') return content;
    if (Array.isArray(content)) return content.map((part) => typeof part === 'string' ? part : (part && typeof part.text === 'string' ? part.text : '')).filter(Boolean).join('\n');
    return typeof data.text === 'string' ? data.text : '';
  };
  const sessionQueryRecord = (rawId) => {
    let id = rawId === undefined || rawId === null ? '' : String(rawId);
    if (id.startsWith('sidecar-agent:') && !shared.sessions.has(id) && !pluginInvocationSessions.has(id) && !shared.hostSessions.has(id)) id = id.slice('sidecar-agent:'.length);
    const live = shared.sessions.get(id) || pluginInvocationSessions.get(id);
    if (live) {
      const header = cloneJson(live.header || { id, cwd: process.cwd(), createdAt: live.createdAt || Date.now() });
      return { id, header, events: live.events, live: true, persisted: false, session: live };
    }
    const hosted = shared.hostSessions.get(id);
    if (hosted) {
      const meta = hosted.meta && typeof hosted.meta === 'object' ? hosted.meta : {};
      const header = {
        id,
        cwd: typeof meta.cwd === 'string' && meta.cwd ? meta.cwd : process.cwd(),
        createdAt: Number.isFinite(meta.createdAt) ? meta.createdAt : Date.now(),
        ...(typeof meta.parentSession === 'string' && meta.parentSession ? { parentSession: meta.parentSession } : {}),
        ...(typeof meta.origin === 'string' && meta.origin ? { origin: meta.origin } : {}),
      };
      return { id, header, events: Array.isArray(hosted.events) ? hosted.events : [], live: false, persisted: true, session: null };
    }
    return null;
  };
  const sessionQueryRecords = () => {
    const ids = new Set([...shared.sessions.keys(), ...shared.hostSessions.keys()]);
    return [...ids].map(sessionQueryRecord).filter(Boolean);
  };
  const sessionQueryEventView = (event) => ({
    seq: event.seq,
    time: event.time,
    type: event.type,
    surface: event.surface || 'current',
    data: event.data,
  });
  const sessionQueryEventMatches = (event, filters, query) => {
    for (const filter of Array.isArray(filters) ? filters : []) {
      if (!filter || typeof filter !== 'object') continue;
      if (filter.kind === 'seq') {
        if (Number.isFinite(filter.from) && event.seq < filter.from) return false;
        if (Number.isFinite(filter.to) && event.seq > filter.to) return false;
      } else if (filter.kind === 'time') {
        if (Number.isFinite(filter.from) && event.time < filter.from) return false;
        if (Number.isFinite(filter.to) && event.time > filter.to) return false;
      } else if (filter.kind === 'type') {
        if (Array.isArray(filter.values) && !filter.values.includes(event.type)) return false;
      } else if (filter.kind === 'surface') {
        if (Array.isArray(filter.values) && !filter.values.includes(event.surface || 'current')) return false;
      }
    }
    if (query) {
      const lower = String(query).toLowerCase();
      if (!sessionQueryEventText(event).toLowerCase().includes(lower) && !String(event.type || '').toLowerCase().includes(lower)) return false;
    }
    return true;
  };
  const sessionQuerySessionMatches = (record, filters) => {
    for (const filter of Array.isArray(filters) ? filters : []) {
      if (!filter || typeof filter !== 'object') continue;
      if (filter.kind === 'id') {
        if (Array.isArray(filter.values) && !filter.values.includes(record.header.id)) return false;
      } else if (filter.kind === 'cwd') {
        if (Array.isArray(filter.values) && !filter.values.includes(record.header.cwd)) return false;
      } else if (filter.kind === 'parent') {
        if (Array.isArray(filter.values) && !filter.values.includes(record.header.parentSession === undefined ? null : record.header.parentSession)) return false;
      } else if (filter.kind === 'created-at') {
        if (Number.isFinite(filter.from) && record.header.createdAt < filter.from) return false;
        if (Number.isFinite(filter.to) && record.header.createdAt > filter.to) return false;
      } else if (filter.kind === 'availability') {
        if (Array.isArray(filter.values)) {
          const ok = (filter.values.includes('live') && record.live) || (filter.values.includes('persisted') && record.persisted);
          if (!ok) return false;
        }
      }
    }
    return true;
  };
  const sessionQuerySnippet = (text, query) => {
    const flat = String(text || '').replace(/\s+/g, ' ').trim();
    if (!query) return flat.slice(0, 200);
    const index = flat.toLowerCase().indexOf(String(query).toLowerCase());
    const start = Math.max(0, index - 60);
    return flat.slice(start, start + 200);
  };
  const sessionQueryCursorOffset = (cursor) => {
    if (cursor === undefined || cursor === null) return 0;
    const match = /^offset:(\d+)$/.exec(String(cursor));
    if (!match) throw codedError('SESSION_QUERY_INVALID_CURSOR', 'invalid session query cursor');
    return Number(match[1]);
  };
  const sessionQueryHeaderPayload = (record) => ({ header: cloneJson(record.header), live: record.live, persisted: record.persisted });
  const sessionQueryService = {
    async listSessions(signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'session listing aborted');
      return sessionHeaderList().filter((header) => header.origin !== 'subagent').map((header) => ({ header: cloneJson(header) }));
    },
    getListMetadata(session) {
      const events = session && Array.isArray(session.events) ? session.events : [];
      let lastPromptAt = null;
      for (const event of events) {
        if (!event) continue;
        if (event.type === 'user/message' || event.type === 'user_message') {
          if (Number.isFinite(event.time)) lastPromptAt = event.time;
        }
      }
      return { lastPromptAt };
    },
    async filterSessions(filters, signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'session filtering aborted');
      return sessionQueryRecords().filter((record) => sessionQuerySessionMatches(record, filters)).map((record) => ({ header: cloneJson(record.header), live: record.live, persisted: record.persisted }));
    },
    async readTitleSnapshots(ids, signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'session title read aborted');
      return (Array.isArray(ids) ? ids : []).map((id) => {
        const record = sessionQueryRecord(String(id));
        if (!record) return { status: 'rejected', sessionId: String(id), reason: 'SESSION_QUERY_SESSION_NOT_FOUND' };
        let title;
        const meta = record.session && record.session.meta && typeof record.session.meta === 'object' ? record.session.meta : {};
        if (typeof meta.title === 'string' && meta.title) title = { title: meta.title };
        return { status: 'ok', sessionId: record.header.id, value: { session: cloneJson(record.header), ...(title ? { title } : {}) } };
      });
    },
    async searchSessions(request, options = {}) {
      const signal = options && options.signal;
      if (signal && signal.aborted) throw codedError('ABORTED', 'session search aborted');
      const query = request && typeof request.query === 'string' ? request.query.trim() : '';
      if (!query) throw codedError('SESSION_QUERY_INVALID_QUERY', 'session-search query must contain non-whitespace text');
      const offset = sessionQueryCursorOffset(request && request.cursor);
      const pageSize = 50;
      const hits = [];
      for (const record of sessionQueryRecords()) {
        if (!sessionQuerySessionMatches(record, request && request.sessionFilters)) continue;
        let best = null;
        for (const event of record.events) {
          if (!sessionQueryEventMatches(event, request && request.eventFilters, query)) continue;
          const text = sessionQueryEventText(event);
          best = { seq: event.seq, type: event.type, surface: event.surface || 'current', time: event.time, snippet: sessionQuerySnippet(text, query) };
          break;
        }
        if (!best && record.header.id.includes(query)) {
          best = { seq: 0, type: 'session', surface: 'current', time: record.header.createdAt, snippet: record.header.id };
        }
        if (!best) continue;
        hits.push({ header: cloneJson(record.header), live: record.live, persisted: record.persisted, bestMatch: best });
      }
      const items = hits.slice(offset, offset + pageSize);
      const nextCursor = offset + pageSize < hits.length ? `offset:${offset + pageSize}` : undefined;
      return { items, ...(nextCursor ? { nextCursor } : {}) };
    },
    async searchEvents(request, options = {}) {
      const signal = options && options.signal;
      if (signal && signal.aborted) throw codedError('ABORTED', 'event search aborted');
      const id = request && request.sessionId ? String(request.sessionId) : '';
      const record = sessionQueryRecord(id);
      if (!record) throw codedError('SESSION_QUERY_SESSION_NOT_FOUND', `session not found: ${id}`);
      const query = request && typeof request.query === 'string' ? request.query.trim() : '';
      if (!query) throw codedError('SESSION_QUERY_INVALID_QUERY', 'event-search query must contain non-whitespace text');
      const offset = sessionQueryCursorOffset(request && request.cursor);
      const pageSize = 50;
      const matches = record.events.filter((event) => sessionQueryEventMatches(event, request && request.filters, query)).map((event) => ({
        seq: event.seq, type: event.type, surface: event.surface || 'current', time: event.time, snippet: sessionQuerySnippet(sessionQueryEventText(event), query),
      }));
      const items = matches.slice(offset, offset + pageSize);
      const nextCursor = offset + pageSize < matches.length ? `offset:${offset + pageSize}` : undefined;
      return { session: cloneJson(record.header), items, ...(nextCursor ? { nextCursor } : {}) };
    },
    async traceSession(id, signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'session trace aborted');
      const record = sessionQueryRecord(String(id));
      if (!record) throw codedError('SESSION_QUERY_SESSION_NOT_FOUND', `session not found: ${id}`);
      const all = sessionQueryRecords();
      const ancestors = [];
      const seen = new Set([record.header.id]);
      let parentId = record.header.parentSession;
      while (parentId && !seen.has(parentId)) {
        const parent = all.find((item) => item.header.id === parentId);
        if (!parent) break;
        seen.add(parent.header.id);
        ancestors.push(sessionQueryHeaderPayload(parent));
        parentId = parent.header.parentSession;
      }
      const childrenOf = (parentId, visited) => {
        const result = [];
        for (const child of all) {
          if (child.header.parentSession !== parentId || visited.has(child.header.id)) continue;
          visited.add(child.header.id);
          result.push({ session: sessionQueryHeaderPayload(child), descendants: childrenOf(child.header.id, visited) });
        }
        return result;
      };
      const descendants = childrenOf(record.header.id, new Set([record.header.id]));
      return { target: sessionQueryHeaderPayload(record), ancestors, descendants, complete: true };
    },
    async traceEvent(request, signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'event trace aborted');
      const id = request && request.sessionId ? String(request.sessionId) : '';
      const record = sessionQueryRecord(id);
      if (!record) throw codedError('SESSION_QUERY_SESSION_NOT_FOUND', `session not found: ${id}`);
      const seq = Number(request && request.seq);
      const event = record.events.find((item) => item.seq === seq);
      if (!event) throw codedError('SESSION_QUERY_EVENT_NOT_FOUND', `event not found: ${seq} in ${id}`);
      return {
        session: cloneJson(record.header),
        target: { seq: event.seq, type: event.type, surface: event.surface || 'current', time: event.time },
        replacementChain: [], replacedEventSeqs: [], sourceEventSeqs: [], derivedEventSeqs: [],
      };
    },
    async readEvent(request, signal) {
      if (signal && signal.aborted) throw codedError('ABORTED', 'event read aborted');
      const id = request && request.sessionId ? String(request.sessionId) : '';
      const record = sessionQueryRecord(id);
      if (!record) throw codedError('SESSION_QUERY_SESSION_NOT_FOUND', `session not found: ${id}`);
      const seq = Number(request && request.seq);
      const index = record.events.findIndex((item) => item.seq === seq);
      if (index < 0) throw codedError('SESSION_QUERY_EVENT_NOT_FOUND', `event not found: ${seq} in ${id}`);
      const before = Number.isInteger(request && request.before) && request.before > 0 ? Math.min(request.before, 20) : 0;
      const after = Number.isInteger(request && request.after) && request.after > 0 ? Math.min(request.after, 20) : 0;
      const windowEvents = record.events.slice(Math.max(0, index - before), index + after + 1).map(sessionQueryEventView);
      return { session: cloneJson(record.header), target: windowEvents[index - Math.max(0, index - before)], events: windowEvents };
    },
  };
  const sessionControllerService = {
    async resolveAgent(id) {
      const raw = typeof id === 'string' ? id.trim() : '';
      const sessionId = raw.startsWith('sidecar-agent:') ? raw.slice('sidecar-agent:'.length) : raw;
      const session = sessionId ? shared.sessions.get(sessionId) : undefined;
      if (!session) {
        return { error: codedError('SESSION_NOT_FOUND', `session "${sessionId || raw}" is not active in the sidecar`) };
      }
      const agent = {
        id: sessionId,
        session,
        steer(message) {
          const normalized = message && typeof message === 'object' ? cloneJson(message) : null;
          if (!normalized) return undefined;
          if (!normalized.id) normalized.id = `msg-${Date.now().toString(36)}-${++shared.counter}`;
          session.append('user/message', {
            id: normalized.id,
            role: normalized.role || 'user',
            content: normalized.content || [],
            ...(normalized.source !== undefined ? { source: normalized.source } : {}),
          });
          return normalized;
        },
        inject() {},
        requestHeader() { return undefined; },
        requestContext() { return undefined; },
      };
      return { agent };
    },
    has(id) {
      const raw = typeof id === 'string' ? id.trim() : '';
      const sessionId = raw.startsWith('sidecar-agent:') ? raw.slice('sidecar-agent:'.length) : raw;
      return shared.sessions.has(sessionId);
    },
  };
  const goalService = {
    get(agent) {
      const key = agent && agent.session && agent.session.id ? agent.session.id : (agent && agent.id) || '';
      const goal = sidecarGoalStore.get(key);
      return goal ? cloneJson(goal) : undefined;
    },
    create(agent, input = {}) {
      const key = agent && agent.session && agent.session.id ? agent.session.id : (agent && agent.id) || '';
      if (!key) throw codedError('GOAL_AGENT_REQUIRED', 'goal requires an owning agent session');
      if (sidecarGoalStore.has(key)) throw codedError('GOAL_EXISTS', 'a goal already exists for this session');
      const objective = typeof input.objective === 'string' ? input.objective.trim() : '';
      if (!objective) throw codedError('GOAL_INVALID_OBJECTIVE', 'goal objective must be non-empty');
      const maxGoalRounds = Number.isSafeInteger(input.maxGoalRounds) && input.maxGoalRounds > 0 ? input.maxGoalRounds : 10;
      const goal = {
        id: `goal-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`,
        revision: 1,
        objective,
        phase: 'active',
        roundsStarted: 0,
        maxGoalRounds,
        activation: 'armed',
      };
      sidecarGoalStore.set(key, goal);
      return cloneJson(goal);
    },
    edit(agent, ref, replacements = {}) {
      const goal = this._require(agent, ref);
      if (typeof replacements.objective === 'string' && replacements.objective.trim()) goal.objective = replacements.objective.trim();
      if (Number.isSafeInteger(replacements.maxGoalRounds) && replacements.maxGoalRounds > 0) goal.maxGoalRounds = replacements.maxGoalRounds;
      goal.revision += 1;
      return cloneJson(goal);
    },
    pause(agent, ref) {
      const goal = this._require(agent, ref);
      goal.phase = 'paused'; goal.activation = 'disarmed'; goal.revision += 1;
      return cloneJson(goal);
    },
    resume(agent, ref) {
      const goal = this._require(agent, ref);
      if (goal.phase === 'complete') throw codedError('GOAL_TERMINAL', 'completed goal cannot be resumed');
      goal.phase = 'active'; goal.activation = 'armed'; goal.revision += 1;
      return cloneJson(goal);
    },
    complete(agent, ref) {
      const goal = this._require(agent, ref);
      goal.phase = 'complete'; goal.activation = 'disarmed'; goal.revision += 1;
      return cloneJson(goal);
    },
    block(agent, ref, blockedReason) {
      const goal = this._require(agent, ref);
      goal.phase = 'blocked'; goal.activation = 'disarmed'; goal.revision += 1;
      goal.blockedReason = { code: blockedReason && blockedReason.code ? String(blockedReason.code) : 'blocked', message: blockedReason && blockedReason.message ? String(blockedReason.message) : '' };
      return cloneJson(goal);
    },
    _require(agent, ref) {
      const key = agent && agent.session && agent.session.id ? agent.session.id : (agent && agent.id) || '';
      const goal = sidecarGoalStore.get(key);
      if (!goal) throw codedError('GOAL_NOT_FOUND', 'no goal exists for this session');
      if (ref && (String(ref.id) !== goal.id || !Number.isSafeInteger(ref.revision) || ref.revision !== goal.revision)) throw codedError('GOAL_REVISION_CONFLICT', 'goal id/revision does not match the current goal');
      return goal;
    },
  };
  const ptyOwners = new WeakMap();
  const ptyEnvironment = (extra) => {
    const env = {};
    for (const [key, value] of Object.entries(process.env)) {
      if (value === undefined) continue;
      if (/KEY|PASSWORD|SECRET|TOKEN/i.test(key) || key.toUpperCase().startsWith('DSH_')) continue;
      env[key] = value;
    }
    if (extra && typeof extra === 'object') for (const [key, value] of Object.entries(extra)) if (value !== undefined) env[key] = String(value);
    return env;
  };
  const ptyReadBuffer = (session, options = {}) => {
    const count = Number.isInteger(options && options.count) && options.count > 0 ? Math.min(options.count, 1000) : 1000;
    const rawLines = session.raw.length ? session.raw.split('\n') : [];
    const lines = rawLines.slice(Math.max(0, rawLines.length - count));
    const text = lines.join('\n');
    const totalLines = rawLines.length;
    return { text, lineEnd: totalLines, totalLines, truncated: session.dropped || rawLines.length > lines.length };
  };
  const ptyResult = (session, waitReason) => ({
    viewport: session.raw.slice(-8192),
    sessionStatus: session.exited ? { kind: 'exited', exitCode: session.exitCode, signal: session.signal } : { kind: 'running' },
    truncated: session.dropped,
    ...(waitReason ? { waitReason } : {}),
  });
  const ptyService = {
    async spawn(owner, options = {}, signal) {
      if (!owner || typeof owner !== 'object') throw codedError('PTY_OWNER_REQUIRED', 'pty.spawn requires an owner context');
      if (signal && signal.aborted) throw codedError('PTY_ABORTED', 'pty spawn aborted');
      let ownerMap = ptyOwners.get(owner);
      if (!ownerMap) { ownerMap = new Map(); ptyOwners.set(owner, ownerMap); }
      if (ownerMap.size >= 8) throw codedError('PTY_LIMIT', 'too many persistent shells for this owner');
      const id = `pty-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
      const cwd = options && typeof options.cwd === 'string' && options.cwd ? options.cwd : process.cwd();
      const shell = process.env.SHELL && /(?:bash|sh|zsh)$/.test(process.env.SHELL) ? process.env.SHELL : 'bash';
      const args = shell.endsWith('bash') ? ['--noprofile', '--norc', '-i'] : ['-i'];
      let child;
      try {
        child = spawn(shell, args, { cwd, env: ptyEnvironment(options && options.env), stdio: ['pipe', 'pipe', 'pipe'] });
      } catch (error) {
        throw codedError('PTY_SPAWN_FAILED', String(error && error.message ? error.message : error).slice(0, 200));
      }
      sidecarPtyChildren.add(child);
      const session = {
        id, owner, child, cwd, name: options && typeof options.name === 'string' && options.name ? options.name : (options && typeof options.type === 'string' && options.type ? options.type : 'shell'), type: options && typeof options.type === 'string' && options.type ? options.type : 'shell', pid: child.pid, raw: '', dropped: false, exited: false, exitCode: null, signal: null,
        lastDataAt: Date.now(), startedAt: Date.now(), waiters: new Set(),
      };
      const append = (chunk) => {
        session.raw += String(chunk);
        if (session.raw.length > 256 * 1024) { session.raw = session.raw.slice(-192 * 1024); session.dropped = true; }
        session.lastDataAt = Date.now();
      };
      child.stdout.on('data', append);
      child.stderr.on('data', append);
      child.stdin.on('error', () => {});
      child.on('error', (error) => { append(`\n[pty error: ${String(error && error.message ? error.message : error)}]\n`); session.exited = true; session.exitCode = 1; });
      child.on('exit', (code, sig) => {
        session.exited = true; session.exitCode = code; session.signal = sig; session.lastDataAt = Date.now();
        sidecarPtyChildren.delete(child);
        for (const notify of [...session.waiters]) notify();
      });
      ownerMap.set(id, session);
      return { sessionId: id };
    },
    _session(owner, id) {
      const ownerMap = owner && ptyOwners.get(owner);
      return ownerMap ? ownerMap.get(id) || null : null;
    },
    list(owner) {
      const ownerMap = owner && ptyOwners.get(owner);
      if (!ownerMap) return [];
      const result = [];
      for (const session of ownerMap.values()) {
        result.push({ sessionId: session.id, name: session.name, type: session.type, pid: session.pid, status: session.exited ? 'exited' : 'running', exitCode: session.exitCode, signal: session.signal, cwd: session.cwd });
      }
      return result;
    },
    read(owner, id, options = {}) {
      const ownerMap = owner && ptyOwners.get(owner);
      const session = ownerMap ? ownerMap.get(id) : null;
      if (!session) throw codedError('PTY_SESSION_NOT_FOUND', `pty session not found: ${id}`);
      return ptyReadBuffer(session, options);
    },
    startSend(owner, id, request = {}) {
      const ownerMap = owner && ptyOwners.get(owner);
      const session = ownerMap ? ownerMap.get(id) : null;
      if (!session) throw codedError('PTY_SESSION_NOT_FOUND', `pty session not found: ${id}`);
      const text = typeof request.text === 'string' ? request.text : '';
      const submit = request.submit === true;
      const signal = request.signal;
      let operationCursor = session.raw.length;
      if (text.length > 0 || submit) {
        if (session.exited || !session.child.stdin.writable) throw codedError('PTY_SESSION_EXITED', 'pty shell is not running');
        session.child.stdin.write(text + (submit ? '\n' : ''));
        session.lastDataAt = Date.now();
      }
      const readOutput = () => {
        if (operationCursor > session.raw.length || operationCursor < 0) operationCursor = 0;
        const delta = session.raw.slice(operationCursor);
        operationCursor = session.raw.length;
        return { delta, truncated: session.dropped };
      };
      const done = new Promise((resolve) => {
        let settled = false;
        let timer = null;
        const finish = (waitReason) => {
          if (settled) return;
          settled = true;
          if (timer) clearTimeout(timer);
          if (signal) signal.removeEventListener('abort', onAbort);
          session.waiters.delete(onAbort);
          resolve(ptyResult(session, waitReason));
        };
        const onAbort = () => finish(signal && signal.aborted ? (signal.reason && signal.reason.name === 'TimeoutReason' ? 'timeout' : 'aborted') : undefined);
        session.waiters.add(onAbort);
        if (signal) {
          if (signal.aborted) { onAbort(); return; }
          signal.addEventListener('abort', onAbort, { once: true });
        }
        const quietMs = 35;
        const check = () => {
          if (settled) return;
          if (session.exited) { finish(undefined); return; }
          const quietFor = Date.now() - session.lastDataAt;
          if (quietFor >= quietMs) { finish(undefined); return; }
          timer = setTimeout(check, Math.min(20, quietMs - quietFor + 2));
        };
        timer = setTimeout(check, quietMs);
      });
      return { done, readOutput };
    },
    async kill(owner, id, reason) {
      const ownerMap = owner && ptyOwners.get(owner);
      const session = ownerMap ? ownerMap.get(id) : null;
      if (!session) return false;
      ownerMap.delete(id);
      try { session.child.stdin.end(); } catch {}
      if (!session.exited) {
        try { session.child.kill('SIGTERM'); } catch {}
        await new Promise((resolve) => {
          const timer = setTimeout(() => { try { session.child.kill('SIGKILL'); } catch {} resolve(); }, 250);
          session.child.once('exit', () => { clearTimeout(timer); resolve(); });
          if (session.exited) { clearTimeout(timer); resolve(); }
        });
      }
      for (const notify of [...session.waiters]) notify();
      return true;
    },
  };
  const teamTaskView = (board, task) => {
    const blockedComplete = task.blockedBy.every((id) => board.get(id) && board.get(id).status === 'completed');
    return {
      id: task.id,
      revision: task.revision,
      subject: task.subject,
      description: task.description,
      status: task.status,
      ...(task.ownerId !== undefined ? { ownerId: task.ownerId, ownerName: task.ownerName } : {}),
      blockedBy: [...task.blockedBy],
      writeScopes: [...task.writeScopes],
      ready: task.status === 'pending' && blockedComplete,
      writeScopeWarnings: [],
    };
  };
  const agentTeamBoard = (caller) => {
    const key = caller && caller.session && caller.session.id ? caller.session.id : (caller && caller.id) || 'default';
    let board = sidecarAgentTeamBoards.get(key);
    if (!board) { board = new Map(); sidecarAgentTeamBoards.set(key, board); }
    return board;
  };
  const agentTeamsService = {
    isEnabled(agent) {
      return Boolean(agent && (agent.session || agent.id));
    },
    async createTask(caller, input = {}) {
      const board = agentTeamBoard(caller);
      const id = `team-task-${board.size + 1}`;
      const task = {
        id, revision: 1,
        subject: String(input.subject || ''),
        description: String(input.description || ''),
        status: 'pending',
        blockedBy: Array.isArray(input.blockedBy) ? input.blockedBy.map(String) : [],
        writeScopes: Array.isArray(input.writeScopes) ? input.writeScopes.map(String) : [],
      };
      board.set(id, task);
      return teamTaskView(board, task);
    },
    listTasks(caller) {
      const board = agentTeamBoard(caller);
      return [...board.values()].filter((task) => task.status !== 'deleted').map((task) => teamTaskView(board, task));
    },
    getTask(caller, id) {
      const board = agentTeamBoard(caller);
      const task = board.get(String(id));
      if (!task || task.status === 'deleted') throw codedError('TEAM_TASK_NOT_FOUND', `team task not found: ${id}`);
      return teamTaskView(board, task);
    },
    async updateTask(caller, input = {}) {
      const board = agentTeamBoard(caller);
      const task = board.get(String(input.taskId));
      if (!task || task.status === 'deleted') throw codedError('TEAM_TASK_NOT_FOUND', `team task not found: ${input.taskId}`);
      if (input.expectedRevision !== undefined && input.expectedRevision !== task.revision) {
        throw codedError('TEAM_TASK_REVISION_CONFLICT', `team task revision mismatch: expected ${task.revision}, got ${input.expectedRevision}`);
      }
      const action = String(input.action || '');
      if (action === 'claim') {
        task.ownerId = caller && caller.id ? caller.id : task.ownerId;
        task.ownerName = task.ownerId;
        if (task.status === 'pending') task.status = 'in_progress';
      } else if (action === 'release') {
        delete task.ownerId; delete task.ownerName;
        if (task.status === 'in_progress') task.status = 'pending';
      } else if (action === 'edit') {
        if (typeof input.subject === 'string') task.subject = input.subject;
        if (typeof input.description === 'string') task.description = input.description;
        if (Array.isArray(input.writeScopes)) task.writeScopes = input.writeScopes.map(String);
      } else if (action === 'set_dependencies') {
        if (Array.isArray(input.blockedBy)) task.blockedBy = input.blockedBy.map(String);
      } else if (action === 'complete') {
        task.status = 'completed';
      } else if (action === 'reopen') {
        task.status = 'pending'; delete task.ownerId; delete task.ownerName;
      } else if (action === 'reassign') {
        if (input.owner === undefined || input.owner === null || input.owner === '') { delete task.ownerId; delete task.ownerName; }
        else { task.ownerId = String(input.owner); task.ownerName = String(input.owner); }
      } else if (action === 'delete') {
        task.status = 'deleted';
      } else {
        throw codedError('TEAM_TASK_INVALID_ACTION', `unsupported team task action: ${action}`);
      }
      task.revision += 1;
      return teamTaskView(board, task);
    },
  };
  const ptySnapshot = (session) => ({
    sessionId: session.id,
    name: session.name,
    type: session.type,
    pid: session.pid,
    status: session.exited ? { kind: 'exited', exitCode: session.exitCode, signal: session.signal } : { kind: 'running' },
  });
  const terminalsService = {
    async spawn(owner, options = {}, signal) {
      const spawned = await ptyService.spawn(owner, {
        ...(options && options.cwd !== undefined ? { cwd: options.cwd } : {}),
        ...(options && options.type !== undefined ? { type: options.type } : {}),
        ...(options && options.name !== undefined ? { name: options.name } : {}),
        ...(options && options.env !== undefined ? { env: options.env } : {}),
      }, signal);
      const session = ptyService._session(owner, spawned.sessionId);
      return { ...ptySnapshot(session), motd: '' };
    },
    startSend(owner, id, request = {}) {
      const operation = ptyService.startSend(owner, id, {
        text: request.text,
        submit: request.submit,
        ...(request.signal ? { signal: request.signal } : {}),
      });
      let cancelled = false;
      const done = operation.done.then((result) => {
        const sessionStatus = result.sessionStatus.kind === 'exited'
          ? { kind: 'exited', exitCode: result.sessionStatus.exitCode, signal: result.sessionStatus.signal }
          : { kind: 'running' };
        const waitReason = cancelled ? 'timeout' : (result.sessionStatus.kind === 'exited' ? 'session_exit' : (result.waitReason === 'timeout' ? 'timeout' : 'inferred_idle'));
        return { viewport: result.viewport, waitReason, sessionStatus, truncated: result.truncated };
      });
      return {
        done,
        readOutput() { const out = operation.readOutput(); return { delta: out.delta, truncated: out.truncated }; },
        cancel() {
          cancelled = true;
          ptyService.kill(owner, id, 'terminal send cancelled').catch(() => {});
        },
      };
    },
    read(owner, id, options = {}) {
      const count = Number.isInteger(options.count) && options.count > 0 ? Math.min(options.count, 1000) : 500;
      const page = ptyService.read(owner, id, { offset: options.offset, count });
      const lines = page.text.length ? page.text.split('\n').length : 0;
      const lineEnd = page.lineEnd;
      const lineBegin = Math.max(0, lineEnd - lines);
      return { text: page.text, totalLines: page.totalLines, lineBegin, lineEnd, truncated: page.truncated };
    },
    signal(owner, id, name) {
      const allowed = ['SIGINT', 'SIGTERM', 'SIGKILL', 'SIGTSTP', 'SIGHUP'];
      if (!allowed.includes(name)) throw codedError('INVALID_ARGUMENT', `unsupported terminal signal: ${name}`);
      const session = ptyService._session(owner, id);
      if (!session) throw codedError('PTY_SESSION_NOT_FOUND', `pty session not found: ${id}`);
      if (session.exited) throw codedError('PTY_SESSION_EXITED', 'terminal session has already exited');
      try { session.child.kill(name); } catch (error) { throw codedError('PTY_SIGNAL_FAILED', String(error && error.message ? error.message : error).slice(0, 200)); }
      return { delivered: true, targetPgid: session.pid };
    },
    list(owner) {
      const ownerMap = owner && ptyOwners.get(owner);
      if (!ownerMap) return [];
      return [...ownerMap.values()].map(ptySnapshot);
    },
    kill(owner, id) {
      return ptyService.kill(owner, id, 'terminal_close');
    },
  };
  const webSearchProviders = new Map();
  const webFetchProviders = new Map();
  const webProviderKey = (provider) => String((provider && (provider.id || provider.name || provider.key)) || ('provider-' + Date.now().toString(36)));
  const webService = {
    registerSearchProvider(provider) {
      if (!provider) return () => {};
      const key = webProviderKey(provider);
      webSearchProviders.set(key, provider);
      return () => { if (webSearchProviders.get(key) === provider) webSearchProviders.delete(key); };
    },
    registerFetchProvider(provider) {
      if (!provider) return () => {};
      const key = webProviderKey(provider);
      webFetchProviders.set(key, provider);
      return () => { if (webFetchProviders.get(key) === provider) webFetchProviders.delete(key); };
    },
    unregisterSearchProvider(provider) { webSearchProviders.delete(webProviderKey(provider)); },
    unregisterFetchProvider(provider) { webFetchProviders.delete(webProviderKey(provider)); },
    searchProviders() { return Array.from(webSearchProviders.values()); },
    fetchProviders() { return Array.from(webFetchProviders.values()); },
    async search(request, signal) {
      const query = String(request && request.query !== undefined ? request.query : '').trim();
      if (!query) throw codedError('INVALID_ARGUMENT', 'query must be a non-empty string');
      const maxResults = webClampInt(request && request.maxResults, 8, 1, 20);
      if (hostCallbackUrl()) {
        try {
          const raw = await callHostBridge('web.search', { query, maxResults }, meta, 60000);
          if (raw && raw.ok === false) throw codedError(String(raw.code || 'WEB_SEARCH_FAILED'), String(raw.message || 'web search failed').slice(0, 240));
          return hostSearchResultToDsh(raw, maxResults);
        } catch (error) {
          const code = error && error.code ? String(error.code) : '';
          if (code && !/^HOST_(CALL|METHOD|SERVICE)/.test(code)) throw error;
          console.warn(`[eta-sidecar:${meta.id}] host web.search fallback: ${String(error && error.message ? error.message : error).slice(0, 140)}`);
        }
      }
      if (signal && signal.aborted) throw codedError('WEB_CANCELLED', 'web search aborted');
      return sidecarWebSearch({ query, maxResults });
    },
    async fetch(request, signal) {
      const url = String(request && request.url !== undefined ? request.url : '').trim();
      if (!url) throw codedError('INVALID_ARGUMENT', 'url must be a non-empty string');
      if (hostCallbackUrl()) {
        try {
          const raw = await callHostBridge('web.fetch', { url }, meta, 60000);
          if (raw && raw.ok === false) throw codedError(String(raw.code || 'WEB_FETCH_FAILED'), String(raw.message || 'web fetch failed').slice(0, 240));
          return hostFetchResultToDsh(raw);
        } catch (error) {
          const code = error && error.code ? String(error.code) : '';
          if (code && !/^HOST_(CALL|METHOD|SERVICE)/.test(code)) throw error;
          console.warn(`[eta-sidecar:${meta.id}] host web.fetch fallback: ${String(error && error.message ? error.message : error).slice(0, 140)}`);
        }
      }
      if (signal && signal.aborted) throw codedError('WEB_CANCELLED', 'web fetch aborted');
      return sidecarWebFetch({ url }, signal);
    },
  };
  const llmService = {
    listProviders() {
      return Array.from(sidecarLlmAdapters.values()).map((registration) => ({ ...registration.provider }));
    },
    routes() {
      return Array.from(sidecarLlmAdapters.keys());
    },
    registerAdapter(providers, adapter) {
      if (!adapter || typeof adapter !== 'object' || typeof adapter.stream !== 'function') {
        throw codedError('LLM_INVALID_ADAPTER', 'registerAdapter requires an adapter with stream()');
      }
      const routes = Array.isArray(providers) ? providers : [];
      if (routes.length === 0) throw codedError('LLM_INVALID_ADAPTER', 'an adapter must register at least one provider');
      let owned = new Set();
      let released = false;
      const commit = (nextRoutes, allowEmpty) => {
        if (released) throw codedError('LLM_REGISTRATION_DISPOSED', 'a disposed adapter registration cannot replace its routes');
        if (!allowEmpty && nextRoutes.length === 0) throw codedError('LLM_INVALID_ADAPTER', 'an adapter must register at least one provider');
        const prepared = prepareLlmRoutes(nextRoutes, adapter, owned);
        for (const provider of owned) sidecarLlmAdapters.delete(provider);
        owned = new Set();
        for (const registration of prepared) {
          sidecarLlmAdapters.set(registration.provider.id, registration);
          owned.add(registration.provider.id);
        }
        llmEmitUpdated(meta.id);
      };
      commit(routes, false);
      const dispose = () => {
        if (released) return;
        released = true;
        for (const provider of owned) sidecarLlmAdapters.delete(provider);
        owned.clear();
        llmEmitUpdated(meta.id);
      };
      dispose.replace = (next) => commit(Array.isArray(next) ? next : [], true);
      trackDisposer(dispose);
      return dispose;
    },
    listConfigurableProviders() {
      return Array.from(sidecarLlmConfigurableProviders.values()).map((entry) => cloneJson(entry));
    },
    registerConfigurableProviders(entries) {
      const list = Array.isArray(entries) ? entries : [];
      if (list.length === 0) throw codedError('LLM_INVALID_DIRECTORY', 'a configurable-provider registration must declare at least one provider');
      let owned = new Map();
      let released = false;
      const validate = (candidates) => {
        const detached = new Map();
        for (const entry of candidates) {
          if (!entry || typeof entry !== 'object' || typeof entry.provider !== 'string' || entry.provider.length === 0
            || typeof entry.displayName !== 'string' || entry.displayName.length === 0
            || typeof entry.settingsNs !== 'string' || entry.settingsNs.length === 0
            || !Array.isArray(entry.settingsPath) || entry.settingsPath.some((segment) => typeof segment !== 'string' || segment.length === 0)) {
            throw codedError('LLM_INVALID_DIRECTORY', 'configurable providers need non-empty provider, displayName, settingsNs, and a valid settingsPath');
          }
          if ((sidecarLlmConfigurableProviders.has(entry.provider) && !owned.has(entry.provider)) || detached.has(entry.provider)) {
            throw codedError('LLM_DUPLICATE_DIRECTORY', `configurable provider "${entry.provider}" is already declared`);
          }
          detached.set(entry.provider, cloneJson(entry));
        }
        return detached;
      };
      const commit = (candidates) => {
        if (released) throw codedError('LLM_REGISTRATION_DISPOSED', 'this configurable-provider registration was disposed');
        const detached = validate(candidates);
        for (const provider of owned.keys()) sidecarLlmConfigurableProviders.delete(provider);
        owned = detached;
        for (const [provider, entry] of owned) sidecarLlmConfigurableProviders.set(provider, entry);
        llmEmitUpdated(meta.id);
      };
      commit(list);
      const dispose = () => {
        if (released) return;
        released = true;
        for (const provider of owned.keys()) sidecarLlmConfigurableProviders.delete(provider);
        owned = new Map();
        llmEmitUpdated(meta.id);
      };
      dispose.replace = (next) => commit(Array.isArray(next) ? next : []);
      trackDisposer(dispose);
      return dispose;
    },
    registerModelDiscovery(settingsNs, discover) {
      if (typeof settingsNs !== 'string' || settingsNs.length === 0) throw codedError('LLM_INVALID_DISCOVERY', 'model discovery needs a non-empty settings namespace');
      if (typeof discover !== 'function') throw codedError('LLM_INVALID_DISCOVERY', 'model discovery must be a function');
      if (sidecarLlmDiscovery.has(settingsNs)) throw codedError('LLM_DUPLICATE_DISCOVERY', `model discovery for "${settingsNs}" is already registered`);
      sidecarLlmDiscovery.set(settingsNs, discover);
      const dispose = () => { if (sidecarLlmDiscovery.get(settingsNs) === discover) sidecarLlmDiscovery.delete(settingsNs); };
      trackDisposer(dispose);
      return dispose;
    },
    async discoverModels(settingsNs, request, signal) {
      const discover = sidecarLlmDiscovery.get(settingsNs);
      if (!discover) throw codedError('LLM_NO_DISCOVERY', `no model discovery is registered for "${settingsNs}"`);
      if ((!request || !request.provider) && (!request || !request.baseURL)) throw codedError('LLM_INVALID_DISCOVERY', 'model discovery needs a provider route or a baseURL');
      const discovered = signal === undefined ? await discover(request) : await discover(request, signal);
      const seen = new Set();
      const models = [];
      for (const model of discovered || []) {
        if (typeof model?.id !== 'string' || model.id.length === 0 || seen.has(model.id)) continue;
        seen.add(model.id);
        models.push(cloneJson(model));
      }
      return models;
    },
    providerRetryPolicy(provider) {
      return llmRegistration(provider).retryPolicy;
    },
    imageRequestPricing(provider, model) {
      const registration = sidecarLlmAdapters.get(provider);
      if (!registration || typeof registration.adapter.imageRequestPricing !== 'function') return undefined;
      return registration.adapter.imageRequestPricing(provider, model);
    },
    imageRequestTarget(provider, model, image) {
      const registration = llmRegistration(provider);
      if (typeof registration.adapter.imageRequestTarget === 'function') return registration.adapter.imageRequestTarget(provider, model, image);
      return image ? { width: image.width, height: image.height, maxImageBytes: image.bytes, imageTargetBytes: image.bytes } : { width: 0, height: 0, maxImageBytes: 0, imageTargetBytes: 0 };
    },
    emitAdaptersUpdated() {
      llmEmitUpdated(meta.id);
    },
    providers() {
      return { routes: Array.from(sidecarLlmAdapters.keys()), configurableProviders: Array.from(sidecarLlmConfigurableProviders.values()).map((entry) => cloneJson(entry)), revision: sidecarLlmRevision, discovery: sidecarLlmDiscovery.size };
    },
    async listModels(provider) {
      return llmListModels(provider);
    },
    async isModelInCatalog(provider, model) {
      if (!sidecarLlmAdapters.has(provider)) return false;
      return (await llmListModels(provider)).some((entry) => entry.id === model);
    },
    async resolveModelInfo(provider, model, signal) {
      return llmResolveModelInfo(provider, model, signal);
    },
    async resolveModel(provider, model, signal) {
      return llmResolveModelInfo(provider, model, signal);
    },
    async resolveCallConfig(config, signal) {
      const info = await llmResolveModelInfo(config.provider, config.model, signal);
      let resolved = { ...config };
      if (resolved.maxTokens === undefined && Number.isSafeInteger(info.defaultMaxTokens) && info.defaultMaxTokens > 0) resolved.maxTokens = info.defaultMaxTokens;
      const reasoning = info.reasoning;
      if (reasoning) {
        const effective = resolved.reasoningEffort ?? reasoning.defaultEffort;
        if (effective !== undefined && !reasoning.efforts.some((effort) => effort.id === effective)) {
          throw codedError('LLM_UNSUPPORTED_REASONING_EFFORT', `provider "${config.provider}" model "${config.model}" does not support reasoning effort "${effective}"`);
        }
        if (effective !== undefined) resolved.reasoningEffort = effective;
      }
      return resolved;
    },
    async prepareCall(config, signal, configure) {
      const registration = llmRegistration(config.provider);
      const adapter = registration.adapter;
      let adapterCall;
      if (typeof adapter.prepareCall === 'function') adapterCall = await adapter.prepareCall(config.provider, config.model, signal);
      else adapterCall = { model: await llmResolveModelInfo(config.provider, config.model, signal), stream: (options) => adapter.stream(options) };
      const modelInfo = await llmNormalizeModelInfo(registration, config.model, adapterCall?.model, signal);
      let proposed = { ...config };
      if (typeof configure === 'function') {
        const { provider, model, ...controls } = config;
        proposed = { ...configure(structuredClone(controls), structuredClone(modelInfo)), provider, model };
      }
      if (proposed.maxTokens === undefined && Number.isSafeInteger(modelInfo.defaultMaxTokens) && modelInfo.defaultMaxTokens > 0) proposed.maxTokens = modelInfo.defaultMaxTokens;
      if (proposed.reasoningEffort === undefined && modelInfo.reasoning?.defaultEffort !== undefined) proposed.reasoningEffort = modelInfo.reasoning.defaultEffort;
      let dispatched = false;
      const dispatch = (options) => {
        if (dispatched) throw codedError('LLM_INVALID_PREPARED_CALL', 'a prepared LLM call can only be dispatched once');
        dispatched = true;
        return adapterCall.stream(options);
      };
      return {
        config: proposed,
        retryPolicy: registration.retryPolicy,
        ...(modelInfo.inputModalities === undefined ? {} : { inputModalities: modelInfo.inputModalities }),
        async *stream(options) {
          const stream = dispatch({ ...proposed, ...options });
          for await (const chunk of stream) yield chunk;
        },
      };
    },
    async *stream(options) {
      yield* streamSidecarLlm(options);
    },
  };
  const dshGoCredentials = createDshGoCredentialsService();
  const dshGoLocale = createDshGoLocaleService();
  const dshGoUi = createDshGoUiShims(meta);
  const storageDomainService = {
    async open(domainSpec) {
      const specObj = domainSpec && typeof domainSpec === 'object' ? domainSpec : null;
      const rawName = specObj ? (specObj.name || specObj.id || 'default') : (domainSpec || 'default');
      const safeDomain = String(rawName).replace(/[^A-Za-z0-9._-]+/g, '_').slice(0, 80) || 'default';
      const base = dshGoStorageFor(meta.id + '.sd.' + safeDomain);
      const cloneValue = (value) => value === undefined ? undefined : JSON.parse(JSON.stringify(value));
      const readTable = (name) => { const value = base.get('table:' + name); return value && typeof value === 'object' ? JSON.parse(JSON.stringify(value)) : {}; };
      const writeTable = (name, value) => { base.set('table:' + name, value); };
      const initialGlobal = specObj && specObj.global && Object.prototype.hasOwnProperty.call(specObj.global, 'initial') ? cloneValue(specObj.global.initial) : (specObj && specObj.global && specObj.global.default !== undefined ? cloneValue(specObj.global.default) : {});
      const readGlobal = () => { const stored = base.get('global'); return stored === undefined ? cloneValue(initialGlobal) : cloneValue(stored); };
      const globalHandle = {
        get() { return readGlobal(); },
        async set(value) { base.set('global', cloneValue(value)); return undefined; },
        async update(fn) { const next = fn(readGlobal()); base.set('global', cloneValue(next)); return cloneValue(next); },
        async delete() { const existed = base.get('global') !== undefined; base.set('global', undefined); return existed; },
      };
      const tables = new Map();
      const makeTable = (tableName) => {
        const name = String(tableName || 'default').replace(/[^A-Za-z0-9._-]+/g, '_').slice(0, 80) || 'default';
        const table = {
          name,
          get(key) { const value = readTable(name)[String(key)]; return value === undefined ? undefined : cloneValue(value); },
          async put(key, value) { const data = readTable(name); data[String(key)] = value === undefined ? null : cloneValue(value); writeTable(name, data); return undefined; },
          async set(key, value) { return table.put(key, value); },
          async delete(key) { const data = readTable(name); const existed = Object.prototype.hasOwnProperty.call(data, String(key)); delete data[String(key)]; writeTable(name, data); return existed; },
          async deleteMany(keys) { const data = readTable(name); let count = 0; for (const key of Array.from(keys || [])) { if (Object.prototype.hasOwnProperty.call(data, String(key))) { delete data[String(key)]; count += 1; } } if (count > 0) writeTable(name, data); return count; },
          async update(key, fn) { const data = readTable(name); const k = String(key); if (!Object.prototype.hasOwnProperty.call(data, k)) { const err = new Error('missing key: ' + k); err.code = 'missing-key'; throw err; } const next = fn(cloneValue(data[k])); data[k] = cloneValue(next); writeTable(name, data); return cloneValue(next); },
          async has(key) { return Object.prototype.hasOwnProperty.call(readTable(name), String(key)); },
          keys() { return Object.keys(readTable(name)); },
          entries() { return Object.entries(readTable(name))[Symbol.iterator](); },
          values() { return Object.values(readTable(name))[Symbol.iterator](); },
          [Symbol.iterator]() { return table.entries(); },
          async list() { return Object.entries(readTable(name)).map(([key, value]) => ({ key, value })); },
          async close() {},
        };
        Object.defineProperty(table, 'size', { enumerable: true, get() { return Object.keys(readTable(name)).length; } });
        return table;
      };
      return {
        name: safeDomain,
        version: specObj && Number.isFinite(specObj.version) ? specObj.version : 1,
        global: globalHandle,
        table(tableName) {
          const key = String(tableName || 'default');
          if (!tables.has(key)) tables.set(key, makeTable(key));
          return tables.get(key);
        },
        async close() {},
      };
    },
  };
  const settingsStore = dshGoStorageFor(meta.id + '.settings');
  const cloneSettingsValue = (value) => value === undefined ? undefined : JSON.parse(JSON.stringify(value));
  const readSettingsValues = () => { const v = settingsStore.get('values'); return v && typeof v === 'object' && !Array.isArray(v) ? JSON.parse(JSON.stringify(v)) : {}; };
  const settingsWatchers = new Map();
  const notifySettings = (key, value) => { const set = settingsWatchers.get(key); if (!set) return; for (const cb of Array.from(set)) { try { cb(cloneSettingsValue(value)); } catch {} } };
  const validateSettingsValue = (schema, input) => {
    if (typeof schema === 'function') {
      try { const out = schema(input); if (out !== undefined) return out; } catch {}
      try { const out = schema['~standard'] && schema['~standard'].validate ? schema['~standard'].validate(input) : null; if (out && !out.issues && out.value !== undefined) return out.value; } catch {}
    }
    return input;
  };
  const settingsServiceAdapter = {
    get(key, fallback) {
      const values = readSettingsValues();
      if (key === undefined) return values;
      const value = values[String(key)];
      return value !== undefined ? value : (fallback !== undefined ? fallback : {});
    },
    configure(values, _fiber) {
      if (values && typeof values === 'object') {
        const current = readSettingsValues();
        for (const [k, v] of Object.entries(values)) { current[k] = cloneSettingsValue(v); notifySettings(k, v); }
        settingsStore.set('values', current);
      }
      return () => {};
    },
    set(key, value) {
      const values = readSettingsValues();
      values[String(key)] = cloneSettingsValue(value);
      settingsStore.set('values', values);
      notifySettings(String(key), value);
      return true;
    },
    delete(key) {
      const values = readSettingsValues();
      const existed = Object.prototype.hasOwnProperty.call(values, String(key));
      delete values[String(key)];
      settingsStore.set('values', values);
      return existed;
    },
    list() { return readSettingsValues(); },
    register(namespace, schema, options) {
      const ns = String(namespace || 'default');
      const opts = options && typeof options === 'object' ? options : {};
      let disposed = false;
      let currentRaw = cloneSettingsValue(opts.base !== undefined ? opts.base : (opts.defaults !== undefined ? opts.defaults : (opts.initial !== undefined ? opts.initial : {})));
      let currentResolved = validateSettingsValue(schema, currentRaw);
      const scopeDispose = () => {
        if (disposed) return;
        disposed = true;
        settingsWatchers.delete(ns);
      };
      let unwatchRef = () => {};
      const scope = function() { scopeDispose(); return unwatchRef(); };
      Object.assign(scope, {
        namespace: ns,
        get() { return currentResolved; },
        getValue() { return currentResolved; },
        watch(cb) {
          if (typeof cb !== 'function') return () => {};
          let set = settingsWatchers.get(ns);
          if (!set) { set = new Set(); settingsWatchers.set(ns, set); }
          set.add(cb);
          const dispose = () => { set.delete(cb); };
          unwatchRef = dispose;
          return dispose;
        },
        subscribe(cb) { return scope.watch(cb); },
        onChange(cb) { return scope.watch(cb); },
        async set(value) { return scope.replace(value); },
        async replace(value) {
          currentRaw = cloneSettingsValue(value);
          currentResolved = validateSettingsValue(schema, currentRaw);
          const values = readSettingsValues();
          values[ns] = currentRaw;
          settingsStore.set('values', values);
          notifySettings(ns, currentResolved);
          return currentResolved;
        },
        async update(fn) {
          const next = typeof fn === 'function' ? fn(currentResolved) : fn;
          return scope.replace(next);
        },
        validate(value) { return validateSettingsValue(schema, value); },
        dispose: scopeDispose,
        get disposed() { return disposed; },
      });
      return scope;
    },
    watch(key, cb) {
      const ns = String(key || 'default');
      let set = settingsWatchers.get(ns);
      if (!set) { set = new Set(); settingsWatchers.set(ns, set); }
      set.add(cb);
      return () => set.delete(cb);
    },
    subscribe(key, cb) { return settingsServiceAdapter.watch(key, cb); },
    update(key, value) { return settingsServiceAdapter.set(key, value); },
    describe() {
      return Object.entries(readSettingsValues()).map(([ns, value]) => ({ ns, autoGenerate: false, schema: {}, value: cloneSettingsValue(value), base: undefined, user: cloneSettingsValue(value), applies: 'live', secrets: [], revision: 1 }));
    },
    entries() {
      return Object.entries(readSettingsValues()).map(([id, value]) => ({ id, options: { id }, value: cloneSettingsValue(value), writable: true }));
    },
  };
  const invariantsService = {
    register(_name, invariant) { return () => {}; },
    unregister() {},
    list() { return []; },
  };
  const makeTimeout = (...args) => { const callback = typeof args[0] === 'function' ? args.shift() : null; const delay = Number(args[0] || 0); if (callback) { const timer = setTimeout(callback, Math.max(0, delay)); if (timer && typeof timer.unref === 'function') timer.unref(); return () => clearTimeout(timer); } return new Promise((resolve) => { setTimeout(resolve, Math.max(0, delay)); }); };
  const makeInterval = (...args) => { const callback = typeof args[0] === 'function' ? args.shift() : null; const delay = Number(args[0] || 0); if (!callback) { const ticks = []; const timer = setInterval(() => { const next = ticks.shift(); if (next) next(); }, Math.max(1, delay)); if (timer && typeof timer.unref === 'function') timer.unref(); const iter = { next: () => new Promise((r) => ticks.push(() => r({ done: false, value: undefined }))), return: () => { clearInterval(timer); for (const next of ticks.splice(0)) next(); return Promise.resolve({ done: true, value: undefined }); }, [Symbol.asyncIterator]() { return iter; } }; return iter; } const timer = setInterval(callback, Math.max(1, delay)); if (timer && typeof timer.unref === 'function') timer.unref(); return () => clearInterval(timer); };
  const timerService = {
    timeout: makeTimeout,
    setTimeout: (...args) => makeTimeout(...args),
    interval: makeInterval,
    setInterval: (...args) => makeInterval(...args),
    throttle(fn, delay) { let last = 0; const wrapped = (...args) => { const now = Date.now(); if (now - last >= delay) { last = now; return fn(...args); } }; wrapped.dispose = () => {}; return wrapped; },
    debounce(fn, delay) { let timer = null; const wrapped = (...args) => { if (timer) clearTimeout(timer); timer = setTimeout(() => { timer = null; fn(...args); }, delay); if (timer && typeof timer.unref === 'function') timer.unref(); }; wrapped.dispose = () => { if (timer) clearTimeout(timer); timer = null; }; return wrapped; },
  };
  const sessionTitleProviders = new Map();
  const sessionTitleSnapshots = new WeakMap();
  const sessionTitleSnapshotById = new Map();
  const sessionTitleRead = (key, id) => {
    if (key && typeof key === 'object' && sessionTitleSnapshots.has(key)) return sessionTitleSnapshots.get(key);
    if (id !== undefined && id !== null && sessionTitleSnapshotById.has(String(id))) return sessionTitleSnapshotById.get(String(id));
    return undefined;
  };
  const sessionTitleWrite = (key, id, snap) => {
    if (key && typeof key === 'object') sessionTitleSnapshots.set(key, snap);
    if (id !== undefined && id !== null) {
      if (sessionTitleSnapshotById.size >= 256 && !sessionTitleSnapshotById.has(String(id))) {
        const oldest = sessionTitleSnapshotById.keys().next().value;
        if (oldest !== undefined) sessionTitleSnapshotById.delete(oldest);
      }
      sessionTitleSnapshotById.set(String(id), snap);
    }
  };
  const sessionTitleText = (value, max) => {
    let text = String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim();
    if (text.length > max) text = text.slice(0, max).trim();
    return text;
  };
  const sessionTitleUserText = (event) => {
    const data = event && event.data;
    if (!data) return '';
    if (data.source && data.source.kind !== undefined && data.source.kind !== 'user') return '';
    if (typeof data.text === 'string') return data.text;
    if (typeof data.message === 'string') return data.message;
    if (Array.isArray(data.content)) return data.content.map((block) => typeof block === 'string' ? block : (block && block.type === 'text' && typeof block.text === 'string' ? block.text : '')).filter(Boolean).join(' ');
    if (Array.isArray(data.messages)) return data.messages.map((item) => typeof item === 'string' ? item : (item && typeof item.text === 'string' ? item.text : '')).filter(Boolean).join(' ');
    return '';
  };
  const sessionTitleEligible = (session) => {
    const events = Array.isArray(session && session.events) ? session.events : [];
    const out = [];
    for (const event of events) {
      if (!event || event.type !== 'user/message') continue;
      const text = sessionTitleUserText(event).trim();
      if (!text) continue;
      out.push({ seq: Number.isSafeInteger(event.seq) ? event.seq : out.length + 1, text });
      if (out.length >= 64) break;
    }
    return out;
  };
  const sessionTitleSnapshot = (session, computeFallback) => {
    const key = session && typeof session === 'object' ? session : null;
    const id = key && key.id !== undefined ? key.id : key;
    const cached = sessionTitleRead(key, id);
    if (cached) return cached;
    const events = Array.isArray(key && key.events) ? key.events : [];
    let found = null;
    for (const event of events) {
      if (!event || event.type !== 'session/title' || !event.data) continue;
      const data = event.data;
      const title = sessionTitleText(data.title, 160);
      if (!title) continue;
      const source = data.source && typeof data.source === 'object' ? data.source : { kind: 'fallback' };
      found = { title, messageSeqs: Array.isArray(data.messageSeqs) ? data.messageSeqs.slice(0, 64) : [], source, eventSeq: Number.isSafeInteger(event.seq) ? event.seq : 0, updatedAt: Number.isFinite(event.time) ? event.time : Date.now() };
    }
    if (found) { sessionTitleWrite(key, id, found); return found; }
    if (!computeFallback) return undefined;
    const eligible = sessionTitleEligible(key);
    const first = eligible[0];
    if (!first) return undefined;
    const header = key && key.header && typeof key.header === 'object' ? key.header : {};
    const raw = typeof header.title === 'string' && header.title.trim() ? header.title : first.text;
    const title = sessionTitleText(raw, 60);
    if (!title) return undefined;
    const snap = { title, messageSeqs: [first.seq], source: { kind: 'fallback' }, eventSeq: first.seq, updatedAt: Date.now() };
    sessionTitleWrite(key, id, snap);
    return snap;
  };
  const sessionTitleService = {
    name: 'sessionTitle',
    get(session) { return sessionTitleSnapshot(session, true); },
    rename(session, title) {
      const normalized = sessionTitleText(title, 160);
      if (!normalized) throw new Error('session title must contain visible characters');
      const existing = sessionTitleSnapshot(session, false);
      const seq = session && typeof session.append === 'function' ? (session.append('session/title', { title: normalized, messageSeqs: [], source: { kind: 'user' } }) || {}).seq || 0 : 0;
      const snap = { title: normalized, messageSeqs: [], source: { kind: 'user' }, eventSeq: Number.isSafeInteger(seq) ? seq : 0, updatedAt: Date.now() };
      const id = session && typeof session === 'object' && session.id !== undefined ? session.id : session;
      sessionTitleWrite(session, id, snap);
      return snap;
    },
    async refresh(session, signal) {
      const current = sessionTitleSnapshot(session, true);
      const registration = Array.from(sessionTitleProviders.values())[0];
      if (!registration) return current;
      const messages = sessionTitleEligible(session);
      if (messages.length === 0) return current;
      try {
        const result = await registration.provider.generate({ session, messages, currentTitle: current, signal: signal || new AbortController().signal });
        const title = sessionTitleText(result && result.title, 160);
        if (!title) return current;
        const seqs = Array.isArray(result.messageSeqs) ? result.messageSeqs.slice(0, 64) : [];
        const source = { kind: 'provider', provider: registration.provider.id, ...(result.model ? { model: result.model } : {}) };
        const seq = session && typeof session.append === 'function' ? (session.append('session/title', { title, messageSeqs: seqs, source }) || {}).seq || 0 : 0;
        const snap = { title, messageSeqs: seqs, source, eventSeq: Number.isSafeInteger(seq) ? seq : 0, updatedAt: Date.now() };
        const id = session && typeof session === 'object' && session.id !== undefined ? session.id : session;
        sessionTitleWrite(session, id, snap);
        return snap;
      } catch { return current; }
    },
    register(provider) {
      if (!provider || typeof provider !== 'object' || typeof provider.id !== 'string' || typeof provider.generate !== 'function') throw new TypeError('session-title provider requires id and generate()');
      if (sessionTitleProviders.has(provider.id)) throw new Error(`session-title provider "${provider.id}" is already registered`);
      sessionTitleProviders.set(provider.id, { provider });
      const dispose = () => { if (sessionTitleProviders.get(provider.id)?.provider === provider) sessionTitleProviders.delete(provider.id); return Promise.resolve(); };
      return dispose;
    },
  };
  const typertRegistrations = new Map();
  const typertService = {
    register(manifest) {
      const key = manifest && typeof manifest === 'object' ? String(manifest.namespace || manifest.name || manifest.service || ('typert-' + (typertRegistrations.size + 1))) : ('typert-' + (typertRegistrations.size + 1));
      if (typertRegistrations.size >= 128 && !typertRegistrations.has(key)) return () => {};
      typertRegistrations.set(key, manifest);
      return () => { if (typertRegistrations.get(key) === manifest) typertRegistrations.delete(key); };
    },
    unregister(key) { return typertRegistrations.delete(String(key)); },
    get(key) { return typertRegistrations.get(String(key)); },
    list() { return Array.from(typertRegistrations.keys()); },
    definitions() { return Array.from(typertRegistrations.values()); },
    lookups: { configure() {}, get() { return undefined; }, definitions() { return []; }, has() { return false; } },
    contexts: { configureHost() {}, getHost() { return undefined; }, registerClient() {}, get() { return undefined; } },
    resources: { register() { return () => {}; }, get() { return undefined; }, list() { return []; } },
    local: { get() { return undefined; }, hasSeen() { return false; } },
  };
  const workspaceControllerService = {
    list() { return { workspaces: sidecarWorkspaces().map(workspaceProjection) }; },
    async create(request = {}) {
      const raw = request && typeof request === 'object' ? request.path : request;
      const cwd = path.resolve(typeof raw === 'string' && raw.trim() ? raw.trim() : os.homedir());
      const id = 'workspace:' + cwd;
      const existed = workspaceRegistryService.has(id) || sidecarExtraWorkspaces.has(cwd);
      if (!existed) sidecarExtraWorkspaces.set(cwd, { createdAt: Date.now() });
      sidecarRemovedWorkspaces.delete(id);
      const row = workspaceRegistryService.get(id) || sidecarWorkspaces().find((workspace) => workspace.path === cwd);
      return { workspace: workspaceProjection(row), created: !existed };
    },
    async rename(request = {}) {
      const id = String(request.workspaceId || request.id || '');
      const row = workspaceRegistryService.get(id);
      if (!row) throw codedError('WORKSPACE_NOT_FOUND', `workspace not found: ${id}`);
      const title = String(request.title || '').trim() || row.title;
      sidecarWorkspaceTitles.set(row.path, title);
      const updated = workspaceRegistryService.get(id);
      return { workspace: workspaceProjection(updated) };
    },
    async delete(request = {}) {
      const id = String(request.workspaceId || request.id || '');
      sidecarRemovedWorkspaces.add(id);
      sidecarExtraWorkspaces.delete(String(id).replace(/^workspace:/, ''));
      return { deleted: true };
    },
    async archiveSession(request = {}) { const id = String(request.sessionId || ''); if (id) sidecarArchivedSessions.add(id); return { archivedSessionIds: [...sidecarArchivedSessions] }; },
    async unarchiveSession(request = {}) { const id = String(request.sessionId || ''); sidecarArchivedSessions.delete(id); return { archivedSessionIds: [...sidecarArchivedSessions] }; },
    async pinSession(request = {}) { const id = String(request.sessionId || ''); if (id) { sidecarPinnedSessions.delete(id); sidecarPinnedSessions.add(id); } return { pinnedSessionIds: [...sidecarPinnedSessions].reverse() }; },
    async unpinSession(request = {}) { const id = String(request.sessionId || ''); sidecarPinnedSessions.delete(id); return { pinnedSessionIds: [...sidecarPinnedSessions].reverse() }; },
    async *follow(signal) {
      yield { type: 'baseline', value: {
        items: sidecarWorkspaces().map(workspaceProjection),
        environments: sidecarWorkspaces().map((row) => ({ environmentId: 'env:' + row.id, resources: [{ kind: 'directory', path: row.path }], createdAt: new Date(row.createdAt).toISOString(), updatedAt: new Date(row.updatedAt).toISOString() })),
        archivedSessionIds: [...sidecarArchivedSessions],
        pinnedSessionIds: [...sidecarPinnedSessions].reverse(),
      } };
      if (signal && typeof signal.addEventListener === 'function') await new Promise((resolve) => { if (signal.aborted) resolve(); else signal.addEventListener('abort', resolve, { once: true }); });
    },
    get archivedSessionIds() { return [...sidecarArchivedSessions]; },
    get pinnedSessionIds() { return [...sidecarPinnedSessions].reverse(); },
  };
  const settingsControllerService = {
    describe() {
      const values = readSettingsValues();
      return { writable: true, hasDocument: true, namespaces: Object.entries(values).map(([ns, value]) => ({ ns, autoGenerate: false, schema: {}, value: cloneJson(value), applies: 'live', secrets: [], revision: 1 })) };
    },
    async mutate(ns, ops, expectedRevision) {
      const key = String(ns || 'default');
      const values = readSettingsValues();
      let target = values[key] && typeof values[key] === 'object' && !Array.isArray(values[key]) ? cloneJson(values[key]) : {};
      for (const op of Array.isArray(ops) ? ops : []) {
        if (!op || typeof op !== 'object') continue;
        const parts = Array.isArray(op.path) ? op.path.map(String) : String(op.path || '').split('.').filter(Boolean);
        const kind = String(op.op || op.kind || 'set');
        if (parts.length === 0) { if (kind === 'replace' || kind === 'set') target = cloneJson(op.value); continue; }
        let cursor = target;
        for (let i = 0; i < parts.length - 1; i++) { if (!cursor[parts[i]] || typeof cursor[parts[i]] !== 'object') cursor[parts[i]] = {}; cursor = cursor[parts[i]]; }
        if (kind === 'unset' || kind === 'delete' || kind === 'remove') delete cursor[parts[parts.length - 1]];
        else cursor[parts[parts.length - 1]] = cloneJson(op.value);
      }
      values[key] = target;
      settingsStore.set('values', values);
      notifySettings(key, target);
      return { ns: key, autoGenerate: false, schema: {}, value: target, applies: 'live', secrets: [], revision: 1 };
    },
    async update(ns, patch, expectedRevision) {
      const values = readSettingsValues();
      const key = String(ns || 'default');
      const cur = values[key] && typeof values[key] === 'object' && !Array.isArray(values[key]) ? values[key] : {};
      values[key] = Object.assign({}, cur, cloneJson(patch || {}));
      settingsStore.set('values', values); notifySettings(key, values[key]);
      return { ns: key, autoGenerate: false, schema: {}, value: values[key], applies: 'live', secrets: [], revision: 1 };
    },
    async replace(ns, section, expectedRevision) { return settingsControllerService.update(ns, section, expectedRevision); },
    async write(ns, op, value, expectedRevision) { return settingsControllerService.update(ns, value || {}, expectedRevision); },
  };
  const credentialsControllerService = {
    async describe(refs) {
      const out = {};
      for (const ref of Array.isArray(refs) ? refs : []) {
        const key = String(ref);
        const configured = sidecarCredentialStore.has(key);
        out[key] = { configured, writable: true, ...(configured ? { source: 'eta-sidecar', masked: '••••••' } : {}) };
      }
      return out;
    },
    async set(ref, value) { dshGoCredentials.set(String(ref), String(value)); },
    async unset(ref) { dshGoCredentials.unset(String(ref)); },
  };
  const agentPresetStore = new Map();
  const agentPresetSelections = new WeakMap();
  const agentPresetsService = {
    list() { return Array.from(agentPresetStore.values()).map((entry) => cloneJson(entry)); },
    get(id) { return cloneJson(agentPresetStore.get(String(id))); },
    async register(definition) {
      const id = String((definition && definition.id) || '').trim();
      if (!id) throw new Error('Preset id must not be empty');
      if (agentPresetStore.has(id)) throw new Error(`Duplicate agent preset: ${id}`);
      agentPresetStore.set(id, { id, name: id, title: id, description: '', ...cloneJson(definition || {}) });
      return async () => { agentPresetStore.delete(id); };
    },
    unregister(id) { return agentPresetStore.delete(String(id)); },
    async select(agent, agentPreset) {
      const value = String(agentPreset || '');
      if (agent && typeof agent === 'object') agentPresetSelections.set(agent, value);
      return value;
    },
    presetForSession(session) { return session && typeof session === 'object' ? (agentPresetSelections.get(session) || null) : null; },
    async remoteExportList() { return agentPresetsService.list(); },
    get defaultId() { return agentPresetStore.size ? String(agentPresetStore.keys().next().value) : undefined; },
  };
  const sessionStateDefinitions = new Map();
  const sessionDataSubjectEvents = (subject) => {
    if (!subject) return [];
    try {
      if (Array.isArray(subject)) return subject;
      if (Array.isArray(subject.events)) return subject.events;
      if (subject.events && Array.isArray(subject.events.toArray)) return subject.events.toArray();
    } catch {}
    return [];
  };
  const sessionDataCompute = (registration, subject) => {
    const events = sessionDataSubjectEvents(subject);
    const header = (subject && subject.header) || { id: (subject && subject.id) || '' };
    const inherited = Number(subject && subject.inheritedEventCount) || 0;
    let value = typeof registration.init === 'function' ? registration.init(header, inherited) : undefined;
    if (typeof registration.apply === 'function') { for (const event of events) value = registration.apply(value, event); }
    return { value, events };
  };
  const sessionDataService = {
    register(registration) {
      if (!registration || typeof registration.key !== 'string' || !registration.key) throw codedError('SESSION_STATE_INVALID', 'session state key is required');
      if (sessionStateDefinitions.has(registration.key)) throw codedError('SESSION_STATE_CONFLICT', `session state already registered: ${registration.key}`);
      sessionStateDefinitions.set(registration.key, registration);
      let disposed = false;
      const handle = {
        stateOf(subject) { return sessionDataCompute(registration, subject).value; },
        readerFor(subject) { return () => sessionDataCompute(registration, subject).value; },
        async dispose() { if (disposed) return; disposed = true; if (sessionStateDefinitions.get(registration.key) === registration) sessionStateDefinitions.delete(registration.key); },
      };
      const dispose = () => handle.dispose();
      const ready = Promise.resolve(handle);
      return Object.assign(dispose, {
        then: (onFulfilled, onRejected) => ready.then(onFulfilled, onRejected),
        catch: (onRejected) => ready.catch(onRejected),
        finally: (onFinally) => ready.finally(onFinally),
        [Symbol.toStringTag]: 'Promise',
      });
    },
    getState(data, key) {
      const registration = sessionStateDefinitions.get(String(key));
      if (!registration) return undefined;
      const computed = sessionDataCompute(registration, data);
      return { value: computed.value, meta: { seq: computed.events.length - 1, stateVersion: registration.stateVersion, registered: true, error: false } };
    },
    getStates(data, keys) {
      const selected = keys === undefined ? Array.from(sessionStateDefinitions.keys()) : [...keys];
      const states = {}; const meta = {};
      for (const key of selected) { const entry = sessionDataService.getState(data, key); if (!entry) continue; states[key] = entry.value; meta[key] = entry.meta; }
      return { asOfSeq: sessionDataSubjectEvents(data).length - 1, states, meta };
    },
    async get(data, key) { return sessionDataService.getState(data, key); },
  };
  const connectionAuthProviders = new Set();
  const connectionAuthenticationService = {
    required: false,
    token: 'eta-sidecar',
    register(provider) { if (!provider || typeof provider !== 'object') return () => Promise.resolve(); const entry = { provider }; connectionAuthProviders.add(entry); return async () => { connectionAuthProviders.delete(entry); }; },
    authenticate(request = {}) {
      let failed = false;
      for (const entry of [...connectionAuthProviders]) {
        try { const peer = entry.provider.authenticate(request); if (peer !== undefined && !(peer && peer.signal && peer.signal.aborted)) return { peer }; } catch { failed = true; }
      }
      return { rejection: failed ? 503 : 401 };
    },
    providers() { return [...connectionAuthProviders]; },
  };
  const deepseekAuthConnections = new Map();
  const deepseekAuthService = {
    connect(kind, route, connection) { const key = String(kind || ''); if (deepseekAuthConnections.has(key)) throw codedError('DUPLICATE_CONNECTION', `deepseek-auth: the ${key} deployment is already connected`); deepseekAuthConnections.set(key, { route, connection }); return () => { deepseekAuthConnections.delete(key); }; },
    routeKind(route) { for (const [kind, item] of deepseekAuthConnections.entries()) if (item.route === route) return kind; return undefined; },
    candidates(request = {}) {
      const out = [];
      for (const kind of Array.isArray(request.accepts) ? request.accepts : []) {
        const connection = request.connections && request.connections[kind];
        if (!connection) continue;
        const ref = connection.reference || connection.ref || 'DEEPSEEK_API_KEY';
        const stored = dshGoCredentials.get(ref) || dshGoCredentials.get(String(ref));
        out.push(stored ? { kind, reference: ref, source: 'eta-sidecar' } : { kind, unresolved: true, reason: 'credential-not-configured' });
      }
      return out;
    },
    async authorize(request = {}) {
      for (const kind of Array.isArray(request.accepts) ? request.accepts : []) {
        const connection = request.connections && request.connections[kind];
        if (!connection) continue;
        const ref = String(connection.reference || connection.ref || 'DEEPSEEK_API_KEY');
        const stored = dshGoCredentials.get(ref);
        if (stored && stored.value) return { kind, reference: ref, headers: { [Array.isArray(request.apiKeyHeaders) && request.apiKeyHeaders[0] || 'authorization']: String(stored.value) }, baseURL: connection.baseURL };
        void connection;
      }
      return undefined;
    },
  };
  const connectionService = Object.assign({}, dshGoUi.connection, {
    authentication: connectionAuthenticationService,
    fetch: { register() { return () => {}; }, get() { return undefined; }, list() { return []; } },
    routes: { register() { return () => {}; }, list() { return []; } },
    user: { id: 'local', name: 'Eta' },
    send() {}, broadcast() {}, subscriptions: new Map(),
  });
  const workspaceProjection = (row) => {
    if (!row) return undefined;
    const id = String(row.id || '');
    const stamp = (value) => { const date = new Date(value || Date.now()); return Number.isNaN(date.getTime()) ? new Date().toISOString() : date.toISOString(); };
    return { workspaceId: id, defaultEnvironmentId: 'env:' + id, path: row.path, title: row.title || path.basename(row.path || '') || row.path, sessionIds: [...(row.sessionIds || (row.getSessionHeaders ? row.getSessionHeaders().map((header) => header.id) : []))], createdAt: stamp(row.createdAt), updatedAt: stamp(row.updatedAt) };
  };
  const permissionState = getDshPermissionState();
  const executionModeOverrides = new Map();
  const writableRootRegistrations = new Map();
  const permissionSubscribers = new Set();
  const defaultWorkspaceRoot = path.resolve(process.cwd());
  const validSandboxMode = (value) => typeof value === 'string' && DSH_SANDBOX_MODES.has(value);
  const validApprovalPolicy = (value) => typeof value === 'string' && DSH_APPROVAL_POLICIES.has(value);
  const approvalConfig = {
    get policy() { return permissionState.approvalDefaultPolicy; },
    set policy(value) { permissionState.setApprovalDefaultPolicy(value); },
  };
  const normalizeApprovalOutcome = (value) => ['allowed-once', 'rejected', 'cancelled', 'unavailable'].includes(value) ? value : 'unavailable';
  const approvalService = {
    config: approvalConfig,
    overrideOf(session) { return permissionState.approvalOf(session); },
    async request(req = {}) {
      const signal = req && req.signal;
      if (signal && signal.aborted) return 'cancelled';
      const session = req && ((req.agent && req.agent.session) || req.session);
      if (permissionState.effectiveApproval(session, permissionState.approvalDefaultPolicy) === 'never') return 'rejected';
      const runFallback = () => Promise.resolve()
        .then(() => pluginEventBus.waterfall(meta.id, 'approval/request', [req, () => Promise.resolve('unavailable')]))
        .then(normalizeApprovalOutcome, () => 'unavailable');
      const withAbort = (promise) => {
        if (!signal) return promise;
        return new Promise((resolve) => {
          let settled = false;
          const finish = (value) => {
            if (settled) return;
            settled = true;
            try { signal.removeEventListener('abort', onAbort); } catch {}
            resolve(value);
          };
          const onAbort = () => finish('cancelled');
          try { signal.addEventListener('abort', onAbort, { once: true }); } catch {}
          promise.then(finish);
          if (signal.aborted) finish('cancelled');
        });
      };
      if (hostCallbackUrl()) {
        const requestId = 'ap-' + crypto.randomBytes(8).toString('hex');
        const reason = String(req && (req.reason || (req.displayReason && req.displayReason.en) || '') || '').slice(0, 4000);
        const toolName = String(req && (req.toolName || (req.tool && req.tool.name) || 'plugin-action') || 'plugin-action').slice(0, 160);
        const callId = req && req.callId !== undefined ? String(req.callId).slice(0, 120) : undefined;
        let abortResolve;
        const aborted = new Promise((resolve) => { abortResolve = resolve; });
        const onAbort = () => {
          abortResolve({ __aborted: true });
          callHostBridge('approval.cancel', { id: requestId }, meta, 8000).catch(() => {});
        };
        if (signal) signal.addEventListener('abort', onAbort, { once: true });
        try {
          const bridgeCall = callHostBridge('approval.request', {
            id: requestId,
            toolName,
            reason,
            ...(callId ? { callId } : {}),
            ...(session && session.id ? { sessionId: String(session.id).slice(0, 120) } : {}),
          }, meta, 600000);
          const raw = await Promise.race([bridgeCall, aborted]);
          if (raw && raw.__aborted) return 'cancelled';
          const outcome = raw && normalizeApprovalOutcome(raw.outcome);
          if (outcome && outcome !== 'unavailable') return outcome;
        } catch (error) {
          const code = error && error.code ? error.code : '';
          if (code === 'HOST_CALL_TIMEOUT') {
            callHostBridge('approval.cancel', { id: requestId }, meta, 8000).catch(() => {});
            return 'unavailable';
          }
          // Host bridge unavailable/forbidden/unknown method: let plugin-level answerers try.
        } finally {
          if (signal) signal.removeEventListener('abort', onAbort);
        }
      }
      return await withAbort(runFallback());
    },
    async ask(req = {}) { return await approvalService.request(req); },
    async decide(req = {}) { return await approvalService.request(req); },
    setPolicy(agent, policy) {
      if (!validApprovalPolicy(policy)) throw new TypeError('approval policy must be one of "ask" or "never"');
      const session = agent && typeof agent === 'object' && agent.session ? agent.session : agent;
      permissionState.setApproval(session, policy);
    },
    register(_channels, handler) {
      if (typeof _channels === 'function') return pluginEventBus.on(meta.id, 'approval/request', _channels);
      if (typeof handler === 'function') return pluginEventBus.on(meta.id, 'approval/request', handler);
      return () => {};
    },
    on(event, handler, options) {
      if (event === 'approval/request' && typeof handler === 'function') return pluginEventBus.on(meta.id, event, handler, options);
      return () => {};
    },
  };
  const permissionPresetsService = {
    catalog() { return permissionState.catalog(); },
    resolve(name) {
      if (name && typeof name === 'object' && typeof name.preset === 'string') name = name.preset;
      return permissionState.resolvePreset(String(name));
    },
    set(session, name) {
      if (name === undefined && session && typeof session === 'object' && typeof session.preset === 'string') {
        name = session.preset;
        session = session.sessionId ? String(session.sessionId) : session.session;
      }
      const result = permissionState.setPreset(session, String(name));
      for (const listener of Array.from(permissionSubscribers)) { try { listener(); } catch {} }
      return result;
    },
    setPreset(request) { return permissionPresetsService.set(request && (request.sessionId || request.session), request && request.preset); },
    current(session) { return permissionState.currentPreset(session); },
    currentValue(session) { return permissionState.currentPreset(session); },
    selection(session) { return { currentValue: permissionState.currentPreset(session) }; },
    list() { return permissionState.catalog().options; },
    get(name) { try { return permissionState.resolvePreset(String(name)); } catch { return undefined; } },
    register(name, spec) {
      if (spec === undefined && name && typeof name === 'object' && typeof name.value === 'string') {
        spec = name;
        name = name.value;
      }
      const registered = permissionState.registerPreset(String(name), spec);
      for (const listener of Array.from(permissionSubscribers)) { try { listener(); } catch {} }
      return () => {};
    },
    subscribe(listener) {
      if (typeof listener !== 'function') return () => {};
      permissionSubscribers.add(listener);
      return () => { permissionSubscribers.delete(listener); };
    },
    on(listener) { return permissionPresetsService.subscribe(listener); },
  };
  const sandboxPolicyService = {
    get defaultMode() { return permissionState.defaultPreset === 'danger-full-access' ? 'danger-full-access' : 'workspace-write'; },
    get workspaceRoot() { return defaultWorkspaceRoot; },
    get additionalWritableRoots() { return undefined; },
    get(session) { return sandboxPolicyService.resolve({ session }).mode; },
    resolve(request = {}) {
      const req = typeof request === 'string' ? { session: request } : (request || {});
      const session = req.session || (req.agent && req.agent.session);
      const parentMode = req.parent !== undefined ? executionModeOverrides.get(req.parent) : undefined;
      const sessionMode = permissionState.modeOf(session);
      const mode = validSandboxMode(req.mode) ? req.mode : (validSandboxMode(parentMode) ? parentMode : (validSandboxMode(sessionMode) ? sessionMode : sandboxPolicyService.defaultMode));
      let workspaceRoot = defaultWorkspaceRoot;
      try {
        const cwd = workingDirectoryService.get(session || {});
        if (typeof cwd === 'string' && path.isAbsolute(cwd) && !cwd.includes('\0')) workspaceRoot = cwd;
      } catch {}
      if (!path.isAbsolute(workspaceRoot)) workspaceRoot = defaultWorkspaceRoot;
      const key = session && typeof session === 'object' ? (session.id || session.sessionId) : (typeof session === 'string' ? session : undefined);
      const roots = key ? writableRootRegistrations.get(key) : undefined;
      const additionalWritableRoots = roots && roots.size > 0 ? Array.from(roots.values()) : undefined;
      return {
        mode,
        workspaceRoot,
        ...(additionalWritableRoots === undefined ? {} : { additionalWritableRoots }),
        ...(session && typeof session === 'object' && typeof session.id === 'string' ? { sessionId: session.id } : {}),
      };
    },
    overrideOf(session) { return permissionState.modeOf(session); },
    set(session, mode) { permissionState.setMode(session, mode); return true; },
    registerExecutionMode(token, mode) {
      if (!validSandboxMode(mode)) throw new TypeError('sandbox mode is invalid');
      executionModeOverrides.set(token, mode);
      return () => { if (executionModeOverrides.get(token) === mode) executionModeOverrides.delete(token); };
    },
    registerWritableRoot(session, directory) {
      if (typeof directory !== 'string' || !path.isAbsolute(directory) || directory.includes('\0')) throw new Error('sandbox-policy: writable directories must be absolute execution-world paths without NUL bytes');
      const key = session && typeof session === 'object' ? (session.id || session.sessionId) : (typeof session === 'string' ? session : '__default__');
      const token = Symbol('writable-root');
      let map = writableRootRegistrations.get(key);
      if (!map) { map = new Map(); writableRootRegistrations.set(key, map); }
      map.set(token, directory);
      return () => {
        const current = writableRootRegistrations.get(key);
        if (!current) return;
        current.delete(token);
        if (current.size === 0) writableRootRegistrations.delete(key);
      };
    },
    list() { return Array.from(DSH_SANDBOX_MODES); },
    register() { return () => {}; },
  };

  function createNamedRegistry(extra) {
    const entries = new Map();
    return Object.assign({
      register(name, value) {
        let key = name;
        let item = value;
        if (name && typeof name === 'object') { item = name; key = item.id || item.name || item.key || item.namespace; }
        if (typeof key !== 'string' || !key) throw new TypeError('registry entry requires a non-empty name');
        entries.set(key, item);
        return () => { if (entries.get(key) === item) entries.delete(key); };
      },
      get(name) { return entries.get(String(name)); },
      has(name) { return entries.has(String(name)); },
      list() { return Array.from(entries.keys()); },
      entries() { return Array.from(entries.entries()); },
      keys() { return Array.from(entries.keys()); },
    }, extra || {});
  }
  const configFormsService = createNamedRegistry({
    schema(name) { if (name === undefined) return Array.from(configFormsService.entries()).map(([key, value]) => ({ name: key, schema: value && value.schema ? value.schema : null })); const form = configFormsService.get(name); return form && form.schema ? form.schema : null; },
  });
  const settingsSchemaService = createNamedRegistry({
    schema(name) { const entry = settingsSchemaService.get(name); return entry && entry.schema ? entry.schema : entry; },
  });
  const resourcesService = createNamedRegistry({
    read(name) {
      const resource = resourcesService.get(name);
      if (resource === undefined) return undefined;
      if (typeof resource === 'function') return resource();
      if (resource && typeof resource.read === 'function') return resource.read();
      if (resource && Object.prototype.hasOwnProperty.call(resource, 'content')) return resource.content;
      return resource;
    },
  });
  const modulesService = createNamedRegistry({
    resolve(name) {
      const mod = modulesService.get(name);
      if (mod === undefined) return undefined;
      if (mod && typeof mod.resolve === 'function') return mod.resolve(name);
      return mod;
    },
  });
  const cmdlineArgsService = (() => {
    const values = new Map();
    return {
      args: [],
      register(name, defaultValue) { const key = String(name); if (!values.has(key)) values.set(key, defaultValue); return () => { if (values.get(key) === defaultValue) values.delete(key); }; },
      get(name) { return values.get(String(name)); },
      has(name) { return values.has(String(name)); },
      all() { const out = {}; for (const [key, value] of values.entries()) out[key] = value; return out; },
      set(name, value) { values.set(String(name), value); },
    };
  })();
  const workspacesService = {
    list() { return sidecarWorkspaces().map(workspaceProjection); },
    get(id) {
      const key = String(id === undefined || id === null ? '' : id);
      const row = workspaceRegistryService.get(key) || sidecarWorkspaces().find((item) => item.id === key || item.path === key);
      return row ? workspaceProjection(row) : undefined;
    },
    current() { const rows = sidecarWorkspaces(); return rows.length > 0 ? workspaceProjection(rows[0]) : undefined; },
    register(rawPath, title) {
      const directory = path.resolve(typeof rawPath === 'string' ? rawPath : String(rawPath || os.homedir()));
      const id = 'workspace:' + directory;
      const existed = sidecarExtraWorkspaces.has(directory);
      if (!existed) sidecarExtraWorkspaces.set(directory, { createdAt: Date.now() });
      sidecarRemovedWorkspaces.delete(id);
      if (typeof title === 'string' && title) sidecarWorkspaceTitles.set(directory, title);
      return () => {
        if (workspaceRegistryService.has(id)) return;
        sidecarExtraWorkspaces.delete(directory);
      };
    },
  };
  const shellService = (() => {
    const DEFAULT_TIMEOUT_MS = 120000;
    const MAX_TIMEOUT_MS = 600000;
    const DEFAULT_OUTPUT_BYTES = 64000;
    const STDERR_OUTPUT_BYTES = 64000;
    const GRACE_MS = 3000;
    const clampTimeout = (value, fallback) => {
      if (value === undefined || value === null) return fallback;
      const num = Number(value);
      if (!Number.isFinite(num) || num <= 0) throw new TypeError('shell: timeoutMs must be a positive finite number');
      return Math.min(Math.max(1, Math.floor(num)), MAX_TIMEOUT_MS);
    };
    const normalizeWorkdir = (workdir) => {
      const raw = typeof workdir === 'string' && workdir ? workdir : process.cwd();
      return path.isAbsolute(raw) ? raw : path.resolve(process.cwd(), raw);
    };
    const currentPolicy = (request) => {
      if (request && request.sandboxPolicy && typeof request.sandboxPolicy === 'object') return request.sandboxPolicy;
      if (typeof sandboxPolicyService !== 'undefined') return sandboxPolicyService.resolve({});
      return { mode: permissionState.defaultPreset === 'danger-full-access' ? 'danger-full-access' : 'workspace-write', workspaceRoot: path.resolve(process.cwd()) };
    };
    const resolve = (request) => {
      const req = request || {};
      if (typeof req.command !== 'string' || !req.command.trim()) throw codedError('SHELL_COMMAND_INVALID', 'command is required');
      const stdoutMaxBytes = req.stdoutMaxBytes === undefined ? DEFAULT_OUTPUT_BYTES : Number(req.stdoutMaxBytes);
      if (!Number.isFinite(stdoutMaxBytes) || stdoutMaxBytes <= 0) throw new TypeError('shell: stdoutMaxBytes must be a positive finite number');
      return {
        command: req.command,
        workdir: normalizeWorkdir(req.workdir),
        timeoutMs: clampTimeout(req.timeoutMs, DEFAULT_TIMEOUT_MS),
        onExpiry: req.onExpiry === 'none' ? 'none' : 'kill',
        stdoutMaxBytes: Math.max(1, Math.floor(stdoutMaxBytes)),
        ...(req.signal ? { signal: req.signal } : {}),
        ...(req.stdin !== undefined ? { stdin: String(req.stdin) } : {}),
        ...(req.env && typeof req.env === 'object' ? { env: Object.assign({}, req.env) } : {}),
        ...(req.dshEnv && typeof req.dshEnv === 'object' ? { dshEnv: Object.assign({}, req.dshEnv) } : {}),
        sandboxPolicy: currentPolicy(req),
      };
    };
    const execute = async (rawSpec) => {
      const spec = rawSpec && typeof rawSpec === 'object' && 'workdir' in rawSpec && 'timeoutMs' in rawSpec && 'onExpiry' in rawSpec ? rawSpec : resolve(rawSpec || {});
      const env = {};
      for (const [key, value] of Object.entries(process.env)) {
        if (value === undefined) continue;
        if (/KEY|PASSWORD|SECRET|TOKEN/i.test(key) || key.toUpperCase().startsWith('DSH_')) continue;
        env[key] = value;
      }
      env.NO_COLOR = '1';
      env.TERM = 'dumb';
      env.PAGER = 'cat';
      env.GIT_PAGER = 'cat';
      if (spec.env && typeof spec.env === 'object') for (const [key, value] of Object.entries(spec.env)) if (value !== undefined) env[key] = String(value);
      if (spec.dshEnv && typeof spec.dshEnv === 'object') for (const [key, value] of Object.entries(spec.dshEnv)) if (value !== undefined) env[key] = String(value);
      const outCap = Math.max(1, Number(spec.stdoutMaxBytes) || DEFAULT_OUTPUT_BYTES);
      const errCap = STDERR_OUTPUT_BYTES;
      const outChunks = [];
      const errChunks = [];
      let outBytes = 0, errBytes = 0, outTruncated = false, errTruncated = false;
      const appendChunk = (chunks, chunk, cap, flagSetter) => {
        const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
        let used = chunks.reduce((sum, item) => sum + item.length, 0);
        const room = cap - used;
        if (room <= 0) { flagSetter(); return; }
        if (buf.length > room) { chunks.push(buf.subarray(0, room)); flagSetter(); }
        else chunks.push(buf);
      };
      const outText = () => Buffer.concat(outChunks).toString('utf8');
      const errText = () => Buffer.concat(errChunks).toString('utf8');
      const policy = spec.sandboxPolicy && typeof spec.sandboxPolicy === 'object' ? spec.sandboxPolicy : null;
      const sandboxMode = policy && validSandboxMode(policy.mode) ? policy.mode : undefined;
      const sandboxInfo = sandboxMode ? { mode: sandboxMode, denied: false, enforcement: 'partial' } : undefined;
      let sandboxDenial = '';
      if (sandboxMode === 'read-only') {
        sandboxDenial = '[sandbox: file access denied under read-only mode] shell commands are disabled in read-only mode';
      } else if (sandboxMode === 'workspace-write') {
        try {
          const roots = [policy.workspaceRoot, ...(Array.isArray(policy.additionalWritableRoots) ? policy.additionalWritableRoots : []), os.tmpdir()]
            .filter((root) => typeof root === 'string' && path.isAbsolute(root) && !root.includes('\0'));
          const realWorkdir = await canonicalForContainment(spec.workdir);
          let contained = false;
          for (const root of roots) {
            const realRoot = await canonicalForContainment(root);
            if (isPathInsideRoot(realWorkdir, realRoot)) { contained = true; break; }
          }
          if (!contained) sandboxDenial = `[sandbox: file access denied under workspace-write mode] workdir "${spec.workdir}" is outside the writable workspace`;
        } catch (error) {
          sandboxDenial = `[sandbox: file access denied under workspace-write mode] cannot verify workdir: ${String(error && error.message ? error.message : error).slice(0, 120)}`;
        }
      }
      let child = null;
      let status = 'running';
      let exitCode = null;
      let signalName = null;
      let firstCause = '';
      let spawnError = null;
      let outCursor = 0, errCursor = 0;
      let loseOut = false, loseErr = false;
      let deadlineTimer = null, killTimer = null;
      let settled = false;
      let resolveDone = null;
      const done = new Promise((resolvePromise) => { resolveDone = resolvePromise; });
      let resolveResult = null, rejectResult = null;
      const resultPromise = new Promise((resolvePromise, rejectPromise) => { resolveResult = resolvePromise; rejectResult = rejectPromise; });
      resultPromise.catch(() => {});
      const onAbort = () => { if (status === 'running' && !firstCause) { firstCause = 'abort'; kill(); } };
      const kill = () => {
        if (status !== 'running') return false;
        status = 'killed';
        try { if (child) child.kill('SIGTERM'); } catch {}
        killTimer = setTimeout(() => { try { if (child && child.exitCode === null) child.kill('SIGKILL'); } catch {} }, GRACE_MS);
        killTimer.unref?.();
        return true;
      };
      const finish = () => {
        if (settled) return;
        settled = true;
        if (deadlineTimer) clearTimeout(deadlineTimer);
        if (killTimer) clearTimeout(killTimer);
        if (spec.signal) spec.signal.removeEventListener('abort', onAbort);
        if (status === 'running') status = signalName ? 'killed' : 'completed';
        if (spawnError) rejectResult(spawnError);
        else resolveResult({
          exitCode,
          signal: signalName,
          timedOut: firstCause === 'timeout',
          aborted: firstCause === 'abort',
          timeoutMs: spec.timeoutMs,
          stdout: { text: outText(), truncated: outTruncated },
          stderr: { text: errText(), truncated: errTruncated },
          ...(sandboxInfo ? { sandbox: { ...sandboxInfo, denied: sandboxInfo.denied || Boolean(sandboxDenial) } } : {}),
        });
        resolveDone();
      };
      if (sandboxDenial) {
        spawnError = codedError('SHELL_SANDBOX_DENIED', sandboxDenial);
        status = 'killed';
        appendChunk(errChunks, Buffer.from(sandboxDenial + '\n'), errCap, () => { errTruncated = true; });
        queueMicrotask(finish);
        return {
          get status() { return status; }, get exitCode() { return exitCode; }, get signal() { return signalName; },
          sandbox: { ...sandboxInfo, denied: true }, done, readOutput() { return { delta: sandboxDenial + '\n', lossy: false }; },
          observed: { stdout: { readFrom(offset = 0) { return { text: outText().slice(Math.max(0, Number(offset) || 0)), lossy: false }; } }, stderr: { readFrom(offset = 0) { return { text: errText().slice(Math.max(0, Number(offset) || 0)), lossy: false }; } } },
          kill() { return false; }, result() { return resultPromise; },
        };
      }
      try {
        child = spawn('bash', ['-c', spec.command], { cwd: spec.workdir, env, stdio: ['pipe', 'pipe', 'pipe'] });
      } catch (error) {
        spawnError = error;
        status = 'killed';
        appendChunk(errChunks, Buffer.from('spawn failed: ' + String(error && error.message ? error.message : error)), errCap, () => { errTruncated = true; });
        queueMicrotask(finish);
        const handleFromError = {
          get status() { return status; }, get exitCode() { return exitCode; }, get signal() { return signalName; },
          sandbox: sandboxInfo, done, readOutput() { return { delta: '', lossy: false }; },
          observed: { stdout: { readFrom(offset = 0) { const text = outText(); return { text: text.slice(Math.max(0, Number(offset) || 0)), lossy: outTruncated }; } }, stderr: { readFrom(offset = 0) { const text = errText(); return { text: text.slice(Math.max(0, Number(offset) || 0)), lossy: errTruncated }; } } },
          kill() { return false; }, result() { return resultPromise; },
        };
        return handleFromError;
      }
      child.stdout.on('data', (chunk) => appendChunk(outChunks, chunk, outCap, () => { outTruncated = true; }));
      child.stderr.on('data', (chunk) => appendChunk(errChunks, chunk, errCap, () => { errTruncated = true; }));
      child.stdin.on('error', () => {});
      if (spec.stdin !== undefined) child.stdin.write(String(spec.stdin));
      child.stdin.end();
      child.on('error', (error) => {
        spawnError = error;
        if (status === 'running') status = 'killed';
        appendChunk(errChunks, Buffer.from('spawn failed: ' + String(error && error.message ? error.message : error)), errCap, () => { errTruncated = true; });
        finish();
      });
      child.on('close', (code, signal) => {
        exitCode = typeof code === 'number' ? code : null;
        signalName = signal || null;
        if (signal && status !== 'killed') status = 'killed';
        finish();
      });
      if (spec.onExpiry !== 'none' && Number.isFinite(Number(spec.timeoutMs)) && Number(spec.timeoutMs) > 0) {
        deadlineTimer = setTimeout(() => { if (status === 'running' && !firstCause) { firstCause = 'timeout'; kill(); } }, Math.min(Number(spec.timeoutMs), 2147483647));
        deadlineTimer.unref?.();
      }
      if (spec.signal) {
        if (spec.signal.aborted) { firstCause = 'abort'; kill(); }
        else spec.signal.addEventListener('abort', onAbort, { once: true });
      }
      const handle = {
        get status() { return status; },
        get exitCode() { return exitCode; },
        get signal() { return signalName; },
        sandbox: sandboxInfo,
        done,
        readOutput() {
          const currentOut = outText();
          const currentErr = errText();
          const outDelta = currentOut.slice(outCursor);
          const errDelta = currentErr.slice(errCursor);
          outCursor = currentOut.length;
          errCursor = currentErr.length;
          const separator = outDelta.length > 0 && !outDelta.endsWith('\n') ? '\n' : '';
          const lossyNow = loseOut || loseErr || outTruncated || errTruncated;
          loseOut = false; loseErr = false;
          return { delta: outDelta + (errDelta.length > 0 ? separator + '[stderr]\n' + errDelta : ''), lossy: lossyNow };
        },
        observed: {
          stdout: { readFrom(offset = 0) { const text = outText(); return { text: text.slice(Math.max(0, Number(offset) || 0)), lossy: outTruncated }; } },
          stderr: { readFrom(offset = 0) { const text = errText(); return { text: text.slice(Math.max(0, Number(offset) || 0)), lossy: errTruncated }; } },
        },
        kill,
        result() { return resultPromise; },
      };
      return handle;
    };
    return {
      get sandboxMode() { return permissionState.defaultPreset === 'danger-full-access' ? 'danger-full-access' : 'workspace-write'; },
      program: Object.freeze({ dialect: 'bash', executable: 'bash' }),
      resolve,
      execute,
      async run(request) {
        const spec = resolve(request || {});
        const execution = await execute(spec);
        const result = await execution.result();
        return { ...result, stdout: result.stdout.text, stderr: result.stderr.text, code: result.exitCode };
      },
      async exec(request) { return await shellService.run(request); },
      spawn(request) {
        const spec = resolve(request || {});
        const placeholder = { status: 'running', exitCode: null, signal: null };
        const executionPromise = execute(spec);
        return {
          get status() { return placeholder.status; }, get exitCode() { return placeholder.exitCode; }, get signal() { return placeholder.signal; },
          sandbox: undefined, done: executionPromise.then((handle) => handle.done),
          readOutput() { return { delta: '', lossy: false }; },
          observed: { stdout: { readFrom() { return { text: '', lossy: false }; } }, stderr: { readFrom() { return { text: '', lossy: false }; } } },
          kill() { void executionPromise.then((handle) => handle.kill()); return true; },
          result() { return executionPromise.then((handle) => handle.result()); },
        };
      },
    };
  })();
  const looseCommandsUi = createDshGoLooseRemote(dshGoCredentials);
  return { sessions: sessionsService, agents: agentsService, subagents: providersService, skills: skillsService, attachments: attachmentsService, connectors: connectorsService, sessionProjections: projectionsService, commands: commandsService, workingDirectory: workingDirectoryService, userInteraction: userInteractionService, userQuestions: userInteractionService, settings: settingsServiceAdapter, tokenMeter: tokenMeterService, bash: bashService, bashEnv: bashEnvService, fs: fsService, compact: compactService, compaction: compactService, sessionTitle: sessionTitleService, typert: typertService, jobs: jobsService, tasks: tasksService, subprocess: subprocessService, web: webService, workspaceRegistry: workspaceRegistryService, workspaceController: workspaceControllerService, sessionQuery: sessionQueryService, sessionController: sessionControllerService, pty: ptyService, terminals: terminalsService, goals: goalService, agentTeams: agentTeamsService, llm: llmService, credentials: dshGoCredentials, 'remote.credentials': dshGoCredentials, credentialsController: credentialsControllerService, settingsController: settingsControllerService, agentPresets: agentPresetsService, sessionData: sessionDataService, deepseekAuth: deepseekAuthService, 'connection.authentication': connectionAuthenticationService, 'connection:authentication': connectionAuthenticationService, locale: dshGoLocale, slots: dshGoUi.slots, webServer: dshGoUi.webServer, connection: connectionService, remote: createDshGoLooseRemote(dshGoCredentials), 'remote.commands': looseCommandsUi, commandUi: looseCommandsUi, storageDomain: storageDomainService, invariants: invariantsService, dshGo: createDshGoService(meta, track), approval: approvalService, permissionPresets: permissionPresetsService, sandboxPolicy: sandboxPolicyService, configForms: configFormsService, cmdlineArgs: cmdlineArgsService, workspaces: workspacesService, mcpManager: createDshMcpManagerService(toolsFacade, track), pluginManager: createPluginManagerService(), storage: getDshStorageHub(), sessionPersistence: getSessionPersistenceService(), settingsSchema: settingsSchemaService, resources: resourcesService, modules: modulesService, loader: getLoaderService(), configEditor: getConfigEditorService(), agentDefaultModel: getAgentDefaultModelService(), shell: shellService, timer: timerService, 'std:timer': timerService };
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
async function callHostBridge(method, params, originMeta, timeoutMs) {
  const endpoint = hostCallbackUrl();
  if (!endpoint) throw codedError('HOST_CALL_UNAVAILABLE', 'host callback is not configured');
  if (typeof method !== 'string' || !PLUGIN_EVENT_PATTERN.test(method)) {
    throw codedError('HOST_CALL_INVALID', 'host call method is invalid');
  }
  const payload = params === undefined ? {} : params;
  const controller = new AbortController();
  const bridgeTimeout = Number.isFinite(timeoutMs) && timeoutMs > 0 ? Math.min(600000, timeoutMs) : 8000;
  const timer = setTimeout(() => controller.abort(), bridgeTimeout);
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
      const isClass = /^class(?:\s|\{)/.test(Function.prototype.toString.call(root));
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
    if (CORDIS_SERVICES.has(service) && !PLUGIN_OVERRIDABLE_SERVICES.has(service)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service name is reserved: ${service}`);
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
  const sharedStorageHub = getDshStorageHub();
  try {
    Object.defineProperties(storage, {
      backend: { value: sharedStorageHub.backend, enumerable: true, configurable: true },
      mount: { value: (form, facility) => sharedStorageHub.mount(form, facility), enumerable: true, configurable: true },
      form: { value: (form) => sharedStorageHub.form(form), enumerable: true, configurable: true },
      domain: { get() { return sharedStorageHub.form('domain'); }, enumerable: true, configurable: true },
    });
  } catch {}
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
      const cloneValidatedConfig = (value, seen = new WeakSet()) => {
        if (!value || typeof value !== 'object') return value;
        if (typeof value.get === 'function' && Symbol.for('cosmokit.volatile.write') in value) return value;
        if (seen.has(value)) return value;
        seen.add(value);
        if (Array.isArray(value)) return value.map((item) => cloneValidatedConfig(item, seen));
        const out = {};
        for (const [key, child] of Object.entries(value)) out[key] = cloneValidatedConfig(child, seen);
        return out;
      };
      config = cloneValidatedConfig(validated.value);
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
          if (tools.size >= PLUGIN_TOOL_LIMIT) throw codedError('PLUGIN_TOOL_LIMIT', 'too many tools');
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
        include(registry) {
          if (!registry || typeof registry !== 'object') throw codedError('PLUGIN_TOOL_INVALID', 'tool include expects a registry');
          if (!Array.isArray(node.includedToolRegistries)) node.includedToolRegistries = [];
          node.includedToolRegistries.push(registry);
          return () => {
            const index = node.includedToolRegistries.indexOf(registry);
            if (index >= 0) node.includedToolRegistries.splice(index, 1);
          };
        },
        setRoot(root) {
          if (!root || typeof root !== 'object') throw codedError('PLUGIN_TOOL_INVALID', 'tool root must be a registry');
          const previous = node.toolRoot || null;
          node.toolRoot = root;
          return () => { if (node.toolRoot === root) node.toolRoot = previous; };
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
          const exec = { ...request, name, arguments: args, signal, deferContext() {}, concludeTurn() {} };
          try {
            const value = await tool.execute(args, exec);
            const result = normalizeResult(tool, value, args);
            try { node.ctx.emit('tools/result', exec, result); } catch (eventError) { console.warn(`[eta-sidecar:${meta.id}] tools/result listener failed`, String(eventError)); }
            return result;
          } catch (error) {
            const message = String(error && error.message ? error.message : error);
            const result = { isError: true, error: { message, info: { name: error && error.name ? error.name : 'Error', code: error && error.code ? error.code : 'TOOL_FAILED' } }, content: [{ type: 'text', text: message }] };
            try { node.ctx.emit('tools/result', exec, result); } catch {}
            return result;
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
          const textFn = section && typeof section.text === 'function' ? section.text : null;
          if (!section || typeof section !== 'object' || (typeof section.text !== 'string' && !textFn)) {
            throw codedError('PLUGIN_PROMPT_INVALID', 'systemPrompt.section requires text');
          }
          if (promptSections.length >= 24) throw codedError('PLUGIN_PROMPT_LIMIT', 'too many prompt sections');
          let resolvedText = typeof section.text === 'string' ? section.text : '';
          if (textFn) {
            try { const value = textFn({}); if (typeof value === 'string') resolvedText = value; } catch {}
          }
          const entry = {
            name: typeof section.name === 'string' ? section.name.slice(0, 80) : node.meta.name || meta.id,
            order: Number.isFinite(Number(section.order)) ? Number(section.order) : 0,
            text: resolvedText.slice(0, 8000),
            textFn,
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
        context(section) { return this.section(section); },
        getSectionOrder(name) {
          const orders = {
            HARNESS_IDENTITY: -1000, DEPLOYMENT_PERSONA_PREFIX: 0, BEHAVIOR_PROGRESS_UPDATES: 100, PLAN_POLICY: 500,
            TEAM_POLICY: 600, PTC_ONLY: 800, FILE_REFERENCE: 900, TOOL_BASH: 1000, TOOL_PWSH: 1010, TOOL_READ: 1100,
            TOOL_WRITE: 1200, TOOL_EDIT: 1300, TOOL_APPLY_PATCH: 1350, TOOL_GLOB: 1400, TOOL_GREP: 1500,
            TOOL_JOBS: 1600, TOOL_PTY: 1700, TOOL_PTY_PANEL: 1710, TOOL_WEB_SEARCH: 2000, TOOL_WEB_FETCH: 2100,
            TOOL_LSP: 2200, TOOL_SESSION_QUERY: 2300, TOOL_GOAL: 2400, TOOL_SCHEDULE: 2500, TOOL_SUBAGENT: 2800,
            TOOL_REPORT: 2900, TOOL_COMPUTER_USE: 3000, MCP_SERVERS: 3100, TOOLS_SDK: 5000,
            DELIVERABLE_FILE_REFERENCES: 9000, HARNESS_SOURCE: 10000, WEB_SURFACE: 10100, DEPLOYMENT_PERSONA_SUFFIX: 10200,
          };
          return orders[name];
        },
        getContextOrder(name) {
          const orders = {
            WORKING_DIRECTORY: 100, OTHER_DIRECTORIES: 105, SANDBOX_POLICY: 110, APPROVAL_POLICY: 115,
            SUBAGENT_DELEGATION: 120, HARNESS_SOURCE: 200, WEB_SURFACE: 210, PLUGIN_CLIS: 220,
          };
          return orders[name];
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
          const renderedSections = promptSections.slice().sort((a, b) => a.order - b.order).map((section) => {
            let text = section.text;
            if (section.textFn) {
              try { const value = section.textFn(context || {}); text = typeof value === 'string' ? value : ''; } catch { text = ''; }
            }
            return { name: section.name, order: section.order, text: String(text || '').slice(0, 8000) };
          });
          return {
            sections: renderedSections,
            tools: schemas,
            variables,
          };
        },
        renderPrompt(assembly) {
          if (!assembly || !Array.isArray(assembly.sections)) return '';
          return assembly.sections.map((section) => String(section.text || '')).filter(Boolean).join('\\n\\n');
        },
      };
    }
    return node.builtinFacades.systemPrompt;
  }

  function getNodeHostServices(node) {
    if (!node.hostServices) {
      node.hostServices = createHostServiceAdapters(meta, pluginHostStore, (disposer) => {
        if (typeof disposer === 'function') node.disposers.push(disposer);
      }, getNodeToolsFacade(node));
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
    } else if (PLUGIN_OVERRIDABLE_SERVICES.has(name) && provided.has(name)) {
      value = provided.get(name);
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
    } else if (['sessions', 'agents', 'subagents', 'skills', 'attachments', 'connectors', 'sessionProjections', 'commands', 'workingDirectory', 'userInteraction', 'userQuestions', 'settings', 'tokenMeter', 'bash', 'bashEnv', 'fs', 'compact', 'jobs', 'tasks', 'subprocess', 'web', 'workspaceRegistry', 'sessionQuery', 'sessionController', 'pty', 'terminals', 'goals', 'agentTeams', 'llm', 'credentials', 'remote.credentials', 'locale', 'slots', 'webServer', 'connection', 'remote', 'remote.commands', 'dshGo', 'storageDomain', 'invariants', 'commandUi', 'approval', 'permissionPresets', 'sandboxPolicy', 'compaction', 'sessionTitle', 'typert', 'configForms', 'configEditor', 'cmdlineArgs', 'workspaces', 'mcpManager', 'pluginManager', 'storage', 'sessionPersistence', 'settingsSchema', 'resources', 'modules', 'loader', 'shell', 'timer', 'std:timer', 'workspaceController', 'settingsController', 'credentialsController', 'agentPresets', 'sessionData', 'deepseekAuth', 'connection.authentication', 'connection:authentication', 'agentDefaultModel'].includes(name)) {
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
    let resolveAwait;
    let rejectAwait;
    let settled = false;
    const abortController = new AbortController();
    const promise = new Promise((resolve, reject) => { resolveFn = resolve; rejectFn = reject; });
    promise.catch(() => {});
    const awaitPromise = new Promise((resolve, reject) => { resolveAwait = resolve; rejectAwait = reject; });
    awaitPromise.catch(() => {});
    let fiber;
    const makeView = () => ({
      ctx: node.ctx,
      config: node.config,
      dispose: fiber.dispose,
      await: () => awaitPromise,
      get name() { return fiber.name; },
      get status() { return fiber.status; },
      fiber,
    });
    fiber = {
      name: node.meta.name,
      uid: node.meta.id || node.meta.name || 'plugin',
      config: node.config,
      ctx: node.ctx,
      status: 'pending',
      state: 0,
      inject: {},
      parent: null,
      fiber: null,
      get signal() { return abortController.signal; },
      assertActive() { if (fiber.uid === null || fiber.state === 4 || fiber.state === 5) throw codedError('INACTIVE_EFFECT', 'fiber is not active'); },
      dispose: async () => {
        try { abortController.abort(); } catch {}
        disposeNode(node);
        fiber.state = 4;
        fiber.status = 'disposed';
        if (!settled) {
          settled = true;
          rejectFn(codedError('PLUGIN_DISPOSED', 'plugin fiber disposed'));
        }
        resolveAwait(makeView());
      },
      await: () => awaitPromise,
      then(onFulfilled, onRejected) { return awaitPromise.then(onFulfilled, onRejected); },
      catch(onRejected) { return awaitPromise.catch(onRejected); },
      finally(onFinally) { return awaitPromise.finally(onFinally); },
      _markPending: () => { resolveAwait(makeView()); },
      _resolve: () => {
        if (settled) return;
        settled = true;
        fiber.status = 'active';
        fiber.state = 2;
        resolveAwait(makeView());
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
        fiber.state = 5;
        rejectAwait(error);
        rejectFn(error);
      },
    };
    fiber.fiber = fiber;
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
    if (process.env.ETA_DEBUG_STACK === '1') console.warn('[nested] enter', meta.id, target && target.name, 'satisfied=', depsSatisfied);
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
        if (node.fiber) node.fiber._markPending();
        return;
      }
    }
    try {
      if (process.env.ETA_DEBUG_STACK === '1') console.warn('[nested] apply-call', meta.id, target && target.name);
      await applyFn(node.ctx, node.config);
      if (process.env.ETA_DEBUG_STACK === '1') console.warn('[nested] apply-returned', meta.id, target && target.name);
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
      if (process.env.ETA_DEBUG_STACK === '1' && error && error.stack) console.warn('[eta-debug-stack-orig] ' + String(error.stack).split('\n').slice(0, 8).join(' | ').slice(0, 1400));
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
      get store() {
        const store = {};
        const ownerFiber = node.fiber || rootNode.fiber;
        const names = new Set(CORDIS_SERVICES);
        for (const key of provided.keys()) names.add(key);
        for (const key of serviceValues.keys()) names.add(key);
        const ownerByKey = new Map();
        const visitOwners = (current) => {
          if (!current) return;
          if (current.fiber) for (const record of current.providedRecords) ownerByKey.set(record.key, current.fiber);
          for (const child of current.children) visitOwners(child);
        };
        visitOwners(rootNode);
        for (const name of names) {
          if (!isAllowedService(name) || !canResolveServiceForNode(node, name)) continue;
          store[Symbol.for(`eta.service.${name}`)] = { name, fiber: ownerByKey.get(serviceKeyForNode(node, name)) || ownerFiber };
        }
        return store;
      },
      get(name, _strict) {
        if (!isAllowedService(name)) return undefined;
        const resolved = resolveServiceForNode(node, name, { strict: false });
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
      values() {
        const fibers = [];
        const visit = (current) => {
          if (!current) return;
          if (current.fiber) fibers.push(current.fiber);
          for (const child of current.children) visit(child);
        };
        visit(rootNode);
        return [{ fibers }];
      },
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
      get(name) { if (typeof name !== 'string') return undefined; const resolved = resolveServiceForNode(node, name, { strict: false }); return resolved.found ? resolved.value : undefined; },
      has(name) { return typeof name === 'string' && resolveServiceForNode(node, name, { strict: false }).found; },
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
        queueMicrotask(() => { if (!node.disposed) executeInject(node, required, optional, callback, available, false); });
        return node.ctx;
      },
      provide(service, value) {
        if (!isAllowedService(service)) throw codedError('PLUGIN_SERVICE_UNDECLARED', `invalid service name: ${String(service)}`);
        if (CORDIS_SERVICES.has(service) && !PLUGIN_OVERRIDABLE_SERVICES.has(service)) throw codedError('PLUGIN_SERVICE_DUPLICATE', `service name is reserved: ${service}`);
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
      get(service) { return resolveServiceForNode(node, service, { strict: false }).value; },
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
          const isClass = /^class(?:\s|\{)/.test(Function.prototype.toString.call(target));
          if (isClass) applyFn = (pluginCtx, pluginConfig) => new target(pluginCtx, pluginConfig);
          else if (typeof target.setup === 'function') applyFn = target.setup.bind(target);
          else applyFn = target.bind(target);
        } else if (target && typeof target.apply === 'function') {
          applyFn = target.apply.bind(target);
        } else if (target && typeof target.setup === 'function') {
          applyFn = target.setup.bind(target);
        }
        if (!applyFn) throw codedError('PLUGIN_ENTRY_INVALID', 'ctx.plugin requires a function or module with apply/setup');
        const childConfig = clonePluginConfig(nestedConfig === undefined ? config : (nestedConfig === null ? {} : nestedConfig));
        const childNode = createNode(node, {
          meta: { name: (target && typeof target.name === 'string' && target.name) ? target.name : node.meta.name },
          config: childConfig,
        });
        const fiber = createFiberObject(childNode);
        const nestedInject = cordisInjectSpec(target);
        fiber.inject = Object.fromEntries([...nestedInject.required, ...nestedInject.optional].map((name) => [name, null]));
        fiber.parent = node.fiber || rootNode.fiber || fiber;
        childNode.fiber = fiber;
        if (process.env.ETA_DEBUG_STACK === '1') console.warn('[nested] launch', meta.id, target && target.name, 'inject=', JSON.stringify(nestedInject));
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
        const cleanups = [];
        const result = callback();
        if (result && typeof result.next === 'function') {
          let step = result.next();
          while (!step.done) {
            if (typeof step.value === 'function') cleanups.push(step.value);
            else if (step.value && typeof step.value.then === 'function') cleanups.push(() => step.value);
            step = result.next();
          }
          if (typeof step.value === 'function') cleanups.push(step.value);
        } else if (typeof result === 'function') {
          cleanups.push(result);
        } else if (result && typeof result.then === 'function') {
          cleanups.push(() => result);
        }
        let active = true;
        const runCleanups = () => {
          for (let index = cleanups.length - 1; index >= 0; index -= 1) {
            try {
              const value = cleanups[index]();
              if (value && typeof value.catch === 'function') value.catch((error) => console.warn(`[eta-sidecar:${meta.id}] effect cleanup failed`, String(error)));
            } catch (error) { console.warn(`[eta-sidecar:${meta.id}] effect cleanup failed`, String(error)); }
          }
        };
        const cleanup = () => {
          if (!active) return;
          active = false;
          runCleanups();
        };
        if (cleanups.length > 0) node.disposers.push(cleanup);
        return () => {
          if (!active) return undefined;
          cleanup();
          const index = node.disposers.indexOf(cleanup);
          if (index >= 0) node.disposers.splice(index, 1);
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
        if (prop === 'storage') {
          if (node.injectedValues.has('storage')) return node.injectedValues.get('storage');
          if (provided.has('storage')) return provided.get('storage');
        }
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
  rootFiber.parent = rootFiber;
  rootFiber.inject = Object.fromEntries([...moduleInject.required, ...moduleInject.optional].map((name) => [name, null]));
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
    const __dbg = process.env.ETA_DEBUG_STACK === '1';
    await withTimeout(Promise.resolve().then(() => { if (__dbg) console.warn('[setup-trace]', meta.id, 'apply-start'); return apply(rootNode.ctx, config); }).then(async () => {
      if (__dbg) console.warn('[setup-trace]', meta.id, 'apply-done pending=', rootNode.pendingTasks.length, 'ready=', rootNode.readyHandlers.length);
      for (const handler of rootNode.readyHandlers.slice()) await Promise.resolve().then(() => handler());
      while (rootNode.pendingTasks.length > 0) {
        const tasks = rootNode.pendingTasks.splice(0);
        if (__dbg) console.warn('[setup-trace]', meta.id, 'await pending', tasks.length);
        await Promise.all(tasks);
      }
      if (__dbg) console.warn('[setup-trace]', meta.id, 'all-done');
    }), meta.timeoutMs, 'PLUGIN_SETUP_TIMEOUT');
  } catch (error) {
    if (process.env.ETA_DEBUG_STACK === '1' && error && error.stack) console.warn('[plugin setup raw]', String(error.stack).split('\n').slice(0, 8).join(' | '));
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

const DSH_TOOLS_SHIM_ESM = "\nfunction etaDshPlain(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }\nfunction etaDshCopyAnnotations(spec, out) {\n  for (const key of ['description', 'title', 'default', 'examples']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshConvertParamMap(map, path) {\n  if (!etaDshPlain(map)) throw new Error(path + ' must be an object');\n  const properties = {};\n  const required = [];\n  for (const key of Object.keys(map)) {\n    const prop = map[key];\n    if (!etaDshPlain(prop)) throw new Error(path + '.' + key + ' must be an object');\n    const copy = Object.assign({}, prop);\n    const isRequired = copy.required === true;\n    delete copy.required;\n    properties[key] = etaDshConvertValue(copy, path + '.' + key);\n    if (isRequired) required.push(key);\n  }\n  const out = { type: 'object', properties };\n  if (required.length > 0) out.required = required;\n  out.additionalProperties = true;\n  return out;\n}\nfunction etaDshConvertValue(spec, path) {\n  if (!etaDshPlain(spec)) throw new Error(path + ' must be a schema object');\n  if (Array.isArray(spec.oneOf)) {\n    if (spec.oneOf.length < 2) throw new Error(path + '.oneOf requires at least two branches');\n    return etaDshCopyAnnotations(spec, { oneOf: spec.oneOf.map((branch, index) => etaDshConvertValue(branch, path + '.oneOf[' + index + ']')) });\n  }\n  let type = spec.type;\n  if (type === 'natural') type = 'integer';\n  if (type === 'float') type = 'number';\n  if (type === undefined || type === 'json') return etaDshCopyAnnotations(spec, {});\n  const out = etaDshCopyAnnotations(spec, { type });\n  if (type === 'object') {\n    const converted = spec.properties ? etaDshConvertParamMap(spec.properties, path + '.properties') : { type: 'object', properties: {}, additionalProperties: true };\n    out.properties = converted.properties;\n    if (converted.required) out.required = converted.required;\n    out.additionalProperties = spec.additionalProperties === false ? false : true;\n    return out;\n  }\n  if (type === 'array') {\n    if (spec.items !== undefined) out.items = etaDshConvertValue(spec.items, path + '[]');\n    return out;\n  }\n  for (const key of ['enum', 'const', 'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'minLength', 'maxLength', 'pattern', 'format', 'minItems', 'maxItems', 'uniqueItems']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshIsObjectJsonSchema(spec) {\n  return etaDshPlain(spec) && spec.type === 'object' && etaDshPlain(spec.properties) && !Object.prototype.hasOwnProperty.call(spec, 'requiredPerProperty');\n}\nfunction parameterSchemaSpecToJsonSchema(spec) {\n  if (spec === undefined || spec === null) return { type: 'object', properties: {}, additionalProperties: true };\n  if (!etaDshPlain(spec)) throw new Error('parameters must be an object');\n  if (etaDshIsObjectJsonSchema(spec)) return JSON.parse(JSON.stringify(spec));\n  return etaDshConvertParamMap(spec, 'parameters');\n}\nfunction valueSchemaSpecToJsonSchema(spec) {\n  return etaDshConvertValue(spec === undefined ? { type: 'json' } : spec, 'schema');\n}\nfunction assertSupportedJsonSchema(schema) {\n  if (!etaDshPlain(schema)) throw new Error('JSON schema must be an object');\n  return schema;\n}\nfunction assertObjectJsonSchema(schema) {\n  assertSupportedJsonSchema(schema);\n  if (schema.type !== 'object') throw new Error('JSON schema must be an object root');\n  return schema;\n}\nfunction etaDshJsonEqual(a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch { return a === b; } }\nfunction etaDshCheckType(type, value) {\n  if (type === 'string') return typeof value === 'string';\n  if (type === 'number') return typeof value === 'number' && Number.isFinite(value);\n  if (type === 'integer') return typeof value === 'number' && Number.isInteger(value);\n  if (type === 'boolean') return typeof value === 'boolean';\n  if (type === 'null') return value === null;\n  if (type === 'array') return Array.isArray(value);\n  if (type === 'object') return etaDshPlain(value);\n  return true;\n}\nfunction validateJsonSchemaValue(schema, value, path) {\n  const base = path === undefined ? '' : String(path);\n  const violations = [];\n  if (!etaDshPlain(schema)) return violations;\n  if (Array.isArray(schema.oneOf)) {\n    const matched = schema.oneOf.some((branch) => validateJsonSchemaValue(branch, value, base).length === 0);\n    if (!matched) violations.push((base || '$') + ': must match exactly one schema branch');\n    return violations;\n  }\n  if (Object.prototype.hasOwnProperty.call(schema, 'const') && !etaDshJsonEqual(value, schema.const)) {\n    violations.push((base || '$') + ': must equal declared const');\n  }\n  if (Array.isArray(schema.enum) && !schema.enum.some((item) => etaDshJsonEqual(value, item))) {\n    violations.push((base || '$') + ': must be one of the declared enum values');\n  }\n  if (typeof schema.type === 'string' && !etaDshCheckType(schema.type, value)) {\n    violations.push((base || '$') + ': expected ' + schema.type);\n    return violations;\n  }\n  if (typeof value === 'string') {\n    if (typeof schema.minLength === 'number' && value.length < schema.minLength) violations.push((base || '$') + ': string too short');\n    if (typeof schema.maxLength === 'number' && value.length > schema.maxLength) violations.push((base || '$') + ': string too long');\n    if (typeof schema.pattern === 'string') {\n      try { if (!(new RegExp(schema.pattern)).test(value)) violations.push((base || '$') + ': string does not match pattern'); } catch {}\n    }\n  }\n  if (typeof value === 'number') {\n    if (typeof schema.minimum === 'number' && value < schema.minimum) violations.push((base || '$') + ': number below minimum');\n    if (typeof schema.maximum === 'number' && value > schema.maximum) violations.push((base || '$') + ': number above maximum');\n  }\n  if (Array.isArray(value)) {\n    if (typeof schema.minItems === 'number' && value.length < schema.minItems) violations.push((base || '$') + ': array too short');\n    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) violations.push((base || '$') + ': array too long');\n    if (schema.items) value.forEach((item, index) => violations.push(...validateJsonSchemaValue(schema.items, item, (base || '$') + '[' + index + ']')));\n  }\n  if (etaDshPlain(value)) {\n    if (Array.isArray(schema.required)) {\n      for (const key of schema.required) if (!Object.prototype.hasOwnProperty.call(value, key)) violations.push((base ? base + '.' : '') + key + ': is required');\n    }\n    const props = etaDshPlain(schema.properties) ? schema.properties : {};\n    for (const key of Object.keys(value)) {\n      if (Object.prototype.hasOwnProperty.call(props, key)) {\n        violations.push(...validateJsonSchemaValue(props[key], value[key], base ? base + '.' + key : key));\n      } else if (schema.additionalProperties === false) {\n        violations.push((base ? base + '.' : '') + key + ': additional property is not allowed');\n      }\n    }\n  }\n  return violations;\n}\nfunction validateArgs(spec, args) {\n  return validateJsonSchemaValue(parameterSchemaSpecToJsonSchema(spec), args, '');\n}\nclass ToolArgsError extends Error {\n  constructor(violations) {\n    super('invalid arguments: ' + (Array.isArray(violations) ? violations.join('; ') : String(violations)));\n    this.name = 'ToolArgsError';\n    this.code = 'INVALID_ARGS';\n    this.violations = Array.isArray(violations) ? violations : [];\n  }\n}\nfunction defineTool(options) {\n  if (!etaDshPlain(options)) throw new TypeError('defineTool expects an object');\n  if (typeof options.name !== 'string' || !options.name.trim()) throw new TypeError('defineTool requires a non-empty name');\n  if (options.timeoutMs !== undefined && (!Number.isFinite(options.timeoutMs) || options.timeoutMs <= 0)) throw new Error('defineTool(' + options.name + '): timeoutMs must be a positive finite number');\n  const executeFn = typeof options.execute === 'function' ? options.execute : (typeof options.handler === 'function' ? options.handler : null);\n  if (!executeFn) throw new TypeError('defineTool(' + options.name + '): execute must be a function');\n  let outputSpec = options.output;\n  let outputSchema;\n  let render;\n  if (etaDshPlain(outputSpec) && outputSpec.schema !== undefined) {\n    outputSchema = etaDshConvertValue(outputSpec.schema, 'output.schema');\n    render = typeof outputSpec.render === 'function' ? outputSpec.render : function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  } else {\n    outputSchema = {};\n    render = function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  }\n  const parameters = parameterSchemaSpecToJsonSchema(options.parameters === undefined || options.parameters === null ? {} : options.parameters);\n  const tool = {\n    name: options.name,\n    description: typeof options.description === 'string' ? options.description : '',\n    parameters,\n    output: { schema: outputSchema, render },\n    async execute(args, exec) {\n      const violations = validateJsonSchemaValue(parameters, args, '');\n      if (violations.length > 0) throw new ToolArgsError(violations);\n      return executeFn(args, exec);\n    },\n  };\n  if (options.timeoutMs !== undefined) tool.timeoutMs = options.timeoutMs;\n  if (typeof options.finalizeContent === 'function') tool.finalizeContent = options.finalizeContent;\n  if (typeof options.presentCall === 'function') tool.presentCall = options.presentCall;\n  if (typeof options.presentResult === 'function') tool.presentResult = options.presentResult;\n  if (typeof options.isConcurrencySafe === 'function') tool.isConcurrencySafe = options.isConcurrencySafe;\n  if (etaDshPlain(outputSpec) && typeof outputSpec.presentationMeta === 'function') tool.output.presentationMeta = outputSpec.presentationMeta;\n  return tool;\n}\nfunction registerTool(options) { return defineTool(options); }\nfunction tool(options) { return defineTool(options); }\nfunction jsonSchemaToTs() { return ''; }\nfunction jsonSchemaToPy() { return ''; }\nfunction renderToolsSdk() { return ''; }\nfunction renderToolsSdkPy() { return ''; }\nclass JsonSchemaError extends Error { constructor(message) { super(message || 'invalid JSON schema'); this.name = 'JsonSchemaError'; } }\nclass CodeRunFailedError extends Error { constructor(message) { super(message || 'code run failed'); this.name = 'CodeRunFailedError'; this.code = 'CODE_RUN_FAILED'; } }\nconst RUN_CODE_NAME = 'run_code';\nconst TOOL_ABORTED = 'ABORTED';\nconst TOOL_ABORTED_BEFORE_DISPATCH = 'ABORTED_BEFORE_DISPATCH';\nconst TOOL_REGISTRY_SCHEDULER = Symbol.for('eta.dsh.tools.scheduler');\nfunction defineContentToolFixture(options) { return options && options.tool ? options.tool : defineTool(options); }\n\nexport { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs, validateJsonSchemaValue, assertSupportedJsonSchema, assertObjectJsonSchema, ToolArgsError, JsonSchemaError, CodeRunFailedError, RUN_CODE_NAME, TOOL_ABORTED, TOOL_ABORTED_BEFORE_DISPATCH, TOOL_REGISTRY_SCHEDULER, jsonSchemaToTs, jsonSchemaToPy, renderToolsSdk, renderToolsSdkPy, defineContentToolFixture };\nexport default { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs };\n\n\nfunction isPlainJsonRecord(value) { return etaDshPlain(value) && Object.getPrototypeOf(value) === Object.prototype; }\nfunction isPlainJsonArray(value) { return Array.isArray(value); }\nfunction isJsonSchemaRecord(value) { return etaDshPlain(value) && (typeof value.type === 'string' || Array.isArray(value.oneOf) || Array.isArray(value.anyOf) || typeof value.properties === 'object'); }\nclass ToolCompositionError extends Error { constructor(message) { super(message || 'tool composition error'); this.name = 'ToolCompositionError'; this.code = 'INVALID_TOOL_COMPOSITION'; } }\nclass HostUnsupportedError extends Error { constructor(toolName, host) { super('tool \"' + toolName + '\" runs only on the local host, but this call targets host \"' + host + '\"'); this.name = 'HostUnsupportedError'; this.code = 'HOST_UNSUPPORTED'; this.toolName = toolName; this.host = host; } }\nclass HostUnavailableError extends Error { constructor(host) { super('host \"' + host + '\" is unavailable: no execution host registry is loaded'); this.name = 'HostUnavailableError'; this.code = 'HOST_UNAVAILABLE'; this.host = host; } }\nclass ToolNotFoundError extends Error { constructor(toolName, callable) { super('unknown tool \"' + toolName + '\"' + (callable && callable.length ? '; tools you can call directly: ' + callable.join(', ') : '')); this.name = 'ToolNotFoundError'; this.code = 'UNKNOWN_TOOL'; this.toolName = toolName; } }\nclass ToolContextUnavailableError extends Error { constructor(message, options) { super(message || 'tool context is unavailable', options); this.name = 'ToolContextUnavailableError'; this.code = 'TOOL_CONTEXT_UNAVAILABLE'; } }\nclass ToolOutputError extends Error { constructor(toolName, violations) { super('tool \"' + toolName + '\" returned invalid output: ' + (violations || []).join('; ')); this.name = 'ToolOutputError'; this.code = 'INVALID_TOOL_OUTPUT'; this.toolName = toolName; this.violations = violations || []; } }\nclass ToolBatchExecutionError extends Error { constructor(cause, partial) { super('Tool batch execution failed', { cause }); this.name = 'ToolBatchExecutionError'; this.partial = partial || { results: [] }; } }\nclass ToolRegistryUnavailableError extends Error { constructor() { super('The selected tool registry is unavailable. Load a native or PTC tool registry in this composition before running the agent.'); this.name = 'ToolRegistryUnavailableError'; this.code = 'TOOL_REGISTRY_UNAVAILABLE'; } }\nfunction projectToolSchema(definition, detach) {\n  const def = definition && definition.tool ? definition.tool : definition || {};\n  const schema = { name: def.name, description: def.description || '', parameters: parameterSchemaSpecToJsonSchema(def.parameters || {}) };\n  if (def.deferLoading !== undefined) schema.deferLoading = !!def.deferLoading;\n  if (def.guidance !== undefined) schema.guidance = def.guidance;\n  return detach === false ? schema : JSON.parse(JSON.stringify(schema));\n}\nfunction isToolDefinition(value) { return !!value && typeof value === 'object' && typeof value.name === 'string' && typeof value.execute === 'function'; }\nfunction validateDefinition(def) {\n  if (!def || typeof def !== 'object') throw new ToolCompositionError('tool definition must be an object');\n  if (typeof def.name !== 'string' || !/^[A-Za-z0-9_.:/-]{1,80}$/.test(def.name)) throw new ToolCompositionError('invalid tool name: ' + String(def.name));\n  if (typeof def.description !== 'string') throw new ToolCompositionError('tool ' + def.name + ' requires a description');\n  if (typeof def.execute !== 'function') throw new ToolCompositionError('tool ' + def.name + ' requires an execute function');\n  return def;\n}\nconst ToolRegistryUnavailable = ToolRegistryUnavailableError;\nclass ToolsService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'tools'; }\n  register(tool) { return this.ctx.tools.register(tool); }\n  get(name) { return this.ctx.tools.get(name); }\n  has(name) { return this.ctx.tools.has(name); }\n  list() { return this.ctx.tools.list(); }\n  schemas() { return this.ctx.tools.schemas(); }\n  guard(fn) { return this.ctx.tools.guard(fn); }\n  execute(call) { return this.ctx.tools.execute(call); }\n}\nToolsService.Config = {};\nconst ToolRuntime = ToolsService;\n\nexport { isPlainJsonRecord, isPlainJsonArray, isJsonSchemaRecord, ToolCompositionError, HostUnsupportedError, HostUnavailableError, ToolNotFoundError, ToolContextUnavailableError, ToolOutputError, ToolBatchExecutionError, ToolRegistryUnavailableError, ToolRegistryUnavailable, projectToolSchema, isToolDefinition, validateDefinition, ToolsService, ToolRuntime };\n";
const DSH_TOOLS_SHIM_CJS = "'use strict';\n\nfunction etaDshPlain(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }\nfunction etaDshCopyAnnotations(spec, out) {\n  for (const key of ['description', 'title', 'default', 'examples']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshConvertParamMap(map, path) {\n  if (!etaDshPlain(map)) throw new Error(path + ' must be an object');\n  const properties = {};\n  const required = [];\n  for (const key of Object.keys(map)) {\n    const prop = map[key];\n    if (!etaDshPlain(prop)) throw new Error(path + '.' + key + ' must be an object');\n    const copy = Object.assign({}, prop);\n    const isRequired = copy.required === true;\n    delete copy.required;\n    properties[key] = etaDshConvertValue(copy, path + '.' + key);\n    if (isRequired) required.push(key);\n  }\n  const out = { type: 'object', properties };\n  if (required.length > 0) out.required = required;\n  out.additionalProperties = true;\n  return out;\n}\nfunction etaDshConvertValue(spec, path) {\n  if (!etaDshPlain(spec)) throw new Error(path + ' must be a schema object');\n  if (Array.isArray(spec.oneOf)) {\n    if (spec.oneOf.length < 2) throw new Error(path + '.oneOf requires at least two branches');\n    return etaDshCopyAnnotations(spec, { oneOf: spec.oneOf.map((branch, index) => etaDshConvertValue(branch, path + '.oneOf[' + index + ']')) });\n  }\n  let type = spec.type;\n  if (type === 'natural') type = 'integer';\n  if (type === 'float') type = 'number';\n  if (type === undefined || type === 'json') return etaDshCopyAnnotations(spec, {});\n  const out = etaDshCopyAnnotations(spec, { type });\n  if (type === 'object') {\n    const converted = spec.properties ? etaDshConvertParamMap(spec.properties, path + '.properties') : { type: 'object', properties: {}, additionalProperties: true };\n    out.properties = converted.properties;\n    if (converted.required) out.required = converted.required;\n    out.additionalProperties = spec.additionalProperties === false ? false : true;\n    return out;\n  }\n  if (type === 'array') {\n    if (spec.items !== undefined) out.items = etaDshConvertValue(spec.items, path + '[]');\n    return out;\n  }\n  for (const key of ['enum', 'const', 'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'minLength', 'maxLength', 'pattern', 'format', 'minItems', 'maxItems', 'uniqueItems']) {\n    if (Object.prototype.hasOwnProperty.call(spec, key)) out[key] = spec[key];\n  }\n  return out;\n}\nfunction etaDshIsObjectJsonSchema(spec) {\n  return etaDshPlain(spec) && spec.type === 'object' && etaDshPlain(spec.properties) && !Object.prototype.hasOwnProperty.call(spec, 'requiredPerProperty');\n}\nfunction parameterSchemaSpecToJsonSchema(spec) {\n  if (spec === undefined || spec === null) return { type: 'object', properties: {}, additionalProperties: true };\n  if (!etaDshPlain(spec)) throw new Error('parameters must be an object');\n  if (etaDshIsObjectJsonSchema(spec)) return JSON.parse(JSON.stringify(spec));\n  return etaDshConvertParamMap(spec, 'parameters');\n}\nfunction valueSchemaSpecToJsonSchema(spec) {\n  return etaDshConvertValue(spec === undefined ? { type: 'json' } : spec, 'schema');\n}\nfunction assertSupportedJsonSchema(schema) {\n  if (!etaDshPlain(schema)) throw new Error('JSON schema must be an object');\n  return schema;\n}\nfunction assertObjectJsonSchema(schema) {\n  assertSupportedJsonSchema(schema);\n  if (schema.type !== 'object') throw new Error('JSON schema must be an object root');\n  return schema;\n}\nfunction etaDshJsonEqual(a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch { return a === b; } }\nfunction etaDshCheckType(type, value) {\n  if (type === 'string') return typeof value === 'string';\n  if (type === 'number') return typeof value === 'number' && Number.isFinite(value);\n  if (type === 'integer') return typeof value === 'number' && Number.isInteger(value);\n  if (type === 'boolean') return typeof value === 'boolean';\n  if (type === 'null') return value === null;\n  if (type === 'array') return Array.isArray(value);\n  if (type === 'object') return etaDshPlain(value);\n  return true;\n}\nfunction validateJsonSchemaValue(schema, value, path) {\n  const base = path === undefined ? '' : String(path);\n  const violations = [];\n  if (!etaDshPlain(schema)) return violations;\n  if (Array.isArray(schema.oneOf)) {\n    const matched = schema.oneOf.some((branch) => validateJsonSchemaValue(branch, value, base).length === 0);\n    if (!matched) violations.push((base || '$') + ': must match exactly one schema branch');\n    return violations;\n  }\n  if (Object.prototype.hasOwnProperty.call(schema, 'const') && !etaDshJsonEqual(value, schema.const)) {\n    violations.push((base || '$') + ': must equal declared const');\n  }\n  if (Array.isArray(schema.enum) && !schema.enum.some((item) => etaDshJsonEqual(value, item))) {\n    violations.push((base || '$') + ': must be one of the declared enum values');\n  }\n  if (typeof schema.type === 'string' && !etaDshCheckType(schema.type, value)) {\n    violations.push((base || '$') + ': expected ' + schema.type);\n    return violations;\n  }\n  if (typeof value === 'string') {\n    if (typeof schema.minLength === 'number' && value.length < schema.minLength) violations.push((base || '$') + ': string too short');\n    if (typeof schema.maxLength === 'number' && value.length > schema.maxLength) violations.push((base || '$') + ': string too long');\n    if (typeof schema.pattern === 'string') {\n      try { if (!(new RegExp(schema.pattern)).test(value)) violations.push((base || '$') + ': string does not match pattern'); } catch {}\n    }\n  }\n  if (typeof value === 'number') {\n    if (typeof schema.minimum === 'number' && value < schema.minimum) violations.push((base || '$') + ': number below minimum');\n    if (typeof schema.maximum === 'number' && value > schema.maximum) violations.push((base || '$') + ': number above maximum');\n  }\n  if (Array.isArray(value)) {\n    if (typeof schema.minItems === 'number' && value.length < schema.minItems) violations.push((base || '$') + ': array too short');\n    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) violations.push((base || '$') + ': array too long');\n    if (schema.items) value.forEach((item, index) => violations.push(...validateJsonSchemaValue(schema.items, item, (base || '$') + '[' + index + ']')));\n  }\n  if (etaDshPlain(value)) {\n    if (Array.isArray(schema.required)) {\n      for (const key of schema.required) if (!Object.prototype.hasOwnProperty.call(value, key)) violations.push((base ? base + '.' : '') + key + ': is required');\n    }\n    const props = etaDshPlain(schema.properties) ? schema.properties : {};\n    for (const key of Object.keys(value)) {\n      if (Object.prototype.hasOwnProperty.call(props, key)) {\n        violations.push(...validateJsonSchemaValue(props[key], value[key], base ? base + '.' + key : key));\n      } else if (schema.additionalProperties === false) {\n        violations.push((base ? base + '.' : '') + key + ': additional property is not allowed');\n      }\n    }\n  }\n  return violations;\n}\nfunction validateArgs(spec, args) {\n  return validateJsonSchemaValue(parameterSchemaSpecToJsonSchema(spec), args, '');\n}\nclass ToolArgsError extends Error {\n  constructor(violations) {\n    super('invalid arguments: ' + (Array.isArray(violations) ? violations.join('; ') : String(violations)));\n    this.name = 'ToolArgsError';\n    this.code = 'INVALID_ARGS';\n    this.violations = Array.isArray(violations) ? violations : [];\n  }\n}\nfunction defineTool(options) {\n  if (!etaDshPlain(options)) throw new TypeError('defineTool expects an object');\n  if (typeof options.name !== 'string' || !options.name.trim()) throw new TypeError('defineTool requires a non-empty name');\n  if (options.timeoutMs !== undefined && (!Number.isFinite(options.timeoutMs) || options.timeoutMs <= 0)) throw new Error('defineTool(' + options.name + '): timeoutMs must be a positive finite number');\n  const executeFn = typeof options.execute === 'function' ? options.execute : (typeof options.handler === 'function' ? options.handler : null);\n  if (!executeFn) throw new TypeError('defineTool(' + options.name + '): execute must be a function');\n  let outputSpec = options.output;\n  let outputSchema;\n  let render;\n  if (etaDshPlain(outputSpec) && outputSpec.schema !== undefined) {\n    outputSchema = etaDshConvertValue(outputSpec.schema, 'output.schema');\n    render = typeof outputSpec.render === 'function' ? outputSpec.render : function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  } else {\n    outputSchema = {};\n    render = function(_args, value) { return [{ type: 'text', text: typeof value === 'string' ? value : JSON.stringify(value === undefined ? null : value) }]; };\n  }\n  const parameters = parameterSchemaSpecToJsonSchema(options.parameters === undefined || options.parameters === null ? {} : options.parameters);\n  const tool = {\n    name: options.name,\n    description: typeof options.description === 'string' ? options.description : '',\n    parameters,\n    output: { schema: outputSchema, render },\n    async execute(args, exec) {\n      const violations = validateJsonSchemaValue(parameters, args, '');\n      if (violations.length > 0) throw new ToolArgsError(violations);\n      return executeFn(args, exec);\n    },\n  };\n  if (options.timeoutMs !== undefined) tool.timeoutMs = options.timeoutMs;\n  if (typeof options.finalizeContent === 'function') tool.finalizeContent = options.finalizeContent;\n  if (typeof options.presentCall === 'function') tool.presentCall = options.presentCall;\n  if (typeof options.presentResult === 'function') tool.presentResult = options.presentResult;\n  if (typeof options.isConcurrencySafe === 'function') tool.isConcurrencySafe = options.isConcurrencySafe;\n  if (etaDshPlain(outputSpec) && typeof outputSpec.presentationMeta === 'function') tool.output.presentationMeta = outputSpec.presentationMeta;\n  return tool;\n}\nfunction registerTool(options) { return defineTool(options); }\nfunction tool(options) { return defineTool(options); }\nfunction jsonSchemaToTs() { return ''; }\nfunction jsonSchemaToPy() { return ''; }\nfunction renderToolsSdk() { return ''; }\nfunction renderToolsSdkPy() { return ''; }\nclass JsonSchemaError extends Error { constructor(message) { super(message || 'invalid JSON schema'); this.name = 'JsonSchemaError'; } }\nclass CodeRunFailedError extends Error { constructor(message) { super(message || 'code run failed'); this.name = 'CodeRunFailedError'; this.code = 'CODE_RUN_FAILED'; } }\nconst RUN_CODE_NAME = 'run_code';\nconst TOOL_ABORTED = 'ABORTED';\nconst TOOL_ABORTED_BEFORE_DISPATCH = 'ABORTED_BEFORE_DISPATCH';\nconst TOOL_REGISTRY_SCHEDULER = Symbol.for('eta.dsh.tools.scheduler');\nfunction defineContentToolFixture(options) { return options && options.tool ? options.tool : defineTool(options); }\n\nmodule.exports = { defineTool, registerTool, tool, parameterSchemaSpecToJsonSchema, valueSchemaSpecToJsonSchema, validateArgs, validateJsonSchemaValue, assertSupportedJsonSchema, assertObjectJsonSchema, ToolArgsError, JsonSchemaError, CodeRunFailedError, RUN_CODE_NAME, TOOL_ABORTED, TOOL_ABORTED_BEFORE_DISPATCH, TOOL_REGISTRY_SCHEDULER, jsonSchemaToTs, jsonSchemaToPy, renderToolsSdk, renderToolsSdkPy, defineContentToolFixture };\n\n\nfunction isPlainJsonRecord(value) { return etaDshPlain(value) && Object.getPrototypeOf(value) === Object.prototype; }\nfunction isPlainJsonArray(value) { return Array.isArray(value); }\nfunction isJsonSchemaRecord(value) { return etaDshPlain(value) && (typeof value.type === 'string' || Array.isArray(value.oneOf) || Array.isArray(value.anyOf) || typeof value.properties === 'object'); }\nclass ToolCompositionError extends Error { constructor(message) { super(message || 'tool composition error'); this.name = 'ToolCompositionError'; this.code = 'INVALID_TOOL_COMPOSITION'; } }\nclass HostUnsupportedError extends Error { constructor(toolName, host) { super('tool \"' + toolName + '\" runs only on the local host, but this call targets host \"' + host + '\"'); this.name = 'HostUnsupportedError'; this.code = 'HOST_UNSUPPORTED'; this.toolName = toolName; this.host = host; } }\nclass HostUnavailableError extends Error { constructor(host) { super('host \"' + host + '\" is unavailable: no execution host registry is loaded'); this.name = 'HostUnavailableError'; this.code = 'HOST_UNAVAILABLE'; this.host = host; } }\nclass ToolNotFoundError extends Error { constructor(toolName, callable) { super('unknown tool \"' + toolName + '\"' + (callable && callable.length ? '; tools you can call directly: ' + callable.join(', ') : '')); this.name = 'ToolNotFoundError'; this.code = 'UNKNOWN_TOOL'; this.toolName = toolName; } }\nclass ToolContextUnavailableError extends Error { constructor(message, options) { super(message || 'tool context is unavailable', options); this.name = 'ToolContextUnavailableError'; this.code = 'TOOL_CONTEXT_UNAVAILABLE'; } }\nclass ToolOutputError extends Error { constructor(toolName, violations) { super('tool \"' + toolName + '\" returned invalid output: ' + (violations || []).join('; ')); this.name = 'ToolOutputError'; this.code = 'INVALID_TOOL_OUTPUT'; this.toolName = toolName; this.violations = violations || []; } }\nclass ToolBatchExecutionError extends Error { constructor(cause, partial) { super('Tool batch execution failed', { cause }); this.name = 'ToolBatchExecutionError'; this.partial = partial || { results: [] }; } }\nclass ToolRegistryUnavailableError extends Error { constructor() { super('The selected tool registry is unavailable. Load a native or PTC tool registry in this composition before running the agent.'); this.name = 'ToolRegistryUnavailableError'; this.code = 'TOOL_REGISTRY_UNAVAILABLE'; } }\nfunction projectToolSchema(definition, detach) {\n  const def = definition && definition.tool ? definition.tool : definition || {};\n  const schema = { name: def.name, description: def.description || '', parameters: parameterSchemaSpecToJsonSchema(def.parameters || {}) };\n  if (def.deferLoading !== undefined) schema.deferLoading = !!def.deferLoading;\n  if (def.guidance !== undefined) schema.guidance = def.guidance;\n  return detach === false ? schema : JSON.parse(JSON.stringify(schema));\n}\nfunction isToolDefinition(value) { return !!value && typeof value === 'object' && typeof value.name === 'string' && typeof value.execute === 'function'; }\nfunction validateDefinition(def) {\n  if (!def || typeof def !== 'object') throw new ToolCompositionError('tool definition must be an object');\n  if (typeof def.name !== 'string' || !/^[A-Za-z0-9_.:/-]{1,80}$/.test(def.name)) throw new ToolCompositionError('invalid tool name: ' + String(def.name));\n  if (typeof def.description !== 'string') throw new ToolCompositionError('tool ' + def.name + ' requires a description');\n  if (typeof def.execute !== 'function') throw new ToolCompositionError('tool ' + def.name + ' requires an execute function');\n  return def;\n}\nconst ToolRegistryUnavailable = ToolRegistryUnavailableError;\nclass ToolsService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'tools'; }\n  register(tool) { return this.ctx.tools.register(tool); }\n  get(name) { return this.ctx.tools.get(name); }\n  has(name) { return this.ctx.tools.has(name); }\n  list() { return this.ctx.tools.list(); }\n  schemas() { return this.ctx.tools.schemas(); }\n  guard(fn) { return this.ctx.tools.guard(fn); }\n  execute(call) { return this.ctx.tools.execute(call); }\n}\nToolsService.Config = {};\nconst ToolRuntime = ToolsService;\n\nmodule.exports.isPlainJsonRecord = isPlainJsonRecord;\nmodule.exports.isPlainJsonArray = isPlainJsonArray;\nmodule.exports.isJsonSchemaRecord = isJsonSchemaRecord;\nmodule.exports.ToolCompositionError = ToolCompositionError;\nmodule.exports.HostUnsupportedError = HostUnsupportedError;\nmodule.exports.HostUnavailableError = HostUnavailableError;\nmodule.exports.ToolNotFoundError = ToolNotFoundError;\nmodule.exports.ToolContextUnavailableError = ToolContextUnavailableError;\nmodule.exports.ToolOutputError = ToolOutputError;\nmodule.exports.ToolBatchExecutionError = ToolBatchExecutionError;\nmodule.exports.ToolRegistryUnavailableError = ToolRegistryUnavailableError;\nmodule.exports.ToolRegistryUnavailable = ToolRegistryUnavailable;\nmodule.exports.projectToolSchema = projectToolSchema;\nmodule.exports.isToolDefinition = isToolDefinition;\nmodule.exports.validateDefinition = validateDefinition;\nmodule.exports.ToolsService = ToolsService;\nmodule.exports.ToolRuntime = ToolRuntime;\n";

const CORDIS_SHIM_ESM = "\nfunction etaCordisNormalizeName(name) { return typeof name === 'string' ? name.replace(/:/g, '.') : name; }\nclass Service {\n  constructor(ctx, name) {\n    name = name === undefined || name === null ? this.constructor.provide : name;\n    this.ctx = ctx;\n    if (typeof name === 'string' && name) {\n      this.name = etaCordisNormalizeName(name);\n      if (ctx && ctx.reflect && typeof ctx.reflect.provide === 'function') {\n        ctx.reflect.provide(this.name, this, this.constructor.check, ctx);\n      } else if (ctx && typeof ctx.provide === 'function') {\n        try { ctx.provide(this.name, this); } catch (error) { if (!error || error.code !== 'PLUGIN_SERVICE_DUPLICATE') throw error; }\n      }\n    }\n  }\n}\nService.init = Symbol.for('cordis.init');\nService.check = Symbol.for('cordis.check');\nService.invoke = Symbol.for('cordis.invoke');\nService.metadata = Symbol.for('cordis.metadata');\nService.extend = Symbol.for('cordis.extend');\nService.tracker = Symbol.for('cordis.tracker');\nService.mergeIntercept = Symbol.for('cordis.mergeIntercept');\nService.resolveIntercept = Symbol.for('cordis.resolveIntercept');\nclass Context {\n  static is(value) { return !!value && value[Context.is] === true; }\n  static extend(meta) { return this && typeof this.extend === 'function' ? this.extend(meta) : this; }\n}\nContext.root = Symbol.for('cordis.root');\nContext.effect = Symbol.for('cordis.effect');\nContext.filter = Symbol.for('cordis.filter');\nContext.isolate = Symbol.for('cordis.isolate');\nContext.intercept = Symbol.for('cordis.intercept');\nContext.is[Symbol.toPrimitive] = () => Symbol.for('cordis.is');\nContext.prototype[Context.is] = true;\nfunction definePlugin(plugin) { return plugin; }\nclass Inject {}\nclass Fiber {}\nclass CordisError extends Error {}\nclass ValidationError extends CordisError {}\nconst symbols = { root: Context.root, effect: Context.effect, filter: Context.filter, isolate: Context.isolate, intercept: Context.intercept, init: Service.init, check: Service.check, invoke: Service.invoke, metadata: Service.metadata, extend: Service.extend, tracker: Service.tracker, mergeIntercept: Service.mergeIntercept, resolveIntercept: Service.resolveIntercept };\nfunction normalizeServiceName(name) { return etaCordisNormalizeName(name); }\nfunction isBailed(value) { return value !== undefined && value !== null && value !== false; }\nfunction isConstructor(value) { return typeof value === 'function' && /^class\\s/.test(Function.prototype.toString.call(value)); }\nfunction isObject(value) { return !!value && (typeof value === 'object' || typeof value === 'function'); }\nfunction resolveConfig(_runtime, config) { return config; }\nfunction getTraceable(value) { return value; }\nfunction getPropertyDescriptor() { return undefined; }\nfunction joinPrototype() { return undefined; }\nfunction createCallable() { return function() {}; }\nfunction withProps(fn) { return fn; }\nfunction composeError() { return new Error('cordis error'); }\nfunction buildOuterStack() { return ''; }\nconst c16 = 16, c256 = 256;\nconst noop = function() {};\nclass DisposableList { constructor() { this.items = []; } push(item) { this.items.push(item); return () => { const i = this.items.indexOf(item); if (i >= 0) this.items.splice(i, 1); }; } clear() { this.items.length = 0; } dispose() { this.clear(); } }\nclass EventsService {\n  constructor(ctx) { this.ctx = ctx; }\n  on(name, listener, options) { return this.ctx.on(name, listener, options); }\n  once(name, listener, options) { return this.ctx.once(name, listener, options); }\n  emit(...args) { return this.ctx.emit(...args); }\n  parallel(...args) { return this.ctx.parallel(...args); }\n  serial(...args) { return this.ctx.serial(...args); }\n  bail(...args) { return this.ctx.bail(...args); }\n  waterfall(...args) { return this.ctx.waterfall(...args); }\n  dispatch() { return []; }\n}\nclass LoggerService {\n  constructor(ctx) { this.ctx = ctx; }\n  info(...items) { return this.ctx.logger.info(...items); }\n  warn(...items) { return this.ctx.logger.warn(...items); }\n  error(...items) { return this.ctx.logger.error(...items); }\n  debug(...items) { return this.ctx.logger.debug(...items); }\n}\nclass ReflectService { constructor(ctx) { this.ctx = ctx; } get(name, strict) { return this.ctx.reflect.get(name, strict); } provide(name, value, check, owner) { return this.ctx.reflect.provide(name, value, check, owner); } namespace(name) { return this.ctx.reflect.namespace(name); } }\nclass RegistryService { constructor(ctx) { this.ctx = ctx; } plugin(plugin, config) { return this.ctx.plugin(plugin, config); } inject(deps, callback) { return this.ctx.inject(deps, callback); } }\nclass Logger { constructor(name, base) { this.name = name; this.base = base || console; } info(...a) { return this.base.info(...a); } warn(...a) { return this.base.warn(...a); } error(...a) { return this.base.error(...a); } debug(...a) { return this.base.debug(...a); } }\nconst defaultFormatters = {};\n\nexport { Service, Context, definePlugin, Inject, Fiber, CordisError, ValidationError, symbols, normalizeServiceName, isBailed, isConstructor, isObject, resolveConfig, getTraceable, getPropertyDescriptor, joinPrototype, createCallable, withProps, composeError, buildOuterStack, c16, c256, EventsService, LoggerService, ReflectService, RegistryService, Logger, defaultFormatters, DisposableList };\nexport default { Service, Context, definePlugin, symbols };\n\n\nconst FiberState = Object.freeze({ PENDING: 0, LOADING: 1, ACTIVE: 2, UNLOADING: 3, DISPOSED: 4, FAILED: 5 });\nfunction enumType(values) { return values; }\nfunction locate(message, last) { return last || undefined; }\n\nexport { FiberState, enumType, locate };\n";
const CORDIS_SHIM_CJS = "'use strict';\n\nfunction etaCordisNormalizeName(name) { return typeof name === 'string' ? name.replace(/:/g, '.') : name; }\nclass Service {\n  constructor(ctx, name) {\n    name = name === undefined || name === null ? this.constructor.provide : name;\n    this.ctx = ctx;\n    if (typeof name === 'string' && name) {\n      this.name = etaCordisNormalizeName(name);\n      if (ctx && ctx.reflect && typeof ctx.reflect.provide === 'function') {\n        ctx.reflect.provide(this.name, this, this.constructor.check, ctx);\n      } else if (ctx && typeof ctx.provide === 'function') {\n        try { ctx.provide(this.name, this); } catch (error) { if (!error || error.code !== 'PLUGIN_SERVICE_DUPLICATE') throw error; }\n      }\n    }\n  }\n}\nService.init = Symbol.for('cordis.init');\nService.check = Symbol.for('cordis.check');\nService.invoke = Symbol.for('cordis.invoke');\nService.metadata = Symbol.for('cordis.metadata');\nService.extend = Symbol.for('cordis.extend');\nService.tracker = Symbol.for('cordis.tracker');\nService.mergeIntercept = Symbol.for('cordis.mergeIntercept');\nService.resolveIntercept = Symbol.for('cordis.resolveIntercept');\nclass Context {\n  static is(value) { return !!value && value[Context.is] === true; }\n  static extend(meta) { return this && typeof this.extend === 'function' ? this.extend(meta) : this; }\n}\nContext.root = Symbol.for('cordis.root');\nContext.effect = Symbol.for('cordis.effect');\nContext.filter = Symbol.for('cordis.filter');\nContext.isolate = Symbol.for('cordis.isolate');\nContext.intercept = Symbol.for('cordis.intercept');\nContext.is[Symbol.toPrimitive] = () => Symbol.for('cordis.is');\nContext.prototype[Context.is] = true;\nfunction definePlugin(plugin) { return plugin; }\nclass Inject {}\nclass Fiber {}\nclass CordisError extends Error {}\nclass ValidationError extends CordisError {}\nconst symbols = { root: Context.root, effect: Context.effect, filter: Context.filter, isolate: Context.isolate, intercept: Context.intercept, init: Service.init, check: Service.check, invoke: Service.invoke, metadata: Service.metadata, extend: Service.extend, tracker: Service.tracker, mergeIntercept: Service.mergeIntercept, resolveIntercept: Service.resolveIntercept };\nfunction normalizeServiceName(name) { return etaCordisNormalizeName(name); }\nfunction isBailed(value) { return value !== undefined && value !== null && value !== false; }\nfunction isConstructor(value) { return typeof value === 'function' && /^class\\s/.test(Function.prototype.toString.call(value)); }\nfunction isObject(value) { return !!value && (typeof value === 'object' || typeof value === 'function'); }\nfunction resolveConfig(_runtime, config) { return config; }\nfunction getTraceable(value) { return value; }\nfunction getPropertyDescriptor() { return undefined; }\nfunction joinPrototype() { return undefined; }\nfunction createCallable() { return function() {}; }\nfunction withProps(fn) { return fn; }\nfunction composeError() { return new Error('cordis error'); }\nfunction buildOuterStack() { return ''; }\nconst c16 = 16, c256 = 256;\nconst noop = function() {};\nclass DisposableList { constructor() { this.items = []; } push(item) { this.items.push(item); return () => { const i = this.items.indexOf(item); if (i >= 0) this.items.splice(i, 1); }; } clear() { this.items.length = 0; } dispose() { this.clear(); } }\nclass EventsService {\n  constructor(ctx) { this.ctx = ctx; }\n  on(name, listener, options) { return this.ctx.on(name, listener, options); }\n  once(name, listener, options) { return this.ctx.once(name, listener, options); }\n  emit(...args) { return this.ctx.emit(...args); }\n  parallel(...args) { return this.ctx.parallel(...args); }\n  serial(...args) { return this.ctx.serial(...args); }\n  bail(...args) { return this.ctx.bail(...args); }\n  waterfall(...args) { return this.ctx.waterfall(...args); }\n  dispatch() { return []; }\n}\nclass LoggerService {\n  constructor(ctx) { this.ctx = ctx; }\n  info(...items) { return this.ctx.logger.info(...items); }\n  warn(...items) { return this.ctx.logger.warn(...items); }\n  error(...items) { return this.ctx.logger.error(...items); }\n  debug(...items) { return this.ctx.logger.debug(...items); }\n}\nclass ReflectService { constructor(ctx) { this.ctx = ctx; } get(name, strict) { return this.ctx.reflect.get(name, strict); } provide(name, value, check, owner) { return this.ctx.reflect.provide(name, value, check, owner); } namespace(name) { return this.ctx.reflect.namespace(name); } }\nclass RegistryService { constructor(ctx) { this.ctx = ctx; } plugin(plugin, config) { return this.ctx.plugin(plugin, config); } inject(deps, callback) { return this.ctx.inject(deps, callback); } }\nclass Logger { constructor(name, base) { this.name = name; this.base = base || console; } info(...a) { return this.base.info(...a); } warn(...a) { return this.base.warn(...a); } error(...a) { return this.base.error(...a); } debug(...a) { return this.base.debug(...a); } }\nconst defaultFormatters = {};\n\nmodule.exports = { Service, Context, definePlugin, Inject, Fiber, CordisError, ValidationError, symbols, normalizeServiceName, isBailed, isConstructor, isObject, resolveConfig, getTraceable, getPropertyDescriptor, joinPrototype, createCallable, withProps, composeError, buildOuterStack, c16, c256, EventsService, LoggerService, ReflectService, RegistryService, Logger, defaultFormatters, DisposableList };\n\n\nconst FiberState = Object.freeze({ PENDING: 0, LOADING: 1, ACTIVE: 2, UNLOADING: 3, DISPOSED: 4, FAILED: 5 });\nfunction enumType(values) { return values; }\nfunction locate(message, last) { return last || undefined; }\n\nmodule.exports.FiberState = FiberState;\nmodule.exports.enumType = enumType;\nmodule.exports.locate = locate;\n";

const SCHEMASTERY_SHIM_ESM = "\nfunction isPlainObject(value) {\n  return value !== null && typeof value === 'object' && !Array.isArray(value);\n}\nconst FACTORY_METHODS = new Set(['string', 'number', 'natural', 'percent', 'boolean', 'date', 'regExp', 'array', 'dict', 'tuple', 'object', 'strictObject', 'looseObject', 'union', 'intersect', 'transform', 'lazy', 'const', 'literal', 'from', 'is', 'any', 'never', 'unknown', 'extend', 'enum', 'record', 'null', 'json']);\nfunction cloneValue(value) {\n  if (Array.isArray(value)) return value.map(cloneValue);\n  if (value && typeof value === 'object') { const out = {}; for (const key of Object.keys(value)) out[key] = cloneValue(value[key]); return out; }\n  return value;\n}\nfunction cloneSpec(spec, extra) { return Object.assign({}, spec || { kind: 'any' }, extra || {}); }\nfunction resolveSchema(value) {\n  if (value && typeof value.__etaSpec === 'function') return value.__etaSpec();\n  if (isPlainObject(value) && typeof value.kind === 'string') return value;\n  return { kind: 'any' };\n}\nfunction issue(path, message) { return { message: path + ' ' + message }; }\nfunction isVolatileRef(value) {\n  return value !== null && typeof value === 'object' && typeof value.get === 'function' && Symbol.for('cosmokit.volatile.write') in value;\n}\nfunction makeVolatileRef(value) { let current = value; const ref = { get() { return current; } }; ref[Symbol.for('cosmokit.volatile.write')] = (next) => { current = next; }; ref[Symbol.for('cosmokit.volatile')] = true; return Object.freeze(ref); }\nfunction validateSchemaInner(spec, value, path) {\n  path = path || '$';\n  spec = spec || { kind: 'any' };\n  if (isVolatileRef(value)) value = value.get();\n  if (value === undefined) {\n    if (spec.kind === 'never') return { issues: [issue(path, 'is never allowed')] };\n    if (spec.required && !Object.prototype.hasOwnProperty.call(spec, 'default')) return { issues: [issue(path, 'is required')] };\n    if (Object.prototype.hasOwnProperty.call(spec, 'default')) {\n      const dv = spec.default;\n      value = cloneValue(typeof dv === 'function' ? dv() : dv);\n    } else if (spec.kind === 'object' || spec.kind === 'dict' || spec.kind === 'record') {\n      value = {};\n    } else if (spec.kind === 'array' || spec.kind === 'tuple') {\n      value = [];\n    } else {\n      return { value: undefined };\n    }\n  }\n  if (spec.kind === 'never') return { issues: [issue(path, 'is never allowed')] };\n  if (spec.kind === 'any' || spec.kind === 'unknown' || spec.kind === 'from') return { value: value };\n  if (spec.kind === 'null') return value === null ? { value: value } : { issues: [issue(path, 'expected null')] };\n  if (spec.kind === 'const' || spec.kind === 'literal') {\n    if (value !== spec.constValue) return { issues: [issue(path, 'expected constant ' + JSON.stringify(spec.constValue))] };\n    return { value: value };\n  }\n  if (spec.kind === 'enum') {\n    if (!Array.isArray(spec.values) || !spec.values.includes(value)) return { issues: [issue(path, 'must be one of declared enum values')] };\n    return { value: value };\n  }\n  if (spec.kind === 'union') {\n    const branches = spec.branches || [];\n    for (const branch of branches) {\n      const res = validateSchema(resolveSchema(branch), value, path);\n      if (!res.issues) return res;\n    }\n    return { issues: [issue(path, 'does not match any union branch')] };\n  }\n  if (spec.kind === 'intersect') {\n    let current = value;\n    for (const branch of spec.branches || []) {\n      const res = validateSchema(resolveSchema(branch), current, path);\n      if (res.issues) return res;\n      current = isPlainObject(current) && isPlainObject(res.value) ? Object.assign({}, current, res.value) : res.value;\n    }\n    return { value: current };\n  }\n  if (spec.kind === 'transform') {\n    const res = validateSchema(resolveSchema(spec.inner), value, path);\n    if (res.issues) return res;\n    try { return { value: spec.transform ? spec.transform(res.value) : res.value }; } catch (error) { return { issues: [issue(path, String(error && error.message ? error.message : error))] }; }\n  }\n  if (spec.kind === 'object') {\n    if (!isPlainObject(value)) return { issues: [issue(path, 'expected object')] };\n    const shape = spec.shape || {};\n    const out = spec.strict ? {} : Object.assign({}, value);\n    const issues = [];\n    for (const key of Object.keys(shape)) {\n      const fieldSpec = resolveSchema(shape[key]);\n      const res = validateSchema(fieldSpec, value[key], path + '.' + key);\n      if (res.issues) { issues.push.apply(issues, res.issues); continue; }\n      if (fieldSpec.volatile) out[key] = makeVolatileRef(res.value);\n      else if (res.value === undefined) delete out[key];\n      else out[key] = res.value;\n    }\n    if (spec.strict) {\n      for (const key of Object.keys(value)) if (!Object.prototype.hasOwnProperty.call(shape, key)) issues.push(issue(path + '.' + key, 'is not allowed'));\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'array') {\n    if (!Array.isArray(value)) return { issues: [issue(path, 'expected array')] };\n    if (typeof spec.min === 'number' && value.length < spec.min) return { issues: [issue(path, 'must have at least ' + spec.min + ' items')] };\n    if (typeof spec.max === 'number' && value.length > spec.max) return { issues: [issue(path, 'must have at most ' + spec.max + ' items')] };\n    if (typeof spec.length === 'number' && value.length !== spec.length) return { issues: [issue(path, 'must have length ' + spec.length)] };\n    if (spec.nonempty && value.length === 0) return { issues: [issue(path, 'must not be empty')] };\n    const innerSpec = resolveSchema(spec.inner);\n    const out = [];\n    const issues = [];\n    value.forEach(function(item, idx) {\n      const res = validateSchema(innerSpec, item, path + '[' + idx + ']');\n      if (res.issues) issues.push.apply(issues, res.issues);\n      if (res.value !== undefined) out.push(res.value);\n    });\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'tuple') {\n    if (!Array.isArray(value)) return { issues: [issue(path, 'expected tuple array')] };\n    const items = spec.items || [];\n    const out = [];\n    const issues = [];\n    for (let i = 0; i < items.length; i += 1) {\n      const res = validateSchema(resolveSchema(items[i]), value[i], path + '[' + i + ']');\n      if (res.issues) issues.push.apply(issues, res.issues); else out.push(res.value);\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'dict' || spec.kind === 'record') {\n    if (!isPlainObject(value)) return { issues: [issue(path, 'expected object')] };\n    const inner = resolveSchema(spec.inner);\n    const out = {};\n    const issues = [];\n    for (const key of Object.keys(value)) {\n      const res = validateSchema(inner, value[key], path + '.' + key);\n      if (res.issues) issues.push.apply(issues, res.issues); else if (res.value !== undefined) out[key] = res.value;\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'number' || spec.kind === 'natural' || spec.kind === 'percent') {\n    const n = typeof value === 'number' ? value : Number(value);\n    if (!Number.isFinite(n)) return { issues: [issue(path, 'expected number')] };\n    if (spec.kind === 'natural' && (!Number.isInteger(n) || n < 0)) return { issues: [issue(path, 'expected non-negative integer')] };\n    if (spec.kind === 'percent' && (n < 0 || n > 1)) return { issues: [issue(path, 'expected percent between 0 and 1')] };\n    const minV = spec.min !== undefined ? spec.min : spec.gte !== undefined ? spec.gte : spec.gt !== undefined ? spec.gt : undefined;\n    const maxV = spec.max !== undefined ? spec.max : spec.lte !== undefined ? spec.lte : spec.lt !== undefined ? spec.lt : undefined;\n    if (typeof minV === 'number' && n < minV) return { issues: [issue(path, 'must be >= ' + minV)] };\n    if (typeof maxV === 'number' && n > maxV) return { issues: [issue(path, 'must be <= ' + maxV)] };\n    if (spec.gt !== undefined && n <= spec.gt) return { issues: [issue(path, 'must be > ' + spec.gt)] };\n    if (spec.lt !== undefined && n >= spec.lt) return { issues: [issue(path, 'must be < ' + spec.lt)] };\n    if (spec.integer && !Number.isInteger(n)) return { issues: [issue(path, 'expected integer')] };\n    if (spec.finite && !Number.isFinite(n)) return { issues: [issue(path, 'expected finite number')] };\n    const stepV = spec.step !== undefined ? spec.step : spec.multipleOf;\n    if (typeof stepV === 'number' && stepV > 0) {\n      const base = typeof spec.min === 'number' ? spec.min : 0;\n      const ratio = (n - base) / stepV;\n      if (Math.abs(ratio - Math.round(ratio)) > 1e-9) return { issues: [issue(path, 'must be a multiple of ' + stepV)] };\n    }\n    return { value: n };\n  }\n  if (spec.kind === 'string') {\n    if (typeof value !== 'string') return { issues: [issue(path, 'expected string')] };\n    if (spec.trim) value = value.trim();\n    if (spec.toLowerCase) value = value.toLowerCase();\n    if (spec.toUpperCase) value = value.toUpperCase();\n    if (typeof spec.min === 'number' && value.length < spec.min) return { issues: [issue(path, 'must have at least ' + spec.min + ' characters')] };\n    if (typeof spec.max === 'number' && value.length > spec.max) return { issues: [issue(path, 'must have at most ' + spec.max + ' characters')] };\n    if (typeof spec.length === 'number' && value.length !== spec.length) return { issues: [issue(path, 'must have length ' + spec.length)] };\n    if (spec.nonempty && value.length === 0) return { issues: [issue(path, 'must not be empty')] };\n    if (spec.startsWith && !value.startsWith(spec.startsWith)) return { issues: [issue(path, 'must start with ' + spec.startsWith)] };\n    if (spec.endsWith && !value.endsWith(spec.endsWith)) return { issues: [issue(path, 'must end with ' + spec.endsWith)] };\n    if (spec.includes && !value.includes(spec.includes)) return { issues: [issue(path, 'must include ' + spec.includes)] };\n    if (spec.email && !/^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$/.test(value)) return { issues: [issue(path, 'expected email')] };\n    if (spec.url && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(value)) return { issues: [issue(path, 'expected url')] };\n    if (spec.uuid && !/^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/.test(value)) return { issues: [issue(path, 'expected uuid')] };\n    if (spec.base64 && !/^[A-Za-z0-9+/]*={0,2}$/.test(value)) return { issues: [issue(path, 'expected base64')] };\n    if (spec.base64url && !/^[A-Za-z0-9_-]*$/.test(value)) return { issues: [issue(path, 'expected base64url')] };\n    const pat = spec.pattern !== undefined ? spec.pattern : spec.regex;\n    if (pat) {\n      try { if (!(pat instanceof RegExp ? pat : new RegExp(pat)).test(value)) return { issues: [issue(path, 'does not match pattern')] }; } catch {}\n    }\n    return { value: value };\n  }\n  if (spec.kind === 'boolean') return typeof value === 'boolean' ? { value: value } : { issues: [issue(path, 'expected boolean')] };\n  if (spec.kind === 'date') {\n    const d = value instanceof Date ? value : new Date(value);\n    return Number.isNaN(d.getTime()) ? { issues: [issue(path, 'expected date')] } : { value: d };\n  }\n  if (spec.kind === 'regExp') return value instanceof RegExp ? { value: value } : { issues: [issue(path, 'expected RegExp')] };\n  if (spec.kind === 'json') {\n    try { JSON.stringify(value); return { value: value }; } catch { return { issues: [issue(path, 'expected JSON value')] }; }\n  }\n  return { value: value };\n}\nfunction validateSchema(spec, value, path) {\n  spec = spec || { kind: 'any' };\n  if (isVolatileRef(value)) value = value.get();\n  const res = validateSchemaInner(spec, value, path);\n  if (res && res.issues && spec.loose) {\n    let fallback = undefined;\n    if (Object.prototype.hasOwnProperty.call(spec, 'default')) { const dv = spec.default; fallback = cloneValue(typeof dv === 'function' ? dv() : dv); }\n    return { value: fallback };\n  }\n  return res;\n}\nfunction makeSchema(kind, spec) {\n  spec = Object.assign({ kind: kind || 'any' }, spec || {});\n  function callable(value) {\n    const result = validateSchema(spec, value, '$');\n    if (result.issues) {\n      const error = new Error(result.issues.map(function(i) { return i.message; }).join('; '));\n      error.name = 'SchemaValidationError';\n      error.issues = result.issues;\n      throw error;\n    }\n    return result.value;\n  }\n  const extend = function(patch) { return makeSchema(kind, cloneSpec(spec, patch)); };\n  const chain = {\n    required: function(v) { return extend({ required: v === undefined ? true : !!v }); },\n    default: function(v) { return extend({ default: v }); },\n    description: function(v) { return extend({ description: v }); },\n    describe: function(v) { return extend({ description: v }); },\n    comment: function(v) { return extend({ comment: v }); },\n    pattern: function(v) { return extend({ pattern: v }); },\n    regex: function(v) { return extend({ pattern: v }); },\n    regexp: function(v) { return extend({ pattern: v }); },\n    match: function(v) { return extend({ pattern: v }); },\n    before: function(v) { return extend({ before: v }); },\n    after: function(v) { return extend({ after: v }); },\n    min: function(v) { return extend({ min: v }); },\n    max: function(v) { return extend({ max: v }); },\n    length: function(v) { return extend({ length: v }); },\n    nonempty: function(v) { return extend({ nonempty: v === undefined ? true : !!v }); },\n    startsWith: function(v) { return extend({ startsWith: v }); },\n    endsWith: function(v) { return extend({ endsWith: v }); },\n    includes: function(v) { return extend({ includes: v }); },\n    email: function(v) { return extend({ email: v === undefined ? true : !!v }); },\n    url: function(v) { return extend({ url: v === undefined ? true : !!v }); },\n    uuid: function(v) { return extend({ uuid: v === undefined ? true : !!v }); },\n    base64: function(v) { return extend({ base64: v === undefined ? true : !!v }); },\n    base64url: function(v) { return extend({ base64url: v === undefined ? true : !!v }); },\n    trim: function(v) { return extend({ trim: v === undefined ? true : !!v }); },\n    toLowerCase: function(v) { return extend({ toLowerCase: v === undefined ? true : !!v }); },\n    toUpperCase: function(v) { return extend({ toUpperCase: v === undefined ? true : !!v }); },\n    lowercase: function(v) { return extend({ toLowerCase: v === undefined ? true : !!v }); },\n    uppercase: function(v) { return extend({ toUpperCase: v === undefined ? true : !!v }); },\n    step: function(v) { return extend({ step: v }); },\n    multipleOf: function(v) { return extend({ multipleOf: v }); },\n    gte: function(v) { return extend({ gte: v }); },\n    lte: function(v) { return extend({ lte: v }); },\n    gt: function(v) { return extend({ gt: v }); },\n    lt: function(v) { return extend({ lt: v }); },\n    integer: function(v) { return extend({ integer: v === undefined ? true : !!v }); },\n    int: function(v) { return extend({ integer: v === undefined ? true : !!v }); },\n    finite: function(v) { return extend({ finite: v === undefined ? true : !!v }); },\n    positive: function() { return extend({ gt: 0 }); },\n    negative: function() { return extend({ lt: 0 }); },\n    hidden: function() { return extend({ hidden: true }); },\n    disabled: function() { return extend({ disabled: true }); },\n    collapse: function(v) { return extend({ collapse: v === undefined ? true : !!v }); },\n    role: function(v) { return extend({ role: v }); },\n    link: function(v) { return extend({ link: v }); },\n    set: function(v) { return extend({ set: v }); },\n    push: function(v) { return extend({ push: v }); },\n    i18n: function(v) { return extend({ i18n: v }); },\n    volatile: function() { return extend({ volatile: true }); },\n    secret: function(v) { return extend({ secret: v === undefined ? true : !!v }); },\n    deprecated: function(v) { return extend({ deprecated: v === undefined ? true : v }); },\n    extra: function(a, b) { if (arguments.length >= 2 && typeof a === 'string') { const patch = { extra: Object.assign({}, spec.extra && typeof spec.extra === 'object' ? spec.extra : {}, { [a]: b }) }; if (a === 'description') patch.description = b; if (a === 'role') patch.role = b; return extend(patch); } return extend({ extra: a }); },\n    example: function(v) { return extend({ example: v }); },\n    examples: function(v) { return extend({ examples: v }); },\n    badge: function(v) { return extend({ badge: v }); },\n    badges: function(v) { return extend({ badges: v }); },\n    experimental: function() { return extend({ experimental: true }); },\n    optional: function() { return self; },\n    nullable: function() { return makeSchema('union', { branches: [spec, { kind: 'null' }] }); },\n    loose: function() { return extend({ loose: true }); },\n    strict: function() { return extend({ strict: true }); },\n    toJSONSchema: function() {\n      if (kind === 'object') { const properties = {}; const required = []; for (const key of Object.keys(spec.shape || {})) { const sub = resolveSchema(spec.shape[key]); properties[key] = sub.type ? { type: sub.type } : {}; if (sub.required) required.push(key); } return Object.assign({ type: 'object', properties }, required.length ? { required } : {}); }\n      if (kind === 'array') return { type: 'array' };\n      return { type: ['natural', 'percent'].includes(kind) ? 'number' : (kind === 'any' || kind === 'unknown' ? undefined : kind) };\n    },\n    toString: function() { return 'eta-schema:' + spec.kind; },\n    __etaSpec: function() { return spec; },\n    '~standard': {\n      version: 1,\n      vendor: 'eta-schemastery-shim',\n      validate: function(value) {\n        const result = validateSchema(spec, value, '$');\n        return result.issues ? { issues: result.issues.map(function(i) { return { message: i.message }; }) } : { value: result.value };\n      },\n    },\n  };\n  let self;\n  self = new Proxy(callable, {\n    get: function(target, prop) {\n      if (prop === 'Schema') return self;\n      if (prop === '~standard') return chain['~standard'];\n      if (prop === '__etaSpec') return chain.__etaSpec;\n      if (prop === 'then' || prop === 'catch' || prop === 'finally') return undefined;\n      if (Object.prototype.hasOwnProperty.call(target, prop)) return target[prop];\n      if (prop === 'type') return kind;\n      if (prop === 'dict' && kind === 'object') return spec.shape || {};\n      if (prop === 'list') { if (kind === 'union' || kind === 'intersect') return spec.branches || []; return undefined; }\n      if (prop === 'inner') { if (kind === 'array' || kind === 'dict' || kind === 'record' || kind === 'transform') return spec.inner; return undefined; }\n      if (prop === 'meta') { return { default: spec.default, required: !!spec.required, volatile: !!spec.volatile, loose: !!spec.loose, description: spec.description || '', pattern: spec.pattern, hidden: !!spec.hidden, disabled: !!spec.disabled, secret: !!spec.secret }; }\n      if (prop in chain) return chain[prop];\n      if (typeof prop === 'string' && FACTORY_METHODS.has(prop)) {\n        return function() { return makeFactory(prop, Array.prototype.slice.call(arguments)); };\n      }\n      return undefined;\n    },\n    apply: function(target, thisArg, args) {\n      if (args.length === 0) return {};\n      return target(args[0]);\n    },\n  });\n  return self;\n}\nfunction makeFactory(name, args) {\n  if (name === 'object' || name === 'strictObject' || name === 'looseObject') return makeSchema('object', { shape: args[0] || {}, strict: name === 'strictObject', default: {} });\n  if (name === 'array') return makeSchema('array', { inner: args[0], default: [] });\n  if (name === 'dict') return makeSchema('dict', { inner: args[0], default: {} });\n  if (name === 'record') return makeSchema('record', { inner: args.length > 1 ? args[1] : args[0], default: {} });\n  if (name === 'tuple') return makeSchema('tuple', { items: Array.isArray(args[0]) ? args[0] : args, default: [] });\n  if (name === 'const' || name === 'literal') return makeSchema('const', { constValue: args[0] });\n  if (name === 'enum') { const values = Array.isArray(args[0]) ? args[0] : args; return makeSchema('enum', { values: values.flat() }); }\n  if (name === 'from') return makeSchema('any', { from: args[0] });\n  if (name === 'transform') return makeSchema('transform', { inner: args[0], transform: args[1] });\n  if (name === 'lazy') { try { const built = args[0](); return built && typeof built.__etaSpec === 'function' ? built : makeSchema('any'); } catch (error) { return makeSchema('any'); } }\n  if (name === 'union') { const branches = Array.isArray(args[0]) ? args[0] : args; return makeSchema('union', { branches: branches.flat() }); }\n  if (name === 'intersect') { const branches = Array.isArray(args[0]) ? args[0] : args; return makeSchema('intersect', { branches: branches.flat() }); }\n  if (name === 'extend') { const merged = Object.assign({}, args[0] && args[0].__etaSpec ? args[0].__etaSpec().shape : args[0]); for (const extra of args.slice(1)) Object.assign(merged, extra && extra.__etaSpec ? extra.__etaSpec().shape : extra); return makeSchema('object', { shape: merged, default: {} }); }\n  if (name === 'is') return makeSchema('any');\n  if (name === 'any' || name === 'unknown') return makeSchema('any');\n  if (name === 'null') return makeSchema('null');\n  if (name === 'never') return makeSchema('never');\n  if (name === 'json') return makeSchema('json');\n  return makeSchema(name);\n}\nconst Schema = makeSchema('any');\n\nconst SchemaDefault = Schema;\nexport default SchemaDefault;\nexport { Schema, validateSchema, makeSchema };\n";
const SCHEMASTERY_SHIM_CJS = "'use strict';\n\nfunction isPlainObject(value) {\n  return value !== null && typeof value === 'object' && !Array.isArray(value);\n}\nconst FACTORY_METHODS = new Set(['string', 'number', 'natural', 'percent', 'boolean', 'date', 'regExp', 'array', 'dict', 'tuple', 'object', 'strictObject', 'looseObject', 'union', 'intersect', 'transform', 'lazy', 'const', 'literal', 'from', 'is', 'any', 'never', 'unknown', 'extend', 'enum', 'record', 'null', 'json']);\nfunction cloneValue(value) {\n  if (Array.isArray(value)) return value.map(cloneValue);\n  if (value && typeof value === 'object') { const out = {}; for (const key of Object.keys(value)) out[key] = cloneValue(value[key]); return out; }\n  return value;\n}\nfunction cloneSpec(spec, extra) { return Object.assign({}, spec || { kind: 'any' }, extra || {}); }\nfunction resolveSchema(value) {\n  if (value && typeof value.__etaSpec === 'function') return value.__etaSpec();\n  if (isPlainObject(value) && typeof value.kind === 'string') return value;\n  return { kind: 'any' };\n}\nfunction issue(path, message) { return { message: path + ' ' + message }; }\nfunction isVolatileRef(value) {\n  return value !== null && typeof value === 'object' && typeof value.get === 'function' && Symbol.for('cosmokit.volatile.write') in value;\n}\nfunction makeVolatileRef(value) { let current = value; const ref = { get() { return current; } }; ref[Symbol.for('cosmokit.volatile.write')] = (next) => { current = next; }; ref[Symbol.for('cosmokit.volatile')] = true; return Object.freeze(ref); }\nfunction validateSchemaInner(spec, value, path) {\n  path = path || '$';\n  spec = spec || { kind: 'any' };\n  if (isVolatileRef(value)) value = value.get();\n  if (value === undefined) {\n    if (spec.kind === 'never') return { issues: [issue(path, 'is never allowed')] };\n    if (spec.required && !Object.prototype.hasOwnProperty.call(spec, 'default')) return { issues: [issue(path, 'is required')] };\n    if (Object.prototype.hasOwnProperty.call(spec, 'default')) {\n      const dv = spec.default;\n      value = cloneValue(typeof dv === 'function' ? dv() : dv);\n    } else if (spec.kind === 'object' || spec.kind === 'dict' || spec.kind === 'record') {\n      value = {};\n    } else if (spec.kind === 'array' || spec.kind === 'tuple') {\n      value = [];\n    } else {\n      return { value: undefined };\n    }\n  }\n  if (spec.kind === 'never') return { issues: [issue(path, 'is never allowed')] };\n  if (spec.kind === 'any' || spec.kind === 'unknown' || spec.kind === 'from') return { value: value };\n  if (spec.kind === 'null') return value === null ? { value: value } : { issues: [issue(path, 'expected null')] };\n  if (spec.kind === 'const' || spec.kind === 'literal') {\n    if (value !== spec.constValue) return { issues: [issue(path, 'expected constant ' + JSON.stringify(spec.constValue))] };\n    return { value: value };\n  }\n  if (spec.kind === 'enum') {\n    if (!Array.isArray(spec.values) || !spec.values.includes(value)) return { issues: [issue(path, 'must be one of declared enum values')] };\n    return { value: value };\n  }\n  if (spec.kind === 'union') {\n    const branches = spec.branches || [];\n    for (const branch of branches) {\n      const res = validateSchema(resolveSchema(branch), value, path);\n      if (!res.issues) return res;\n    }\n    return { issues: [issue(path, 'does not match any union branch')] };\n  }\n  if (spec.kind === 'intersect') {\n    let current = value;\n    for (const branch of spec.branches || []) {\n      const res = validateSchema(resolveSchema(branch), current, path);\n      if (res.issues) return res;\n      current = isPlainObject(current) && isPlainObject(res.value) ? Object.assign({}, current, res.value) : res.value;\n    }\n    return { value: current };\n  }\n  if (spec.kind === 'transform') {\n    const res = validateSchema(resolveSchema(spec.inner), value, path);\n    if (res.issues) return res;\n    try { return { value: spec.transform ? spec.transform(res.value) : res.value }; } catch (error) { return { issues: [issue(path, String(error && error.message ? error.message : error))] }; }\n  }\n  if (spec.kind === 'object') {\n    if (!isPlainObject(value)) return { issues: [issue(path, 'expected object')] };\n    const shape = spec.shape || {};\n    const out = spec.strict ? {} : Object.assign({}, value);\n    const issues = [];\n    for (const key of Object.keys(shape)) {\n      const fieldSpec = resolveSchema(shape[key]);\n      const res = validateSchema(fieldSpec, value[key], path + '.' + key);\n      if (res.issues) { issues.push.apply(issues, res.issues); continue; }\n      if (fieldSpec.volatile) out[key] = makeVolatileRef(res.value);\n      else if (res.value === undefined) delete out[key];\n      else out[key] = res.value;\n    }\n    if (spec.strict) {\n      for (const key of Object.keys(value)) if (!Object.prototype.hasOwnProperty.call(shape, key)) issues.push(issue(path + '.' + key, 'is not allowed'));\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'array') {\n    if (!Array.isArray(value)) return { issues: [issue(path, 'expected array')] };\n    if (typeof spec.min === 'number' && value.length < spec.min) return { issues: [issue(path, 'must have at least ' + spec.min + ' items')] };\n    if (typeof spec.max === 'number' && value.length > spec.max) return { issues: [issue(path, 'must have at most ' + spec.max + ' items')] };\n    if (typeof spec.length === 'number' && value.length !== spec.length) return { issues: [issue(path, 'must have length ' + spec.length)] };\n    if (spec.nonempty && value.length === 0) return { issues: [issue(path, 'must not be empty')] };\n    const innerSpec = resolveSchema(spec.inner);\n    const out = [];\n    const issues = [];\n    value.forEach(function(item, idx) {\n      const res = validateSchema(innerSpec, item, path + '[' + idx + ']');\n      if (res.issues) issues.push.apply(issues, res.issues);\n      if (res.value !== undefined) out.push(res.value);\n    });\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'tuple') {\n    if (!Array.isArray(value)) return { issues: [issue(path, 'expected tuple array')] };\n    const items = spec.items || [];\n    const out = [];\n    const issues = [];\n    for (let i = 0; i < items.length; i += 1) {\n      const res = validateSchema(resolveSchema(items[i]), value[i], path + '[' + i + ']');\n      if (res.issues) issues.push.apply(issues, res.issues); else out.push(res.value);\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'dict' || spec.kind === 'record') {\n    if (!isPlainObject(value)) return { issues: [issue(path, 'expected object')] };\n    const inner = resolveSchema(spec.inner);\n    const out = {};\n    const issues = [];\n    for (const key of Object.keys(value)) {\n      const res = validateSchema(inner, value[key], path + '.' + key);\n      if (res.issues) issues.push.apply(issues, res.issues); else if (res.value !== undefined) out[key] = res.value;\n    }\n    return issues.length ? { issues } : { value: out };\n  }\n  if (spec.kind === 'number' || spec.kind === 'natural' || spec.kind === 'percent') {\n    const n = typeof value === 'number' ? value : Number(value);\n    if (!Number.isFinite(n)) return { issues: [issue(path, 'expected number')] };\n    if (spec.kind === 'natural' && (!Number.isInteger(n) || n < 0)) return { issues: [issue(path, 'expected non-negative integer')] };\n    if (spec.kind === 'percent' && (n < 0 || n > 1)) return { issues: [issue(path, 'expected percent between 0 and 1')] };\n    const minV = spec.min !== undefined ? spec.min : spec.gte !== undefined ? spec.gte : spec.gt !== undefined ? spec.gt : undefined;\n    const maxV = spec.max !== undefined ? spec.max : spec.lte !== undefined ? spec.lte : spec.lt !== undefined ? spec.lt : undefined;\n    if (typeof minV === 'number' && n < minV) return { issues: [issue(path, 'must be >= ' + minV)] };\n    if (typeof maxV === 'number' && n > maxV) return { issues: [issue(path, 'must be <= ' + maxV)] };\n    if (spec.gt !== undefined && n <= spec.gt) return { issues: [issue(path, 'must be > ' + spec.gt)] };\n    if (spec.lt !== undefined && n >= spec.lt) return { issues: [issue(path, 'must be < ' + spec.lt)] };\n    if (spec.integer && !Number.isInteger(n)) return { issues: [issue(path, 'expected integer')] };\n    if (spec.finite && !Number.isFinite(n)) return { issues: [issue(path, 'expected finite number')] };\n    const stepV = spec.step !== undefined ? spec.step : spec.multipleOf;\n    if (typeof stepV === 'number' && stepV > 0) {\n      const base = typeof spec.min === 'number' ? spec.min : 0;\n      const ratio = (n - base) / stepV;\n      if (Math.abs(ratio - Math.round(ratio)) > 1e-9) return { issues: [issue(path, 'must be a multiple of ' + stepV)] };\n    }\n    return { value: n };\n  }\n  if (spec.kind === 'string') {\n    if (typeof value !== 'string') return { issues: [issue(path, 'expected string')] };\n    if (spec.trim) value = value.trim();\n    if (spec.toLowerCase) value = value.toLowerCase();\n    if (spec.toUpperCase) value = value.toUpperCase();\n    if (typeof spec.min === 'number' && value.length < spec.min) return { issues: [issue(path, 'must have at least ' + spec.min + ' characters')] };\n    if (typeof spec.max === 'number' && value.length > spec.max) return { issues: [issue(path, 'must have at most ' + spec.max + ' characters')] };\n    if (typeof spec.length === 'number' && value.length !== spec.length) return { issues: [issue(path, 'must have length ' + spec.length)] };\n    if (spec.nonempty && value.length === 0) return { issues: [issue(path, 'must not be empty')] };\n    if (spec.startsWith && !value.startsWith(spec.startsWith)) return { issues: [issue(path, 'must start with ' + spec.startsWith)] };\n    if (spec.endsWith && !value.endsWith(spec.endsWith)) return { issues: [issue(path, 'must end with ' + spec.endsWith)] };\n    if (spec.includes && !value.includes(spec.includes)) return { issues: [issue(path, 'must include ' + spec.includes)] };\n    if (spec.email && !/^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$/.test(value)) return { issues: [issue(path, 'expected email')] };\n    if (spec.url && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(value)) return { issues: [issue(path, 'expected url')] };\n    if (spec.uuid && !/^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/.test(value)) return { issues: [issue(path, 'expected uuid')] };\n    if (spec.base64 && !/^[A-Za-z0-9+/]*={0,2}$/.test(value)) return { issues: [issue(path, 'expected base64')] };\n    if (spec.base64url && !/^[A-Za-z0-9_-]*$/.test(value)) return { issues: [issue(path, 'expected base64url')] };\n    const pat = spec.pattern !== undefined ? spec.pattern : spec.regex;\n    if (pat) {\n      try { if (!(pat instanceof RegExp ? pat : new RegExp(pat)).test(value)) return { issues: [issue(path, 'does not match pattern')] }; } catch {}\n    }\n    return { value: value };\n  }\n  if (spec.kind === 'boolean') return typeof value === 'boolean' ? { value: value } : { issues: [issue(path, 'expected boolean')] };\n  if (spec.kind === 'date') {\n    const d = value instanceof Date ? value : new Date(value);\n    return Number.isNaN(d.getTime()) ? { issues: [issue(path, 'expected date')] } : { value: d };\n  }\n  if (spec.kind === 'regExp') return value instanceof RegExp ? { value: value } : { issues: [issue(path, 'expected RegExp')] };\n  if (spec.kind === 'json') {\n    try { JSON.stringify(value); return { value: value }; } catch { return { issues: [issue(path, 'expected JSON value')] }; }\n  }\n  return { value: value };\n}\nfunction validateSchema(spec, value, path) {\n  spec = spec || { kind: 'any' };\n  if (isVolatileRef(value)) value = value.get();\n  const res = validateSchemaInner(spec, value, path);\n  if (res && res.issues && spec.loose) {\n    let fallback = undefined;\n    if (Object.prototype.hasOwnProperty.call(spec, 'default')) { const dv = spec.default; fallback = cloneValue(typeof dv === 'function' ? dv() : dv); }\n    return { value: fallback };\n  }\n  return res;\n}\nfunction makeSchema(kind, spec) {\n  spec = Object.assign({ kind: kind || 'any' }, spec || {});\n  function callable(value) {\n    const result = validateSchema(spec, value, '$');\n    if (result.issues) {\n      const error = new Error(result.issues.map(function(i) { return i.message; }).join('; '));\n      error.name = 'SchemaValidationError';\n      error.issues = result.issues;\n      throw error;\n    }\n    return result.value;\n  }\n  const extend = function(patch) { return makeSchema(kind, cloneSpec(spec, patch)); };\n  const chain = {\n    required: function(v) { return extend({ required: v === undefined ? true : !!v }); },\n    default: function(v) { return extend({ default: v }); },\n    description: function(v) { return extend({ description: v }); },\n    describe: function(v) { return extend({ description: v }); },\n    comment: function(v) { return extend({ comment: v }); },\n    pattern: function(v) { return extend({ pattern: v }); },\n    regex: function(v) { return extend({ pattern: v }); },\n    regexp: function(v) { return extend({ pattern: v }); },\n    match: function(v) { return extend({ pattern: v }); },\n    before: function(v) { return extend({ before: v }); },\n    after: function(v) { return extend({ after: v }); },\n    min: function(v) { return extend({ min: v }); },\n    max: function(v) { return extend({ max: v }); },\n    length: function(v) { return extend({ length: v }); },\n    nonempty: function(v) { return extend({ nonempty: v === undefined ? true : !!v }); },\n    startsWith: function(v) { return extend({ startsWith: v }); },\n    endsWith: function(v) { return extend({ endsWith: v }); },\n    includes: function(v) { return extend({ includes: v }); },\n    email: function(v) { return extend({ email: v === undefined ? true : !!v }); },\n    url: function(v) { return extend({ url: v === undefined ? true : !!v }); },\n    uuid: function(v) { return extend({ uuid: v === undefined ? true : !!v }); },\n    base64: function(v) { return extend({ base64: v === undefined ? true : !!v }); },\n    base64url: function(v) { return extend({ base64url: v === undefined ? true : !!v }); },\n    trim: function(v) { return extend({ trim: v === undefined ? true : !!v }); },\n    toLowerCase: function(v) { return extend({ toLowerCase: v === undefined ? true : !!v }); },\n    toUpperCase: function(v) { return extend({ toUpperCase: v === undefined ? true : !!v }); },\n    lowercase: function(v) { return extend({ toLowerCase: v === undefined ? true : !!v }); },\n    uppercase: function(v) { return extend({ toUpperCase: v === undefined ? true : !!v }); },\n    step: function(v) { return extend({ step: v }); },\n    multipleOf: function(v) { return extend({ multipleOf: v }); },\n    gte: function(v) { return extend({ gte: v }); },\n    lte: function(v) { return extend({ lte: v }); },\n    gt: function(v) { return extend({ gt: v }); },\n    lt: function(v) { return extend({ lt: v }); },\n    integer: function(v) { return extend({ integer: v === undefined ? true : !!v }); },\n    int: function(v) { return extend({ integer: v === undefined ? true : !!v }); },\n    finite: function(v) { return extend({ finite: v === undefined ? true : !!v }); },\n    positive: function() { return extend({ gt: 0 }); },\n    negative: function() { return extend({ lt: 0 }); },\n    hidden: function() { return extend({ hidden: true }); },\n    disabled: function() { return extend({ disabled: true }); },\n    collapse: function(v) { return extend({ collapse: v === undefined ? true : !!v }); },\n    role: function(v) { return extend({ role: v }); },\n    link: function(v) { return extend({ link: v }); },\n    set: function(v) { return extend({ set: v }); },\n    push: function(v) { return extend({ push: v }); },\n    i18n: function(v) { return extend({ i18n: v }); },\n    volatile: function() { return extend({ volatile: true }); },\n    secret: function(v) { return extend({ secret: v === undefined ? true : !!v }); },\n    deprecated: function(v) { return extend({ deprecated: v === undefined ? true : v }); },\n    extra: function(a, b) { if (arguments.length >= 2 && typeof a === 'string') { const patch = { extra: Object.assign({}, spec.extra && typeof spec.extra === 'object' ? spec.extra : {}, { [a]: b }) }; if (a === 'description') patch.description = b; if (a === 'role') patch.role = b; return extend(patch); } return extend({ extra: a }); },\n    example: function(v) { return extend({ example: v }); },\n    examples: function(v) { return extend({ examples: v }); },\n    badge: function(v) { return extend({ badge: v }); },\n    badges: function(v) { return extend({ badges: v }); },\n    experimental: function() { return extend({ experimental: true }); },\n    optional: function() { return self; },\n    nullable: function() { return makeSchema('union', { branches: [spec, { kind: 'null' }] }); },\n    loose: function() { return extend({ loose: true }); },\n    strict: function() { return extend({ strict: true }); },\n    toJSONSchema: function() {\n      if (kind === 'object') { const properties = {}; const required = []; for (const key of Object.keys(spec.shape || {})) { const sub = resolveSchema(spec.shape[key]); properties[key] = sub.type ? { type: sub.type } : {}; if (sub.required) required.push(key); } return Object.assign({ type: 'object', properties }, required.length ? { required } : {}); }\n      if (kind === 'array') return { type: 'array' };\n      return { type: ['natural', 'percent'].includes(kind) ? 'number' : (kind === 'any' || kind === 'unknown' ? undefined : kind) };\n    },\n    toString: function() { return 'eta-schema:' + spec.kind; },\n    __etaSpec: function() { return spec; },\n    '~standard': {\n      version: 1,\n      vendor: 'eta-schemastery-shim',\n      validate: function(value) {\n        const result = validateSchema(spec, value, '$');\n        return result.issues ? { issues: result.issues.map(function(i) { return { message: i.message }; }) } : { value: result.value };\n      },\n    },\n  };\n  let self;\n  self = new Proxy(callable, {\n    get: function(target, prop) {\n      if (prop === 'Schema') return self;\n      if (prop === '~standard') return chain['~standard'];\n      if (prop === '__etaSpec') return chain.__etaSpec;\n      if (prop === 'then' || prop === 'catch' || prop === 'finally') return undefined;\n      if (Object.prototype.hasOwnProperty.call(target, prop)) return target[prop];\n      if (prop === 'type') return kind;\n      if (prop === 'dict' && kind === 'object') return spec.shape || {};\n      if (prop === 'list') { if (kind === 'union' || kind === 'intersect') return spec.branches || []; return undefined; }\n      if (prop === 'inner') { if (kind === 'array' || kind === 'dict' || kind === 'record' || kind === 'transform') return spec.inner; return undefined; }\n      if (prop === 'meta') { return { default: spec.default, required: !!spec.required, volatile: !!spec.volatile, loose: !!spec.loose, description: spec.description || '', pattern: spec.pattern, hidden: !!spec.hidden, disabled: !!spec.disabled, secret: !!spec.secret }; }\n      if (prop in chain) return chain[prop];\n      if (typeof prop === 'string' && FACTORY_METHODS.has(prop)) {\n        return function() { return makeFactory(prop, Array.prototype.slice.call(arguments)); };\n      }\n      return undefined;\n    },\n    apply: function(target, thisArg, args) {\n      if (args.length === 0) return {};\n      return target(args[0]);\n    },\n  });\n  return self;\n}\nfunction makeFactory(name, args) {\n  if (name === 'object' || name === 'strictObject' || name === 'looseObject') return makeSchema('object', { shape: args[0] || {}, strict: name === 'strictObject', default: {} });\n  if (name === 'array') return makeSchema('array', { inner: args[0], default: [] });\n  if (name === 'dict') return makeSchema('dict', { inner: args[0], default: {} });\n  if (name === 'record') return makeSchema('record', { inner: args.length > 1 ? args[1] : args[0], default: {} });\n  if (name === 'tuple') return makeSchema('tuple', { items: Array.isArray(args[0]) ? args[0] : args, default: [] });\n  if (name === 'const' || name === 'literal') return makeSchema('const', { constValue: args[0] });\n  if (name === 'enum') { const values = Array.isArray(args[0]) ? args[0] : args; return makeSchema('enum', { values: values.flat() }); }\n  if (name === 'from') return makeSchema('any', { from: args[0] });\n  if (name === 'transform') return makeSchema('transform', { inner: args[0], transform: args[1] });\n  if (name === 'lazy') { try { const built = args[0](); return built && typeof built.__etaSpec === 'function' ? built : makeSchema('any'); } catch (error) { return makeSchema('any'); } }\n  if (name === 'union') { const branches = Array.isArray(args[0]) ? args[0] : args; return makeSchema('union', { branches: branches.flat() }); }\n  if (name === 'intersect') { const branches = Array.isArray(args[0]) ? args[0] : args; return makeSchema('intersect', { branches: branches.flat() }); }\n  if (name === 'extend') { const merged = Object.assign({}, args[0] && args[0].__etaSpec ? args[0].__etaSpec().shape : args[0]); for (const extra of args.slice(1)) Object.assign(merged, extra && extra.__etaSpec ? extra.__etaSpec().shape : extra); return makeSchema('object', { shape: merged, default: {} }); }\n  if (name === 'is') return makeSchema('any');\n  if (name === 'any' || name === 'unknown') return makeSchema('any');\n  if (name === 'null') return makeSchema('null');\n  if (name === 'never') return makeSchema('never');\n  if (name === 'json') return makeSchema('json');\n  return makeSchema(name);\n}\nconst Schema = makeSchema('any');\n\nmodule.exports = Schema;\nmodule.exports.default = Schema;\nmodule.exports.Schema = Schema;\nmodule.exports.validateSchema = validateSchema;\nmodule.exports.makeSchema = makeSchema;\n";
const DSH_LLM_SHIM_ESM = "\nlet etaDshIdCounter = 0;\nfunction etaDshNextId(prefix) { etaDshIdCounter += 1; return prefix + '-' + Date.now().toString(36) + '-' + etaDshIdCounter; }\nclass HarnessError extends Error {\n  constructor(message, code) { super(message || 'harness error'); this.name = 'HarnessError'; this.code = code || 'HARNESS_ERROR'; }\n}\nclass LlmError extends HarnessError {\n  constructor(message, code) { super(message || 'llm error', code || 'LLM_ERROR'); this.name = 'LlmError'; }\n}\nfunction isHarnessError(error) { return !!error && typeof error === 'object' && typeof error.code === 'string' && (error instanceof HarnessError || error.name === 'HarnessError' || error.name === 'LlmError'); }\nfunction createMessage(input) { return Object.freeze(Object.assign({ id: etaDshNextId('msg') }, input || {})); }\nfunction createUserMessage(input) { return createMessage(Object.assign({ role: 'user' }, input || {})); }\nfunction createAssistantMessage(input) { return createMessage(Object.assign({ role: 'assistant' }, input || {})); }\nfunction createToolResultMessage(input) {\n  const source = input && input.source ? input.source : { kind: 'tool', callId: input && input.callId };\n  return createUserMessage({ source, content: input && input.content ? input.content : [] });\n}\nfunction freezeMessage(message) { return Object.freeze(message); }\nfunction deepFreeze(value) { return value; }\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction errorChain(error) { return [error]; }\nfunction isContextWindowExceededError(error) { return !!error && error.code === 'CONTEXT_WINDOW_EXCEEDED'; }\nfunction isQuotaExceededError(error) { return !!error && error.code === 'QUOTA_EXCEEDED'; }\nfunction contentHasImage(content) { return Array.isArray(content) && content.some((item) => item && (item.type === 'image' || item.type === 'image_url')); }\nfunction normalizeApiKey(value) { return typeof value === 'string' ? value.trim() : ''; }\nfunction assertUsableApiKey(value) { const key = normalizeApiKey(value); if (!key) throw new LlmError('API key is required', 'INVALID_CREDENTIAL'); return key; }\nfunction resolveRetryPolicy(value) { return value || {}; }\n\nexport { HarnessError, LlmError, isHarnessError, createMessage, createUserMessage, createAssistantMessage, createToolResultMessage, freezeMessage, deepFreeze, assertNever, errorChain, isContextWindowExceededError, isQuotaExceededError, contentHasImage, normalizeApiKey, assertUsableApiKey, resolveRetryPolicy };\nexport const APP_IDENTITY = 'eta';\nexport const CallId = (value) => value || etaDshNextId('call');\nexport const MessageId = (value) => value || etaDshNextId('msg');\nexport const SessionId = (value) => value || etaDshNextId('session');\nexport const ProviderRequestId = (value) => value || etaDshNextId('req');\nexport const ReasoningEffortId = (value) => value || etaDshNextId('effort');\nexport class LlmAdapter {}\nexport class LlmService {}\nexport const BlockAssembler = class BlockAssembler {};\nexport const RetryPolicySchema = (() => { const loose = new Proxy(function(value) { return value; }, { get(_target, key) { if (key === 'then' || key === Symbol.toPrimitive) return undefined; if (typeof key === 'string') return () => loose; return undefined; } }); return loose; })();\nexport const CONTEXT_SUMMARY_MAX_CHARS = 12000;\nexport const CONTEXT_WINDOW_EXCEEDED_CODE = 'CONTEXT_WINDOW_EXCEEDED';\nexport const EMPTY_RESPONSE_CODE = 'EMPTY_RESPONSE';\nexport const INVALID_CREDENTIAL_CODE = 'INVALID_CREDENTIAL';\nexport const QUOTA_EXCEEDED_CODE = 'QUOTA_EXCEEDED';\nexport const attributionHeaders = () => ({});\nexport const userAgent = 'eta-dsh-compat';\nexport const boundContextSummary = (value) => value;\nexport const callConfigEquals = () => false;\nexport const isAgentLoopRequest = () => false;\nexport const markAgentLoopRequest = (value) => value;\nexport default { HarnessError, LlmError, createUserMessage, createAssistantMessage, createToolResultMessage };\n\n\nconst ACCOUNT_QUOTA_EXCEEDED_CODE = 'ACCOUNT_QUOTA_EXCEEDED';\nconst IMAGE_OFFLOAD_REQUIRED_CODE = 'IMAGE_OFFLOAD_REQUIRED';\nconst LLM_FAILURE_CODES = Object.freeze({ ABORTED: {}, ACCOUNT_QUOTA: {}, ACCOUNT_SIGN_IN_REQUIRED: {}, ACCOUNT_TOKEN_INVALID: {}, AUTH: {}, CLIENT_UPGRADE_REQUIRED: {}, CONTENT_REFUSED: {}, CONTEXT_WINDOW_EXCEEDED: {}, DISCOVERY_FAILED: {}, DISCOVERY_UNSUPPORTED: {}, DUPLICATE_ADAPTER: {}, DUPLICATE_DIRECTORY: {}, DUPLICATE_DISCOVERY: {}, EMPTY_RESPONSE: {}, INVALID_CREDENTIAL: {}, INVALID_REQUEST: {}, NETWORK: {}, QUOTA_EXCEEDED: {}, RATE_LIMIT: {}, SERVER_ERROR: {}, TIMEOUT: {}, UNKNOWN: {} });\nconst ToolCallId = (value) => value || etaDshNextId('tool-call');\nconst LlmAttemptId = (value) => value || etaDshNextId('attempt');\nfunction createSystemMessage(text) { return createMessage({ role: 'system', content: typeof text === 'string' ? [{ type: 'text', text }] : text }); }\nfunction createDeveloperMessage(input) { return createMessage(Object.assign({ role: 'developer' }, typeof input === 'string' ? { content: [{ type: 'text', text: input }] } : (input || {}))); }\nfunction extractTextContent(content, options) { const sep = options && options.separator !== undefined ? options.separator : ''; const text = Array.isArray(content) ? content.filter((b) => b && b.type === 'text' && typeof b.text === 'string').map((b) => b.text).join(sep) : (typeof content === 'string' ? content : ''); return options && options.trim ? text.trim() : text; }\nfunction expandAssistantStream(stream) { return Array.isArray(stream) ? stream.slice() : []; }\nfunction assistantStreamChunks(stream, types) { return (Array.isArray(stream) ? stream : []).filter((c) => !types || types.includes(c.type)); }\nfunction assistantStreamFirstTokenTime(stream) { const first = Array.isArray(stream) ? stream.find((c) => c && typeof c.time === 'number') : undefined; return first ? first.time : undefined; }\nfunction assistantStreamHasVisibleContent(stream) { return (Array.isArray(stream) ? stream : []).some((c) => c && (c.type === 'text-delta' || c.type === 'reasoning-delta' || c.type === 'tool-call')); }\nfunction assistantStreamHasVisibleText(stream) { return (Array.isArray(stream) ? stream : []).some((c) => c && c.type === 'text-delta'); }\nfunction chunkHasVisibleText(chunk) { return !!chunk && chunk.type === 'text-delta' && !!chunk.text; }\nfunction isTokenDelta(chunk) { return !!chunk && (chunk.type === 'text-delta' || chunk.type === 'reasoning-delta' || chunk.type === 'tool-call-delta'); }\nfunction isVisibleChunk(chunk) { return !!chunk && chunk.type !== 'usage' && chunk.type !== 'meta'; }\nfunction joinAssistantStreamText(stream) { return (Array.isArray(stream) ? stream : []).filter((c) => c && c.type === 'text-delta').map((c) => c.text || c.delta || '').join(''); }\nfunction lastAssistantStreamChunk(stream, types) { const chunks = assistantStreamChunks(stream, types); return chunks[chunks.length - 1]; }\nfunction runFirstTokenTime(run) { return run && typeof run.firstTokenTime === 'number' ? run.firstTokenTime : undefined; }\nfunction runFirstVisibleTime(run) { return run && typeof run.firstVisibleTime === 'number' ? run.firstVisibleTime : undefined; }\nfunction assembleAssistantStream(stream) { return { content: [{ type: 'text', text: joinAssistantStreamText(stream) }] }; }\nclass AssistantStreamAccumulator {\n  constructor() { this.records = []; this.text = ''; }\n  push(chunk) { this.records.push(chunk); if (chunk && chunk.type === 'text-delta') this.text += chunk.text || chunk.delta || ''; return this; }\n  result() { return { records: this.records.slice(), text: this.text, content: [{ type: 'text', text: this.text }] }; }\n}\nfunction contentHasFile(content) { return Array.isArray(content) && content.some((b) => b && (b.type === 'file' || b.type === 'file_ref')); }\nfunction fileHandleText(ref) { return ref && ref.handle ? String(ref.handle) : ''; }\nfunction offloadedImageText(ref) { return ref ? '[image ' + String(ref.attachmentId || ref.id || 'offloaded') + ']' : ''; }\nfunction projectFilesToText(content) { return Array.isArray(content) ? content.filter((b) => b && b.type !== 'file').sort ? content : [] : []; }\nfunction projectToolUpdates(content) { return Array.isArray(content) ? content : []; }\nfunction imageAccessUnavailable(value) { return value || null; }\n\nexport { ACCOUNT_QUOTA_EXCEEDED_CODE, IMAGE_OFFLOAD_REQUIRED_CODE, LLM_FAILURE_CODES, ToolCallId, LlmAttemptId, createSystemMessage, createDeveloperMessage, extractTextContent, expandAssistantStream, assistantStreamChunks, assistantStreamFirstTokenTime, assistantStreamHasVisibleContent, assistantStreamHasVisibleText, chunkHasVisibleText, isTokenDelta, isVisibleChunk, joinAssistantStreamText, lastAssistantStreamChunk, runFirstTokenTime, runFirstVisibleTime, assembleAssistantStream, AssistantStreamAccumulator, contentHasFile, fileHandleText, offloadedImageText, projectFilesToText, projectToolUpdates };\n";
const DSH_LLM_SHIM_CJS = "'use strict';\n\nlet etaDshIdCounter = 0;\nfunction etaDshNextId(prefix) { etaDshIdCounter += 1; return prefix + '-' + Date.now().toString(36) + '-' + etaDshIdCounter; }\nclass HarnessError extends Error {\n  constructor(message, code) { super(message || 'harness error'); this.name = 'HarnessError'; this.code = code || 'HARNESS_ERROR'; }\n}\nclass LlmError extends HarnessError {\n  constructor(message, code) { super(message || 'llm error', code || 'LLM_ERROR'); this.name = 'LlmError'; }\n}\nfunction isHarnessError(error) { return !!error && typeof error === 'object' && typeof error.code === 'string' && (error instanceof HarnessError || error.name === 'HarnessError' || error.name === 'LlmError'); }\nfunction createMessage(input) { return Object.freeze(Object.assign({ id: etaDshNextId('msg') }, input || {})); }\nfunction createUserMessage(input) { return createMessage(Object.assign({ role: 'user' }, input || {})); }\nfunction createAssistantMessage(input) { return createMessage(Object.assign({ role: 'assistant' }, input || {})); }\nfunction createToolResultMessage(input) {\n  const source = input && input.source ? input.source : { kind: 'tool', callId: input && input.callId };\n  return createUserMessage({ source, content: input && input.content ? input.content : [] });\n}\nfunction freezeMessage(message) { return Object.freeze(message); }\nfunction deepFreeze(value) { return value; }\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction errorChain(error) { return [error]; }\nfunction isContextWindowExceededError(error) { return !!error && error.code === 'CONTEXT_WINDOW_EXCEEDED'; }\nfunction isQuotaExceededError(error) { return !!error && error.code === 'QUOTA_EXCEEDED'; }\nfunction contentHasImage(content) { return Array.isArray(content) && content.some((item) => item && (item.type === 'image' || item.type === 'image_url')); }\nfunction normalizeApiKey(value) { return typeof value === 'string' ? value.trim() : ''; }\nfunction assertUsableApiKey(value) { const key = normalizeApiKey(value); if (!key) throw new LlmError('API key is required', 'INVALID_CREDENTIAL'); return key; }\nfunction resolveRetryPolicy(value) { return value || {}; }\n\nconst api = { HarnessError, LlmError, isHarnessError, createMessage, createUserMessage, createAssistantMessage, createToolResultMessage, freezeMessage, deepFreeze, assertNever, errorChain, isContextWindowExceededError, isQuotaExceededError, contentHasImage, normalizeApiKey, assertUsableApiKey, resolveRetryPolicy, APP_IDENTITY: 'eta', CallId: (v) => v || etaDshNextId('call'), MessageId: (v) => v || etaDshNextId('msg'), SessionId: (v) => v || etaDshNextId('session'), ProviderRequestId: (v) => v || etaDshNextId('req'), ReasoningEffortId: (v) => v || etaDshNextId('effort'), LlmAdapter: class LlmAdapter {}, LlmService: class LlmService {}, BlockAssembler: class BlockAssembler {}, RetryPolicySchema: (() => { const loose = new Proxy(function(value) { return value; }, { get(_target, key) { if (key === 'then' || key === Symbol.toPrimitive) return undefined; if (typeof key === 'string') return () => loose; return undefined; } }); return loose; })(), CONTEXT_SUMMARY_MAX_CHARS: 12000, CONTEXT_WINDOW_EXCEEDED_CODE: 'CONTEXT_WINDOW_EXCEEDED', EMPTY_RESPONSE_CODE: 'EMPTY_RESPONSE', INVALID_CREDENTIAL_CODE: 'INVALID_CREDENTIAL', QUOTA_EXCEEDED_CODE: 'QUOTA_EXCEEDED', attributionHeaders: () => ({}), userAgent: 'eta-dsh-compat', boundContextSummary: (v) => v, callConfigEquals: () => false, isAgentLoopRequest: () => false, markAgentLoopRequest: (v) => v };\napi.default = { HarnessError, LlmError, createUserMessage, createAssistantMessage, createToolResultMessage };\nmodule.exports = api;\n\n\nconst ACCOUNT_QUOTA_EXCEEDED_CODE = 'ACCOUNT_QUOTA_EXCEEDED';\nconst IMAGE_OFFLOAD_REQUIRED_CODE = 'IMAGE_OFFLOAD_REQUIRED';\nconst LLM_FAILURE_CODES = Object.freeze({ ABORTED: {}, ACCOUNT_QUOTA: {}, ACCOUNT_SIGN_IN_REQUIRED: {}, ACCOUNT_TOKEN_INVALID: {}, AUTH: {}, CLIENT_UPGRADE_REQUIRED: {}, CONTENT_REFUSED: {}, CONTEXT_WINDOW_EXCEEDED: {}, DISCOVERY_FAILED: {}, DISCOVERY_UNSUPPORTED: {}, DUPLICATE_ADAPTER: {}, DUPLICATE_DIRECTORY: {}, DUPLICATE_DISCOVERY: {}, EMPTY_RESPONSE: {}, INVALID_CREDENTIAL: {}, INVALID_REQUEST: {}, NETWORK: {}, QUOTA_EXCEEDED: {}, RATE_LIMIT: {}, SERVER_ERROR: {}, TIMEOUT: {}, UNKNOWN: {} });\nconst ToolCallId = (value) => value || etaDshNextId('tool-call');\nconst LlmAttemptId = (value) => value || etaDshNextId('attempt');\nfunction createSystemMessage(text) { return createMessage({ role: 'system', content: typeof text === 'string' ? [{ type: 'text', text }] : text }); }\nfunction createDeveloperMessage(input) { return createMessage(Object.assign({ role: 'developer' }, typeof input === 'string' ? { content: [{ type: 'text', text: input }] } : (input || {}))); }\nfunction extractTextContent(content, options) { const sep = options && options.separator !== undefined ? options.separator : ''; const text = Array.isArray(content) ? content.filter((b) => b && b.type === 'text' && typeof b.text === 'string').map((b) => b.text).join(sep) : (typeof content === 'string' ? content : ''); return options && options.trim ? text.trim() : text; }\nfunction expandAssistantStream(stream) { return Array.isArray(stream) ? stream.slice() : []; }\nfunction assistantStreamChunks(stream, types) { return (Array.isArray(stream) ? stream : []).filter((c) => !types || types.includes(c.type)); }\nfunction assistantStreamFirstTokenTime(stream) { const first = Array.isArray(stream) ? stream.find((c) => c && typeof c.time === 'number') : undefined; return first ? first.time : undefined; }\nfunction assistantStreamHasVisibleContent(stream) { return (Array.isArray(stream) ? stream : []).some((c) => c && (c.type === 'text-delta' || c.type === 'reasoning-delta' || c.type === 'tool-call')); }\nfunction assistantStreamHasVisibleText(stream) { return (Array.isArray(stream) ? stream : []).some((c) => c && c.type === 'text-delta'); }\nfunction chunkHasVisibleText(chunk) { return !!chunk && chunk.type === 'text-delta' && !!chunk.text; }\nfunction isTokenDelta(chunk) { return !!chunk && (chunk.type === 'text-delta' || chunk.type === 'reasoning-delta' || chunk.type === 'tool-call-delta'); }\nfunction isVisibleChunk(chunk) { return !!chunk && chunk.type !== 'usage' && chunk.type !== 'meta'; }\nfunction joinAssistantStreamText(stream) { return (Array.isArray(stream) ? stream : []).filter((c) => c && c.type === 'text-delta').map((c) => c.text || c.delta || '').join(''); }\nfunction lastAssistantStreamChunk(stream, types) { const chunks = assistantStreamChunks(stream, types); return chunks[chunks.length - 1]; }\nfunction runFirstTokenTime(run) { return run && typeof run.firstTokenTime === 'number' ? run.firstTokenTime : undefined; }\nfunction runFirstVisibleTime(run) { return run && typeof run.firstVisibleTime === 'number' ? run.firstVisibleTime : undefined; }\nfunction assembleAssistantStream(stream) { return { content: [{ type: 'text', text: joinAssistantStreamText(stream) }] }; }\nclass AssistantStreamAccumulator {\n  constructor() { this.records = []; this.text = ''; }\n  push(chunk) { this.records.push(chunk); if (chunk && chunk.type === 'text-delta') this.text += chunk.text || chunk.delta || ''; return this; }\n  result() { return { records: this.records.slice(), text: this.text, content: [{ type: 'text', text: this.text }] }; }\n}\nfunction contentHasFile(content) { return Array.isArray(content) && content.some((b) => b && (b.type === 'file' || b.type === 'file_ref')); }\nfunction fileHandleText(ref) { return ref && ref.handle ? String(ref.handle) : ''; }\nfunction offloadedImageText(ref) { return ref ? '[image ' + String(ref.attachmentId || ref.id || 'offloaded') + ']' : ''; }\nfunction projectFilesToText(content) { return Array.isArray(content) ? content.filter((b) => b && b.type !== 'file').sort ? content : [] : []; }\nfunction projectToolUpdates(content) { return Array.isArray(content) ? content : []; }\nfunction imageAccessUnavailable(value) { return value || null; }\n\nmodule.exports.ACCOUNT_QUOTA_EXCEEDED_CODE = ACCOUNT_QUOTA_EXCEEDED_CODE;\nmodule.exports.IMAGE_OFFLOAD_REQUIRED_CODE = IMAGE_OFFLOAD_REQUIRED_CODE;\nmodule.exports.LLM_FAILURE_CODES = LLM_FAILURE_CODES;\nmodule.exports.ToolCallId = ToolCallId;\nmodule.exports.LlmAttemptId = LlmAttemptId;\nmodule.exports.createSystemMessage = createSystemMessage;\nmodule.exports.createDeveloperMessage = createDeveloperMessage;\nmodule.exports.extractTextContent = extractTextContent;\nmodule.exports.expandAssistantStream = expandAssistantStream;\nmodule.exports.assistantStreamChunks = assistantStreamChunks;\nmodule.exports.assistantStreamFirstTokenTime = assistantStreamFirstTokenTime;\nmodule.exports.assistantStreamHasVisibleContent = assistantStreamHasVisibleContent;\nmodule.exports.assistantStreamHasVisibleText = assistantStreamHasVisibleText;\nmodule.exports.chunkHasVisibleText = chunkHasVisibleText;\nmodule.exports.isTokenDelta = isTokenDelta;\nmodule.exports.isVisibleChunk = isVisibleChunk;\nmodule.exports.joinAssistantStreamText = joinAssistantStreamText;\nmodule.exports.lastAssistantStreamChunk = lastAssistantStreamChunk;\nmodule.exports.runFirstTokenTime = runFirstTokenTime;\nmodule.exports.runFirstVisibleTime = runFirstVisibleTime;\nmodule.exports.assembleAssistantStream = assembleAssistantStream;\nmodule.exports.AssistantStreamAccumulator = AssistantStreamAccumulator;\nmodule.exports.contentHasFile = contentHasFile;\nmodule.exports.fileHandleText = fileHandleText;\nmodule.exports.offloadedImageText = offloadedImageText;\nmodule.exports.projectFilesToText = projectFilesToText;\nmodule.exports.projectToolUpdates = projectToolUpdates;\n";
const DSH_SYSTEM_PROMPT_SHIM_ESM = "\nconst PERSONA_ORDER = 0;\nconst PERSONA_SECTION = 'deployment:persona';\nconst TOOL_ORDER_REST = '<unlisted-tools>';\nclass SystemPrompt {\n  constructor(ctx) { this.ctx = ctx; }\n  section(value) { return this.ctx.systemPrompt.section(value); }\n  tools(provider) { return this.ctx.systemPrompt.tools(provider); }\n  variable(name, provider) { return this.ctx.systemPrompt.variable(name, provider); }\n  assemble(context) { return this.ctx.systemPrompt.assemble(context); }\n  renderPrompt(assembly) { return this.ctx.systemPrompt.renderPrompt(assembly); }\n}\nfunction renderPrompt(assembly) {\n  if (!assembly || !Array.isArray(assembly.sections)) return '';\n  const variables = assembly.variables && typeof assembly.variables === 'object' ? assembly.variables : {};\n  return assembly.sections.map((section) => {\n    let text = String(section && section.text !== undefined ? section.text : '');\n    text = text.replace(/\\{\\{([A-Za-z][A-Za-z0-9_.-]{0,63})\\}\\}/g, (match, name) => {\n      if (!Object.prototype.hasOwnProperty.call(variables, name) || variables[name] === undefined) return '';\n      return String(variables[name]);\n    });\n    return text;\n  }).filter(Boolean).join('\\n\\n');\n}\nfunction joinContextSections(sections) { return Array.isArray(sections) ? sections.join('\\n\\n') : ''; }\nfunction renderContextSections(sections) { return joinContextSections(sections); }\nfunction renderContextSnapshot(snapshot) { return snapshot ? String(snapshot) : ''; }\n\nexport { SystemPrompt, renderPrompt, PERSONA_ORDER, PERSONA_SECTION, TOOL_ORDER_REST, joinContextSections, renderContextSections, renderContextSnapshot };\nexport default SystemPrompt;\n\n\nconst PERSONA_PREFIX_SECTION = 'deployment:persona-prefix';\nconst PERSONA_SUFFIX_SECTION = 'deployment:persona-suffix';\nfunction renderPromptText(input) { return renderPrompt(input || {}); }\n\nexport { PERSONA_PREFIX_SECTION, PERSONA_SUFFIX_SECTION, renderPromptText };\n";
const DSH_SYSTEM_PROMPT_SHIM_CJS = "'use strict';\n\nconst PERSONA_ORDER = 0;\nconst PERSONA_SECTION = 'deployment:persona';\nconst TOOL_ORDER_REST = '<unlisted-tools>';\nclass SystemPrompt {\n  constructor(ctx) { this.ctx = ctx; }\n  section(value) { return this.ctx.systemPrompt.section(value); }\n  tools(provider) { return this.ctx.systemPrompt.tools(provider); }\n  variable(name, provider) { return this.ctx.systemPrompt.variable(name, provider); }\n  assemble(context) { return this.ctx.systemPrompt.assemble(context); }\n  renderPrompt(assembly) { return this.ctx.systemPrompt.renderPrompt(assembly); }\n}\nfunction renderPrompt(assembly) {\n  if (!assembly || !Array.isArray(assembly.sections)) return '';\n  const variables = assembly.variables && typeof assembly.variables === 'object' ? assembly.variables : {};\n  return assembly.sections.map((section) => {\n    let text = String(section && section.text !== undefined ? section.text : '');\n    text = text.replace(/\\{\\{([A-Za-z][A-Za-z0-9_.-]{0,63})\\}\\}/g, (match, name) => {\n      if (!Object.prototype.hasOwnProperty.call(variables, name) || variables[name] === undefined) return '';\n      return String(variables[name]);\n    });\n    return text;\n  }).filter(Boolean).join('\\n\\n');\n}\nfunction joinContextSections(sections) { return Array.isArray(sections) ? sections.join('\\n\\n') : ''; }\nfunction renderContextSections(sections) { return joinContextSections(sections); }\nfunction renderContextSnapshot(snapshot) { return snapshot ? String(snapshot) : ''; }\n\nmodule.exports = { SystemPrompt, renderPrompt, PERSONA_ORDER, PERSONA_SECTION, TOOL_ORDER_REST, joinContextSections, renderContextSections, renderContextSnapshot };\nmodule.exports.default = SystemPrompt;\n\n\nconst PERSONA_PREFIX_SECTION = 'deployment:persona-prefix';\nconst PERSONA_SUFFIX_SECTION = 'deployment:persona-suffix';\nfunction renderPromptText(input) { return renderPrompt(input || {}); }\n\nmodule.exports.PERSONA_PREFIX_SECTION = PERSONA_PREFIX_SECTION;\nmodule.exports.PERSONA_SUFFIX_SECTION = PERSONA_SUFFIX_SECTION;\nmodule.exports.renderPromptText = renderPromptText;\n";
const DSH_APPROVAL_SHIM_ESM = "\nconst APPROVAL_POLICIES = ['ask', 'allow-once', 'always-allow', 'deny'];\nclass ApprovalService {\n  constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('approval', this); } catch {} } }\n  async request() { return 'denied'; }\n  async ask() { return 'denied'; }\n}\nconst ApprovalRequestId = (value) => value || ('approval-' + Date.now().toString(36));\nfunction effectiveApprovalPolicy(value) { return value || 'ask'; }\nfunction setApprovalPolicy(_ctx, value) { return value || 'ask'; }\n\nexport { ApprovalService, APPROVAL_POLICIES, ApprovalRequestId, effectiveApprovalPolicy, setApprovalPolicy };\nexport default ApprovalService;\n";
const DSH_APPROVAL_SHIM_CJS = "'use strict';\n\nconst APPROVAL_POLICIES = ['ask', 'allow-once', 'always-allow', 'deny'];\nclass ApprovalService {\n  constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('approval', this); } catch {} } }\n  async request() { return 'denied'; }\n  async ask() { return 'denied'; }\n}\nconst ApprovalRequestId = (value) => value || ('approval-' + Date.now().toString(36));\nfunction effectiveApprovalPolicy(value) { return value || 'ask'; }\nfunction setApprovalPolicy(_ctx, value) { return value || 'ask'; }\n\nmodule.exports = { ApprovalService, APPROVAL_POLICIES, ApprovalRequestId, effectiveApprovalPolicy, setApprovalPolicy };\nmodule.exports.default = ApprovalService;\n";
const DSH_INVARIANTS_SHIM_ESM = "\nclass InvariantError extends Error { constructor(message, code) { super(message || 'invariant violation'); this.name = 'InvariantError'; this.code = code || 'INVARIANT_VIOLATION'; } }\nclass InvariantService { constructor(ctx) { this.ctx = ctx; } check(condition, message) { if (!condition) throw new InvariantError(message); return true; } }\n\nexport { InvariantError, InvariantService };\nexport default InvariantService;\n";
const DSH_INVARIANTS_SHIM_CJS = "'use strict';\n\nclass InvariantError extends Error { constructor(message, code) { super(message || 'invariant violation'); this.name = 'InvariantError'; this.code = code || 'INVARIANT_VIOLATION'; } }\nclass InvariantService { constructor(ctx) { this.ctx = ctx; } check(condition, message) { if (!condition) throw new InvariantError(message); return true; } }\n\nmodule.exports = { InvariantError, InvariantService };\nmodule.exports.default = InvariantService;\n";

const DSH_SKILL_SHIM_ESM = "\nfunction isModelInvocable(skill) { return !skill || !skill.invocation || skill.invocation.modelInvocable !== false; }\nfunction isUserInvocable(skill) { return !skill || !skill.invocation || skill.invocation.userInvocable !== false; }\nfunction escapeText(value) { return String(value === undefined || value === null ? '' : value).replace(/&/g, '&amp;').replace(/\"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }\nfunction renderSkillContent(skill) {\n  const name = escapeText(skill && skill.name ? skill.name : 'skill');\n  const body = String(skill && skill.content !== undefined ? skill.content : '');\n  return '<skill_content name=\"' + name + '\">\\n' + body + '\\n</skill_content>';\n}\nclass SkillService {\n  constructor(ctx) { this.ctx = ctx; }\n  register(skill) { return this.ctx.skills.register(skill); }\n  registerProvider(create) { return this.ctx.skills.registerProvider ? this.ctx.skills.registerProvider(create) : () => {}; }\n  list(options) { return Promise.resolve(this.ctx.skills.list(options)); }\n  snapshot(options) { return this.ctx.skills.snapshot ? this.ctx.skills.snapshot(options) : Promise.resolve({ skills: this.ctx.skills.list(options), complete: true }); }\n  get(name, options) { return Promise.resolve(this.ctx.skills.get(name, options)); }\n}\n\nexport { SkillService, isModelInvocable, isUserInvocable, renderSkillContent, escapeText };\nexport default SkillService;\n\n\nconst BUNDLED_SKILL_RANK = 600;\nclass SkillError extends Error { constructor(message, code) { super(message || 'skill error'); this.name = 'SkillError'; this.code = code || 'SKILL_ERROR'; } }\nconst SkillRegistry = SkillService;\nfunction isSkillName(value) { return typeof value === 'string' && /^[a-z0-9][a-z0-9-]{0,63}$/.test(value); }\n\nexport { BUNDLED_SKILL_RANK, SkillError, SkillRegistry, isSkillName };\n";
const DSH_SKILL_SHIM_CJS = "'use strict';\n\nfunction isModelInvocable(skill) { return !skill || !skill.invocation || skill.invocation.modelInvocable !== false; }\nfunction isUserInvocable(skill) { return !skill || !skill.invocation || skill.invocation.userInvocable !== false; }\nfunction escapeText(value) { return String(value === undefined || value === null ? '' : value).replace(/&/g, '&amp;').replace(/\"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }\nfunction renderSkillContent(skill) {\n  const name = escapeText(skill && skill.name ? skill.name : 'skill');\n  const body = String(skill && skill.content !== undefined ? skill.content : '');\n  return '<skill_content name=\"' + name + '\">\\n' + body + '\\n</skill_content>';\n}\nclass SkillService {\n  constructor(ctx) { this.ctx = ctx; }\n  register(skill) { return this.ctx.skills.register(skill); }\n  registerProvider(create) { return this.ctx.skills.registerProvider ? this.ctx.skills.registerProvider(create) : () => {}; }\n  list(options) { return Promise.resolve(this.ctx.skills.list(options)); }\n  snapshot(options) { return this.ctx.skills.snapshot ? this.ctx.skills.snapshot(options) : Promise.resolve({ skills: this.ctx.skills.list(options), complete: true }); }\n  get(name, options) { return Promise.resolve(this.ctx.skills.get(name, options)); }\n}\n\nmodule.exports = { SkillService, isModelInvocable, isUserInvocable, renderSkillContent, escapeText };\nmodule.exports.default = SkillService;\n\n\nconst BUNDLED_SKILL_RANK = 600;\nclass SkillError extends Error { constructor(message, code) { super(message || 'skill error'); this.name = 'SkillError'; this.code = code || 'SKILL_ERROR'; } }\nconst SkillRegistry = SkillService;\nfunction isSkillName(value) { return typeof value === 'string' && /^[a-z0-9][a-z0-9-]{0,63}$/.test(value); }\n\nmodule.exports.BUNDLED_SKILL_RANK = BUNDLED_SKILL_RANK;\nmodule.exports.SkillError = SkillError;\nmodule.exports.SkillRegistry = SkillRegistry;\nmodule.exports.isSkillName = isSkillName;\n";
const DSH_ATTACHMENT_SHIM_ESM = "\nclass AttachmentError extends Error {\n  constructor(message, code) { super(message || 'attachment error'); this.name = 'AttachmentError'; this.code = code || 'ATTACHMENT_ERROR'; }\n}\nconst AttachmentId = (value) => value || ('attachment-' + Date.now().toString(36));\nclass AttachmentStore {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'attachments'; this.imageLimits = { maxImageBytes: 8 * 1024 * 1024, maxImagesPerMessage: 8, maxMessageImageBytes: 16 * 1024 * 1024, maxImagePixels: 16000000, mediaTypes: ['image/png', 'image/jpeg', 'image/webp', 'image/gif'] }; }\n  async validateImage() {}\n  async saveImage(input) { throw new AttachmentError('attachment saving is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n  async readImage() { throw new AttachmentError('attachment reading is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n}\n\nexport { AttachmentStore, AttachmentError, AttachmentId };\nexport default AttachmentStore;\n\n\nconst ImageVariantId = (value) => value || ('imgv-' + Math.random().toString(36).slice(2, 10));\nfunction isAttachmentError(error) { return !!error && typeof error === 'object' && error.name === 'AttachmentError' && typeof error.code === 'string'; }\nfunction isImageAdmissionError(error) { return isAttachmentError(error) && /IMAGE|ATTACHMENT/.test(error.code || ''); }\nfunction longEdgeDimensions(width, height, maxLongEdge) { const long = Math.max(width || 0, height || 0); if (!long || !maxLongEdge || long <= maxLongEdge) return { width: width || 0, height: height || 0 }; const scale = maxLongEdge / long; return { width: Math.max(1, Math.round((width || 0) * scale)), height: Math.max(1, Math.round((height || 0) * scale)) }; }\nfunction requestImageDimensions(width, height, maxLongEdge, maxPixels) { let d = longEdgeDimensions(width, height, maxLongEdge); if (maxPixels && d.width * d.height > maxPixels) { const s = Math.sqrt(maxPixels / (d.width * d.height)); d = { width: Math.max(1, Math.floor(d.width * s)), height: Math.max(1, Math.floor(d.height * s)) }; } return d; }\nasync function admitEncodedFile(input) { if (!input || !input.data) throw new AttachmentError('encoded file data is required', 'ATTACHMENT_INVALID'); return input; }\nasync function admitEncodedImages(input) { return Array.isArray(input) ? input.slice() : []; }\n\nexport { ImageVariantId, isAttachmentError, isImageAdmissionError, longEdgeDimensions, requestImageDimensions, admitEncodedFile, admitEncodedImages };\n";
const DSH_ATTACHMENT_SHIM_CJS = "'use strict';\n\nclass AttachmentError extends Error {\n  constructor(message, code) { super(message || 'attachment error'); this.name = 'AttachmentError'; this.code = code || 'ATTACHMENT_ERROR'; }\n}\nconst AttachmentId = (value) => value || ('attachment-' + Date.now().toString(36));\nclass AttachmentStore {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'attachments'; this.imageLimits = { maxImageBytes: 8 * 1024 * 1024, maxImagesPerMessage: 8, maxMessageImageBytes: 16 * 1024 * 1024, maxImagePixels: 16000000, mediaTypes: ['image/png', 'image/jpeg', 'image/webp', 'image/gif'] }; }\n  async validateImage() {}\n  async saveImage(input) { throw new AttachmentError('attachment saving is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n  async readImage() { throw new AttachmentError('attachment reading is unavailable in the sidecar', 'ATTACHMENT_UNAVAILABLE'); }\n}\n\nmodule.exports = { AttachmentStore, AttachmentError, AttachmentId };\nmodule.exports.default = AttachmentStore;\n\n\nconst ImageVariantId = (value) => value || ('imgv-' + Math.random().toString(36).slice(2, 10));\nfunction isAttachmentError(error) { return !!error && typeof error === 'object' && error.name === 'AttachmentError' && typeof error.code === 'string'; }\nfunction isImageAdmissionError(error) { return isAttachmentError(error) && /IMAGE|ATTACHMENT/.test(error.code || ''); }\nfunction longEdgeDimensions(width, height, maxLongEdge) { const long = Math.max(width || 0, height || 0); if (!long || !maxLongEdge || long <= maxLongEdge) return { width: width || 0, height: height || 0 }; const scale = maxLongEdge / long; return { width: Math.max(1, Math.round((width || 0) * scale)), height: Math.max(1, Math.round((height || 0) * scale)) }; }\nfunction requestImageDimensions(width, height, maxLongEdge, maxPixels) { let d = longEdgeDimensions(width, height, maxLongEdge); if (maxPixels && d.width * d.height > maxPixels) { const s = Math.sqrt(maxPixels / (d.width * d.height)); d = { width: Math.max(1, Math.floor(d.width * s)), height: Math.max(1, Math.floor(d.height * s)) }; } return d; }\nasync function admitEncodedFile(input) { if (!input || !input.data) throw new AttachmentError('encoded file data is required', 'ATTACHMENT_INVALID'); return input; }\nasync function admitEncodedImages(input) { return Array.isArray(input) ? input.slice() : []; }\n\nmodule.exports.ImageVariantId = ImageVariantId;\nmodule.exports.isAttachmentError = isAttachmentError;\nmodule.exports.isImageAdmissionError = isImageAdmissionError;\nmodule.exports.longEdgeDimensions = longEdgeDimensions;\nmodule.exports.requestImageDimensions = requestImageDimensions;\nmodule.exports.admitEncodedFile = admitEncodedFile;\nmodule.exports.admitEncodedImages = admitEncodedImages;\n";

const DSH_SESSION_SHIM_ESM = "\nclass SessionForkError extends Error { constructor(message, code) { super(message || 'session fork failed'); this.name = 'SessionForkError'; this.code = code || 'SESSION_FORK_FAILED'; } }\nclass Session {\n  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }\n  static create(id, seed, header) { return new Session(id, seed, header); }\n  static fromRestore(id, seed, header) { return new Session(id, seed, header); }\n  get events() { return this._events.slice(); }\n  get seq() { return this._events.length; }\n  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }\n  requestHeader() { return undefined; }\n  requestContext() { return undefined; }\n  deriveMessages() { return this._events.slice(); }\n}\nclass SessionStore {\n  constructor(ctx) { this.ctx = ctx; }\n  create(id, options) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.create(typeof id === 'string' ? Object.assign({ id }, options || {}) : id || {}) : new Session(id && id.id); }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  delete(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.delete(id) : false; }\n}\nclass SessionPreparation {}\nfunction canonicalHeader(header) { return header || {}; }\nfunction headerEquals(a, b) { return JSON.stringify(a) === JSON.stringify(b); }\nfunction isJsonValue(value) { return value === null || ['string', 'number', 'boolean'].includes(typeof value) || Array.isArray(value) || (typeof value === 'object' && !value || (!!value && typeof value === 'object')); }\nfunction snapshotJsonValue(value) { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } }\nfunction snapshotSessionEvent(event) { return snapshotJsonValue(event); }\nfunction adoptSessionEvent(event) { return event; }\nfunction foldRequestHeader() { return undefined; }\nfunction foldSurface() { return []; }\nfunction deriveEventMessage(event) { return event; }\nfunction findLastMessageTurnEnd() { return -1; }\nfunction interruptedTurnClosers() { return []; }\nfunction isAppendSurfaceEvent() { return false; }\nfunction isReplacementSurfaceEvent() { return false; }\nfunction isSurfaceEligibleType() { return true; }\nfunction isSurfaceEvent() { return false; }\nfunction lastActivityTime(session) { return session && session.events && session.events.length ? session.events[session.events.length - 1].time : 0; }\nfunction packChunkRuns(events) { return events; }\nconst SESSION_FORMAT_VERSION = 1;\nconst TOOL_NOT_STARTED = 'not-started';\nconst TOOL_OUTCOME_UNKNOWN = 'unknown';\nconst SessionId = (value) => value || ('session-' + Date.now().toString(36));\n\nexport { Session, SessionStore, SessionForkError, SessionPreparation, SESSION_FORMAT_VERSION, TOOL_NOT_STARTED, TOOL_OUTCOME_UNKNOWN, SessionId, canonicalHeader, headerEquals, isJsonValue, snapshotJsonValue, snapshotSessionEvent, adoptSessionEvent, foldRequestHeader, foldSurface, deriveEventMessage, findLastMessageTurnEnd, interruptedTurnClosers, isAppendSurfaceEvent, isReplacementSurfaceEvent, isSurfaceEligibleType, isSurfaceEvent, lastActivityTime, packChunkRuns };\nexport default SessionStore;\n\n\nconst SessionSeq = (value) => { if (!Number.isSafeInteger(value) || value < 0) throw new TypeError('SessionSeq must be a non-negative safe integer'); return value; };\nconst SessionLogOffset = (value) => { if (!Number.isSafeInteger(value) || value < 0) throw new TypeError('SessionLogOffset must be a non-negative safe integer'); return value; };\nconst KNOWN_SESSION_EVENT_TYPES = new Set(['action-cards/decision','agent-preset/selected','agent/inbox/spliced','approval/asked','approval/decided','approval/policy','assistant/attempt','assistant/message','command/done','command/run','compaction/end','compaction/prune','compaction/start','compaction/summary','deliverables/presented','developer/message','environment/change','feedback/message-delete','feedback/message-put','feedback/record','goal/change','hook/invoked','hook/result','image/offload','job/registered','job/settled','message','model/selected','plan/change','session/end-seed','session/start','step/end','step/start','subagent/started','subagent/settled','tool/call','tool/result','turn/end','turn/start','user/message','workspace-root/change']);\nconst MESSAGE_PROJECTION_EVENT_TYPES = new Set(['assistant/message','developer/message','user/message','tool/result','command/run','command/done','compaction/summary']);\nclass ToolCallRecovery { constructor(cause) { this.cause = cause; this.pendingCalls = new Map(); } }\nfunction encodeSeqRanges(values) { const sorted = Array.from(new Set(values || [])).sort((a, b) => a - b); const out = []; for (const v of sorted) { const last = out[out.length - 1]; if (last && typeof last === 'object' && last.end === v - 1) last.end = v; else out.push(v); } return out; }\nfunction decodeSeqRanges(value, maxEntries) { const out = []; for (const entry of Array.isArray(value) ? value : []) { if (typeof entry === 'number') out.push(SessionSeq(entry)); else if (entry && typeof entry === 'object') for (let s = entry.start; s <= entry.end; s += 1) { out.push(SessionSeq(s)); if (maxEntries && out.length > maxEntries) return out; } } return out; }\nfunction buildForkSeed(events, boundary) { const seed = (events || []).filter((e) => e.seq <= boundary).slice(); seed.push({ type: 'session/end-seed', seq: SessionSeq(boundary + 1), time: Date.now(), data: {} }); return seed; }\nfunction buildSessionHeader(input) { return Object.assign({ formatVersion: SESSION_FORMAT_VERSION, id: (input && input.id) || SessionId(), createdAt: Date.now() }, input || {}); }\nfunction checkSessionLog(events) { const issues = []; (events || []).forEach((event, index) => { if (!event || typeof event.type !== 'string') issues.push('event ' + index + ' has no type'); if (event && event.seq !== index) issues.push('event ' + index + ' has non-contiguous seq'); }); return { ok: issues.length === 0, issues }; }\nfunction needsInheritedSeedMarker(header) { return !!(header && header.forkedFrom); }\nfunction validateSessionEventData(event) { return event && event.data !== undefined; }\nfunction validateSurfaceMetadata(event) { return event && event.surface; }\nfunction assertSourceEventReferences(event) { return event; }\n\nexport { SessionSeq, SessionLogOffset, KNOWN_SESSION_EVENT_TYPES, MESSAGE_PROJECTION_EVENT_TYPES, ToolCallRecovery, encodeSeqRanges, decodeSeqRanges, buildForkSeed, buildSessionHeader, checkSessionLog, needsInheritedSeedMarker, validateSessionEventData, validateSurfaceMetadata, assertSourceEventReferences };\n";
const DSH_SESSION_SHIM_CJS = "'use strict';\n\nclass SessionForkError extends Error { constructor(message, code) { super(message || 'session fork failed'); this.name = 'SessionForkError'; this.code = code || 'SESSION_FORK_FAILED'; } }\nclass Session {\n  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }\n  static create(id, seed, header) { return new Session(id, seed, header); }\n  static fromRestore(id, seed, header) { return new Session(id, seed, header); }\n  get events() { return this._events.slice(); }\n  get seq() { return this._events.length; }\n  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }\n  requestHeader() { return undefined; }\n  requestContext() { return undefined; }\n  deriveMessages() { return this._events.slice(); }\n}\nclass SessionStore {\n  constructor(ctx) { this.ctx = ctx; }\n  create(id, options) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.create(typeof id === 'string' ? Object.assign({ id }, options || {}) : id || {}) : new Session(id && id.id); }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  delete(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.delete(id) : false; }\n}\nclass SessionPreparation {}\nfunction canonicalHeader(header) { return header || {}; }\nfunction headerEquals(a, b) { return JSON.stringify(a) === JSON.stringify(b); }\nfunction isJsonValue(value) { return value === null || ['string', 'number', 'boolean'].includes(typeof value) || Array.isArray(value) || (typeof value === 'object' && !value || (!!value && typeof value === 'object')); }\nfunction snapshotJsonValue(value) { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } }\nfunction snapshotSessionEvent(event) { return snapshotJsonValue(event); }\nfunction adoptSessionEvent(event) { return event; }\nfunction foldRequestHeader() { return undefined; }\nfunction foldSurface() { return []; }\nfunction deriveEventMessage(event) { return event; }\nfunction findLastMessageTurnEnd() { return -1; }\nfunction interruptedTurnClosers() { return []; }\nfunction isAppendSurfaceEvent() { return false; }\nfunction isReplacementSurfaceEvent() { return false; }\nfunction isSurfaceEligibleType() { return true; }\nfunction isSurfaceEvent() { return false; }\nfunction lastActivityTime(session) { return session && session.events && session.events.length ? session.events[session.events.length - 1].time : 0; }\nfunction packChunkRuns(events) { return events; }\nconst SESSION_FORMAT_VERSION = 1;\nconst TOOL_NOT_STARTED = 'not-started';\nconst TOOL_OUTCOME_UNKNOWN = 'unknown';\nconst SessionId = (value) => value || ('session-' + Date.now().toString(36));\n\nmodule.exports = { Session, SessionStore, SessionForkError, SessionPreparation, SESSION_FORMAT_VERSION, TOOL_NOT_STARTED, TOOL_OUTCOME_UNKNOWN, SessionId, canonicalHeader, headerEquals, isJsonValue, snapshotJsonValue, snapshotSessionEvent, adoptSessionEvent, foldRequestHeader, foldSurface, deriveEventMessage, findLastMessageTurnEnd, interruptedTurnClosers, isAppendSurfaceEvent, isReplacementSurfaceEvent, isSurfaceEligibleType, isSurfaceEvent, lastActivityTime, packChunkRuns };\nmodule.exports.default = SessionStore;\n\n\nconst SessionSeq = (value) => { if (!Number.isSafeInteger(value) || value < 0) throw new TypeError('SessionSeq must be a non-negative safe integer'); return value; };\nconst SessionLogOffset = (value) => { if (!Number.isSafeInteger(value) || value < 0) throw new TypeError('SessionLogOffset must be a non-negative safe integer'); return value; };\nconst KNOWN_SESSION_EVENT_TYPES = new Set(['action-cards/decision','agent-preset/selected','agent/inbox/spliced','approval/asked','approval/decided','approval/policy','assistant/attempt','assistant/message','command/done','command/run','compaction/end','compaction/prune','compaction/start','compaction/summary','deliverables/presented','developer/message','environment/change','feedback/message-delete','feedback/message-put','feedback/record','goal/change','hook/invoked','hook/result','image/offload','job/registered','job/settled','message','model/selected','plan/change','session/end-seed','session/start','step/end','step/start','subagent/started','subagent/settled','tool/call','tool/result','turn/end','turn/start','user/message','workspace-root/change']);\nconst MESSAGE_PROJECTION_EVENT_TYPES = new Set(['assistant/message','developer/message','user/message','tool/result','command/run','command/done','compaction/summary']);\nclass ToolCallRecovery { constructor(cause) { this.cause = cause; this.pendingCalls = new Map(); } }\nfunction encodeSeqRanges(values) { const sorted = Array.from(new Set(values || [])).sort((a, b) => a - b); const out = []; for (const v of sorted) { const last = out[out.length - 1]; if (last && typeof last === 'object' && last.end === v - 1) last.end = v; else out.push(v); } return out; }\nfunction decodeSeqRanges(value, maxEntries) { const out = []; for (const entry of Array.isArray(value) ? value : []) { if (typeof entry === 'number') out.push(SessionSeq(entry)); else if (entry && typeof entry === 'object') for (let s = entry.start; s <= entry.end; s += 1) { out.push(SessionSeq(s)); if (maxEntries && out.length > maxEntries) return out; } } return out; }\nfunction buildForkSeed(events, boundary) { const seed = (events || []).filter((e) => e.seq <= boundary).slice(); seed.push({ type: 'session/end-seed', seq: SessionSeq(boundary + 1), time: Date.now(), data: {} }); return seed; }\nfunction buildSessionHeader(input) { return Object.assign({ formatVersion: SESSION_FORMAT_VERSION, id: (input && input.id) || SessionId(), createdAt: Date.now() }, input || {}); }\nfunction checkSessionLog(events) { const issues = []; (events || []).forEach((event, index) => { if (!event || typeof event.type !== 'string') issues.push('event ' + index + ' has no type'); if (event && event.seq !== index) issues.push('event ' + index + ' has non-contiguous seq'); }); return { ok: issues.length === 0, issues }; }\nfunction needsInheritedSeedMarker(header) { return !!(header && header.forkedFrom); }\nfunction validateSessionEventData(event) { return event && event.data !== undefined; }\nfunction validateSurfaceMetadata(event) { return event && event.surface; }\nfunction assertSourceEventReferences(event) { return event; }\n\nmodule.exports.SessionSeq = SessionSeq;\nmodule.exports.SessionLogOffset = SessionLogOffset;\nmodule.exports.KNOWN_SESSION_EVENT_TYPES = KNOWN_SESSION_EVENT_TYPES;\nmodule.exports.MESSAGE_PROJECTION_EVENT_TYPES = MESSAGE_PROJECTION_EVENT_TYPES;\nmodule.exports.ToolCallRecovery = ToolCallRecovery;\nmodule.exports.encodeSeqRanges = encodeSeqRanges;\nmodule.exports.decodeSeqRanges = decodeSeqRanges;\nmodule.exports.buildForkSeed = buildForkSeed;\nmodule.exports.buildSessionHeader = buildSessionHeader;\nmodule.exports.checkSessionLog = checkSessionLog;\nmodule.exports.needsInheritedSeedMarker = needsInheritedSeedMarker;\nmodule.exports.validateSessionEventData = validateSessionEventData;\nmodule.exports.validateSurfaceMetadata = validateSurfaceMetadata;\nmodule.exports.assertSourceEventReferences = assertSourceEventReferences;\n";
const DSH_AGENT_SHIM_ESM = "\nclass AgentRegistry {\n  constructor(ctx) { this.ctx = ctx; }\n  register(agent) { return this.ctx.agents.register(agent); }\n  get(id) { return this.ctx.agents.get(id); }\n  list() { return this.ctx.agents.list(); }\n}\nclass Inbox { constructor() { this.items = []; } push(item) { this.items.push(item); return item; } take() { return this.items.shift(); } get size() { return this.items.length; } }\nfunction agentCarrier(agent) { return agent; }\nfunction agentEvents(agent) { return agent && agent.events ? agent.events : []; }\nfunction assembleContextFor(agent) { return agent; }\nfunction emitAgentEvent() {}\nfunction foldConsumedWork(events) { return events; }\nfunction installModelSelection(agent, selection) { return Object.assign({}, agent || {}, { model: selection }); }\n\nexport { AgentRegistry, Inbox, agentCarrier, agentEvents, assembleContextFor, emitAgentEvent, foldConsumedWork, installModelSelection };\nexport default AgentRegistry;\n\n\nclass AgentModel { constructor(provider, model) { this.provider = provider; this.model = model; this.id = (model && (model.id || model.model)) || String(model || ''); if (model && typeof model === 'object') Object.assign(this, model); } }\nconst modelSelectionProjectionDefinition = { key: 'modelSelection', stateVersion: 0, init: () => undefined, apply: (state, event) => event && event.type === 'model/selected' ? event.data : state };\nfunction foldConsumedWorkForEvent(state, event) { if (!event || !event.data) return state; const next = Object.assign({ turns: 0, steps: 0, tools: 0 }, state || {}); if (event.type === 'turn/end') next.turns += 1; if (event.type === 'step/end') next.steps += 1; if (event.type === 'tool/result') next.tools += 1; return next; }\n\nexport { AgentModel, modelSelectionProjectionDefinition, foldConsumedWorkForEvent };\n";
const DSH_AGENT_SHIM_CJS = "'use strict';\n\nclass AgentRegistry {\n  constructor(ctx) { this.ctx = ctx; }\n  register(agent) { return this.ctx.agents.register(agent); }\n  get(id) { return this.ctx.agents.get(id); }\n  list() { return this.ctx.agents.list(); }\n}\nclass Inbox { constructor() { this.items = []; } push(item) { this.items.push(item); return item; } take() { return this.items.shift(); } get size() { return this.items.length; } }\nfunction agentCarrier(agent) { return agent; }\nfunction agentEvents(agent) { return agent && agent.events ? agent.events : []; }\nfunction assembleContextFor(agent) { return agent; }\nfunction emitAgentEvent() {}\nfunction foldConsumedWork(events) { return events; }\nfunction installModelSelection(agent, selection) { return Object.assign({}, agent || {}, { model: selection }); }\n\nmodule.exports = { AgentRegistry, Inbox, agentCarrier, agentEvents, assembleContextFor, emitAgentEvent, foldConsumedWork, installModelSelection };\nmodule.exports.default = AgentRegistry;\n\n\nclass AgentModel { constructor(provider, model) { this.provider = provider; this.model = model; this.id = (model && (model.id || model.model)) || String(model || ''); if (model && typeof model === 'object') Object.assign(this, model); } }\nconst modelSelectionProjectionDefinition = { key: 'modelSelection', stateVersion: 0, init: () => undefined, apply: (state, event) => event && event.type === 'model/selected' ? event.data : state };\nfunction foldConsumedWorkForEvent(state, event) { if (!event || !event.data) return state; const next = Object.assign({ turns: 0, steps: 0, tools: 0 }, state || {}); if (event.type === 'turn/end') next.turns += 1; if (event.type === 'step/end') next.steps += 1; if (event.type === 'tool/result') next.tools += 1; return next; }\n\nmodule.exports.AgentModel = AgentModel;\nmodule.exports.modelSelectionProjectionDefinition = modelSelectionProjectionDefinition;\nmodule.exports.foldConsumedWorkForEvent = foldConsumedWorkForEvent;\n";
const DSH_SCOPE_SHIM_ESM = "\nclass NamedEntries { constructor(entries) { this.entries = entries || {}; } get(key) { return this.entries[key]; } set(key, value) { this.entries[key] = value; return this; } }\nclass AnonymousEntries { constructor(items) { this.items = items || []; } }\nclass ScopedLayers { constructor() { this.layers = []; } }\nconst ScopeKey = Symbol.for('eta.dsh.scope.key');\nfunction createScope(key) { return { key, parent: null }; }\nfunction isScopeCarrier(value) { return !!value && typeof value === 'object' && !!value[ScopeKey]; }\nfunction scopeOf(value) { return value && value.scope ? value.scope : undefined; }\nfunction scopeParentOf(scope) { return scope && scope.parent ? scope.parent : undefined; }\nfunction scopeChainOf(scope) { const chain = []; let current = scope; while (current) { chain.push(current); current = current.parent; } return chain; }\nfunction scopeTarget(value) { return value; }\nfunction bindScopeParent(child, parent) { if (child && typeof child === 'object') child.parent = parent; return child; }\nfunction carrierKeyOf(key) { return key; }\n\nexport { NamedEntries, AnonymousEntries, ScopedLayers, ScopeKey, createScope, isScopeCarrier, scopeOf, scopeParentOf, scopeChainOf, scopeTarget, bindScopeParent, carrierKeyOf };\n";
const DSH_SCOPE_SHIM_CJS = "'use strict';\n\nclass NamedEntries { constructor(entries) { this.entries = entries || {}; } get(key) { return this.entries[key]; } set(key, value) { this.entries[key] = value; return this; } }\nclass AnonymousEntries { constructor(items) { this.items = items || []; } }\nclass ScopedLayers { constructor() { this.layers = []; } }\nconst ScopeKey = Symbol.for('eta.dsh.scope.key');\nfunction createScope(key) { return { key, parent: null }; }\nfunction isScopeCarrier(value) { return !!value && typeof value === 'object' && !!value[ScopeKey]; }\nfunction scopeOf(value) { return value && value.scope ? value.scope : undefined; }\nfunction scopeParentOf(scope) { return scope && scope.parent ? scope.parent : undefined; }\nfunction scopeChainOf(scope) { const chain = []; let current = scope; while (current) { chain.push(current); current = current.parent; } return chain; }\nfunction scopeTarget(value) { return value; }\nfunction bindScopeParent(child, parent) { if (child && typeof child === 'object') child.parent = parent; return child; }\nfunction carrierKeyOf(key) { return key; }\n\nmodule.exports = { NamedEntries, AnonymousEntries, ScopedLayers, ScopeKey, createScope, isScopeCarrier, scopeOf, scopeParentOf, scopeChainOf, scopeTarget, bindScopeParent, carrierKeyOf };\n";

const DSH_ERROR_SHIM_ESM = "\nclass HarnessError extends Error {\n  constructor(message, code, options) { super(message || 'harness error', options); this.code = code || 'HARNESS_ERROR'; this.name = new.target.name || 'HarnessError'; }\n}\nfunction errorMessage(error) {\n  try {\n    if (error instanceof Error) return error.message;\n    if (error && typeof error === 'object' && typeof error.message === 'string') return error.message;\n    const text = JSON.stringify(error);\n    return text === undefined ? String(error) : text;\n  } catch { return '<unprintable thrown value>'; }\n}\n\nexport { HarnessError, errorMessage };\nexport default HarnessError;\n";
const DSH_ERROR_SHIM_CJS = "'use strict';\n\nclass HarnessError extends Error {\n  constructor(message, code, options) { super(message || 'harness error', options); this.code = code || 'HARNESS_ERROR'; this.name = new.target.name || 'HarnessError'; }\n}\nfunction errorMessage(error) {\n  try {\n    if (error instanceof Error) return error.message;\n    if (error && typeof error === 'object' && typeof error.message === 'string') return error.message;\n    const text = JSON.stringify(error);\n    return text === undefined ? String(error) : text;\n  } catch { return '<unprintable thrown value>'; }\n}\n\nmodule.exports = HarnessError;\nmodule.exports.HarnessError = HarnessError;\nmodule.exports.errorMessage = errorMessage;\n";
const DSH_BRAND_SHIM_ESM = "\nfunction brandString(value) { if (typeof value !== 'string') throw new TypeError('expected string'); return value; }\nfunction brandNumber(value) { if (typeof value !== 'number' || !Number.isFinite(value)) throw new TypeError('expected finite number'); return value; }\n\nexport { brandString, brandNumber };\n";
const DSH_BRAND_SHIM_CJS = "'use strict';\n\nfunction brandString(value) { if (typeof value !== 'string') throw new TypeError('expected string'); return value; }\nfunction brandNumber(value) { if (typeof value !== 'number' || !Number.isFinite(value)) throw new TypeError('expected finite number'); return value; }\n\nmodule.exports.brandString = brandString;\nmodule.exports.brandNumber = brandNumber;\n";
const DSH_VALUES_SHIM_ESM = "\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction isJsonValue(value) { if (value === null || typeof value === 'string' || typeof value === 'boolean') return true; if (typeof value === 'number') return Number.isFinite(value); if (Array.isArray(value)) return value.every(isJsonValue); if (typeof value === 'object') return Object.keys(value).every((k) => value[k] !== undefined && isJsonValue(value[k])); return false; }\nfunction snapshotJsonValue(value) { if (value === undefined) return undefined; return JSON.parse(JSON.stringify(value)); }\nfunction deepEqualJson(a, b) { if (a === b) return true; try { return JSON.stringify(a) === JSON.stringify(b); } catch { return false; } }\nfunction deepFreeze(value) { if (value && typeof value === 'object' && !Object.isFrozen(value)) { Object.freeze(value); for (const key of Object.keys(value)) deepFreeze(value[key]); } return value; }\nfunction hasPlainPrototype(value) { return !!value && typeof value === 'object' && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null); }\nclass WeakMapWithValues { constructor(entries) { this.map = new WeakMap(); if (entries) for (const [k, v] of entries) this.map.set(k, v); } get(k) { return this.map.get(k); } set(k, v) { this.map.set(k, v); return this; } has(k) { return this.map.has(k); } delete(k) { return this.map.delete(k); } getOrCreate(k, create) { if (this.map.has(k)) return this.map.get(k); const v = create(); this.map.set(k, v); return v; } }\nclass PartialArguments { constructor(raw, value) { this.raw = raw || ''; this.value = value; } }\nfunction readBrowserModel() { return undefined; }\nfunction readBrowserUserAgent() { return undefined; }\n\nexport { assertNever, isJsonValue, snapshotJsonValue, deepEqualJson, deepFreeze, hasPlainPrototype, WeakMapWithValues, PartialArguments, readBrowserModel, readBrowserUserAgent };\n";
const DSH_VALUES_SHIM_CJS = "'use strict';\n\nfunction assertNever(value) { throw new Error('unexpected value: ' + String(value)); }\nfunction isJsonValue(value) { if (value === null || typeof value === 'string' || typeof value === 'boolean') return true; if (typeof value === 'number') return Number.isFinite(value); if (Array.isArray(value)) return value.every(isJsonValue); if (typeof value === 'object') return Object.keys(value).every((k) => value[k] !== undefined && isJsonValue(value[k])); return false; }\nfunction snapshotJsonValue(value) { if (value === undefined) return undefined; return JSON.parse(JSON.stringify(value)); }\nfunction deepEqualJson(a, b) { if (a === b) return true; try { return JSON.stringify(a) === JSON.stringify(b); } catch { return false; } }\nfunction deepFreeze(value) { if (value && typeof value === 'object' && !Object.isFrozen(value)) { Object.freeze(value); for (const key of Object.keys(value)) deepFreeze(value[key]); } return value; }\nfunction hasPlainPrototype(value) { return !!value && typeof value === 'object' && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null); }\nclass WeakMapWithValues { constructor(entries) { this.map = new WeakMap(); if (entries) for (const [k, v] of entries) this.map.set(k, v); } get(k) { return this.map.get(k); } set(k, v) { this.map.set(k, v); return this; } has(k) { return this.map.has(k); } delete(k) { return this.map.delete(k); } getOrCreate(k, create) { if (this.map.has(k)) return this.map.get(k); const v = create(); this.map.set(k, v); return v; } }\nclass PartialArguments { constructor(raw, value) { this.raw = raw || ''; this.value = value; } }\nfunction readBrowserModel() { return undefined; }\nfunction readBrowserUserAgent() { return undefined; }\n\nmodule.exports.assertNever = assertNever;\nmodule.exports.isJsonValue = isJsonValue;\nmodule.exports.snapshotJsonValue = snapshotJsonValue;\nmodule.exports.deepEqualJson = deepEqualJson;\nmodule.exports.deepFreeze = deepFreeze;\nmodule.exports.hasPlainPrototype = hasPlainPrototype;\nmodule.exports.WeakMapWithValues = WeakMapWithValues;\nmodule.exports.PartialArguments = PartialArguments;\nmodule.exports.readBrowserModel = readBrowserModel;\nmodule.exports.readBrowserUserAgent = readBrowserUserAgent;\n";
const DSH_TIME_SHIM_ESM = "\nclass Duration {\n  constructor(span) { this.span = span; Object.freeze(this); }\n  static fromMilliseconds(ms) { if (!Number.isFinite(ms)) throw new TypeError('duration milliseconds must be finite'); if (Math.abs(ms) > Number.MAX_SAFE_INTEGER) throw new TypeError('duration out of range'); return new Duration(ms); }\n  decompose() { if (this.span < 0) throw new RangeError('a negative duration has no whole-part decomposition'); let seconds = Math.floor(this.span / 1000); const days = Math.floor(seconds / 86400); seconds %= 86400; const hours = Math.floor(seconds / 3600); seconds %= 3600; const minutes = Math.floor(seconds / 60); seconds %= 60; return Object.freeze({ days, hours, minutes, seconds, milliseconds: this.span - Math.floor(this.span / 1000) * 1000 }); }\n  get milliseconds() { return this.span; }\n}\nconst MAX_FOUR_DIGIT_YEAR_MS = 253402300799999;\nconst MIN_FOUR_DIGIT_YEAR_MS = -62135596800000;\nfunction canonicalizeTimeZone(value) { try { const zone = new Intl.DateTimeFormat('en', { timeZone: value }).resolvedOptions().timeZone; return zone ? { kind: 'accepted', timeZone: zone } : { kind: 'rejected', reason: 'invalid' }; } catch { return { kind: 'rejected', reason: 'invalid' }; } }\nfunction canonicalClientTimeZone(value) { const r = canonicalizeTimeZone(value); return r.kind === 'accepted' ? r.timeZone : undefined; }\nfunction isFourDigitYearInstant(ms) { return typeof ms === 'number' && ms >= MIN_FOUR_DIGIT_YEAR_MS && ms <= MAX_FOUR_DIGIT_YEAR_MS; }\nfunction fourDigitYearEpoch() { return 0; }\nfunction formatFourDigitYearInstant(ms) { return new Date(ms).toISOString().replace(/^[+-]/, ''); }\nfunction parseOffsetInstant(text) { const ms = Date.parse(text); return Number.isFinite(ms) ? ms : undefined; }\nfunction parseLocalCalendar(value) { return value && typeof value === 'object' ? value : undefined; }\nfunction resolveLocalInstant(value) { return value instanceof Date ? value.getTime() : undefined; }\nclass Cron { constructor(expression) { this.expression = expression; } next() { return undefined; } }\nconst CRON_SEARCH_HORIZON_YEARS = 5;\nclass RRule { constructor(rule) { this.rule = rule; } between() { return []; } }\n\nexport { Duration, MAX_FOUR_DIGIT_YEAR_MS, MIN_FOUR_DIGIT_YEAR_MS, canonicalizeTimeZone, canonicalClientTimeZone, isFourDigitYearInstant, fourDigitYearEpoch, formatFourDigitYearInstant, parseOffsetInstant, parseLocalCalendar, resolveLocalInstant, Cron, CRON_SEARCH_HORIZON_YEARS, RRule };\n";
const DSH_TIME_SHIM_CJS = "'use strict';\n\nclass Duration {\n  constructor(span) { this.span = span; Object.freeze(this); }\n  static fromMilliseconds(ms) { if (!Number.isFinite(ms)) throw new TypeError('duration milliseconds must be finite'); if (Math.abs(ms) > Number.MAX_SAFE_INTEGER) throw new TypeError('duration out of range'); return new Duration(ms); }\n  decompose() { if (this.span < 0) throw new RangeError('a negative duration has no whole-part decomposition'); let seconds = Math.floor(this.span / 1000); const days = Math.floor(seconds / 86400); seconds %= 86400; const hours = Math.floor(seconds / 3600); seconds %= 3600; const minutes = Math.floor(seconds / 60); seconds %= 60; return Object.freeze({ days, hours, minutes, seconds, milliseconds: this.span - Math.floor(this.span / 1000) * 1000 }); }\n  get milliseconds() { return this.span; }\n}\nconst MAX_FOUR_DIGIT_YEAR_MS = 253402300799999;\nconst MIN_FOUR_DIGIT_YEAR_MS = -62135596800000;\nfunction canonicalizeTimeZone(value) { try { const zone = new Intl.DateTimeFormat('en', { timeZone: value }).resolvedOptions().timeZone; return zone ? { kind: 'accepted', timeZone: zone } : { kind: 'rejected', reason: 'invalid' }; } catch { return { kind: 'rejected', reason: 'invalid' }; } }\nfunction canonicalClientTimeZone(value) { const r = canonicalizeTimeZone(value); return r.kind === 'accepted' ? r.timeZone : undefined; }\nfunction isFourDigitYearInstant(ms) { return typeof ms === 'number' && ms >= MIN_FOUR_DIGIT_YEAR_MS && ms <= MAX_FOUR_DIGIT_YEAR_MS; }\nfunction fourDigitYearEpoch() { return 0; }\nfunction formatFourDigitYearInstant(ms) { return new Date(ms).toISOString().replace(/^[+-]/, ''); }\nfunction parseOffsetInstant(text) { const ms = Date.parse(text); return Number.isFinite(ms) ? ms : undefined; }\nfunction parseLocalCalendar(value) { return value && typeof value === 'object' ? value : undefined; }\nfunction resolveLocalInstant(value) { return value instanceof Date ? value.getTime() : undefined; }\nclass Cron { constructor(expression) { this.expression = expression; } next() { return undefined; } }\nconst CRON_SEARCH_HORIZON_YEARS = 5;\nclass RRule { constructor(rule) { this.rule = rule; } between() { return []; } }\n\nmodule.exports.Duration = Duration;\nmodule.exports.MAX_FOUR_DIGIT_YEAR_MS = MAX_FOUR_DIGIT_YEAR_MS;\nmodule.exports.MIN_FOUR_DIGIT_YEAR_MS = MIN_FOUR_DIGIT_YEAR_MS;\nmodule.exports.canonicalizeTimeZone = canonicalizeTimeZone;\nmodule.exports.canonicalClientTimeZone = canonicalClientTimeZone;\nmodule.exports.isFourDigitYearInstant = isFourDigitYearInstant;\nmodule.exports.fourDigitYearEpoch = fourDigitYearEpoch;\nmodule.exports.formatFourDigitYearInstant = formatFourDigitYearInstant;\nmodule.exports.parseOffsetInstant = parseOffsetInstant;\nmodule.exports.parseLocalCalendar = parseLocalCalendar;\nmodule.exports.resolveLocalInstant = resolveLocalInstant;\nmodule.exports.Cron = Cron;\nmodule.exports.CRON_SEARCH_HORIZON_YEARS = CRON_SEARCH_HORIZON_YEARS;\nmodule.exports.RRule = RRule;\n";
const DSH_PROJECTION_SHIM_ESM = "\nclass SessionProjectionRegistry {\n  constructor(ctx) { this.ctx = ctx; this.name = 'sessionProjections'; }\n  register(definition) { if (!this.ctx || !this.ctx.sessionProjections) throw new Error('sessionProjections service is unavailable'); return this.ctx.sessionProjections.register(definition); }\n  unregister(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.unregister ? this.ctx.sessionProjections.unregister(key) : false; }\n  list() { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.list ? this.ctx.sessionProjections.list() : []; }\n  get(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.get ? this.ctx.sessionProjections.get(key) : undefined; }\n  has(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.has ? this.ctx.sessionProjections.has(key) : false; }\n}\nSessionProjectionRegistry.inject = [];\nSessionProjectionRegistry.Config = {};\n\nexport { SessionProjectionRegistry };\nexport default SessionProjectionRegistry;\n";
const DSH_PROJECTION_SHIM_CJS = "'use strict';\n\nclass SessionProjectionRegistry {\n  constructor(ctx) { this.ctx = ctx; this.name = 'sessionProjections'; }\n  register(definition) { if (!this.ctx || !this.ctx.sessionProjections) throw new Error('sessionProjections service is unavailable'); return this.ctx.sessionProjections.register(definition); }\n  unregister(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.unregister ? this.ctx.sessionProjections.unregister(key) : false; }\n  list() { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.list ? this.ctx.sessionProjections.list() : []; }\n  get(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.get ? this.ctx.sessionProjections.get(key) : undefined; }\n  has(key) { return this.ctx && this.ctx.sessionProjections && this.ctx.sessionProjections.has ? this.ctx.sessionProjections.has(key) : false; }\n}\nSessionProjectionRegistry.inject = [];\nSessionProjectionRegistry.Config = {};\n\nmodule.exports = SessionProjectionRegistry;\nmodule.exports.SessionProjectionRegistry = SessionProjectionRegistry;\n";
const DSH_COMMANDS_SHIM_ESM = "\nfunction parseCommand(line) { if (typeof line !== 'string') return undefined; const match = /^\\/([a-z][a-z0-9_-]*)(?=$|[\\t\\n\\r ])/u.exec(line); if (!match) return undefined; return Object.freeze({ name: match[1], rawInput: line.slice(match[0].length) }); }\nconst CommandDefinitionId = (value) => value || ('cmd-def-' + Math.random().toString(36).slice(2, 10));\nconst CommandId = (value) => value || ('cmd-' + Math.random().toString(36).slice(2, 10));\nclass CommandRuntime {\n  constructor(ctx) { this.ctx = ctx; this.name = 'commands'; }\n  register(definition) { if (!this.ctx || !this.ctx.commands) throw new Error('commands service is unavailable'); return this.ctx.commands.register(definition); }\n  registerFileReceiptResolver(resolver) { if (this.ctx && this.ctx.commands && this.ctx.commands.registerFileReceiptResolver) return this.ctx.commands.registerFileReceiptResolver(resolver); return () => {}; }\n  list(agent) { return this.ctx && this.ctx.commands ? this.ctx.commands.list(agent) : []; }\n  find(agent, name) { return this.ctx && this.ctx.commands && this.ctx.commands.find ? this.ctx.commands.find(agent, name) : undefined; }\n  execute(agent, name, rawInput, options) { return this.ctx.commands.execute(agent, name, rawInput, options); }\n}\nCommandRuntime.inject = [];\nCommandRuntime.Config = {};\n\nexport { parseCommand, CommandDefinitionId, CommandId, CommandRuntime };\nexport default CommandRuntime;\n";
const DSH_COMMANDS_SHIM_CJS = "'use strict';\n\nfunction parseCommand(line) { if (typeof line !== 'string') return undefined; const match = /^\\/([a-z][a-z0-9_-]*)(?=$|[\\t\\n\\r ])/u.exec(line); if (!match) return undefined; return Object.freeze({ name: match[1], rawInput: line.slice(match[0].length) }); }\nconst CommandDefinitionId = (value) => value || ('cmd-def-' + Math.random().toString(36).slice(2, 10));\nconst CommandId = (value) => value || ('cmd-' + Math.random().toString(36).slice(2, 10));\nclass CommandRuntime {\n  constructor(ctx) { this.ctx = ctx; this.name = 'commands'; }\n  register(definition) { if (!this.ctx || !this.ctx.commands) throw new Error('commands service is unavailable'); return this.ctx.commands.register(definition); }\n  registerFileReceiptResolver(resolver) { if (this.ctx && this.ctx.commands && this.ctx.commands.registerFileReceiptResolver) return this.ctx.commands.registerFileReceiptResolver(resolver); return () => {}; }\n  list(agent) { return this.ctx && this.ctx.commands ? this.ctx.commands.list(agent) : []; }\n  find(agent, name) { return this.ctx && this.ctx.commands && this.ctx.commands.find ? this.ctx.commands.find(agent, name) : undefined; }\n  execute(agent, name, rawInput, options) { return this.ctx.commands.execute(agent, name, rawInput, options); }\n}\nCommandRuntime.inject = [];\nCommandRuntime.Config = {};\n\nmodule.exports = CommandRuntime;\nmodule.exports.parseCommand = parseCommand;\nmodule.exports.CommandDefinitionId = CommandDefinitionId;\nmodule.exports.CommandId = CommandId;\nmodule.exports.CommandRuntime = CommandRuntime;\n";
const DSH_WORKDIR_SHIM_ESM = "\nclass WorkingDirectoryError extends Error { constructor(message, code) { super(message || 'working directory error'); this.name = 'WorkingDirectoryError'; this.code = code || 'WORKING_DIRECTORY_ERROR'; } }\nclass WorkingDirectoryService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'workingDirectory'; }\n  get(session) { return this.ctx.workingDirectory.get(session); }\n  host(session) { return this.ctx.workingDirectory.host(session); }\n  ensure(agent, signal) { return this.ctx.workingDirectory.ensure(agent, signal); }\n  set(agent, path, signal, host) { return this.ctx.workingDirectory.set(agent, path, signal, host); }\n  setHost(agent, host, signal) { return this.ctx.workingDirectory.setHost(agent, host, signal); }\n  resolve(session) { return this.ctx.fs ? this.ctx.fs.resolve(this.get(session)) : Promise.resolve(this.get(session)); }\n}\nWorkingDirectoryService.inject = ['fs', 'sessionProjections'];\nWorkingDirectoryService.Config = {};\n\nexport { WorkingDirectoryError, WorkingDirectoryService };\nexport default WorkingDirectoryService;\n";
const DSH_WORKDIR_SHIM_CJS = "'use strict';\n\nclass WorkingDirectoryError extends Error { constructor(message, code) { super(message || 'working directory error'); this.name = 'WorkingDirectoryError'; this.code = code || 'WORKING_DIRECTORY_ERROR'; } }\nclass WorkingDirectoryService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'workingDirectory'; }\n  get(session) { return this.ctx.workingDirectory.get(session); }\n  host(session) { return this.ctx.workingDirectory.host(session); }\n  ensure(agent, signal) { return this.ctx.workingDirectory.ensure(agent, signal); }\n  set(agent, path, signal, host) { return this.ctx.workingDirectory.set(agent, path, signal, host); }\n  setHost(agent, host, signal) { return this.ctx.workingDirectory.setHost(agent, host, signal); }\n  resolve(session) { return this.ctx.fs ? this.ctx.fs.resolve(this.get(session)) : Promise.resolve(this.get(session)); }\n}\nWorkingDirectoryService.inject = ['fs', 'sessionProjections'];\nWorkingDirectoryService.Config = {};\n\nmodule.exports = WorkingDirectoryService;\nmodule.exports.WorkingDirectoryError = WorkingDirectoryError;\nmodule.exports.WorkingDirectoryService = WorkingDirectoryService;\n";
const DSH_SUBAGENT_SHIM_ESM = "\nconst ROOT_AGENT_NAME = 'root-agent';\nconst SubagentRunId = (value) => value || ('subrun-' + Math.random().toString(36).slice(2, 10));\nclass SubagentError extends Error { constructor(message, code) { super(message || 'subagent error'); this.name = 'SubagentError'; this.code = code || 'SUBAGENT_ERROR'; } }\nfunction delegationDepthOf(agent) { if (!agent) return 0; const headerDepth = agent.session && agent.session.header && Number.isSafeInteger(agent.session.header.delegationDepth) ? agent.session.header.delegationDepth : 0; const runtimeDepth = agent.options && Number.isSafeInteger(agent.options.subagentDepth) ? agent.options.subagentDepth : 0; if (agent.options && agent.options.subagentDepth !== undefined && (!Number.isSafeInteger(agent.options.subagentDepth) || agent.options.subagentDepth < 0)) throw new SubagentError('agent subagentDepth must be a non-negative safe integer', 'INVALID_DEPTH'); if (agent.session || agent.options) return Math.max(headerDepth, runtimeDepth); if (typeof agent.delegationDepth === 'number') return agent.delegationDepth; if (agent.meta && typeof agent.meta.delegationDepth === 'number') return agent.meta.delegationDepth; if (typeof agent.depth === 'number') return agent.depth; return 0; }\nfunction assertSubagentMaxDepth(agentOrMaxDepth, maybeMaxDepth) { if (arguments.length >= 2) { const depth = delegationDepthOf(agentOrMaxDepth); if (typeof maybeMaxDepth === 'number' && depth >= maybeMaxDepth) throw new SubagentError('subagent delegation depth ' + depth + ' reaches maxDepth ' + maybeMaxDepth, 'MAX_DEPTH'); return depth; } const maxDepth = agentOrMaxDepth; if (maxDepth !== undefined && (typeof maxDepth !== 'number' || !Number.isSafeInteger(maxDepth) || maxDepth < 0 || Object.is(maxDepth, -0))) throw new TypeError('subagent maxDepth must be a non-negative safe integer'); }\nasync function settleRun(run) { if (run && typeof run.then === 'function') run = await run; if (run && run.result && typeof run.result.then === 'function') return await run.result; return run; }\nclass AssistantOutputFold { constructor() { this.text = ''; } apply(event) { if (event && event.type === 'assistant/message') { const text = event.data && event.data.text; if (typeof text === 'string') this.text = text; } return this; } }\nfunction finalAssistantOutput(events) { let out = ''; for (const event of Array.isArray(events) ? events : []) if (event && event.type === 'assistant/message' && event.data && typeof event.data.text === 'string') out = event.data.text; return out; }\nclass SubagentRuntime {\n  constructor(ctx) { this.ctx = ctx; this.name = 'subagents'; }\n  list() { return this.ctx.subagents && this.ctx.subagents.list ? this.ctx.subagents.list() : []; }\n  register(provider) { if (this.ctx && this.ctx.subagents && this.ctx.subagents.register) return this.ctx.subagents.register(provider); return () => {}; }\n}\nSubagentRuntime.inject = [];\nSubagentRuntime.Config = {};\n\nexport { ROOT_AGENT_NAME, SubagentRunId, SubagentError, delegationDepthOf, assertSubagentMaxDepth, settleRun, AssistantOutputFold, finalAssistantOutput, SubagentRuntime };\nexport default SubagentRuntime;\n";
const DSH_SUBAGENT_SHIM_CJS = "'use strict';\n\nconst ROOT_AGENT_NAME = 'root-agent';\nconst SubagentRunId = (value) => value || ('subrun-' + Math.random().toString(36).slice(2, 10));\nclass SubagentError extends Error { constructor(message, code) { super(message || 'subagent error'); this.name = 'SubagentError'; this.code = code || 'SUBAGENT_ERROR'; } }\nfunction delegationDepthOf(agent) { if (!agent) return 0; const headerDepth = agent.session && agent.session.header && Number.isSafeInteger(agent.session.header.delegationDepth) ? agent.session.header.delegationDepth : 0; const runtimeDepth = agent.options && Number.isSafeInteger(agent.options.subagentDepth) ? agent.options.subagentDepth : 0; if (agent.options && agent.options.subagentDepth !== undefined && (!Number.isSafeInteger(agent.options.subagentDepth) || agent.options.subagentDepth < 0)) throw new SubagentError('agent subagentDepth must be a non-negative safe integer', 'INVALID_DEPTH'); if (agent.session || agent.options) return Math.max(headerDepth, runtimeDepth); if (typeof agent.delegationDepth === 'number') return agent.delegationDepth; if (agent.meta && typeof agent.meta.delegationDepth === 'number') return agent.meta.delegationDepth; if (typeof agent.depth === 'number') return agent.depth; return 0; }\nfunction assertSubagentMaxDepth(agentOrMaxDepth, maybeMaxDepth) { if (arguments.length >= 2) { const depth = delegationDepthOf(agentOrMaxDepth); if (typeof maybeMaxDepth === 'number' && depth >= maybeMaxDepth) throw new SubagentError('subagent delegation depth ' + depth + ' reaches maxDepth ' + maybeMaxDepth, 'MAX_DEPTH'); return depth; } const maxDepth = agentOrMaxDepth; if (maxDepth !== undefined && (typeof maxDepth !== 'number' || !Number.isSafeInteger(maxDepth) || maxDepth < 0 || Object.is(maxDepth, -0))) throw new TypeError('subagent maxDepth must be a non-negative safe integer'); }\nasync function settleRun(run) { if (run && typeof run.then === 'function') run = await run; if (run && run.result && typeof run.result.then === 'function') return await run.result; return run; }\nclass AssistantOutputFold { constructor() { this.text = ''; } apply(event) { if (event && event.type === 'assistant/message') { const text = event.data && event.data.text; if (typeof text === 'string') this.text = text; } return this; } }\nfunction finalAssistantOutput(events) { let out = ''; for (const event of Array.isArray(events) ? events : []) if (event && event.type === 'assistant/message' && event.data && typeof event.data.text === 'string') out = event.data.text; return out; }\nclass SubagentRuntime {\n  constructor(ctx) { this.ctx = ctx; this.name = 'subagents'; }\n  list() { return this.ctx.subagents && this.ctx.subagents.list ? this.ctx.subagents.list() : []; }\n  register(provider) { if (this.ctx && this.ctx.subagents && this.ctx.subagents.register) return this.ctx.subagents.register(provider); return () => {}; }\n}\nSubagentRuntime.inject = [];\nSubagentRuntime.Config = {};\n\nmodule.exports = SubagentRuntime;\nmodule.exports.ROOT_AGENT_NAME = ROOT_AGENT_NAME;\nmodule.exports.SubagentRunId = SubagentRunId;\nmodule.exports.SubagentError = SubagentError;\nmodule.exports.delegationDepthOf = delegationDepthOf;\nmodule.exports.assertSubagentMaxDepth = assertSubagentMaxDepth;\nmodule.exports.settleRun = settleRun;\nmodule.exports.AssistantOutputFold = AssistantOutputFold;\nmodule.exports.finalAssistantOutput = finalAssistantOutput;\nmodule.exports.SubagentRuntime = SubagentRuntime;\n";
const DSH_USER_QUESTIONS_SHIM_ESM = "\nclass UserQuestionError extends Error { constructor(message, code) { super(message || 'user question error'); this.name = 'UserQuestionError'; this.code = code || 'USER_QUESTION_ERROR'; } }\nconst TIMED_WAIT_PARAMETER = 'wait';\nfunction isTimedAskUserQuestionSchema(schema) { return !!(schema && typeof schema === 'object' && (schema.properties && Object.prototype.hasOwnProperty.call(schema.properties, TIMED_WAIT_PARAMETER))); }\nclass UserQuestionService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'userQuestions'; }\n  ask(request) { if (this.ctx && this.ctx.userQuestions && this.ctx.userQuestions.ask) return this.ctx.userQuestions.ask(request); return Promise.resolve({ pending: true }); }\n}\nUserQuestionService.inject = [];\nUserQuestionService.Config = {};\n\nexport { UserQuestionError, TIMED_WAIT_PARAMETER, isTimedAskUserQuestionSchema, UserQuestionService };\nexport default UserQuestionService;\n";
const DSH_USER_QUESTIONS_SHIM_CJS = "'use strict';\n\nclass UserQuestionError extends Error { constructor(message, code) { super(message || 'user question error'); this.name = 'UserQuestionError'; this.code = code || 'USER_QUESTION_ERROR'; } }\nconst TIMED_WAIT_PARAMETER = 'wait';\nfunction isTimedAskUserQuestionSchema(schema) { return !!(schema && typeof schema === 'object' && (schema.properties && Object.prototype.hasOwnProperty.call(schema.properties, TIMED_WAIT_PARAMETER))); }\nclass UserQuestionService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'userQuestions'; }\n  ask(request) { if (this.ctx && this.ctx.userQuestions && this.ctx.userQuestions.ask) return this.ctx.userQuestions.ask(request); return Promise.resolve({ pending: true }); }\n}\nUserQuestionService.inject = [];\nUserQuestionService.Config = {};\n\nmodule.exports = UserQuestionService;\nmodule.exports.UserQuestionError = UserQuestionError;\nmodule.exports.TIMED_WAIT_PARAMETER = TIMED_WAIT_PARAMETER;\nmodule.exports.isTimedAskUserQuestionSchema = isTimedAskUserQuestionSchema;\nmodule.exports.UserQuestionService = UserQuestionService;\n";
const DSH_SESSION_STORE_SHIM_ESM = "\nclass SessionStoreService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'sessionStore'; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  create(options) { return this.ctx.sessions.create(options); }\n  delete(id) { return this.ctx.sessions.delete ? this.ctx.sessions.delete(id) : false; }\n}\nSessionStoreService.inject = ['sessions'];\nSessionStoreService.Config = {};\n\nexport { SessionStoreService };\nexport default SessionStoreService;\n";
const DSH_SESSION_STORE_SHIM_CJS = "'use strict';\n\nclass SessionStoreService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'sessionStore'; }\n  list() { return this.ctx && this.ctx.sessions ? this.ctx.sessions.list() : []; }\n  get(id) { return this.ctx && this.ctx.sessions ? this.ctx.sessions.get(id) : undefined; }\n  create(options) { return this.ctx.sessions.create(options); }\n  delete(id) { return this.ctx.sessions.delete ? this.ctx.sessions.delete(id) : false; }\n}\nSessionStoreService.inject = ['sessions'];\nSessionStoreService.Config = {};\n\nmodule.exports = SessionStoreService;\nmodule.exports.SessionStoreService = SessionStoreService;\n";
const DSH_TOOLS_PIPELINE_SHIM_ESM = "\nclass NativeToolRegistry {\n  constructor(label) { this.label = label || 'a native tool registry'; this.tools = new Map(); this.included = []; }\n  register(tool) { if (!tool || typeof tool.name !== 'string') throw new Error('tool name is required'); if (this.tools.has(tool.name)) throw new Error('duplicate tool \"' + tool.name + '\" in ' + this.label); this.tools.set(tool.name, tool); return () => { if (this.tools.get(tool.name) === tool) this.tools.delete(tool.name); }; }\n  include(registry) { this.included.push(registry); return () => { const i = this.included.indexOf(registry); if (i >= 0) this.included.splice(i, 1); }; }\n  get(name) { if (this.tools.has(name)) return this.tools.get(name); for (const reg of this.included) { const tool = reg.get(name); if (tool) return tool; } return undefined; }\n  getAll() { const out = new Map(this.tools); for (const reg of this.included) for (const tool of reg.getAll() || []) out.set(tool.name, tool); return Array.from(out.values()); }\n}\nclass AgentToolRegistry extends NativeToolRegistry {\n  constructor() { super('an Agent tool registry'); this.added = new WeakMap(); }\n  set(agent, names) { const registered = new Set(super.getAll(agent).map((t) => t.name)); const unknown = (names || []).filter((n) => !registered.has(n)); if (unknown.length) throw new Error('cannot add unregistered tools ' + unknown.join(', ')); this.added.set(agent, new Set(names)); }\n  get(name, scope) { if (scope !== undefined && !(this.added.get(scope) && this.added.get(scope).has(name))) return undefined; return super.get(name, scope); }\n  getAll(scope) { const all = super.getAll(scope); if (scope === undefined) return all; const names = this.added.get(scope); return names ? all.filter((t) => names.has(t.name)) : []; }\n}\nclass ToolEntries extends NativeToolRegistry {}\nconst DEFAULT_MAX_PARALLEL_TOOL_CALLS = 8;\nclass ToolExecutionPipeline { constructor(options) { this.options = options || {}; } async execute(call, ctx) { const registry = this.options.registry || (ctx && ctx.tools); if (!registry) throw new Error('tool pipeline has no registry'); if (registry.execute) return registry.execute(call); const tool = registry.get ? registry.get(call.name) : undefined; if (!tool) throw new Error('unknown tool \"' + call.name + '\"'); return tool.execute(call.arguments || call.args || {}, Object.assign({ signal: call.signal }, ctx || {})); } }\nasync function executeToolBatch(calls, runner) { const results = []; for (const call of calls || []) { try { results.push({ ok: true, value: await runner(call) }); } catch (error) { results.push({ ok: false, error }); } } return { results }; }\n\nexport { NativeToolRegistry, AgentToolRegistry, ToolEntries, DEFAULT_MAX_PARALLEL_TOOL_CALLS, ToolExecutionPipeline, executeToolBatch };\nexport default NativeToolRegistry;\n";
const DSH_TOOLS_PIPELINE_SHIM_CJS = "'use strict';\n\nclass NativeToolRegistry {\n  constructor(label) { this.label = label || 'a native tool registry'; this.tools = new Map(); this.included = []; }\n  register(tool) { if (!tool || typeof tool.name !== 'string') throw new Error('tool name is required'); if (this.tools.has(tool.name)) throw new Error('duplicate tool \"' + tool.name + '\" in ' + this.label); this.tools.set(tool.name, tool); return () => { if (this.tools.get(tool.name) === tool) this.tools.delete(tool.name); }; }\n  include(registry) { this.included.push(registry); return () => { const i = this.included.indexOf(registry); if (i >= 0) this.included.splice(i, 1); }; }\n  get(name) { if (this.tools.has(name)) return this.tools.get(name); for (const reg of this.included) { const tool = reg.get(name); if (tool) return tool; } return undefined; }\n  getAll() { const out = new Map(this.tools); for (const reg of this.included) for (const tool of reg.getAll() || []) out.set(tool.name, tool); return Array.from(out.values()); }\n}\nclass AgentToolRegistry extends NativeToolRegistry {\n  constructor() { super('an Agent tool registry'); this.added = new WeakMap(); }\n  set(agent, names) { const registered = new Set(super.getAll(agent).map((t) => t.name)); const unknown = (names || []).filter((n) => !registered.has(n)); if (unknown.length) throw new Error('cannot add unregistered tools ' + unknown.join(', ')); this.added.set(agent, new Set(names)); }\n  get(name, scope) { if (scope !== undefined && !(this.added.get(scope) && this.added.get(scope).has(name))) return undefined; return super.get(name, scope); }\n  getAll(scope) { const all = super.getAll(scope); if (scope === undefined) return all; const names = this.added.get(scope); return names ? all.filter((t) => names.has(t.name)) : []; }\n}\nclass ToolEntries extends NativeToolRegistry {}\nconst DEFAULT_MAX_PARALLEL_TOOL_CALLS = 8;\nclass ToolExecutionPipeline { constructor(options) { this.options = options || {}; } async execute(call, ctx) { const registry = this.options.registry || (ctx && ctx.tools); if (!registry) throw new Error('tool pipeline has no registry'); if (registry.execute) return registry.execute(call); const tool = registry.get ? registry.get(call.name) : undefined; if (!tool) throw new Error('unknown tool \"' + call.name + '\"'); return tool.execute(call.arguments || call.args || {}, Object.assign({ signal: call.signal }, ctx || {})); } }\nasync function executeToolBatch(calls, runner) { const results = []; for (const call of calls || []) { try { results.push({ ok: true, value: await runner(call) }); } catch (error) { results.push({ ok: false, error }); } } return { results }; }\n\nmodule.exports = NativeToolRegistry;\nmodule.exports.NativeToolRegistry = NativeToolRegistry;\nmodule.exports.AgentToolRegistry = AgentToolRegistry;\nmodule.exports.ToolEntries = ToolEntries;\nmodule.exports.DEFAULT_MAX_PARALLEL_TOOL_CALLS = DEFAULT_MAX_PARALLEL_TOOL_CALLS;\nmodule.exports.ToolExecutionPipeline = ToolExecutionPipeline;\nmodule.exports.executeToolBatch = executeToolBatch;\n";
const ZOD_SHIM_ESM = "\nclass ZodError extends Error {\n  constructor(issues) { super((issues && issues[0] && issues[0].message) || 'Invalid input'); this.name = 'ZodError'; this.issues = issues || []; }\n}\nfunction issue(message, path) { return { code: 'custom', message: message || 'Invalid input', path: path || [] }; }\nfunction bad(message, path) { return { ok: false, issues: [issue(message, path)] }; }\nfunction ok(value) { return { ok: true, value }; }\nfunction makeSchema(check) {\n  const base = {\n    parse(value) { const r = check(value, []); if (r.ok) return r.value; throw new ZodError(r.issues); },\n    safeParse(value) { const r = check(value, []); return r.ok ? { success: true, data: r.value } : { success: false, error: new ZodError(r.issues) }; },\n    optional() { const s = makeSchema((v, p) => v === undefined ? ok(undefined) : check(v, p)); s._optional = true; return s; },\n    nullable() { return makeSchema((v, p) => v === null ? ok(null) : check(v, p)); },\n    nullish() { return base.optional().nullable(); },\n    default(def) { const s = makeSchema((v, p) => v === undefined ? ok(typeof def === 'function' ? def() : def) : check(v, p)); s._optional = true; return s; },\n    prefault(def) { return base.default(def); },\n    catch(def) { return makeSchema((v, p) => { const r = check(v, p); return r.ok ? r : ok(typeof def === 'function' ? def() : def); }); },\n    transform(fn) { const out = makeSchema((v, p) => { const r = check(v, p); return r.ok ? ok(fn(r.value)) : r; }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    refine(fn, msg) { const out = makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; return fn(r.value) ? r : bad(msg || 'Invalid value', p); }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    superRefine(fn) { const out = makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; const issues = []; fn(r.value, { addIssue: (x) => issues.push(x || issue('Invalid value', p)) }); return issues.length ? { ok: false, issues } : r; }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    describe() { return base; },\n    meta() { return base; },\n    brand() { return base; },\n    readonly() { return base; },\n    nonoptional() { return makeSchema((v, p) => v === undefined ? bad('Required', p) : check(v, p)); },\n    required() { return base.nonoptional(); },\n    pipe(other) { return makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; const s = other.safeParse(r.value); return s.success ? ok(s.data) : { ok: false, issues: s.error.issues }; }); },\n    and(other) { return base.pipe(other); },\n    or(other) { return union([base, other]); },\n    extend(extra) { return object(Object.assign({}, base._shape || {}, extra || {})); },\n    merge(other) { return object(Object.assign({}, base._shape || {}, (other && other._shape) || {})); },\n    pick(keys) { const want = Array.isArray(keys) ? keys : Object.keys(keys || {}); const out = {}; for (const k of want) if (base._shape && base._shape[k]) out[k] = base._shape[k]; return object(out); },\n    omit(keys) { const drop = new Set(Array.isArray(keys) ? keys : Object.keys(keys || {})); const out = {}; for (const [k, v] of Object.entries(base._shape || {})) if (!drop.has(k)) out[k] = v; return object(out); },\n    partial() { const out = {}; for (const [k, v] of Object.entries(base._shape || {})) out[k] = v && typeof v.optional === 'function' ? v.optional() : v; return object(out); },\n\n    keyof() { return enumType(Object.keys(base._shape || {})); },\n    passthrough() { return base; },\n    loose() { return base; },\n    strict() { return base; },\n    strip() { return base; },\n    catchall() { return base; },\n    array() { return array(base); },\n  };\n  base['~standard'] = {\n    version: 1,\n    vendor: 'eta-zod-compat',\n    validate(value) { const r = check(value, []); return r.ok ? { value: r.value } : { issues: r.issues }; },\n    validateAsync: async (value) => base['~standard'].validate(value),\n  };\n  return base;\n}\nfunction string() {\n  const check = (v, p) => typeof v === 'string' ? ok(v) : bad('Expected string', p);\n  const s = makeSchema(check);\n  s.min = (n, msg) => s.refine((v) => v.length >= n, msg || ('String must contain at least ' + n + ' character(s)'));\n  s.max = (n, msg) => s.refine((v) => v.length <= n, msg || ('String must contain at most ' + n + ' character(s)'));\n  s.length = (n, msg) => s.refine((v) => v.length === n, msg || ('String must contain ' + n + ' character(s)'));\n  s.regex = (re, msg) => s.refine((v) => re.test(v), msg || 'Invalid string');\n  s.email = () => s.regex(/^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$/, 'Invalid email');\n  s.uuid = () => s.refine((v) => /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(v), 'Invalid uuid');\n  s.url = () => s.refine((v) => /^https?:\\/\\//.test(v), 'Invalid url');\n  s.trim = () => s.transform((v) => v.trim());\n  s.toLowerCase = () => s.transform((v) => v.toLowerCase());\n  s.toUpperCase = () => s.transform((v) => v.toUpperCase());\n  s.startsWith = (p, msg) => s.refine((v) => v.startsWith(p), msg || ('Invalid string: must start with ' + p));\n  s.endsWith = (p, msg) => s.refine((v) => v.endsWith(p), msg || ('Invalid string: must end with ' + p));\n  s.includes = (p, msg) => s.refine((v) => v.includes(p), msg || ('Invalid string: must include ' + p));\n  s.nonempty = (msg) => s.min(1, msg || 'String must contain at least 1 character(s)');\n  s.datetime = (opts) => s;\n  s.date = (opts) => s;\n  s.time = (opts) => s;\n  s.duration = (opts) => s;\n  s.base64 = (msg) => s.refine((v) => /^[A-Za-z0-9+/]*={0,2}$/.test(v), msg || 'Invalid base64');\n  s.base64url = (msg) => s.refine((v) => /^[A-Za-z0-9_-]*$/.test(v), msg || 'Invalid base64url');\n  s.ip = (opts) => s;\n  s.cidr = (opts) => s;\n  s.ulid = (msg) => s;\n  s.emoji = (msg) => s;\n  return s;\n}\nfunction number() {\n  const check = (v, p) => typeof v === 'number' && Number.isFinite(v) ? ok(v) : bad('Expected number', p);\n  const s = makeSchema(check);\n  s.int = () => s.refine(Number.isInteger, 'Expected integer');\n  s.min = (n, msg) => s.refine((v) => v >= n, msg || ('Number must be greater than or equal to ' + n));\n  s.max = (n, msg) => s.refine((v) => v <= n, msg || ('Number must be less than or equal to ' + n));\n  s.positive = () => s.refine((v) => v > 0, 'Number must be greater than 0');\n  s.nonnegative = () => s.refine((v) => v >= 0, 'Number must be greater than or equal to 0');\n  s.nonpositive = () => s.refine((v) => v <= 0, 'Number must be less than or equal to 0');\n  s.negative = () => s.refine((v) => v < 0, 'Number must be less than 0');\n  s.safe = () => s.refine(Number.isSafeInteger, 'Expected safe integer');\n  s.finite = () => s.refine(Number.isFinite, 'Expected finite number');\n  s.multipleOf = (n, msg) => s.refine((v) => Math.abs(v / n - Math.round(v / n)) < 1e-9, msg || ('Must be a multiple of ' + n));\n  s.step = s.multipleOf;\n  s.gte = s.min;\n  s.lte = s.max;\n  s.gt = (n, msg) => s.refine((v) => v > n, msg || ('Number must be greater than ' + n));\n  s.lt = (n, msg) => s.refine((v) => v < n, msg || ('Number must be less than ' + n));\n  return s;\n}\nfunction boolean() { return makeSchema((v, p) => typeof v === 'boolean' ? ok(v) : bad('Expected boolean', p)); }\nfunction literal(value) { return makeSchema((v, p) => v === value ? ok(v) : bad('Invalid literal value, expected ' + JSON.stringify(value), p)); }\nfunction array(item) {\n  const inner = item || any();\n  const schema = makeSchema((v, p) => {\n    if (!Array.isArray(v)) return bad('Expected array', p);\n    const out = [];\n    const issues = [];\n    v.forEach((entry, i) => {\n      const r = inner.safeParse(entry);\n      if (r.success) out.push(r.data);\n      else issues.push(...r.error.issues.map((x) => ({ code: x.code, message: x.message, path: [i, ...(x.path || [])] })));\n    });\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n  schema.min = (n, msg) => schema.refine((v) => v.length >= n, msg || ('Array must contain at least ' + n + ' element(s)'));\n  schema.max = (n, msg) => schema.refine((v) => v.length <= n, msg || ('Array must contain at most ' + n + ' element(s)'));\n  schema.length = (n, msg) => schema.refine((v) => v.length === n, msg || ('Array must contain ' + n + ' element(s)'));\n  schema.nonempty = (msg) => schema.min(1, msg || 'Array must contain at least 1 element(s)');\n  return schema;\n}\nfunction object(shape) {\n  const fields = shape || {};\n  const schema = makeSchema((v, p) => {\n    if (!v || typeof v !== 'object' || Array.isArray(v)) return bad('Expected object', p);\n    const out = {};\n    const issues = [];\n    for (const key of Object.keys(fields)) {\n      const schema = fields[key];\n      const has = Object.prototype.hasOwnProperty.call(v, key);\n      if (!has && schema && typeof schema.parse === 'function') {\n        if (schema._optional === true) { continue; }\n      }\n      const r = schema.safeParse(v[key]);\n      if (r.success) out[key] = r.data;\n      else issues.push(...r.error.issues.map((x) => ({ code: x.code, message: key + ': ' + x.message, path: [key, ...(x.path || [])] })));\n    }\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n  schema._shape = fields;\n  return schema;\n}\nfunction union(schemas) {\n  return makeSchema((v, p) => {\n    const issues = [];\n    for (const s of schemas || []) {\n      const r = s.safeParse(v);\n      if (r.success) return ok(r.data);\n      issues.push(...r.error.issues);\n    }\n    return { ok: false, issues: issues.length ? issues : [issue('Invalid union', p)] };\n  });\n}\nfunction enumType(values) {\n  const list = Array.isArray(values) ? values.slice() : Object.values(values || {});\n  return makeSchema((v, p) => list.includes(v) ? ok(v) : bad('Invalid enum value', p));\n}\nfunction record(key, value) {\n  const val = value || any();\n  return makeSchema((v, p) => {\n    if (!v || typeof v !== 'object' || Array.isArray(v)) return bad('Expected object', p);\n    const out = {}; const issues = [];\n    for (const [k, x] of Object.entries(v)) {\n      if (key && key.safeParse) { const kr = key.safeParse(k); if (!kr.success) { issues.push(...kr.error.issues); continue; } }\n      const r = val.safeParse(x); if (r.success) out[k] = r.data; else issues.push(...r.error.issues);\n    }\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n}\nfunction any() { return makeSchema((v) => ok(v)); }\nfunction unknown() { return makeSchema((v) => ok(v)); }\nfunction never() { return makeSchema((v, p) => bad('Invalid input: expected never', p)); }\nfunction undefinedType() { return makeSchema((v, p) => v === undefined ? ok(v) : bad('Expected undefined', p)); }\nfunction nullType() { return makeSchema((v, p) => v === null ? ok(v) : bad('Expected null', p)); }\nconst ZodFirstPartyTypeKind = { ZodString: 'ZodString', ZodNumber: 'ZodNumber', ZodNaN: 'ZodNaN', ZodBigInt: 'ZodBigInt', ZodBoolean: 'ZodBoolean', ZodDate: 'ZodDate', ZodSymbol: 'ZodSymbol', ZodUndefined: 'ZodUndefined', ZodNull: 'ZodNull', ZodAny: 'ZodAny', ZodUnknown: 'ZodUnknown', ZodNever: 'ZodNever', ZodVoid: 'ZodVoid', ZodArray: 'ZodArray', ZodObject: 'ZodObject', ZodUnion: 'ZodUnion', ZodDiscriminatedUnion: 'ZodDiscriminatedUnion', ZodIntersection: 'ZodIntersection', ZodTuple: 'ZodTuple', ZodRecord: 'ZodRecord', ZodMap: 'ZodMap', ZodSet: 'ZodSet', ZodFunction: 'ZodFunction', ZodLazy: 'ZodLazy', ZodLiteral: 'ZodLiteral', ZodEnum: 'ZodEnum', ZodEffects: 'ZodEffects', ZodNativeEnum: 'ZodNativeEnum', ZodOptional: 'ZodOptional', ZodNullable: 'ZodNullable', ZodDefault: 'ZodDefault', ZodCatch: 'ZodCatch', ZodPromise: 'ZodPromise', ZodBranded: 'ZodBranded', ZodPipeline: 'ZodPipeline', ZodReadonly: 'ZodReadonly' };\nconst z = {\n  string, number, boolean, literal, array, object, union, record, any, unknown, never,\n  null: nullType, undefined: undefinedType, void: undefinedType,\n  enum: enumType, nativeEnum: enumType,\n  tuple: (items) => makeSchema((v, p) => Array.isArray(v) && v.length === (items || []).length && items.every((s, i) => s.safeParse(v[i]).success) ? ok(v) : bad('Invalid tuple', p)),\n  iso: { datetime: () => string(), date: () => string(), time: () => string(), duration: () => string(), guid: () => string() },\n  email: () => string(),\n  url: () => string(),\n  uuid: () => string(),\n  looseObject: (shape) => object(shape),\n  strictObject: (shape) => object(shape),\n  discriminatedUnion: (key, options) => union(options),\n  intersection: (a, b) => a.and(b),\n  optional: (schema) => schema.optional(),\n  transform: (schema, fn) => schema.transform(fn),\n  pipe: (a, b) => a.pipe(b),\n  toJSONSchema: () => ({}),\n  safeParse: (schema, value) => schema.safeParse(value),\n  safeParseAsync: async (schema, value) => schema.safeParse(value),\n  date: () => makeSchema((v, p) => v instanceof Date ? ok(v) : bad('Expected date', p)),\n  bigint: () => makeSchema((v, p) => typeof v === 'bigint' ? ok(v) : bad('Expected bigint', p)),\n  symbol: () => makeSchema((v, p) => typeof v === 'symbol' ? ok(v) : bad('Expected symbol', p)),\n  custom: (fn, params) => makeSchema((v, p) => { try { return fn(v) ? ok(v) : bad((params && params.message) || 'Invalid input', p); } catch { return bad((params && params.message) || 'Invalid input', p); } }),\n  instanceof: (ctor) => makeSchema((v, p) => v instanceof ctor ? ok(v) : bad('Expected instance', p)),\n  lazy: (fn) => makeSchema((v, p) => fn().safeParse(v).success ? ok(v) : bad('Invalid lazy value', p)),\n  promise: (inner) => makeSchema((v) => ok(v)),\n  preprocess: (fn, schema) => makeSchema((v, p) => schema.safeParse(fn(v)).success ? ok(v) : bad('Invalid value', p)),\n  pipeline: (a, b) => a.pipe(b),\n  set: (item) => makeSchema((v, p) => v instanceof Set ? ok(v) : bad('Expected set', p)),\n  map: (k, val) => makeSchema((v, p) => v instanceof Map ? ok(v) : bad('Expected map', p)),\n  function: () => makeSchema((v, p) => typeof v === 'function' ? ok(v) : bad('Expected function', p)),\n  coerce: { string: () => makeSchema((v) => ok(String(v))), number: () => makeSchema((v) => Number.isFinite(Number(v)) ? ok(Number(v)) : bad('Expected number')), boolean: () => makeSchema((v) => ok(Boolean(v))), date: () => makeSchema((v) => v instanceof Date ? ok(v) : ok(new Date(v))) },\n  ZodError, ZodIssueCode: { custom: 'custom', invalid_type: 'invalid_type', invalid_literal: 'invalid_literal' },\n};\n\nconst custom = z.custom; const date = z.date; const bigint = z.bigint; const symbolType = z.symbol; const instanceOf = z.instanceof; const lazy = z.lazy; const promise = z.promise; const preprocess = z.preprocess; const pipeline = z.pipeline; const setType = z.set; const mapType = z.map; const fnType = z.function; const ZodOptional = class ZodOptional {}; const looseObject = z.looseObject; const strictObject = z.strictObject; const discriminatedUnion = z.discriminatedUnion; const intersection = z.intersection; const optional = z.optional; const transform = z.transform; const pipe = z.pipe; const toJSONSchema = z.toJSONSchema; const safeParse = z.safeParse; const safeParseAsync = z.safeParseAsync; const iso = z.iso; const email = z.email; const url = z.url; const uuid = z.uuid; const coerce = z.coerce; const tuple = z.tuple;\nexport { ZodError, ZodFirstPartyTypeKind, ZodOptional, z, string, number, boolean, literal, array, object, union, record, enumType as enum, any, unknown, never, nullType as null, undefinedType as undefined, custom, date, bigint, symbolType as symbol, instanceOf as instanceof, lazy, promise, preprocess, pipeline, setType as set, mapType as map, fnType as function, looseObject, strictObject, discriminatedUnion, intersection, optional, transform, pipe, toJSONSchema, safeParse, safeParseAsync, iso, email, url, uuid, coerce, tuple };\nexport default z;\n";
const ZOD_SHIM_CJS = "'use strict';\n\nclass ZodError extends Error {\n  constructor(issues) { super((issues && issues[0] && issues[0].message) || 'Invalid input'); this.name = 'ZodError'; this.issues = issues || []; }\n}\nfunction issue(message, path) { return { code: 'custom', message: message || 'Invalid input', path: path || [] }; }\nfunction bad(message, path) { return { ok: false, issues: [issue(message, path)] }; }\nfunction ok(value) { return { ok: true, value }; }\nfunction makeSchema(check) {\n  const base = {\n    parse(value) { const r = check(value, []); if (r.ok) return r.value; throw new ZodError(r.issues); },\n    safeParse(value) { const r = check(value, []); return r.ok ? { success: true, data: r.value } : { success: false, error: new ZodError(r.issues) }; },\n    optional() { const s = makeSchema((v, p) => v === undefined ? ok(undefined) : check(v, p)); s._optional = true; return s; },\n    nullable() { return makeSchema((v, p) => v === null ? ok(null) : check(v, p)); },\n    nullish() { return base.optional().nullable(); },\n    default(def) { const s = makeSchema((v, p) => v === undefined ? ok(typeof def === 'function' ? def() : def) : check(v, p)); s._optional = true; return s; },\n    prefault(def) { return base.default(def); },\n    catch(def) { return makeSchema((v, p) => { const r = check(v, p); return r.ok ? r : ok(typeof def === 'function' ? def() : def); }); },\n    transform(fn) { const out = makeSchema((v, p) => { const r = check(v, p); return r.ok ? ok(fn(r.value)) : r; }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    refine(fn, msg) { const out = makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; return fn(r.value) ? r : bad(msg || 'Invalid value', p); }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    superRefine(fn) { const out = makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; const issues = []; fn(r.value, { addIssue: (x) => issues.push(x || issue('Invalid value', p)) }); return issues.length ? { ok: false, issues } : r; }); for (const k of Object.keys(base)) if (!(k in out)) out[k] = base[k]; return out; },\n    describe() { return base; },\n    meta() { return base; },\n    brand() { return base; },\n    readonly() { return base; },\n    nonoptional() { return makeSchema((v, p) => v === undefined ? bad('Required', p) : check(v, p)); },\n    required() { return base.nonoptional(); },\n    pipe(other) { return makeSchema((v, p) => { const r = check(v, p); if (!r.ok) return r; const s = other.safeParse(r.value); return s.success ? ok(s.data) : { ok: false, issues: s.error.issues }; }); },\n    and(other) { return base.pipe(other); },\n    or(other) { return union([base, other]); },\n    extend(extra) { return object(Object.assign({}, base._shape || {}, extra || {})); },\n    merge(other) { return object(Object.assign({}, base._shape || {}, (other && other._shape) || {})); },\n    pick(keys) { const want = Array.isArray(keys) ? keys : Object.keys(keys || {}); const out = {}; for (const k of want) if (base._shape && base._shape[k]) out[k] = base._shape[k]; return object(out); },\n    omit(keys) { const drop = new Set(Array.isArray(keys) ? keys : Object.keys(keys || {})); const out = {}; for (const [k, v] of Object.entries(base._shape || {})) if (!drop.has(k)) out[k] = v; return object(out); },\n    partial() { const out = {}; for (const [k, v] of Object.entries(base._shape || {})) out[k] = v && typeof v.optional === 'function' ? v.optional() : v; return object(out); },\n\n    keyof() { return enumType(Object.keys(base._shape || {})); },\n    passthrough() { return base; },\n    loose() { return base; },\n    strict() { return base; },\n    strip() { return base; },\n    catchall() { return base; },\n    array() { return array(base); },\n  };\n  base['~standard'] = {\n    version: 1,\n    vendor: 'eta-zod-compat',\n    validate(value) { const r = check(value, []); return r.ok ? { value: r.value } : { issues: r.issues }; },\n    validateAsync: async (value) => base['~standard'].validate(value),\n  };\n  return base;\n}\nfunction string() {\n  const check = (v, p) => typeof v === 'string' ? ok(v) : bad('Expected string', p);\n  const s = makeSchema(check);\n  s.min = (n, msg) => s.refine((v) => v.length >= n, msg || ('String must contain at least ' + n + ' character(s)'));\n  s.max = (n, msg) => s.refine((v) => v.length <= n, msg || ('String must contain at most ' + n + ' character(s)'));\n  s.length = (n, msg) => s.refine((v) => v.length === n, msg || ('String must contain ' + n + ' character(s)'));\n  s.regex = (re, msg) => s.refine((v) => re.test(v), msg || 'Invalid string');\n  s.email = () => s.regex(/^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$/, 'Invalid email');\n  s.uuid = () => s.refine((v) => /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(v), 'Invalid uuid');\n  s.url = () => s.refine((v) => /^https?:\\/\\//.test(v), 'Invalid url');\n  s.trim = () => s.transform((v) => v.trim());\n  s.toLowerCase = () => s.transform((v) => v.toLowerCase());\n  s.toUpperCase = () => s.transform((v) => v.toUpperCase());\n  s.startsWith = (p, msg) => s.refine((v) => v.startsWith(p), msg || ('Invalid string: must start with ' + p));\n  s.endsWith = (p, msg) => s.refine((v) => v.endsWith(p), msg || ('Invalid string: must end with ' + p));\n  s.includes = (p, msg) => s.refine((v) => v.includes(p), msg || ('Invalid string: must include ' + p));\n  s.nonempty = (msg) => s.min(1, msg || 'String must contain at least 1 character(s)');\n  s.datetime = (opts) => s;\n  s.date = (opts) => s;\n  s.time = (opts) => s;\n  s.duration = (opts) => s;\n  s.base64 = (msg) => s.refine((v) => /^[A-Za-z0-9+/]*={0,2}$/.test(v), msg || 'Invalid base64');\n  s.base64url = (msg) => s.refine((v) => /^[A-Za-z0-9_-]*$/.test(v), msg || 'Invalid base64url');\n  s.ip = (opts) => s;\n  s.cidr = (opts) => s;\n  s.ulid = (msg) => s;\n  s.emoji = (msg) => s;\n  return s;\n}\nfunction number() {\n  const check = (v, p) => typeof v === 'number' && Number.isFinite(v) ? ok(v) : bad('Expected number', p);\n  const s = makeSchema(check);\n  s.int = () => s.refine(Number.isInteger, 'Expected integer');\n  s.min = (n, msg) => s.refine((v) => v >= n, msg || ('Number must be greater than or equal to ' + n));\n  s.max = (n, msg) => s.refine((v) => v <= n, msg || ('Number must be less than or equal to ' + n));\n  s.positive = () => s.refine((v) => v > 0, 'Number must be greater than 0');\n  s.nonnegative = () => s.refine((v) => v >= 0, 'Number must be greater than or equal to 0');\n  s.nonpositive = () => s.refine((v) => v <= 0, 'Number must be less than or equal to 0');\n  s.negative = () => s.refine((v) => v < 0, 'Number must be less than 0');\n  s.safe = () => s.refine(Number.isSafeInteger, 'Expected safe integer');\n  s.finite = () => s.refine(Number.isFinite, 'Expected finite number');\n  s.multipleOf = (n, msg) => s.refine((v) => Math.abs(v / n - Math.round(v / n)) < 1e-9, msg || ('Must be a multiple of ' + n));\n  s.step = s.multipleOf;\n  s.gte = s.min;\n  s.lte = s.max;\n  s.gt = (n, msg) => s.refine((v) => v > n, msg || ('Number must be greater than ' + n));\n  s.lt = (n, msg) => s.refine((v) => v < n, msg || ('Number must be less than ' + n));\n  return s;\n}\nfunction boolean() { return makeSchema((v, p) => typeof v === 'boolean' ? ok(v) : bad('Expected boolean', p)); }\nfunction literal(value) { return makeSchema((v, p) => v === value ? ok(v) : bad('Invalid literal value, expected ' + JSON.stringify(value), p)); }\nfunction array(item) {\n  const inner = item || any();\n  const schema = makeSchema((v, p) => {\n    if (!Array.isArray(v)) return bad('Expected array', p);\n    const out = [];\n    const issues = [];\n    v.forEach((entry, i) => {\n      const r = inner.safeParse(entry);\n      if (r.success) out.push(r.data);\n      else issues.push(...r.error.issues.map((x) => ({ code: x.code, message: x.message, path: [i, ...(x.path || [])] })));\n    });\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n  schema.min = (n, msg) => schema.refine((v) => v.length >= n, msg || ('Array must contain at least ' + n + ' element(s)'));\n  schema.max = (n, msg) => schema.refine((v) => v.length <= n, msg || ('Array must contain at most ' + n + ' element(s)'));\n  schema.length = (n, msg) => schema.refine((v) => v.length === n, msg || ('Array must contain ' + n + ' element(s)'));\n  schema.nonempty = (msg) => schema.min(1, msg || 'Array must contain at least 1 element(s)');\n  return schema;\n}\nfunction object(shape) {\n  const fields = shape || {};\n  const schema = makeSchema((v, p) => {\n    if (!v || typeof v !== 'object' || Array.isArray(v)) return bad('Expected object', p);\n    const out = {};\n    const issues = [];\n    for (const key of Object.keys(fields)) {\n      const schema = fields[key];\n      const has = Object.prototype.hasOwnProperty.call(v, key);\n      if (!has && schema && typeof schema.parse === 'function') {\n        if (schema._optional === true) { continue; }\n      }\n      const r = schema.safeParse(v[key]);\n      if (r.success) out[key] = r.data;\n      else issues.push(...r.error.issues.map((x) => ({ code: x.code, message: key + ': ' + x.message, path: [key, ...(x.path || [])] })));\n    }\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n  schema._shape = fields;\n  return schema;\n}\nfunction union(schemas) {\n  return makeSchema((v, p) => {\n    const issues = [];\n    for (const s of schemas || []) {\n      const r = s.safeParse(v);\n      if (r.success) return ok(r.data);\n      issues.push(...r.error.issues);\n    }\n    return { ok: false, issues: issues.length ? issues : [issue('Invalid union', p)] };\n  });\n}\nfunction enumType(values) {\n  const list = Array.isArray(values) ? values.slice() : Object.values(values || {});\n  return makeSchema((v, p) => list.includes(v) ? ok(v) : bad('Invalid enum value', p));\n}\nfunction record(key, value) {\n  const val = value || any();\n  return makeSchema((v, p) => {\n    if (!v || typeof v !== 'object' || Array.isArray(v)) return bad('Expected object', p);\n    const out = {}; const issues = [];\n    for (const [k, x] of Object.entries(v)) {\n      if (key && key.safeParse) { const kr = key.safeParse(k); if (!kr.success) { issues.push(...kr.error.issues); continue; } }\n      const r = val.safeParse(x); if (r.success) out[k] = r.data; else issues.push(...r.error.issues);\n    }\n    return issues.length ? { ok: false, issues } : ok(out);\n  });\n}\nfunction any() { return makeSchema((v) => ok(v)); }\nfunction unknown() { return makeSchema((v) => ok(v)); }\nfunction never() { return makeSchema((v, p) => bad('Invalid input: expected never', p)); }\nfunction undefinedType() { return makeSchema((v, p) => v === undefined ? ok(v) : bad('Expected undefined', p)); }\nfunction nullType() { return makeSchema((v, p) => v === null ? ok(v) : bad('Expected null', p)); }\nconst ZodFirstPartyTypeKind = { ZodString: 'ZodString', ZodNumber: 'ZodNumber', ZodNaN: 'ZodNaN', ZodBigInt: 'ZodBigInt', ZodBoolean: 'ZodBoolean', ZodDate: 'ZodDate', ZodSymbol: 'ZodSymbol', ZodUndefined: 'ZodUndefined', ZodNull: 'ZodNull', ZodAny: 'ZodAny', ZodUnknown: 'ZodUnknown', ZodNever: 'ZodNever', ZodVoid: 'ZodVoid', ZodArray: 'ZodArray', ZodObject: 'ZodObject', ZodUnion: 'ZodUnion', ZodDiscriminatedUnion: 'ZodDiscriminatedUnion', ZodIntersection: 'ZodIntersection', ZodTuple: 'ZodTuple', ZodRecord: 'ZodRecord', ZodMap: 'ZodMap', ZodSet: 'ZodSet', ZodFunction: 'ZodFunction', ZodLazy: 'ZodLazy', ZodLiteral: 'ZodLiteral', ZodEnum: 'ZodEnum', ZodEffects: 'ZodEffects', ZodNativeEnum: 'ZodNativeEnum', ZodOptional: 'ZodOptional', ZodNullable: 'ZodNullable', ZodDefault: 'ZodDefault', ZodCatch: 'ZodCatch', ZodPromise: 'ZodPromise', ZodBranded: 'ZodBranded', ZodPipeline: 'ZodPipeline', ZodReadonly: 'ZodReadonly' };\nconst z = {\n  string, number, boolean, literal, array, object, union, record, any, unknown, never,\n  null: nullType, undefined: undefinedType, void: undefinedType,\n  enum: enumType, nativeEnum: enumType,\n  tuple: (items) => makeSchema((v, p) => Array.isArray(v) && v.length === (items || []).length && items.every((s, i) => s.safeParse(v[i]).success) ? ok(v) : bad('Invalid tuple', p)),\n  iso: { datetime: () => string(), date: () => string(), time: () => string(), duration: () => string(), guid: () => string() },\n  email: () => string(),\n  url: () => string(),\n  uuid: () => string(),\n  looseObject: (shape) => object(shape),\n  strictObject: (shape) => object(shape),\n  discriminatedUnion: (key, options) => union(options),\n  intersection: (a, b) => a.and(b),\n  optional: (schema) => schema.optional(),\n  transform: (schema, fn) => schema.transform(fn),\n  pipe: (a, b) => a.pipe(b),\n  toJSONSchema: () => ({}),\n  safeParse: (schema, value) => schema.safeParse(value),\n  safeParseAsync: async (schema, value) => schema.safeParse(value),\n  date: () => makeSchema((v, p) => v instanceof Date ? ok(v) : bad('Expected date', p)),\n  bigint: () => makeSchema((v, p) => typeof v === 'bigint' ? ok(v) : bad('Expected bigint', p)),\n  symbol: () => makeSchema((v, p) => typeof v === 'symbol' ? ok(v) : bad('Expected symbol', p)),\n  custom: (fn, params) => makeSchema((v, p) => { try { return fn(v) ? ok(v) : bad((params && params.message) || 'Invalid input', p); } catch { return bad((params && params.message) || 'Invalid input', p); } }),\n  instanceof: (ctor) => makeSchema((v, p) => v instanceof ctor ? ok(v) : bad('Expected instance', p)),\n  lazy: (fn) => makeSchema((v, p) => fn().safeParse(v).success ? ok(v) : bad('Invalid lazy value', p)),\n  promise: (inner) => makeSchema((v) => ok(v)),\n  preprocess: (fn, schema) => makeSchema((v, p) => schema.safeParse(fn(v)).success ? ok(v) : bad('Invalid value', p)),\n  pipeline: (a, b) => a.pipe(b),\n  set: (item) => makeSchema((v, p) => v instanceof Set ? ok(v) : bad('Expected set', p)),\n  map: (k, val) => makeSchema((v, p) => v instanceof Map ? ok(v) : bad('Expected map', p)),\n  function: () => makeSchema((v, p) => typeof v === 'function' ? ok(v) : bad('Expected function', p)),\n  coerce: { string: () => makeSchema((v) => ok(String(v))), number: () => makeSchema((v) => Number.isFinite(Number(v)) ? ok(Number(v)) : bad('Expected number')), boolean: () => makeSchema((v) => ok(Boolean(v))), date: () => makeSchema((v) => v instanceof Date ? ok(v) : ok(new Date(v))) },\n  ZodError, ZodIssueCode: { custom: 'custom', invalid_type: 'invalid_type', invalid_literal: 'invalid_literal' },\n};\n\nconst custom = z.custom; const date = z.date; const bigint = z.bigint; const symbolType = z.symbol; const instanceOf = z.instanceof; const lazy = z.lazy; const promise = z.promise; const preprocess = z.preprocess; const pipeline = z.pipeline; const setType = z.set; const mapType = z.map; const fnType = z.function; const ZodOptional = class ZodOptional {}; const looseObject = z.looseObject; const strictObject = z.strictObject; const discriminatedUnion = z.discriminatedUnion; const intersection = z.intersection; const optional = z.optional; const transform = z.transform; const pipe = z.pipe; const toJSONSchema = z.toJSONSchema; const safeParse = z.safeParse; const safeParseAsync = z.safeParseAsync; const iso = z.iso; const email = z.email; const url = z.url; const uuid = z.uuid; const coerce = z.coerce; const tuple = z.tuple;\nmodule.exports = z;\nmodule.exports.z = z;\nmodule.exports.default = z;\nmodule.exports.ZodError = ZodError;\nmodule.exports.ZodFirstPartyTypeKind = ZodFirstPartyTypeKind;\nmodule.exports.custom = custom; module.exports.date = date; module.exports.bigint = bigint; module.exports.symbol = symbolType; module.exports.instanceof = instanceOf; module.exports.lazy = lazy; module.exports.promise = promise; module.exports.preprocess = preprocess; module.exports.pipeline = pipeline; module.exports.set = setType; module.exports.map = mapType; module.exports.function = fnType; module.exports.ZodOptional = ZodOptional; module.exports.looseObject = looseObject; module.exports.strictObject = strictObject; module.exports.discriminatedUnion = discriminatedUnion; module.exports.intersection = intersection; module.exports.optional = optional; module.exports.transform = transform; module.exports.pipe = pipe; module.exports.toJSONSchema = toJSONSchema; module.exports.safeParse = safeParse; module.exports.safeParseAsync = safeParseAsync; module.exports.iso = iso; module.exports.email = email; module.exports.url = url; module.exports.uuid = uuid; module.exports.coerce = coerce; module.exports.tuple = tuple;\n";
const DSH_USER_INTERACTION_SHIM_ESM = "\nclass UserInteractionError extends Error {\n  constructor(message, code) { super(message || 'user interaction error'); this.name = 'UserInteractionError'; this.code = code || 'USER_INTERACTION_ERROR'; }\n  static [Symbol.hasInstance](value) { return !!(value && typeof value === 'object' && value.name === 'UserInteractionError' && typeof value.code === 'string'); }\n}\nconst USER_INTERACTION_CANCELLED = 'ASK_CANCELLED';\nclass UserInteractionService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'userInteraction'; }\n  ask(request) {\n    if (this.ctx && this.ctx.userInteraction && typeof this.ctx.userInteraction.ask === 'function') return this.ctx.userInteraction.ask(request);\n    return Promise.reject(new UserInteractionError('user interaction is unavailable', 'ASK_UNAVAILABLE'));\n  }\n}\nUserInteractionService.inject = [];\nUserInteractionService.Config = {};\n\nexport { UserInteractionError, USER_INTERACTION_CANCELLED, UserInteractionService };\nexport default UserInteractionService;\n";
const DSH_USER_INTERACTION_SHIM_CJS = "'use strict';\n\nclass UserInteractionError extends Error {\n  constructor(message, code) { super(message || 'user interaction error'); this.name = 'UserInteractionError'; this.code = code || 'USER_INTERACTION_ERROR'; }\n  static [Symbol.hasInstance](value) { return !!(value && typeof value === 'object' && value.name === 'UserInteractionError' && typeof value.code === 'string'); }\n}\nconst USER_INTERACTION_CANCELLED = 'ASK_CANCELLED';\nclass UserInteractionService {\n  constructor(ctx) { this.ctx = ctx; this.name = 'userInteraction'; }\n  ask(request) {\n    if (this.ctx && this.ctx.userInteraction && typeof this.ctx.userInteraction.ask === 'function') return this.ctx.userInteraction.ask(request);\n    return Promise.reject(new UserInteractionError('user interaction is unavailable', 'ASK_UNAVAILABLE'));\n  }\n}\nUserInteractionService.inject = [];\nUserInteractionService.Config = {};\n\nmodule.exports = UserInteractionService;\nmodule.exports.UserInteractionError = UserInteractionError;\nmodule.exports.USER_INTERACTION_CANCELLED = USER_INTERACTION_CANCELLED;\nmodule.exports.UserInteractionService = UserInteractionService;\nmodule.exports.default = UserInteractionService;\n";
const DSH_COMPACT_SHIM_ESM = "\nclass ManualCompactionError extends Error {\n  constructor(message, code) { super(message || 'manual compaction failed'); this.name = 'ManualCompactionError'; this.code = code || 'busy'; }\n}\nclass CompactionEngine { constructor(ctx) { this.ctx = ctx; this.name = 'compaction'; } async compactNow() { throw new ManualCompactionError('manual compaction is unavailable in the sidecar', 'busy'); } }\nCompactionEngine.inject = [];\nCompactionEngine.Config = {};\n\nexport { ManualCompactionError, CompactionEngine };\nexport default CompactionEngine;\n";
const DSH_COMPACT_SHIM_CJS = "'use strict';\n\nclass ManualCompactionError extends Error {\n  constructor(message, code) { super(message || 'manual compaction failed'); this.name = 'ManualCompactionError'; this.code = code || 'busy'; }\n}\nclass CompactionEngine { constructor(ctx) { this.ctx = ctx; this.name = 'compaction'; } async compactNow() { throw new ManualCompactionError('manual compaction is unavailable in the sidecar', 'busy'); } }\nCompactionEngine.inject = [];\nCompactionEngine.Config = {};\n\nmodule.exports = CompactionEngine;\nmodule.exports.ManualCompactionError = ManualCompactionError;\nmodule.exports.CompactionEngine = CompactionEngine;\nmodule.exports.default = CompactionEngine;\n";
const DSH_SANDBOX_SHIM_ESM = "\nconst ESCALATION_TARGETS = Object.freeze([]);\nfunction canonicalPath(value) { return typeof value === 'string' ? value : String(value || ''); }\nfunction escalationHintMarker(subject) { return '[escalation unavailable for ' + String(subject || 'operation') + ']'; }\nfunction sandboxDenialMarker(mode) { return '[sandbox: file access denied under ' + String(mode || 'restricted') + ' mode]'; }\nfunction validateEscalationArgs(args) { if (args && args.sandbox_permissions !== undefined) throw new Error('sandbox escalation is not available in this composition'); }\nasync function approveEscalation() { throw new Error('sandbox escalation is unavailable in the sidecar'); }\n\nexport { ESCALATION_TARGETS, canonicalPath, escalationHintMarker, sandboxDenialMarker, validateEscalationArgs, approveEscalation };\nexport default { ESCALATION_TARGETS, approveEscalation };\n";
const DSH_SANDBOX_SHIM_CJS = "'use strict';\n\nconst ESCALATION_TARGETS = Object.freeze([]);\nfunction canonicalPath(value) { return typeof value === 'string' ? value : String(value || ''); }\nfunction escalationHintMarker(subject) { return '[escalation unavailable for ' + String(subject || 'operation') + ']'; }\nfunction sandboxDenialMarker(mode) { return '[sandbox: file access denied under ' + String(mode || 'restricted') + ' mode]'; }\nfunction validateEscalationArgs(args) { if (args && args.sandbox_permissions !== undefined) throw new Error('sandbox escalation is not available in this composition'); }\nasync function approveEscalation() { throw new Error('sandbox escalation is unavailable in the sidecar'); }\n\nmodule.exports = { ESCALATION_TARGETS, canonicalPath, escalationHintMarker, sandboxDenialMarker, validateEscalationArgs, approveEscalation };\nmodule.exports.default = module.exports;\n";
const DSH_BASH_SHIM_ESM = "\nconst DSH_ENV_PREFIX = 'DSH_';\nfunction parseExitStatus(text) {\n  const raw = typeof text === 'string' ? text : '';\n  const signal = /\\n\\[killed by signal: ([^\\]\\n]+)\\]$/.exec(raw);\n  if (signal && signal[1] !== undefined) return { body: raw.slice(0, signal.index), signal: signal[1] };\n  const exit = /\\n\\[exit code: (\\d+)\\]$/.exec(raw);\n  if (exit && exit[1] !== undefined) return { body: raw.slice(0, exit.index), exitCode: Number(exit[1]) };\n  return { body: raw, exitCode: 0 };\n}\n\nclass ShellExecutor { constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('shell', this); } catch {} } } get sandboxMode() { return undefined; } get program() { return undefined; } resolve() { throw new Error('ShellExecutor.resolve must be implemented'); } execute() { throw new Error('ShellExecutor.execute must be implemented'); } }\nexport { DSH_ENV_PREFIX, parseExitStatus, ShellExecutor };\nexport default { DSH_ENV_PREFIX, parseExitStatus, ShellExecutor };\n";
const DSH_BASH_SHIM_CJS = "'use strict';\n\nconst DSH_ENV_PREFIX = 'DSH_';\nfunction parseExitStatus(text) {\n  const raw = typeof text === 'string' ? text : '';\n  const signal = /\\n\\[killed by signal: ([^\\]\\n]+)\\]$/.exec(raw);\n  if (signal && signal[1] !== undefined) return { body: raw.slice(0, signal.index), signal: signal[1] };\n  const exit = /\\n\\[exit code: (\\d+)\\]$/.exec(raw);\n  if (exit && exit[1] !== undefined) return { body: raw.slice(0, exit.index), exitCode: Number(exit[1]) };\n  return { body: raw, exitCode: 0 };\n}\n\nclass ShellExecutor { constructor(ctx) { this.ctx = ctx; if (ctx && typeof ctx.provide === 'function') { try { ctx.provide('shell', this); } catch {} } } get sandboxMode() { return undefined; } get program() { return undefined; } resolve() { throw new Error('ShellExecutor.resolve must be implemented'); } execute() { throw new Error('ShellExecutor.execute must be implemented'); } }\nmodule.exports = { DSH_ENV_PREFIX, parseExitStatus, ShellExecutor };\nmodule.exports.ShellExecutor = ShellExecutor;\nmodule.exports.default = module.exports;\n";
const DSH_FS_SHIM_ESM = "\nfunction FsTargetKey(key) { return key; }\nfunction FsVersion(value) { return value; }\nclass FsError extends Error {\n  constructor(message, code, options) { super(message || 'filesystem error'); this.name = 'FsError'; this.code = code || 'FS_ERROR'; if (options && options.cause !== undefined) this.cause = options.cause; }\n  static [Symbol.hasInstance](value) { return !!(value && typeof value === 'object' && value.name === 'FsError' && typeof value.code === 'string'); }\n}\nclass FileSystem {\n  constructor(ctx) { this.ctx = ctx; this.name = 'fs'; }\n  get sandboxMode() { return undefined; }\n}\nFileSystem.inject = [];\nFileSystem.Config = {};\n\nexport { FileSystem, FsError, FsTargetKey, FsVersion };\nexport default FileSystem;\n";
const DSH_FS_SHIM_CJS = "'use strict';\n\nfunction FsTargetKey(key) { return key; }\nfunction FsVersion(value) { return value; }\nclass FsError extends Error {\n  constructor(message, code, options) { super(message || 'filesystem error'); this.name = 'FsError'; this.code = code || 'FS_ERROR'; if (options && options.cause !== undefined) this.cause = options.cause; }\n  static [Symbol.hasInstance](value) { return !!(value && typeof value === 'object' && value.name === 'FsError' && typeof value.code === 'string'); }\n}\nclass FileSystem {\n  constructor(ctx) { this.ctx = ctx; this.name = 'fs'; }\n  get sandboxMode() { return undefined; }\n}\nFileSystem.inject = [];\nFileSystem.Config = {};\n\nmodule.exports = FileSystem;\nmodule.exports.FileSystem = FileSystem;\nmodule.exports.FsError = FsError;\nmodule.exports.FsTargetKey = FsTargetKey;\nmodule.exports.FsVersion = FsVersion;\nmodule.exports.default = FileSystem;\n";
const DIFF_SHIM_ESM = "\nfunction splitLines(text) { const value = String(text === undefined || text === null ? '' : text); return value.length === 0 ? [] : value.split('\\n'); }\nfunction structuredPatch(oldFileName, newFileName, oldStr, newStr, oldHeader, newHeader, options) {\n  const oldLines = splitLines(oldStr);\n  const newLines = splitLines(newStr);\n  if (oldLines.length === newLines.length && oldLines.every((line, i) => line === newLines[i])) return { oldFileName, newFileName, oldHeader, newHeader, hunks: [] };\n  let prefix = 0;\n  while (prefix < oldLines.length && prefix < newLines.length && oldLines[prefix] === newLines[prefix]) prefix += 1;\n  let suffix = 0;\n  while (suffix < oldLines.length - prefix && suffix < newLines.length - prefix && oldLines[oldLines.length - 1 - suffix] === newLines[newLines.length - 1 - suffix]) suffix += 1;\n  const context = options && Number.isInteger(options.context) ? Math.max(0, options.context) : 3;\n  const start = Math.max(0, prefix - context);\n  const oldEnd = Math.min(oldLines.length, oldLines.length - suffix + context);\n  const newEnd = Math.min(newLines.length, newLines.length - suffix + context);\n  const lines = [];\n  for (let i = start; i < prefix; i += 1) lines.push(' ' + oldLines[i]);\n  for (let i = prefix; i < oldLines.length - suffix; i += 1) lines.push('-' + oldLines[i]);\n  for (let i = prefix; i < newLines.length - suffix; i += 1) lines.push('+' + newLines[i]);\n  for (let i = oldLines.length - suffix; i < oldEnd; i += 1) lines.push(' ' + oldLines[i]);\n  return {\n    oldFileName, newFileName, oldHeader, newHeader,\n    hunks: [{\n      oldStart: start + 1, oldLines: Math.max(0, oldLines.length - suffix - start),\n      newStart: start + 1, newLines: Math.max(0, newLines.length - suffix - Math.min(oldLines.length - suffix, prefix)),\n      lines,\n    }],\n  };\n}\nfunction createPatch(fileName, oldStr, newStr, oldHeader, newHeader, options) { return structuredPatch(fileName, fileName, oldStr, newStr, oldHeader, newHeader, options).hunks.length ? '' : ''; }\n\nexport { structuredPatch, createPatch };\nexport default { structuredPatch, createPatch };\n";
const DIFF_SHIM_CJS = "'use strict';\n\nfunction splitLines(text) { const value = String(text === undefined || text === null ? '' : text); return value.length === 0 ? [] : value.split('\\n'); }\nfunction structuredPatch(oldFileName, newFileName, oldStr, newStr, oldHeader, newHeader, options) {\n  const oldLines = splitLines(oldStr);\n  const newLines = splitLines(newStr);\n  if (oldLines.length === newLines.length && oldLines.every((line, i) => line === newLines[i])) return { oldFileName, newFileName, oldHeader, newHeader, hunks: [] };\n  let prefix = 0;\n  while (prefix < oldLines.length && prefix < newLines.length && oldLines[prefix] === newLines[prefix]) prefix += 1;\n  let suffix = 0;\n  while (suffix < oldLines.length - prefix && suffix < newLines.length - prefix && oldLines[oldLines.length - 1 - suffix] === newLines[newLines.length - 1 - suffix]) suffix += 1;\n  const context = options && Number.isInteger(options.context) ? Math.max(0, options.context) : 3;\n  const start = Math.max(0, prefix - context);\n  const oldEnd = Math.min(oldLines.length, oldLines.length - suffix + context);\n  const newEnd = Math.min(newLines.length, newLines.length - suffix + context);\n  const lines = [];\n  for (let i = start; i < prefix; i += 1) lines.push(' ' + oldLines[i]);\n  for (let i = prefix; i < oldLines.length - suffix; i += 1) lines.push('-' + oldLines[i]);\n  for (let i = prefix; i < newLines.length - suffix; i += 1) lines.push('+' + newLines[i]);\n  for (let i = oldLines.length - suffix; i < oldEnd; i += 1) lines.push(' ' + oldLines[i]);\n  return {\n    oldFileName, newFileName, oldHeader, newHeader,\n    hunks: [{\n      oldStart: start + 1, oldLines: Math.max(0, oldLines.length - suffix - start),\n      newStart: start + 1, newLines: Math.max(0, newLines.length - suffix - Math.min(oldLines.length - suffix, prefix)),\n      lines,\n    }],\n  };\n}\nfunction createPatch(fileName, oldStr, newStr, oldHeader, newHeader, options) { return structuredPatch(fileName, fileName, oldStr, newStr, oldHeader, newHeader, options).hunks.length ? '' : ''; }\n\nmodule.exports = { structuredPatch, createPatch };\nmodule.exports.default = module.exports;\n";

const DSH_OUTPUT_RETENTION_SHIM_ESM = "\nconst encoder = new TextEncoder();\nconst decoder = new TextDecoder();\nfunction assertBudget(value, name) {\n  if (!Number.isInteger(value) || value < 0) throw new Error(name + ' must be a non-negative integer');\n}\nfunction trimTrailingPartialUtf8(bytes) {\n  let i = bytes.length - 1;\n  while (i >= 0 && (bytes[i] & 0xc0) === 0x80 && bytes.length - i <= 3) i--;\n  if (i < 0) return bytes;\n  const lead = bytes[i];\n  const expected = lead < 0x80 ? 1 : lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : lead < 0xf8 ? 4 : 0;\n  if (expected === 0) return bytes;\n  return bytes.length - i < expected ? bytes.subarray(0, i) : bytes;\n}\nfunction trimLeadingContinuationUtf8(bytes) {\n  let i = 0;\n  while (i < bytes.length && (bytes[i] & 0xc0) === 0x80) i++;\n  return bytes.subarray(i);\n}\nfunction concat(chunks) {\n  let length = 0;\n  for (const chunk of chunks) length += chunk.length;\n  const out = new Uint8Array(length);\n  let offset = 0;\n  for (const chunk of chunks) { out.set(chunk, offset); offset += chunk.length; }\n  return out;\n}\nclass ItemRetainer {\n  constructor(strategy) {\n    const maxItems = strategy && strategy.maxItems;\n    assertBudget(maxItems, 'maxItems');\n    this.maxItems = maxItems; this.items = []; this.seen = 0; this.omittedCount = 0;\n  }\n  push(item) {\n    this.seen++;\n    if (this.items.length < this.maxItems) { this.items.push(item); return { kept: true, truncated: false }; }\n    this.omittedCount++;\n    return { kept: false, truncated: true };\n  }\n  finish() {\n    const truncated = this.omittedCount > 0;\n    return { items: this.items.slice(), truncated, seen: this.seen, kept: this.items.length, omitted: truncated ? { kind: 'exact', count: this.omittedCount } : { kind: 'none' } };\n  }\n}\nclass TextRetainer {\n  constructor(strategy) {\n    const kind = strategy && strategy.kind;\n    if (kind === 'head') { assertBudget(strategy.maxBytes, 'maxBytes'); this.prefixCap = strategy.maxBytes; this.suffixCap = 0; }\n    else if (kind === 'tail') { assertBudget(strategy.maxBytes, 'maxBytes'); this.prefixCap = 0; this.suffixCap = strategy.maxBytes; }\n    else if (kind === 'headTail') { assertBudget(strategy.headBytes, 'headBytes'); assertBudget(strategy.tailBytes, 'tailBytes'); this.prefixCap = strategy.headBytes; this.suffixCap = strategy.tailBytes; }\n    else throw new Error('invalid text retention strategy');\n    this.prefixChunks = []; this.prefixHeld = 0; this.suffixChunks = []; this.suffixHeld = 0; this.total = 0;\n  }\n  omittedAt(total) {\n    const prefixLen = Math.min(total, this.prefixCap);\n    const suffixLen = Math.min(total - prefixLen, this.suffixCap);\n    return total - prefixLen - suffixLen;\n  }\n  push(chunk) {\n    const bytes = typeof chunk === 'string' ? encoder.encode(chunk) : chunk;\n    const before = this.total; this.total += bytes.length;\n    const room = this.prefixCap - this.prefixHeld;\n    const take = Math.max(0, Math.min(room, bytes.length));\n    if (take > 0) { this.prefixChunks.push(bytes.subarray(0, take)); this.prefixHeld += take; }\n    if (this.suffixCap > 0) {\n      this.suffixChunks.push(bytes); this.suffixHeld += bytes.length;\n      let head = this.suffixChunks[0];\n      while (head !== undefined && this.suffixHeld - head.length >= this.suffixCap) {\n        this.suffixChunks.shift(); this.suffixHeld -= head.length; head = this.suffixChunks[0];\n      }\n      if (head !== undefined && this.suffixHeld > this.suffixCap) {\n        const excess = this.suffixHeld - this.suffixCap;\n        this.suffixChunks[0] = head.subarray(excess); this.suffixHeld -= excess;\n      }\n    }\n    return { kept: this.omittedAt(this.total) === this.omittedAt(before), truncated: this.omittedAt(this.total) > 0 };\n  }\n  finish() {\n    const prefixLen = Math.min(this.total, this.prefixCap);\n    const suffixLen = Math.min(this.total - prefixLen, this.suffixCap);\n    const prefix = concat(this.prefixChunks);\n    const suffix = concat(this.suffixChunks).subarray(this.suffixHeld - suffixLen);\n    const budgetOmitted = this.omittedAt(this.total);\n    const keptPrefix = budgetOmitted > 0 ? trimTrailingPartialUtf8(prefix) : prefix;\n    const keptSuffix = budgetOmitted > 0 ? trimLeadingContinuationUtf8(suffix) : suffix;\n    const text = budgetOmitted > 0 ? decoder.decode(keptPrefix) + decoder.decode(keptSuffix) : decoder.decode(concat([prefix, suffix]));\n    const omitted = this.total - keptPrefix.length - keptSuffix.length;\n    return { text, truncated: omitted > 0, omittedBytes: omitted > 0 ? { kind: 'exact', count: omitted } : { kind: 'none' } };\n  }\n}\nfunction describeOmitted(omitted, unit) {\n  if (!omitted || omitted.kind === 'none') return '';\n  if (omitted.kind === 'exact') return 'Omitted ' + omitted.count + ' ' + unit + '.';\n  return 'More ' + unit + ' were omitted.';\n}\nfunction formatRetentionNotice(notice, recovery) {\n  return [describeOmitted(notice.omitted, notice.unit), recovery(notice)].filter((part) => part && part.length > 0).join(' ');\n}\nfunction truncateWithoutSplittingSurrogatePair(text, maxChars) {\n  if (text.length <= maxChars) return text;\n  const capped = text.slice(0, maxChars);\n  return /[\\uD800-\\uDBFF]$/.test(capped) ? capped.slice(0, -1) : capped;\n}\n\nexport { ItemRetainer, TextRetainer, describeOmitted, formatRetentionNotice, truncateWithoutSplittingSurrogatePair };\nexport default { ItemRetainer, TextRetainer, describeOmitted, formatRetentionNotice, truncateWithoutSplittingSurrogatePair };\n";
const DSH_OUTPUT_RETENTION_SHIM_CJS = "'use strict';\n\nconst encoder = new TextEncoder();\nconst decoder = new TextDecoder();\nfunction assertBudget(value, name) {\n  if (!Number.isInteger(value) || value < 0) throw new Error(name + ' must be a non-negative integer');\n}\nfunction trimTrailingPartialUtf8(bytes) {\n  let i = bytes.length - 1;\n  while (i >= 0 && (bytes[i] & 0xc0) === 0x80 && bytes.length - i <= 3) i--;\n  if (i < 0) return bytes;\n  const lead = bytes[i];\n  const expected = lead < 0x80 ? 1 : lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : lead < 0xf8 ? 4 : 0;\n  if (expected === 0) return bytes;\n  return bytes.length - i < expected ? bytes.subarray(0, i) : bytes;\n}\nfunction trimLeadingContinuationUtf8(bytes) {\n  let i = 0;\n  while (i < bytes.length && (bytes[i] & 0xc0) === 0x80) i++;\n  return bytes.subarray(i);\n}\nfunction concat(chunks) {\n  let length = 0;\n  for (const chunk of chunks) length += chunk.length;\n  const out = new Uint8Array(length);\n  let offset = 0;\n  for (const chunk of chunks) { out.set(chunk, offset); offset += chunk.length; }\n  return out;\n}\nclass ItemRetainer {\n  constructor(strategy) {\n    const maxItems = strategy && strategy.maxItems;\n    assertBudget(maxItems, 'maxItems');\n    this.maxItems = maxItems; this.items = []; this.seen = 0; this.omittedCount = 0;\n  }\n  push(item) {\n    this.seen++;\n    if (this.items.length < this.maxItems) { this.items.push(item); return { kept: true, truncated: false }; }\n    this.omittedCount++;\n    return { kept: false, truncated: true };\n  }\n  finish() {\n    const truncated = this.omittedCount > 0;\n    return { items: this.items.slice(), truncated, seen: this.seen, kept: this.items.length, omitted: truncated ? { kind: 'exact', count: this.omittedCount } : { kind: 'none' } };\n  }\n}\nclass TextRetainer {\n  constructor(strategy) {\n    const kind = strategy && strategy.kind;\n    if (kind === 'head') { assertBudget(strategy.maxBytes, 'maxBytes'); this.prefixCap = strategy.maxBytes; this.suffixCap = 0; }\n    else if (kind === 'tail') { assertBudget(strategy.maxBytes, 'maxBytes'); this.prefixCap = 0; this.suffixCap = strategy.maxBytes; }\n    else if (kind === 'headTail') { assertBudget(strategy.headBytes, 'headBytes'); assertBudget(strategy.tailBytes, 'tailBytes'); this.prefixCap = strategy.headBytes; this.suffixCap = strategy.tailBytes; }\n    else throw new Error('invalid text retention strategy');\n    this.prefixChunks = []; this.prefixHeld = 0; this.suffixChunks = []; this.suffixHeld = 0; this.total = 0;\n  }\n  omittedAt(total) {\n    const prefixLen = Math.min(total, this.prefixCap);\n    const suffixLen = Math.min(total - prefixLen, this.suffixCap);\n    return total - prefixLen - suffixLen;\n  }\n  push(chunk) {\n    const bytes = typeof chunk === 'string' ? encoder.encode(chunk) : chunk;\n    const before = this.total; this.total += bytes.length;\n    const room = this.prefixCap - this.prefixHeld;\n    const take = Math.max(0, Math.min(room, bytes.length));\n    if (take > 0) { this.prefixChunks.push(bytes.subarray(0, take)); this.prefixHeld += take; }\n    if (this.suffixCap > 0) {\n      this.suffixChunks.push(bytes); this.suffixHeld += bytes.length;\n      let head = this.suffixChunks[0];\n      while (head !== undefined && this.suffixHeld - head.length >= this.suffixCap) {\n        this.suffixChunks.shift(); this.suffixHeld -= head.length; head = this.suffixChunks[0];\n      }\n      if (head !== undefined && this.suffixHeld > this.suffixCap) {\n        const excess = this.suffixHeld - this.suffixCap;\n        this.suffixChunks[0] = head.subarray(excess); this.suffixHeld -= excess;\n      }\n    }\n    return { kept: this.omittedAt(this.total) === this.omittedAt(before), truncated: this.omittedAt(this.total) > 0 };\n  }\n  finish() {\n    const prefixLen = Math.min(this.total, this.prefixCap);\n    const suffixLen = Math.min(this.total - prefixLen, this.suffixCap);\n    const prefix = concat(this.prefixChunks);\n    const suffix = concat(this.suffixChunks).subarray(this.suffixHeld - suffixLen);\n    const budgetOmitted = this.omittedAt(this.total);\n    const keptPrefix = budgetOmitted > 0 ? trimTrailingPartialUtf8(prefix) : prefix;\n    const keptSuffix = budgetOmitted > 0 ? trimLeadingContinuationUtf8(suffix) : suffix;\n    const text = budgetOmitted > 0 ? decoder.decode(keptPrefix) + decoder.decode(keptSuffix) : decoder.decode(concat([prefix, suffix]));\n    const omitted = this.total - keptPrefix.length - keptSuffix.length;\n    return { text, truncated: omitted > 0, omittedBytes: omitted > 0 ? { kind: 'exact', count: omitted } : { kind: 'none' } };\n  }\n}\nfunction describeOmitted(omitted, unit) {\n  if (!omitted || omitted.kind === 'none') return '';\n  if (omitted.kind === 'exact') return 'Omitted ' + omitted.count + ' ' + unit + '.';\n  return 'More ' + unit + ' were omitted.';\n}\nfunction formatRetentionNotice(notice, recovery) {\n  return [describeOmitted(notice.omitted, notice.unit), recovery(notice)].filter((part) => part && part.length > 0).join(' ');\n}\nfunction truncateWithoutSplittingSurrogatePair(text, maxChars) {\n  if (text.length <= maxChars) return text;\n  const capped = text.slice(0, maxChars);\n  return /[\\uD800-\\uDBFF]$/.test(capped) ? capped.slice(0, -1) : capped;\n}\n\nmodule.exports = { ItemRetainer, TextRetainer, describeOmitted, formatRetentionNotice, truncateWithoutSplittingSurrogatePair };\nmodule.exports.default = module.exports;\n";
const DSH_JOBS_SHIM_ESM = "\nfunction JobId(value) { return value; }\nconst JOB_ERROR_CODES = Object.freeze({\n  NOT_FOUND: 'JOB_NOT_FOUND', FOREIGN_SESSION: 'JOB_FOREIGN_SESSION', CONTROLLER_UNAVAILABLE: 'JOB_CONTROLLER_UNAVAILABLE',\n  LIMIT_REACHED: 'JOB_LIMIT_REACHED', STILL_RUNNING: 'JOB_STILL_RUNNING', INVALID_SPEC: 'JOB_INVALID_SPEC',\n});\nclass JobError extends Error {\n  constructor(message, code, options) {\n    super(message || 'job error');\n    this.name = 'JobError';\n    this.code = code || 'JOB_ERROR';\n    if (options && options.cause !== undefined) this.cause = options.cause;\n  }\n}\nclass JobRegistry {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'jobs'; }\n}\n\nexport { JobId, JobError, JOB_ERROR_CODES, JobRegistry };\nexport default JobRegistry;\n";
const DSH_JOBS_SHIM_CJS = "'use strict';\n\nfunction JobId(value) { return value; }\nconst JOB_ERROR_CODES = Object.freeze({\n  NOT_FOUND: 'JOB_NOT_FOUND', FOREIGN_SESSION: 'JOB_FOREIGN_SESSION', CONTROLLER_UNAVAILABLE: 'JOB_CONTROLLER_UNAVAILABLE',\n  LIMIT_REACHED: 'JOB_LIMIT_REACHED', STILL_RUNNING: 'JOB_STILL_RUNNING', INVALID_SPEC: 'JOB_INVALID_SPEC',\n});\nclass JobError extends Error {\n  constructor(message, code, options) {\n    super(message || 'job error');\n    this.name = 'JobError';\n    this.code = code || 'JOB_ERROR';\n    if (options && options.cause !== undefined) this.cause = options.cause;\n  }\n}\nclass JobRegistry {\n  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'jobs'; }\n}\n\nmodule.exports = { JobId, JobError, JOB_ERROR_CODES, JobRegistry };\nmodule.exports.default = JobRegistry;\n";
const DSH_TIMEOUT_SHIM_ESM = "const MAX_TIMER_DELAY_MS = 2147483647;\nclass TimeoutReason extends Error { constructor(code, timeoutMs) { super(String(code) + \' after \' + timeoutMs + \'ms\'); this.name = \'TimeoutReason\'; this.code = code; this.timeoutMs = timeoutMs; } }\nfunction deadline(upstream, timeoutMs, code) {\n  if (!(timeoutMs > 0)) return { signal: upstream || new AbortController().signal, [Symbol.dispose]() {} };\n  const timer = new AbortController();\n  const id = setTimeout(() => timer.abort(new TimeoutReason(code, timeoutMs)), timeoutMs);\n  return { signal: upstream !== undefined ? AbortSignal.any([upstream, timer.signal]) : timer.signal, [Symbol.dispose]() { clearTimeout(id); } };\n}\nfunction timeoutOf(x, code) { const reason = x && x.reason; if (!(reason instanceof TimeoutReason)) return undefined; return code === undefined || reason.code === code ? reason : undefined; }\nexport { MAX_TIMER_DELAY_MS, TimeoutReason, deadline, timeoutOf };\nexport default { MAX_TIMER_DELAY_MS, TimeoutReason, deadline, timeoutOf };\n";
const DSH_TIMEOUT_SHIM_CJS = "'use strict';\nconst MAX_TIMER_DELAY_MS = 2147483647;\nclass TimeoutReason extends Error { constructor(code, timeoutMs) { super(String(code) + \' after \' + timeoutMs + \'ms\'); this.name = \'TimeoutReason\'; this.code = code; this.timeoutMs = timeoutMs; } }\nfunction deadline(upstream, timeoutMs, code) {\n  if (!(timeoutMs > 0)) return { signal: upstream || new AbortController().signal, [Symbol.dispose]() {} };\n  const timer = new AbortController();\n  const id = setTimeout(() => timer.abort(new TimeoutReason(code, timeoutMs)), timeoutMs);\n  return { signal: upstream !== undefined ? AbortSignal.any([upstream, timer.signal]) : timer.signal, [Symbol.dispose]() { clearTimeout(id); } };\n}\nfunction timeoutOf(x, code) { const reason = x && x.reason; if (!(reason instanceof TimeoutReason)) return undefined; return code === undefined || reason.code === code ? reason : undefined; }\nmodule.exports = { MAX_TIMER_DELAY_MS, TimeoutReason, deadline, timeoutOf };\nmodule.exports.default = module.exports;\n";
const VSCODE_RIPGREP_SHIM_ESM = "const rgPath = \"__eta_vscode_ripgrep__\";\nexport { rgPath };\nexport default { rgPath };\n";
const VSCODE_RIPGREP_SHIM_CJS = "'use strict';\nconst rgPath = \"__eta_vscode_ripgrep__\";\nmodule.exports = { rgPath };\nmodule.exports.default = module.exports;\n";
const TURNDOWN_SHIM_ESM = "function decodeEntities(text) {\n  return String(text).replace(/&(#x[0-9a-f]+|#\\d+|nbsp|amp|lt|gt|quot|apos|#39);/gi, (match, entity) => {\n    const key = String(entity).toLowerCase();\n    if (key === 'nbsp') return ' ';\n    if (key === 'amp') return '&';\n    if (key === 'lt') return '<';\n    if (key === 'gt') return '>';\n    if (key === 'quot') return '\"';\n    if (key === 'apos' || key === '#39') return \"'\";\n    if (key.startsWith('#x')) {\n      const code = parseInt(key.slice(2), 16);\n      return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match;\n    }\n    if (key.startsWith('#')) {\n      const code = parseInt(key.slice(1), 10);\n      return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match;\n    }\n    return match;\n  });\n}\nfunction stripTags(html) {\n  return decodeEntities(String(html).replace(/<[^>]*>/g, ''));\n}\nfunction attr(tag, name) {\n  const re = new RegExp('\\\\b' + name + '\\\\s*=\\\\s*(?:\"([^\"]*)\"|\\'([^\\']*)\\'|([^\\\\s>]+))', 'i');\n  const match = re.exec(tag);\n  return match ? decodeEntities(match[1] !== undefined ? match[1] : (match[2] !== undefined ? match[2] : match[3] || '')) : '';\n}\nfunction inlineMarkdown(fragment) {\n  let text = String(fragment || '');\n  text = text.replace(/<code\\b[^>]*>([\\s\\S]*?)<\\/code>/gi, (_m, body) => {\n    const code = decodeEntities(body.replace(/<[^>]*>/g, ''));\n    const ticks = code.includes('`') ? '``' : '`';\n    return ticks + code + ticks;\n  });\n  text = text.replace(/<img\\b[^>]*>/gi, (tag) => {\n    const alt = attr(tag, 'alt');\n    const src = attr(tag, 'src');\n    return src ? '![' + alt + '](' + src + ')' : alt;\n  });\n  text = text.replace(/<a\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>([\\s\\S]*?)<\\/a>/gi, (_m, d, s, u, label) => {\n    const href = decodeEntities(d !== undefined ? d : (s !== undefined ? s : u || ''));\n    const textLabel = stripTags(label).trim() || href;\n    return href ? '[' + textLabel + '](' + href + ')' : textLabel;\n  });\n  text = text.replace(/<(strong|b)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '**' + inner.trim() + '**' : '');\n  text = text.replace(/<(em|i)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '*' + inner.trim() + '*' : '');\n  text = text.replace(/<(del|s|strike)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '~~' + inner.trim() + '~~' : '');\n  text = text.replace(/<[^>]*>/g, '');\n  return decodeEntities(text);\n}\nfunction convertTable(tableHtml) {\n  const rows = [];\n  const rowRe = /<tr\\b[^>]*>([\\s\\S]*?)<\\/tr\\s*>/gi;\n  let rowMatch;\n  while ((rowMatch = rowRe.exec(tableHtml)) !== null) {\n    const cells = [];\n    const cellRe = /<(t[hd])\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi;\n    let cellMatch;\n    while ((cellMatch = cellRe.exec(rowMatch[1])) !== null) {\n      const value = inlineMarkdown(cellMatch[2]).replace(/\\s+/g, ' ').trim().replace(/\\|/g, '\\\\|');\n      cells.push({ header: cellMatch[1].toLowerCase() === 'th', value });\n    }\n    if (cells.length > 0) rows.push(cells);\n  }\n  if (rows.length === 0) return '';\n  const columns = Math.max(...rows.map((row) => row.length));\n  const pad = (row) => {\n    const values = row.map((cell) => cell.value);\n    while (values.length < columns) values.push('');\n    return '| ' + values.join(' | ') + ' |';\n  };\n  const lines = [pad(rows[0]), '| ' + Array.from({ length: columns }, () => '---').join(' | ') + ' |'];\n  for (let index = 1; index < rows.length; index += 1) lines.push(pad(rows[index]));\n  return lines.join('\\n');\n}\nfunction convertHtmlToMarkdown(html, removed) {\n  let text = String(html === null || html === undefined ? '' : html);\n  text = text.replace(/<!--[\\s\\S]*?-->/g, '').replace(/<!DOCTYPE[^>]*>/gi, '');\n  for (const tag of removed) {\n    const safe = String(tag).replace(/[^a-z0-9-]/gi, '');\n    if (!safe) continue;\n    text = text.replace(new RegExp('<' + safe + '\\\\b[^>]*>[\\\\s\\\\S]*?<\\\\/' + safe + '\\\\s*>', 'gi'), '');\n    text = text.replace(new RegExp('<' + safe + '\\\\b[^>]*\\\\/?\\\\s*>', 'gi'), '');\n  }\n  text = text.replace(/<head\\b[^>]*>[\\s\\S]*?<\\/head\\s*>/gi, '');\n  text = text.replace(/<(svg|canvas|template|iframe)\\b[^>]*>[\\s\\S]*?<\\/\\1\\s*>/gi, '');\n  const stash = [];\n  const protect = (value) => {\n    const token = '\\u0000ETA' + stash.length + '\\u0000';\n    stash.push(value);\n    return token;\n  };\n  text = text.replace(/<pre\\b[^>]*>([\\s\\S]*?)<\\/pre\\s*>/gi, (_m, body) => {\n    let code = decodeEntities(body.replace(/<[^>]*>/g, ''));\n    code = code.replace(/^\\n+|\\n+$/g, '');\n    const fence = code.includes('```') ? '````' : '```';\n    return protect('\\n\\n' + fence + '\\n' + code + '\\n' + fence + '\\n\\n');\n  });\n  text = text.replace(/<table\\b[^>]*>[\\s\\S]*?<\\/table\\s*>/gi, (table) => {\n    const markdown = convertTable(table);\n    return markdown ? protect('\\n\\n' + markdown + '\\n\\n') : '';\n  });\n  text = text.replace(/<h([1-6])\\b[^>]*>([\\s\\S]*?)<\\/h\\1\\s*>/gi, (_m, level, body) => {\n    const value = inlineMarkdown(body).replace(/\\s+/g, ' ').trim();\n    return value ? '\\n\\n' + '#'.repeat(Number(level)) + ' ' + value + '\\n\\n' : '\\n\\n';\n  });\n  text = text.replace(/<blockquote\\b[^>]*>([\\s\\S]*?)<\\/blockquote\\s*>/gi, (_m, body) => {\n    const inner = inlineMarkdown(body).trim();\n    if (!inner) return '\\n\\n';\n    return '\\n\\n' + inner.split(/\\r?\\n/).map((line) => '> ' + line.trim()).join('\\n') + '\\n\\n';\n  });\n  text = text.replace(/<ol\\b[^>]*>([\\s\\S]*?)<\\/ol\\s*>/gi, (_m, body) => {\n    let index = 0;\n    const items = body.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_mm, item) => '\\n' + (++index) + '. ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim());\n    return '\\n\\n' + items.trim() + '\\n\\n';\n  });\n  text = text.replace(/<ul\\b[^>]*>([\\s\\S]*?)<\\/ul\\s*>/gi, (_m, body) => {\n    const items = body.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_mm, item) => '\\n- ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim());\n    return '\\n\\n' + items.trim() + '\\n\\n';\n  });\n  text = text.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_m, item) => '\\n- ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim());\n  text = text.replace(/<br\\b[^>]*\\/?>/gi, '\\n');\n  text = text.replace(/<hr\\b[^>]*\\/?>/gi, '\\n\\n---\\n\\n');\n  text = text.replace(/<\\/?(?:p|div|section|article|header|footer|main|aside|nav|figure|figcaption|address|dl|dt|dd|details|summary|form|fieldset|legend|center|body|html)\\b[^>]*>/gi, '\\n\\n');\n  text = inlineMarkdown(text);\n  let output = text.replace(/[ \\t]+\\n/g, '\\n').replace(/\\n{3,}/g, '\\n\\n').replace(/^\\s+|\\s+$/g, '');\n  output = output.replace(/\\u0000ETA(\\d+)\\u0000/g, (_m, index) => stash[Number(index)] || '');\n  output = output.replace(/\\n{3,}/g, '\\n\\n').trim();\n  return output;\n}\nclass TurndownService {\n  constructor(options) {\n    this.options = options || {};\n    this.rules = [];\n    this.removed = new Set(['script', 'style', 'noscript', 'template']);\n  }\n  addRule(key, rule) {\n    if (rule && typeof rule === 'object') this.rules.push(rule);\n    return this;\n  }\n  remove(filter) {\n    const list = Array.isArray(filter) ? filter : [filter];\n    for (const tag of list) if (typeof tag === 'string' && tag.trim()) this.removed.add(tag.trim().toLowerCase());\n    return this;\n  }\n  use(plugin) {\n    if (typeof plugin === 'function') { try { plugin(this); } catch {} }\n    else if (Array.isArray(plugin)) { for (const item of plugin) this.use(item); }\n    return this;\n  }\n  turndown(html) { return convertHtmlToMarkdown(html, this.removed); }\n}\nexport { TurndownService, convertHtmlToMarkdown };\nexport default TurndownService;\n";
const TURNDOWN_SHIM_CJS = "'use strict';\nfunction decodeEntities(text) {\n  return String(text).replace(/&(#x[0-9a-f]+|#\\d+|nbsp|amp|lt|gt|quot|apos|#39);/gi, (match, entity) => {\n    const key = String(entity).toLowerCase();\n    if (key === 'nbsp') return ' ';\n    if (key === 'amp') return '&';\n    if (key === 'lt') return '<';\n    if (key === 'gt') return '>';\n    if (key === 'quot') return '\"';\n    if (key === 'apos' || key === '#39') return \"'\";\n    if (key.startsWith('#x')) { const code = parseInt(key.slice(2), 16); return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match; }\n    if (key.startsWith('#')) { const code = parseInt(key.slice(1), 10); return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match; }\n    return match;\n  });\n}\nfunction stripTags(html) { return decodeEntities(String(html).replace(/<[^>]*>/g, '')); }\nfunction attr(tag, name) {\n  const re = new RegExp('\\\\b' + name + '\\\\s*=\\\\s*(?:\"([^\"]*)\"|\\'([^\\']*)\\'|([^\\\\s>]+))', 'i');\n  const match = re.exec(tag);\n  return match ? decodeEntities(match[1] !== undefined ? match[1] : (match[2] !== undefined ? match[2] : match[3] || '')) : '';\n}\nfunction inlineMarkdown(fragment) {\n  let text = String(fragment || '');\n  text = text.replace(/<code\\b[^>]*>([\\s\\S]*?)<\\/code>/gi, (_m, body) => { const code = decodeEntities(body.replace(/<[^>]*>/g, '')); const ticks = code.includes('`') ? '``' : '`'; return ticks + code + ticks; });\n  text = text.replace(/<img\\b[^>]*>/gi, (tag) => { const alt = attr(tag, 'alt'); const src = attr(tag, 'src'); return src ? '![' + alt + '](' + src + ')' : alt; });\n  text = text.replace(/<a\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>([\\s\\S]*?)<\\/a>/gi, (_m, d, s, u, label) => { const href = decodeEntities(d !== undefined ? d : (s !== undefined ? s : u || '')); const textLabel = stripTags(label).trim() || href; return href ? '[' + textLabel + '](' + href + ')' : textLabel; });\n  text = text.replace(/<(strong|b)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '**' + inner.trim() + '**' : '');\n  text = text.replace(/<(em|i)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '*' + inner.trim() + '*' : '');\n  text = text.replace(/<(del|s|strike)\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi, (_m, _tag, inner) => inner.trim() ? '~~' + inner.trim() + '~~' : '');\n  text = text.replace(/<[^>]*>/g, '');\n  return decodeEntities(text);\n}\nfunction convertTable(tableHtml) {\n  const rows = [];\n  const rowRe = /<tr\\b[^>]*>([\\s\\S]*?)<\\/tr\\s*>/gi;\n  let rowMatch;\n  while ((rowMatch = rowRe.exec(tableHtml)) !== null) {\n    const cells = [];\n    const cellRe = /<(t[hd])\\b[^>]*>([\\s\\S]*?)<\\/\\1\\s*>/gi;\n    let cellMatch;\n    while ((cellMatch = cellRe.exec(rowMatch[1])) !== null) cells.push({ header: cellMatch[1].toLowerCase() === 'th', value: inlineMarkdown(cellMatch[2]).replace(/\\s+/g, ' ').trim().replace(/\\|/g, '\\\\|') });\n    if (cells.length > 0) rows.push(cells);\n  }\n  if (rows.length === 0) return '';\n  const columns = Math.max(...rows.map((row) => row.length));\n  const pad = (row) => { const values = row.map((cell) => cell.value); while (values.length < columns) values.push(''); return '| ' + values.join(' | ') + ' |'; };\n  const lines = [pad(rows[0]), '| ' + Array.from({ length: columns }, () => '---').join(' | ') + ' |'];\n  for (let index = 1; index < rows.length; index += 1) lines.push(pad(rows[index]));\n  return lines.join('\\n');\n}\nfunction convertHtmlToMarkdown(html, removed) {\n  let text = String(html === null || html === undefined ? '' : html);\n  text = text.replace(/<!--[\\s\\S]*?-->/g, '').replace(/<!DOCTYPE[^>]*>/gi, '');\n  for (const tag of removed) {\n    const safe = String(tag).replace(/[^a-z0-9-]/gi, '');\n    if (!safe) continue;\n    text = text.replace(new RegExp('<' + safe + '\\\\b[^>]*>[\\\\s\\\\S]*?<\\\\/' + safe + '\\\\s*>', 'gi'), '');\n    text = text.replace(new RegExp('<' + safe + '\\\\b[^>]*\\\\/?\\\\s*>', 'gi'), '');\n  }\n  text = text.replace(/<head\\b[^>]*>[\\s\\S]*?<\\/head\\s*>/gi, '');\n  text = text.replace(/<(svg|canvas|template|iframe)\\b[^>]*>[\\s\\S]*?<\\/\\1\\s*>/gi, '');\n  const stash = [];\n  const protect = (value) => { const token = '\\u0000ETA' + stash.length + '\\u0000'; stash.push(value); return token; };\n  text = text.replace(/<pre\\b[^>]*>([\\s\\S]*?)<\\/pre\\s*>/gi, (_m, body) => { let code = decodeEntities(body.replace(/<[^>]*>/g, '')); code = code.replace(/^\\n+|\\n+$/g, ''); const fence = code.includes('```') ? '````' : '```'; return protect('\\n\\n' + fence + '\\n' + code + '\\n' + fence + '\\n\\n'); });\n  text = text.replace(/<table\\b[^>]*>[\\s\\S]*?<\\/table\\s*>/gi, (table) => { const markdown = convertTable(table); return markdown ? protect('\\n\\n' + markdown + '\\n\\n') : ''; });\n  text = text.replace(/<h([1-6])\\b[^>]*>([\\s\\S]*?)<\\/h\\1\\s*>/gi, (_m, level, body) => { const value = inlineMarkdown(body).replace(/\\s+/g, ' ').trim(); return value ? '\\n\\n' + '#'.repeat(Number(level)) + ' ' + value + '\\n\\n' : '\\n\\n'; });\n  text = text.replace(/<blockquote\\b[^>]*>([\\s\\S]*?)<\\/blockquote\\s*>/gi, (_m, body) => { const inner = inlineMarkdown(body).trim(); if (!inner) return '\\n\\n'; return '\\n\\n' + inner.split(/\\r?\\n/).map((line) => '> ' + line.trim()).join('\\n') + '\\n\\n'; });\n  text = text.replace(/<ol\\b[^>]*>([\\s\\S]*?)<\\/ol\\s*>/gi, (_m, body) => { let index = 0; const items = body.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_mm, item) => '\\n' + (++index) + '. ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim()); return '\\n\\n' + items.trim() + '\\n\\n'; });\n  text = text.replace(/<ul\\b[^>]*>([\\s\\S]*?)<\\/ul\\s*>/gi, (_m, body) => { const items = body.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_mm, item) => '\\n- ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim()); return '\\n\\n' + items.trim() + '\\n\\n'; });\n  text = text.replace(/<li\\b[^>]*>([\\s\\S]*?)<\\/li\\s*>/gi, (_m, item) => '\\n- ' + inlineMarkdown(item).replace(/\\s+/g, ' ').trim());\n  text = text.replace(/<br\\b[^>]*\\/?>/gi, '\\n');\n  text = text.replace(/<hr\\b[^>]*\\/?>/gi, '\\n\\n---\\n\\n');\n  text = text.replace(/<\\/?(?:p|div|section|article|header|footer|main|aside|nav|figure|figcaption|address|dl|dt|dd|details|summary|form|fieldset|legend|center|body|html)\\b[^>]*>/gi, '\\n\\n');\n  text = inlineMarkdown(text);\n  let output = text.replace(/[ \\t]+\\n/g, '\\n').replace(/\\n{3,}/g, '\\n\\n').replace(/^\\s+|\\s+$/g, '');\n  output = output.replace(/\\u0000ETA(\\d+)\\u0000/g, (_m, index) => stash[Number(index)] || '');\n  output = output.replace(/\\n{3,}/g, '\\n\\n').trim();\n  return output;\n}\nclass TurndownService {\n  constructor(options) { this.options = options || {}; this.rules = []; this.removed = new Set(['script', 'style', 'noscript', 'template']); }\n  addRule(key, rule) { if (rule && typeof rule === 'object') this.rules.push(rule); return this; }\n  remove(filter) { const list = Array.isArray(filter) ? filter : [filter]; for (const tag of list) if (typeof tag === 'string' && tag.trim()) this.removed.add(tag.trim().toLowerCase()); return this; }\n  use(plugin) { if (typeof plugin === 'function') { try { plugin(this); } catch {} } else if (Array.isArray(plugin)) { for (const item of plugin) this.use(item); } return this; }\n  turndown(html) { return convertHtmlToMarkdown(html, this.removed); }\n}\nmodule.exports = { TurndownService, convertHtmlToMarkdown };\nmodule.exports.default = TurndownService;\n";
const TURNDOWN_GFM_SHIM_ESM = "function tables() {}\nfunction strikethrough() {}\nfunction taskListItems() {}\nconst gfm = { tables, strikethrough, taskListItems };\nexport { gfm, tables, strikethrough, taskListItems };\nexport default { gfm, tables, strikethrough, taskListItems };\n";
const TURNDOWN_GFM_SHIM_CJS = "'use strict';\nfunction tables() {}\nfunction strikethrough() {}\nfunction taskListItems() {}\nconst gfm = { tables, strikethrough, taskListItems };\nmodule.exports = { gfm, tables, strikethrough, taskListItems };\nmodule.exports.default = module.exports;\n";
const DSH_WORKSPACE_SHIM_ESM = "function WorkspaceId(value) { return value === undefined || value === null ? '' : String(value); }\nexport { WorkspaceId };\nexport default { WorkspaceId };\n";
const DSH_WORKSPACE_SHIM_CJS = "'use strict';\nfunction WorkspaceId(value) { return value === undefined || value === null ? '' : String(value); }\nmodule.exports = { WorkspaceId };\nmodule.exports.default = module.exports;\n";
const DSH_SESSION_QUERY_SHIM_ESM = "class SessionQueryError extends Error {\n  constructor(message, code, options) { super(message || 'session query error'); this.name = 'SessionQueryError'; this.code = code || 'SESSION_QUERY_ERROR'; if (options && options.cause !== undefined) this.cause = options.cause; }\n}\nfunction extractSessionEventText(event) {\n  const data = event && event.data !== undefined ? event.data : event;\n  if (typeof data === 'string') return data;\n  if (!data || typeof data !== 'object') return '';\n  const content = data.content !== undefined ? data.content : (data.message && data.message.content !== undefined ? data.message.content : data.text);\n  if (typeof content === 'string') return content;\n  if (Array.isArray(content)) return content.map((part) => typeof part === 'string' ? part : (part && typeof part.text === 'string' ? part.text : '')).filter(Boolean).join('\\n');\n  return typeof data.text === 'string' ? data.text : '';\n}\nexport { SessionQueryError, extractSessionEventText };\nexport default { SessionQueryError, extractSessionEventText };\n";
const DSH_SESSION_QUERY_SHIM_CJS = "'use strict';\nclass SessionQueryError extends Error {\n  constructor(message, code, options) { super(message || 'session query error'); this.name = 'SessionQueryError'; this.code = code || 'SESSION_QUERY_ERROR'; if (options && options.cause !== undefined) this.cause = options.cause; }\n}\nfunction extractSessionEventText(event) {\n  const data = event && event.data !== undefined ? event.data : event;\n  if (typeof data === 'string') return data;\n  if (!data || typeof data !== 'object') return '';\n  const content = data.content !== undefined ? data.content : (data.message && data.message.content !== undefined ? data.message.content : data.text);\n  if (typeof content === 'string') return content;\n  if (Array.isArray(content)) return content.map((part) => typeof part === 'string' ? part : (part && typeof part.text === 'string' ? part.text : '')).filter(Boolean).join('\\n');\n  return typeof data.text === 'string' ? data.text : '';\n}\nmodule.exports = { SessionQueryError, extractSessionEventText };\nmodule.exports.default = module.exports;\n";
const DSH_GOAL_SHIM_ESM = "function GoalId(value) { return value === undefined || value === null ? '' : String(value); }\nexport { GoalId };\nexport default { GoalId };\n";
const DSH_GOAL_SHIM_CJS = "'use strict';\nfunction GoalId(value) { return value === undefined || value === null ? '' : String(value); }\nmodule.exports = { GoalId };\nmodule.exports.default = module.exports;\n";
const DSH_TERMINAL_SHIM_ESM = "function TerminalSessionId(value) { return value === undefined || value === null ? '' : String(value); }\nexport { TerminalSessionId };\nexport default { TerminalSessionId };\n";
const DSH_TERMINAL_SHIM_CJS = "'use strict';\nfunction TerminalSessionId(value) { return value === undefined || value === null ? '' : String(value); }\nmodule.exports = { TerminalSessionId };\nmodule.exports.default = module.exports;\n";
const DSH_AGENT_TEAM_SHIM_ESM = "function TeamTaskId(value) { return value === undefined || value === null ? '' : String(value); }\nexport { TeamTaskId };\nexport default { TeamTaskId };\n";
const DSH_AGENT_TEAM_SHIM_CJS = "'use strict';\nfunction TeamTaskId(value) { return value === undefined || value === null ? '' : String(value); }\nmodule.exports = { TeamTaskId };\nmodule.exports.default = module.exports;\n";
const DSH_OFFICE_KIT_SHIM_ESM = "class OfficeKitError extends Error {\n  constructor(code, message, options) {\n    const text = typeof message === 'string' && message ? message : (typeof code === 'string' ? code : 'office kit error');\n    super(text, options && options.cause !== undefined ? { cause: options.cause } : undefined);\n    this.name = 'OfficeKitError';\n    this.code = typeof code === 'string' ? code : 'failed';\n  }\n}\nexport { OfficeKitError };\nexport default { OfficeKitError };\n";
const DSH_OFFICE_KIT_SHIM_CJS = "'use strict';\nclass OfficeKitError extends Error {\n  constructor(code, message, options) {\n    const text = typeof message === 'string' && message ? message : (typeof code === 'string' ? code : 'office kit error');\n    super(text, options && options.cause !== undefined ? { cause: options.cause } : undefined);\n    this.name = 'OfficeKitError';\n    this.code = typeof code === 'string' ? code : 'failed';\n  }\n}\nmodule.exports = { OfficeKitError };\nmodule.exports.default = module.exports;\n";
const DSH_CREDENTIALS_SHIM_ESM = `
function credentialRef(key, options) { options = options || {}; return Object.assign({ key: String(key === undefined || key === null ? '' : key) }, options); }
function normalizeApiKey(value) { return String(value === undefined || value === null ? '' : value).trim(); }
function credentialKey(ref) { return typeof ref === 'string' ? ref : String((ref && (ref.key || ref.id || ref.name)) || ''); }
function resolveCredentialRef(ref) { return typeof ref === 'string' ? credentialRef(ref) : (ref || credentialRef('')); }
export { credentialRef, normalizeApiKey, credentialKey, resolveCredentialRef };
export default { credentialRef, normalizeApiKey, credentialKey, resolveCredentialRef };
`;
const DSH_CREDENTIALS_SHIM_CJS = `'use strict';
function credentialRef(key, options) { options = options || {}; return Object.assign({ key: String(key === undefined || key === null ? '' : key) }, options); }
function normalizeApiKey(value) { return String(value === undefined || value === null ? '' : value).trim(); }
function credentialKey(ref) { return typeof ref === 'string' ? ref : String((ref && (ref.key || ref.id || ref.name)) || ''); }
function resolveCredentialRef(ref) { return typeof ref === 'string' ? credentialRef(ref) : (ref || credentialRef('')); }
module.exports = { credentialRef, normalizeApiKey, credentialKey, resolveCredentialRef };
module.exports.default = module.exports;
`;
const DSH_TOOL_WEB_SHIM_ESM = `
const DEFAULT_FETCH_MAX_OUTPUT_CHARS = 50000;
const DEFAULT_WEB_TOOL_TIMEOUT_MS = 30000;
const inject = ['web', 'systemPrompt', 'tools'];
function applyWebFetchTool() {}
function formatWebFetchOutput(value) { try { return typeof value === 'string' ? value : JSON.stringify(value); } catch { return String(value); } }
export { applyWebFetchTool, formatWebFetchOutput, DEFAULT_FETCH_MAX_OUTPUT_CHARS, DEFAULT_WEB_TOOL_TIMEOUT_MS, inject };
export default { applyWebFetchTool, formatWebFetchOutput, DEFAULT_FETCH_MAX_OUTPUT_CHARS, DEFAULT_WEB_TOOL_TIMEOUT_MS, inject };
`;
const DSH_TOOL_WEB_SHIM_CJS = `'use strict';
const DEFAULT_FETCH_MAX_OUTPUT_CHARS = 50000;
const DEFAULT_WEB_TOOL_TIMEOUT_MS = 30000;
const inject = ['web', 'systemPrompt', 'tools'];
function applyWebFetchTool() {}
function formatWebFetchOutput(value) { try { return typeof value === 'string' ? value : JSON.stringify(value); } catch { return String(value); } }
module.exports = { applyWebFetchTool, formatWebFetchOutput, DEFAULT_FETCH_MAX_OUTPUT_CHARS, DEFAULT_WEB_TOOL_TIMEOUT_MS, inject };
module.exports.default = module.exports;
`;
const DSH_STORAGE_DOMAIN_SHIM_ESM = `
function etaDomainProxy() {
  const target = function () {};
  const proxy = new Proxy(target, {
    get(_t, key) {
      if (key === 'then') return undefined;
      if (key === Symbol.toPrimitive) return () => '';
      if (key === 'toString') return () => '';
      if (key === 'valueOf') return () => '';
      return proxy;
    },
    apply() { return proxy; },
    construct() { return proxy; },
  });
  return proxy;
}
function defineDomain(definition) { return definition && (typeof definition === 'object' || typeof definition === 'function') ? definition : etaDomainProxy(); }
function domainTable() { return etaDomainProxy(); }
export { defineDomain, domainTable, etaDomainProxy };
export default { defineDomain, domainTable, etaDomainProxy };
`;
const DSH_STORAGE_DOMAIN_SHIM_CJS = `'use strict';
function etaDomainProxy() {
  const target = function () {};
  const proxy = new Proxy(target, {
    get(_t, key) {
      if (key === 'then') return undefined;
      if (key === Symbol.toPrimitive) return () => '';
      if (key === 'toString') return () => '';
      if (key === 'valueOf') return () => '';
      return proxy;
    },
    apply() { return proxy; },
    construct() { return proxy; },
  });
  return proxy;
}
function defineDomain(definition) { return definition && (typeof definition === 'object' || typeof definition === 'function') ? definition : etaDomainProxy(); }
function domainTable() { return etaDomainProxy(); }
module.exports = { defineDomain, domainTable, etaDomainProxy };
module.exports.default = module.exports;
`;
const DSH_TYPERT_SHIM_ESM = `
class RemoteError extends Error {
  constructor(message, code, options) { super(message || code || 'remote error', options); this.name = 'RemoteError'; this.code = code || (message && message.code) || 'REMOTE_ERROR'; }
}
class TypertRemoteService {
  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'remote'; }
}
function remoteErrorOf(error) { return error instanceof RemoteError ? error : new RemoteError(String(error && error.message ? error.message : error), error && error.code); }
function principalOf(value) { return value && typeof value === 'object' ? (value.principal || value.actor || value) : value; }
export { RemoteError, TypertRemoteService, remoteErrorOf, principalOf };
export default { RemoteError, TypertRemoteService, remoteErrorOf, principalOf };
`;
const DSH_TYPERT_SHIM_CJS = `'use strict';
class RemoteError extends Error {
  constructor(message, code, options) { super(message || code || 'remote error', options); this.name = 'RemoteError'; this.code = code || (message && message.code) || 'REMOTE_ERROR'; }
}
class TypertRemoteService {
  constructor(ctx, name) { this.ctx = ctx; this.name = name || 'remote'; }
}
function remoteErrorOf(error) { return error instanceof RemoteError ? error : new RemoteError(String(error && error.message ? error.message : error), error && error.code); }
function principalOf(value) { return value && typeof value === 'object' ? (value.principal || value.actor || value) : value; }
module.exports = { RemoteError, TypertRemoteService, remoteErrorOf, principalOf };
module.exports.default = module.exports;
`;
const DSH_SESSION_DATA_SHIM_ESM = `
class ArraySessionData {
  constructor(log, service) {
    if (Array.isArray(log)) { this.header = {}; this.inheritedEventCount = 0; this.events = log.slice(); }
    else { this.header = (log && log.header) || {}; this.inheritedEventCount = (log && log.inheritedEventCount) || 0; this.events = log && Array.isArray(log.events) ? log.events : []; }
    this.service = service; this._readonly = false; this._snapshot = undefined;
  }
  get items() { return this.events; }
  get writable() { return !this._readonly; }
  get seq() { return this.events.length; }
  get isEmpty() { return this.events.length === 0; }
  get length() { return this.events.length; }
  at(index) { return this.events[index]; }
  eventAt(seq) { return this.events[Number(seq)]; }
  toArray() { return this.events.slice(); }
  slice(start, end) { return this.events.slice(start, end); }
  map(fn) { return this.events.map(fn); }
  filter(fn) { return this.events.filter(fn); }
  snapshotEvents(fromSeq = 0, toSeqExclusive = this.events.length) {
    if (fromSeq === 0 && toSeqExclusive === this.events.length) return this._snapshot || (this._snapshot = Object.freeze(this.events.slice()));
    return Object.freeze(this.events.slice(fromSeq, toSeqExclusive));
  }
  readEvents(fromSeq = 0, toSeqExclusive = this.events.length) { return Promise.resolve(this.snapshotEvents(fromSeq, toSeqExclusive)); }
  readonlyView() { return this; }
  getState(key) { return this.service && typeof this.service.getState === 'function' ? this.service.getState(this, key) : undefined; }
  getStates(keys) { return this.service && typeof this.service.getStates === 'function' ? this.service.getStates(this, keys) : { asOfSeq: this.events.length - 1, states: {}, meta: {} }; }
  fork() { return Promise.reject(Object.assign(new Error('session data does not implement fork'), { code: 'SESSION_DATA_SERVICE_UNAVAILABLE' })); }
  flush() { return Promise.resolve(); }
  close() { return Promise.resolve(); }
  push(value) { this.events.push(value); this._snapshot = undefined; return this.events.length; }
  append(value) {
    if (Array.isArray(value) && value.every((entry) => entry && typeof entry === 'object' && 'seq' in entry)) { for (const entry of value) this.events.push(entry); this._snapshot = undefined; return; }
    this.events.push(value); this._snapshot = undefined; return value;
  }
  replace(items) { this.events = Array.isArray(items) ? items.slice() : []; this._snapshot = undefined; }
  [Symbol.iterator]() { return this.events[Symbol.iterator](); }
}
export { ArraySessionData };
export default ArraySessionData;
`;
const DSH_SESSION_DATA_SHIM_CJS = `'use strict';
class ArraySessionData {
  constructor(log, service) {
    if (Array.isArray(log)) { this.header = {}; this.inheritedEventCount = 0; this.events = log.slice(); }
    else { this.header = (log && log.header) || {}; this.inheritedEventCount = (log && log.inheritedEventCount) || 0; this.events = log && Array.isArray(log.events) ? log.events : []; }
    this.service = service; this._readonly = false; this._snapshot = undefined;
  }
  get items() { return this.events; }
  get writable() { return !this._readonly; }
  get seq() { return this.events.length; }
  get isEmpty() { return this.events.length === 0; }
  get length() { return this.events.length; }
  at(index) { return this.events[index]; }
  eventAt(seq) { return this.events[Number(seq)]; }
  toArray() { return this.events.slice(); }
  slice(start, end) { return this.events.slice(start, end); }
  map(fn) { return this.events.map(fn); }
  filter(fn) { return this.events.filter(fn); }
  snapshotEvents(fromSeq = 0, toSeqExclusive = this.events.length) {
    if (fromSeq === 0 && toSeqExclusive === this.events.length) return this._snapshot || (this._snapshot = Object.freeze(this.events.slice()));
    return Object.freeze(this.events.slice(fromSeq, toSeqExclusive));
  }
  readEvents(fromSeq = 0, toSeqExclusive = this.events.length) { return Promise.resolve(this.snapshotEvents(fromSeq, toSeqExclusive)); }
  readonlyView() { return this; }
  getState(key) { return this.service && typeof this.service.getState === 'function' ? this.service.getState(this, key) : undefined; }
  getStates(keys) { return this.service && typeof this.service.getStates === 'function' ? this.service.getStates(this, keys) : { asOfSeq: this.events.length - 1, states: {}, meta: {} }; }
  fork() { return Promise.reject(Object.assign(new Error('session data does not implement fork'), { code: 'SESSION_DATA_SERVICE_UNAVAILABLE' })); }
  flush() { return Promise.resolve(); }
  close() { return Promise.resolve(); }
  push(value) { this.events.push(value); this._snapshot = undefined; return this.events.length; }
  append(value) {
    if (Array.isArray(value) && value.every((entry) => entry && typeof entry === 'object' && 'seq' in entry)) { for (const entry of value) this.events.push(entry); this._snapshot = undefined; return; }
    this.events.push(value); this._snapshot = undefined; return value;
  }
  replace(items) { this.events = Array.isArray(items) ? items.slice() : []; this._snapshot = undefined; }
  [Symbol.iterator]() { return this.events[Symbol.iterator](); }
}
module.exports = { ArraySessionData };
module.exports.default = ArraySessionData;
`;
const DSH_WEB_SHIM_ESM = `
class WebError extends Error {
  constructor(message, code, options) { super(message || code || 'web error', options); this.name = 'WebError'; this.code = code || 'WEB_ERROR'; }
}
export { WebError };
export default { WebError };
`;
const DSH_WEB_SHIM_CJS = `'use strict';
class WebError extends Error {
  constructor(message, code, options) { super(message || code || 'web error', options); this.name = 'WebError'; this.code = code || 'WEB_ERROR'; }
}
module.exports = { WebError };
module.exports.default = module.exports;
`;
const DSH_SETTINGS_SHIM_ESM = `
function etaSettingsProxy() { return new Proxy(function () {}, { get(_t, key) { if (key === 'then') return undefined; return etaSettingsProxy(); }, apply() { return etaSettingsProxy(); } }); }
const settings = etaSettingsProxy();
const SettingsService = class SettingsService { constructor(ctx) { this.ctx = ctx; } get() { return undefined; } set() {} };
function defineSettings(value) { return value || {}; }
export { settings, SettingsService, defineSettings };
export default settings;
`;
const DSH_SETTINGS_SHIM_CJS = `'use strict';
function etaSettingsProxy() { return new Proxy(function () {}, { get(_t, key) { if (key === 'then') return undefined; return etaSettingsProxy(); }, apply() { return etaSettingsProxy(); } }); }
const settings = etaSettingsProxy();
class SettingsService { constructor(ctx) { this.ctx = ctx; } get() { return undefined; } set() {} }
function defineSettings(value) { return value || {}; }
module.exports = { settings, SettingsService, defineSettings };
module.exports.default = settings;
`;
function buildPiAiAdapterShimSource(esm) {
  const body = `
${esm ? "import nodeCrypto from 'node:crypto';" : "const nodeCrypto = require('node:crypto');"}
class PiAiAdapter {
  constructor(ctxOrOptions, maybeOptions) {
    if (maybeOptions !== undefined) { this.ctx = ctxOrOptions; this.options = maybeOptions || {}; }
    else if (ctxOrOptions && typeof ctxOrOptions === 'object' && ('profiles' in ctxOrOptions || 'auth' in ctxOrOptions || 'resolveApiKey' in ctxOrOptions)) { this.options = ctxOrOptions; }
    else { this.ctx = ctxOrOptions; this.options = {}; }
  }
  async listModels(provider) {
    const profiles = this.options && typeof this.options.profiles === 'function' ? this.options.profiles() : (this.options && this.options.profiles);
    const profile = profiles && typeof profiles.get === 'function' ? profiles.get(provider) : undefined;
    const pi = profile && profile.piProvider;
    const models = pi && typeof pi.getModels === 'function' ? pi.getModels() : (pi && Array.isArray(pi.models) ? pi.models : []);
    return (Array.isArray(models) ? models : []).map((m) => ({
      provider, id: String(m.id), name: String(m.name || m.id),
      inputModalities: Array.isArray(m.input) ? m.input.slice() : ['text'],
      ...(Number.isInteger(m.contextWindow) && m.contextWindow > 0 ? { context: { contextWindow: m.contextWindow } } : {}),
      ...(Number.isInteger(m.maxTokens) && m.maxTokens > 0 ? { defaultMaxTokens: m.maxTokens } : {}),
      ...(m.reasoning && m.thinkingLevelMap ? { reasoning: { efforts: Object.entries(m.thinkingLevelMap).filter((entry) => entry[1]).map(([id]) => ({ id, name: id })) } } : {}),
    }));
  }
  async resolveModel(provider, model) { const list = await this.listModels(provider); return list.find((item) => item.id === model) || { provider, id: model, name: model }; }
  async prepareCall(provider, model, signal) { return { model: await this.resolveModel(provider, model, signal), stream: (options) => this.stream(options) }; }
  async complete() { throw new Error('PiAiAdapter host is not configured'); }
  streamWithSnapshot() { return this.stream.apply(this, arguments); }
  imageRequestPricing() { return undefined; }
  imageRequestTarget(_provider, _model, image) { return { width: image.width, height: image.height, maxImageBytes: image.bytes, imageTargetBytes: image.bytes }; }
  providerInfo(provider) {
    const profiles = this.options && typeof this.options.profiles === 'function' ? this.options.profiles() : (this.options && this.options.profiles);
    const profile = profiles && typeof profiles.get === 'function' ? profiles.get(provider) : undefined;
    return { id: provider, name: (profile && (profile.displayName || profile.name)) || provider };
  }
  providerRetryPolicy(provider) {
    const profiles = this.options && typeof this.options.profiles === 'function' ? this.options.profiles() : (this.options && this.options.profiles);
    const profile = profiles && typeof profiles.get === 'function' ? profiles.get(provider) : undefined;
    return profile && profile.retryPolicy;
  }

  async resolveImageBlock(block) {
    if (!block || block.offloaded) return null;
    const ref = block.attachment || block;
    if (block.data && typeof block.data === 'string' && block.mimeType) return { mediaType: block.mimeType, data: block.data };
    let store;
    try { if (this.options && typeof this.options.resolveAttachments === 'function') store = this.options.resolveAttachments(); } catch {}
    if (store && typeof store.readImage === 'function') {
      try {
        const stored = await store.readImage(ref);
        const bytes = stored && stored.data ? stored.data : null;
        if (bytes && bytes.length > 0) {
          let b64 = '';
          if (typeof Buffer !== 'undefined') b64 = Buffer.from(bytes).toString('base64');
          else { let binary = ''; for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]); b64 = btoa(binary); }
          const meta = (stored && stored.ref) || ref || {};
          return { mediaType: meta.mediaType || ref.mediaType || block.mimeType || 'image/png', data: b64 };
        }
      } catch {}
    }
    return null;
  }

  async *anthropicStream(options, model, endpoint, headers) {
    const self = this;
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai anthropic bridge failed') } } });
    const systemParts = [];
    if (typeof options.system === 'string' && options.system) systemParts.push(options.system);
    const messages = [];
    let toolUseCount = 0;
    const pushMessage = (role, parts) => {
      if (!parts || parts.length === 0) return;
      const last = messages[messages.length - 1];
      if (last && last.role === role) last.content = last.content.concat(parts);
      else messages.push({ role, content: parts.slice() });
    };
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'text' && block.text) systemParts.push(String(block.text));
        if (typeof message.content === 'string' && message.content) systemParts.push(message.content);
      } else if (message.role === 'user') {
        const parts = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (typeof block === 'string') parts.push({ type: 'text', text: block });
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) parts.push({ type: 'text', text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) parts.push({ type: 'image', source: { type: 'base64', media_type: img.mediaType, data: img.data } });
            else parts.push({ type: 'text', text: '[image]' });
          }
        }
        pushMessage('user', parts);
      } else if (message.role === 'tool') {
        const inner = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (typeof block === 'string') inner.push({ type: 'text', text: block });
          else if (block.type === 'text' && typeof block.text === 'string') inner.push({ type: 'text', text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) inner.push({ type: 'image', source: { type: 'base64', media_type: img.mediaType, data: img.data } });
            else inner.push({ type: 'text', text: '[image]' });
          }
        }
        if (inner.length === 0) inner.push({ type: 'text', text: '(no output)' });
        pushMessage('user', [{ type: 'tool_result', tool_use_id: String(message.toolCallId || message.callId || ''), content: inner, ...(message.isError ? { is_error: true } : {}) }]);
      } else if (message.role === 'assistant') {
        const parts = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'text' && typeof block.text === 'string' && block.text) parts.push({ type: 'text', text: block.text });
          else if (block.type === 'tool-call') {
            let input = {};
            if (block.arguments && typeof block.arguments === 'object') input = block.arguments;
            else if (typeof block.arguments === 'string' && block.arguments) { try { input = JSON.parse(block.arguments); } catch { input = {}; } }
            const id = String(block.id || block.callId || ('toolu_' + (toolUseCount++)));
            parts.push({ type: 'tool_use', id, name: String(block.name || 'tool'), input });
          }
        }
        pushMessage('assistant', parts);
      }
    }
    const maxTokens = Number.isInteger(options.maxTokens) && options.maxTokens > 0 ? options.maxTokens : (Number.isInteger(model.maxTokens) && model.maxTokens > 0 ? model.maxTokens : 4096);
    const body = { model: String(options.model), max_tokens: maxTokens, messages, stream: true };
    if (systemParts.length > 0) body.system = systemParts.join('\\n\\n');
    if (Array.isArray(options.tools) && options.tools.length > 0) {
      body.tools = options.tools.map((tool) => ({ name: String(tool.name), description: String(tool.description || ''), input_schema: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } }));
    }
    if (typeof options.temperature === 'number') body.temperature = options.temperature;
    if (Array.isArray(options.stop) && options.stop.length > 0) body.stop_sequences = options.stop;
    if (options.reasoningEffort && options.reasoningEffort !== 'off' && model.reasoning && maxTokens >= 2048) {
      const budget = Math.max(1024, Math.min(options.reasoningEffort === 'high' ? 4096 : 2048, maxTokens - 1024));
      body.thinking = { type: 'enabled', budget_tokens: budget };
      delete body.temperature;
    }
    if (options.sessionId) headers['x-session-id'] = String(options.sessionId);
    let response;
    try { response = await fetch(endpoint, { method: 'POST', headers, body: JSON.stringify(body), signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, stopReason = '', streamError = null, sawOutput = false;
    const blocks = new Map();
    const pending = [];
    const ensureBlock = (index, type, meta) => {
      let entry = blocks.get(index);
      if (entry) return entry;
      entry = Object.assign({ dshIndex: blockCount++, type, text: '', args: '', id: '', name: '', ended: false }, meta || {});
      blocks.set(index, entry);
      pending.push({ type: 'block-start', index: entry.dshIndex, blockType: type });
      if (type === 'tool-call') { entry.id = entry.id || ('toolu_' + index); entry.name = entry.name || 'tool'; }
      return entry;
    };
    const closeBlock = (entry) => {
      if (!entry || entry.ended) return;
      entry.ended = true;
      if (entry.type === 'reasoning') pending.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'reasoning', text: entry.text } });
      else if (entry.type === 'text') pending.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'text', text: entry.text } });
      else pending.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } });
    };
    const handleEvent = (obj) => {
      if (!obj || typeof obj !== 'object') return;
      const type = String(obj.type || '');
      if (type === 'error') { const err = obj.error || {}; streamError = err.message || err.type || JSON.stringify(err).slice(0, 500); return; }
      if (type === 'message_start') {
        const msg = obj.message || {};
        if (msg.usage) pending.push({ __usage: msg.usage });
        return;
      }
      if (type === 'content_block_start') {
        const cb = obj.content_block || {};
        const index = Number.isInteger(obj.index) ? obj.index : 0;
        if (cb.type === 'thinking' || cb.type === 'redacted_thinking') ensureBlock(index, 'reasoning');
        else if (cb.type === 'text') ensureBlock(index, 'text');
        else if (cb.type === 'tool_use') ensureBlock(index, 'tool-call', { id: cb.id, name: cb.name });
        return;
      }
      if (type === 'content_block_delta') {
        const index = Number.isInteger(obj.index) ? obj.index : 0;
        const delta = obj.delta || {};
        const entry = blocks.get(index);
        if (delta.type === 'thinking_delta' || delta.type === 'signature_delta') {
          if (entry && delta.type === 'thinking_delta' && typeof delta.thinking === 'string' && delta.thinking) { entry.text += delta.thinking; sawOutput = true; pending.push({ type: 'reasoning-delta', index: entry.dshIndex, text: delta.thinking }); }
        } else if (delta.type === 'text_delta' && typeof delta.text === 'string' && delta.text) {
          const target = entry || ensureBlock(index, 'text');
          target.text += delta.text; sawOutput = true; pending.push({ type: 'text-delta', index: target.dshIndex, text: delta.text });
        } else if (delta.type === 'input_json_delta' && typeof delta.partial_json === 'string' && delta.partial_json) {
          const target = entry || ensureBlock(index, 'tool-call');
          target.args += delta.partial_json; sawOutput = true; pending.push({ type: 'tool-call-delta', index: target.dshIndex, id: target.id, ...(target.name ? { name: target.name } : {}), argumentsDelta: delta.partial_json });
        }
        return;
      }
      if (type === 'content_block_stop') {
        const index = Number.isInteger(obj.index) ? obj.index : 0;
        closeBlock(blocks.get(index));
        return;
      }
      if (type === 'message_delta') {
        if (obj.delta && obj.delta.stop_reason) stopReason = String(obj.delta.stop_reason);
        if (obj.usage) pending.push({ __usage: obj.usage });
        return;
      }
    };
    const contentType = String(response.headers.get('content-type') || '').toLowerCase();
    if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
      const decoder = new TextDecoder(); let buffer = '';
      const processLine = (line) => {
        const clean = line.replace(/\\r$/, '');
        if (!clean.startsWith('data:')) return;
        const payload = clean.slice(5).trim();
        if (!payload || payload === '[DONE]') return;
        try { handleEvent(JSON.parse(payload)); } catch {}
      };
      for await (const part of response.body) {
        buffer += decoder.decode(part, { stream: true });
        let lineIndex = buffer.indexOf('\\n');
        while (lineIndex >= 0) { processLine(buffer.slice(0, lineIndex)); buffer = buffer.slice(lineIndex + 1); lineIndex = buffer.indexOf('\\n'); }
        for (const item of pending.splice(0)) { if (item && item.__usage) { blocks.__usage = Object.assign(blocks.__usage || {}, item.__usage); } else if (item) yield item; }
      }
      if (buffer.trim()) processLine(buffer);
    } else {
      const raw = await response.text(); let parsed = null;
      try { parsed = JSON.parse(raw); } catch {}
      if (parsed) {
        if (parsed.error) streamError = parsed.error.message || JSON.stringify(parsed.error).slice(0, 300);
        else {
          if (parsed.usage) blocks.__usage = Object.assign(blocks.__usage || {}, parsed.usage);
          if (parsed.stop_reason) stopReason = String(parsed.stop_reason);
          const content = Array.isArray(parsed.content) ? parsed.content : [];
          content.forEach((cb, index) => {
            let entry;
            if (cb.type === 'thinking') { entry = ensureBlock(index, 'reasoning'); if (cb.thinking) { entry.text += cb.thinking; sawOutput = true; pending.push({ type: 'reasoning-delta', index: entry.dshIndex, text: cb.thinking }); } }
            else if (cb.type === 'text') { entry = ensureBlock(index, 'text'); if (cb.text) { entry.text += cb.text; sawOutput = true; pending.push({ type: 'text-delta', index: entry.dshIndex, text: cb.text }); } }
            else if (cb.type === 'tool_use') { entry = ensureBlock(index, 'tool-call', { id: cb.id, name: cb.name }); const args = JSON.stringify(cb.input || {}); entry.args += args; sawOutput = true; pending.push({ type: 'tool-call-delta', index: entry.dshIndex, id: entry.id, name: entry.name, argumentsDelta: args }); }
            closeBlock(entry);
          });
        }
      } else streamError = 'unparseable anthropic response: ' + raw.slice(0, 200);
    }
    for (const item of pending.splice(0)) if (item && !item.__usage) yield item;
    for (const entry of Array.from(blocks.values()).sort((a, b) => a.dshIndex - b.dshIndex)) closeBlock(entry);
    for (const item of pending.splice(0)) if (item && !item.__usage) yield item;
    const usage = blocks.__usage || null;
    if (usage && typeof usage === 'object') {
      const inputTokens = Number(usage.input_tokens || 0) || 0;
      const outputTokens = Number(usage.output_tokens || 0) || 0;
      const total = Number(usage.total_tokens || 0) || (inputTokens + outputTokens);
      const cached = Number(usage.cache_read_input_tokens || 0) || 0;
      const cacheWrite = Number(usage.cache_creation_input_tokens || 0) || 0;
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}), ...(cacheWrite > 0 ? { cacheWriteTokens: cacheWrite } : {}) } };
    }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    if (!sawOutput && stopReason !== 'tool_use') { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (stopReason === 'tool_use') yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (stopReason === 'max_tokens') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  async *bedrockStream(options, model, rawBase, apiKey, headers) {
    const self = this;
    const NL = String.fromCharCode(10);
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai bedrock bridge failed') } } });
    const sha256Hex = (value) => nodeCrypto.createHash('sha256').update(value).digest('hex');
    const hmac = (key, value) => nodeCrypto.createHmac('sha256', key).update(value).digest();
    const encodeRfc3986 = (value) => encodeURIComponent(String(value)).replace(/[!'()*]/g, (ch) => '%' + ch.charCodeAt(0).toString(16).toUpperCase());
    const sanitizeToolId = (value) => {
      let out = '';
      for (const ch of String(value || '')) out += /[A-Za-z0-9_-]/.test(ch) ? ch : '_';
      return out.slice(0, 64);
    };
    const mimeToFormat = (mime) => {
      const lower = String(mime || '').toLowerCase();
      if (lower === 'image/jpeg' || lower === 'image/jpg') return 'jpeg';
      if (lower === 'image/png') return 'png';
      if (lower === 'image/gif') return 'gif';
      if (lower === 'image/webp') return 'webp';
      return '';
    };
    const toArgsObject = (value) => {
      if (value && typeof value === 'object' && !Array.isArray(value)) return value;
      if (typeof value === 'string' && value) { try { const parsed = JSON.parse(value); return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {}; } catch { return {}; } }
      return {};
    };
    const toText = (content) => {
      if (typeof content === 'string') return content;
      if (!Array.isArray(content)) return '';
      const parts = [];
      for (const block of content) {
        if (!block) continue;
        if (typeof block === 'string') { parts.push(block); continue; }
        if (block.type === 'text' && typeof block.text === 'string') parts.push(block.text);
      }
      return parts.join('');
    };
    const modelId = String(model.id || options.model || '');
    const lowerModel = (modelId + ' ' + String(model.name || '')).toLowerCase();
    const isClaude = lowerModel.indexOf('claude') >= 0;
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || message.role !== 'assistant') continue;
      for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'tool-call') {
        const key = String(block.id || block.callId || '');
        if (key) self.__bedrockToolIdMap = Object.assign(self.__bedrockToolIdMap || {}, { [key]: sanitizeToolId(key) });
      }
    }
    const toolId = (value) => { const key = String(value || ''); return (self.__bedrockToolIdMap && self.__bedrockToolIdMap[key]) || sanitizeToolId(key); };
    const systemParts = [];
    if (typeof options.system === 'string' && options.system) systemParts.push(options.system);
    const bedrockMessages = [];
    const appendMessage = (role, content) => {
      if (!Array.isArray(content) || content.length === 0) return;
      const last = bedrockMessages.length > 0 ? bedrockMessages[bedrockMessages.length - 1] : null;
      if (role === 'user' && last && last.role === 'user' && role === 'user' && content.every((item) => item && item.toolResult) && last.content.every((item) => item && item.toolResult)) { last.content.push(...content); return; }
      bedrockMessages.push({ role, content });
    };
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        const text = toText(message.content);
        if (text) systemParts.push(text);
      } else if (message.role === 'user') {
        const content = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block.trim()) content.push({ text: block }); continue; }
          if (block.type === 'text' && typeof block.text === 'string') { if (block.text.trim()) content.push({ text: block.text }); continue; }
          if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            const format = img ? mimeToFormat(img.mediaType) : '';
            if (img && format) content.push({ image: { format, source: { bytes: img.data } } });
            else content.push({ text: '[image]' });
          }
        }
        if (content.length === 0) content.push({ text: '<empty>' });
        appendMessage('user', content);
      } else if (message.role === 'assistant') {
        const content = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'text' && typeof block.text === 'string') { if (block.text.trim()) content.push({ text: block.text }); continue; }
          if (block.type === 'reasoning' || block.type === 'thinking') {
            const text = typeof block.text === 'string' ? block.text : (typeof block.thinking === 'string' ? block.thinking : '');
            const signature = typeof block.signature === 'string' ? block.signature : (typeof block.thinkingSignature === 'string' ? block.thinkingSignature : '');
            if (text.trim()) {
              if (isClaude && signature.trim()) content.push({ reasoningContent: { reasoningText: { text, signature } } });
              else if (isClaude) content.push({ text });
              else content.push({ reasoningContent: { reasoningText: { text } } });
            }
            continue;
          }
          if (block.type === 'tool-call') {
            const rawId = String(block.id || block.callId || '');
            if ((self.__bedrockToolIdMap || {})[rawId] === undefined) self.__bedrockToolIdMap = Object.assign(self.__bedrockToolIdMap || {}, { [rawId]: sanitizeToolId(rawId) });
            content.push({ toolUse: { toolUseId: toolId(rawId), name: String(block.name || 'tool'), input: toArgsObject(block.arguments) } });
          }
        }
        appendMessage('assistant', content);
      } else if (message.role === 'tool') {
        const content = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block.trim()) content.push({ text: block }); continue; }
          if (block.type === 'text' && typeof block.text === 'string') { if (block.text.trim()) content.push({ text: block.text }); continue; }
          if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            const format = img ? mimeToFormat(img.mediaType) : '';
            if (img && format) content.push({ image: { format, source: { bytes: img.data } } });
            else content.push({ text: '[image]' });
          }
        }
        if (content.length === 0) content.push({ text: '<empty>' });
        const callId = String(message.toolCallId || message.callId || '');
        appendMessage('user', [{ toolResult: { toolUseId: toolId(callId), content, status: message.isError ? 'error' : 'success' } }]);
      }
    }
    const body = { messages: bedrockMessages };
    if (systemParts.length > 0) body.system = [{ text: systemParts.join(NL + NL) }];
    const inferenceConfig = {};
    if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) inferenceConfig.maxTokens = options.maxTokens;
    if (typeof options.temperature === 'number') inferenceConfig.temperature = options.temperature;
    if (Object.keys(inferenceConfig).length > 0) body.inferenceConfig = inferenceConfig;
    if (Array.isArray(options.tools) && options.tools.length > 0) {
      const tools = options.tools.map((tool) => ({ toolSpec: { name: String(tool.name), description: String(tool.description || ''), inputSchema: { json: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } } } }));
      const toolConfig = { tools };
      const choice = options.toolChoice;
      if (choice === 'auto') toolConfig.toolChoice = { auto: {} };
      else if (choice === 'any' || choice === 'required') toolConfig.toolChoice = { any: {} };
      else if (choice && typeof choice === 'object' && (choice.type === 'tool' || choice.mode === 'tool')) {
        const name = choice.name || (choice.tool && choice.tool.name) || '';
        if (name) toolConfig.toolChoice = { tool: { name: String(name) } };
      }
      body.toolConfig = toolConfig;
    }
    const effort = options.reasoningEffort && options.reasoningEffort !== 'off' ? String(options.reasoningEffort) : '';
    if (effort && model.reasoning !== false) {
      if (isClaude) {
        const budget = effort === 'minimal' ? 1024 : effort === 'low' ? 2048 : effort === 'medium' ? 8192 : 16384;
        body.additionalModelRequestFields = { thinking: { type: 'enabled', budget_tokens: budget } };
        if (!body.inferenceConfig) body.inferenceConfig = {};
        if (!Number.isInteger(body.inferenceConfig.maxTokens) || body.inferenceConfig.maxTokens <= budget) body.inferenceConfig.maxTokens = budget + 1024;
      } else {
        const mapped = model.thinkingLevelMap && typeof model.thinkingLevelMap[effort] === 'string' ? model.thinkingLevelMap[effort] : effort;
        body.additionalModelRequestFields = { reasoning_effort: mapped };
      }
    }
    const payloadText = JSON.stringify(body);
    const arnRegion = (() => { const match = modelId.match(/^arn:aws(?:-[a-z0-9-]+)?:bedrock:([a-z0-9-]+):/); return match ? match[1] : ''; })();
    const endpoint = (() => {
      if (rawBase) { let base = rawBase; while (base.endsWith('/')) base = base.slice(0, -1); return base; }
      let region = arnRegion || String(model.region || options.region || process.env.AWS_REGION || process.env.AWS_DEFAULT_REGION || '').trim();
      if (!region) {
        try { const match = String(model.baseUrl || '').match(/bedrock-runtime(?:-fips)?[.]([a-z0-9-]+)[.]amazonaws[.]com/); if (match) region = match[1]; } catch {}
      }
      if (!region) region = 'us-east-1';
      return 'https://bedrock-runtime.' + region + '.amazonaws.com';
    })();
    const endpointUrl = endpoint + '/model/' + encodeURIComponent(modelId) + '/converse-stream';
    const url = new URL(endpointUrl);
    const region = arnRegion || String(model.region || options.region || process.env.AWS_REGION || process.env.AWS_DEFAULT_REGION || '').trim() || (() => { const match = url.hostname.match(/bedrock-runtime(?:-fips)?[.]([a-z0-9-]+)[.]amazonaws/); return match ? match[1] : 'us-east-1'; })();
    const sendHeaders = Object.assign({}, headers, { 'content-type': 'application/json', accept: 'application/vnd.amazon.eventstream, application/json' });
    for (const key of Object.keys(sendHeaders)) if (key.toLowerCase() === 'authorization') delete sendHeaders[key];
    const bearer = String(apiKey || process.env.AWS_BEARER_TOKEN_BEDROCK || '').trim();
    if (bearer) {
      sendHeaders.authorization = 'Bearer ' + bearer;
    } else {
      const accessKeyId = String(process.env.AWS_ACCESS_KEY_ID || '').trim();
      const secretAccessKey = String(process.env.AWS_SECRET_ACCESS_KEY || '').trim();
      const sessionToken = String(process.env.AWS_SESSION_TOKEN || '').trim();
      if (!accessKeyId || !secretAccessKey) { yield errorFinish('MISSING_CREDENTIAL', 'Amazon Bedrock requires AWS_BEARER_TOKEN_BEDROCK/API key or AWS_ACCESS_KEY_ID + AWS_SECRET_ACCESS_KEY'); return; }
      const iso = new Date().toISOString();
      const date = iso.slice(0, 4) + iso.slice(5, 7) + iso.slice(8, 10);
      const amzDate = date + 'T' + iso.slice(11, 13) + iso.slice(14, 16) + iso.slice(17, 19) + 'Z';
      const payloadHash = sha256Hex(payloadText);
      const canonicalUri = url.pathname || '/';
      const queryEntries = Array.from(url.searchParams.entries()).map(([key, value]) => [encodeRfc3986(key), encodeRfc3986(value)]).sort((a, b) => a[0] === b[0] ? (a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0) : (a[0] < b[0] ? -1 : 1));
      const canonicalQuery = queryEntries.map(([key, value]) => key + '=' + value).join('&');
      const headerMap = { host: url.host, 'x-amz-content-sha256': payloadHash, 'x-amz-date': amzDate };
      if (sessionToken) headerMap['x-amz-security-token'] = sessionToken;
      const signedKeys = Object.keys(headerMap).sort();
      const canonicalHeaders = signedKeys.map((key) => key + ':' + String(headerMap[key]).trim() + NL).join('');
      const signedHeaders = signedKeys.join(';');
      const canonicalRequest = ['POST', canonicalUri, canonicalQuery, canonicalHeaders, signedHeaders, payloadHash].join(NL);
      const scope = date + '/' + region + '/bedrock/aws4_request';
      const stringToSign = ['AWS4-HMAC-SHA256', amzDate, scope, sha256Hex(canonicalRequest)].join(NL);
      const kDate = hmac('AWS4' + secretAccessKey, date);
      const kRegion = hmac(kDate, region);
      const kService = hmac(kRegion, 'bedrock');
      const kSigning = hmac(kService, 'aws4_request');
      const signature = nodeCrypto.createHmac('sha256', kSigning).update(stringToSign).digest('hex');
      sendHeaders['x-amz-content-sha256'] = payloadHash;
      sendHeaders['x-amz-date'] = amzDate;
      if (sessionToken) sendHeaders['x-amz-security-token'] = sessionToken;
      sendHeaders.authorization = 'AWS4-HMAC-SHA256 Credential=' + accessKeyId + '/' + scope + ', SignedHeaders=' + signedHeaders + ', Signature=' + signature;
    }
    let response;
    try { response = await fetch(endpointUrl, { method: 'POST', headers: sendHeaders, body: payloadText, signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, sawOutput = false, stopReason = '', streamError = null, stopped = false, usage = null;
    const blocks = new Map();
    const ensureBlock = (wireIndex, type, meta) => {
      let entry = blocks.get(wireIndex);
      if (entry) return entry;
      entry = Object.assign({ dshIndex: blockCount++, type, text: '', args: '', id: '', name: '', ended: false }, meta || {});
      blocks.set(wireIndex, entry);
      return entry;
    };
    const closeEntry = (entry, chunks) => {
      if (!entry || entry.ended) return;
      entry.ended = true;
      if (entry.type === 'text') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'text', text: entry.text } });
      else if (entry.type === 'reasoning') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'reasoning', text: entry.text } });
      else chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } });
    };
    const applyBedrockEvent = (eventType, payload) => {
      const chunks = [];
      let data = {};
      if (payload && payload.length > 0) { try { data = JSON.parse(Buffer.from(payload).toString('utf8')); } catch { data = {}; } }
      if (eventType === 'contentBlockStart') {
        const index = Number(data.contentBlockIndex || 0);
        const start = data.start && typeof data.start === 'object' ? data.start : {};
        if (start.toolUse) {
          const entry = ensureBlock(index, 'tool-call', { id: sanitizeToolId(start.toolUse.toolUseId || ''), name: String(start.toolUse.name || '') });
          chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'tool-call' });
        }
      } else if (eventType === 'contentBlockDelta') {
        const index = Number(data.contentBlockIndex || 0);
        const delta = data.delta && typeof data.delta === 'object' ? data.delta : {};
        if (delta.text !== undefined) {
          const text = String(delta.text || '');
          let entry = blocks.get(index);
          if (!entry) { entry = ensureBlock(index, 'text'); chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'text' }); }
          if (entry.type === 'text' && text) { entry.text += text; sawOutput = true; chunks.push({ type: 'text-delta', index: entry.dshIndex, text }); }
        } else if (delta.toolUse && typeof delta.toolUse === 'object') {
          let entry = blocks.get(index);
          if (!entry) { entry = ensureBlock(index, 'tool-call'); chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'tool-call' }); }
          const inputDelta = String(delta.toolUse.input || '');
          if (entry.type === 'tool-call' && inputDelta) { entry.args += inputDelta; sawOutput = true; chunks.push({ type: 'tool-call-delta', index: entry.dshIndex, id: entry.id, ...(entry.name ? { name: entry.name } : {}), argumentsDelta: inputDelta }); }
        } else if (delta.reasoningContent && typeof delta.reasoningContent === 'object') {
          let entry = blocks.get(index);
          if (!entry) { entry = ensureBlock(index, 'reasoning'); chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'reasoning' }); }
          if (entry.type === 'reasoning') {
            if (delta.reasoningContent.text) { const text = String(delta.reasoningContent.text); entry.text += text; sawOutput = true; chunks.push({ type: 'reasoning-delta', index: entry.dshIndex, text }); }
            if (typeof delta.reasoningContent.signature === 'string') entry.signature = (entry.signature || '') + delta.reasoningContent.signature;
            if (delta.reasoningContent.redactedContent && !entry.redacted) {
              const placeholder = '[Reasoning redacted]';
              entry.redacted = true; entry.text += placeholder; sawOutput = true; chunks.push({ type: 'reasoning-delta', index: entry.dshIndex, text: placeholder });
            }
          }
        }
      } else if (eventType === 'contentBlockStop') {
        const index = Number(data.contentBlockIndex || 0);
        const entry = blocks.get(index);
        if (entry) closeEntry(entry, chunks);
      } else if (eventType === 'messageStop') {
        stopped = true;
        stopReason = String(data.stopReason || '');
        if (stopReason === 'end_turn' || stopReason === 'stop_sequence') stopReason = 'stop';
        else if (stopReason === 'max_tokens' || stopReason === 'model_context_window_exceeded') stopReason = 'max-tokens';
        else if (stopReason === 'tool_use') stopReason = 'tool-calls';
        else { streamError = 'Provider stopped with: ' + (stopReason || 'unknown'); stopReason = 'error'; }
      } else if (eventType === 'metadata') {
        if (data.usage && typeof data.usage === 'object') usage = data.usage;
      }
      return chunks;
    };
    const parseHeaders = (buf) => {
      const out = {};
      let offset = 0;
      while (offset < buf.length) {
        const nameLen = buf[offset]; offset += 1; if (nameLen === 0) break;
        const name = buf.subarray(offset, offset + nameLen).toString('utf8'); offset += nameLen;
        const type = buf[offset]; offset += 1;
        let value = undefined;
        if (type === 0) value = true;
        else if (type === 1) value = false;
        else if (type === 2) { value = buf.readInt8(offset); offset += 1; }
        else if (type === 3) { value = buf.readInt16BE(offset); offset += 2; }
        else if (type === 4) { value = buf.readInt32BE(offset); offset += 4; }
        else if (type === 5) { value = Number(buf.readBigInt64BE(offset)); offset += 8; }
        else if (type === 6 || type === 7) { const len = buf.readUInt16BE(offset); offset += 2; const raw = buf.subarray(offset, offset + len); offset += len; value = type === 7 ? raw.toString('utf8') : raw; }
        else if (type === 8) { value = Number(buf.readBigInt64BE(offset)); offset += 8; }
        else if (type === 9) { value = buf.subarray(offset, offset + 16).toString('hex'); offset += 16; }
        else break;
        out[name] = value;
      }
      return out;
    };
    if (response.body) {
      const reader = response.body.getReader();
      let buffer = Buffer.alloc(0);
      try {
        while (true) {
          if (options.signal && options.signal.aborted) break;
          const read = await reader.read();
          if (read.done) break;
          buffer = Buffer.concat([buffer, Buffer.from(read.value)]);
          let progressed = true;
          while (progressed) {
            progressed = false;
            if (buffer.length < 12) break;
            const totalLen = buffer.readUInt32BE(0);
            const headersLen = buffer.readUInt32BE(4);
            if (totalLen < 16 || headersLen > totalLen - 16) { streamError = 'invalid Bedrock eventstream frame'; break; }
            if (buffer.length < totalLen) break;
            const message = buffer.subarray(0, totalLen);
            buffer = buffer.subarray(totalLen);
            const headers = parseHeaders(message.subarray(12, 12 + headersLen));
            const payload = message.subarray(12 + headersLen, totalLen - 4);
            const messageType = String(headers[':message-type'] || 'event');
            if (messageType === 'exception' || messageType === 'error') {
              const excType = String(headers[':exception-type'] || headers[':error-code'] || 'BedrockException');
              let detail = '';
              try { const parsed = JSON.parse(payload.toString('utf8')); detail = parsed && (parsed.message || parsed.Message) ? String(parsed.message || parsed.Message) : payload.toString('utf8'); } catch { detail = payload.toString('utf8'); }
              streamError = excType + ': ' + detail.slice(0, 500);
              progressed = false;
              break;
            }
            const eventType = String(headers[':event-type'] || '');
            for (const chunk of applyBedrockEvent(eventType, payload)) yield chunk;
            if (streamError) break;
            progressed = true;
          }
          if (streamError) break;
        }
      } catch (error) {
        if (options.signal && options.signal.aborted) streamError = null;
        else streamError = error && error.message ? error.message : String(error);
      } finally { try { await reader.cancel(); } catch {} }
    } else {
      streamError = 'Bedrock response has no event stream body';
    }
    for (const entry of Array.from(blocks.values()).sort((a, b) => a.dshIndex - b.dshIndex)) {
      if (!entry.ended) { const chunks = []; closeEntry(entry, chunks); for (const chunk of chunks) yield chunk; }
    }
    if (usage && typeof usage === 'object') {
      const inputTokens = Number(usage.inputTokens || 0) || 0;
      const outputTokens = Number(usage.outputTokens || 0) || 0;
      const cacheRead = Number(usage.cacheReadInputTokens || 0) || 0;
      const cacheWrite = Number(usage.cacheWriteInputTokens || 0) || 0;
      const total = Number(usage.totalTokens || 0) || (inputTokens + outputTokens);
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cacheRead > 0 ? { cacheReadTokens: cacheRead } : {}), ...(cacheWrite > 0 ? { cacheWriteTokens: cacheWrite } : {}) } };
    }
    if (options.signal && options.signal.aborted) { yield { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: 'Request was aborted' } } }; return; }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    if (!stopped || !stopReason) { yield errorFinish('LLM_STREAM_FAILED', 'Bedrock stream ended without a stop reason'); return; }
    if (!sawOutput && stopReason !== 'tool-calls') { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (stopReason === 'tool-calls') yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (stopReason === 'max-tokens') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  async *piMessagesStream(options, model, rawBase, apiKey, headers) {
    const self = this;
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai pi-messages bridge failed') } } });
    const joinLines = (parts) => parts.join(String.fromCharCode(10).repeat(2));
    const toArgs = (block) => {
      if (block && block.arguments && typeof block.arguments === 'object') return block.arguments;
      if (block && typeof block.arguments === 'string' && block.arguments) { try { return JSON.parse(block.arguments); } catch { return {}; } }
      return {};
    };
    const systemParts = [];
    if (typeof options.system === 'string' && options.system) systemParts.push(options.system);
    const toolNames = new Map();
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || message.role !== 'assistant') continue;
      for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'tool-call') toolNames.set(String(block.id || block.callId || ''), String(block.name || 'tool'));
    }
    const piMessages = [];
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        if (typeof message.content === 'string' && message.content) systemParts.push(message.content);
        else for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'text' && typeof block.text === 'string' && block.text) systemParts.push(block.text);
      } else if (message.role === 'user') {
        const content = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block) content.push({ type: 'text', text: block }); }
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) content.push({ type: 'text', text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) content.push({ type: 'image', data: img.data, mimeType: img.mediaType });
            else content.push({ type: 'text', text: '[image]' });
          }
        }
        if (content.length > 0) piMessages.push({ role: 'user', content, timestamp: Date.now() });
      } else if (message.role === 'tool') {
        const content = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block) content.push({ type: 'text', text: block }); }
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) content.push({ type: 'text', text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) content.push({ type: 'image', data: img.data, mimeType: img.mediaType });
            else content.push({ type: 'text', text: '[image]' });
          }
        }
        if (content.length === 0) content.push({ type: 'text', text: '(no output)' });
        const callId = String(message.toolCallId || message.callId || '');
        piMessages.push({ role: 'toolResult', toolCallId: callId, toolName: String(message.toolName || toolNames.get(callId) || 'tool'), content, ...(message.isError ? { isError: true } : {}) });
      } else if (message.role === 'assistant') {
        const content = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'text' && typeof block.text === 'string' && block.text) content.push({ type: 'text', text: block.text });
          else if (block.type === 'reasoning' || block.type === 'thinking') {
            const text = typeof block.text === 'string' ? block.text : (typeof block.thinking === 'string' ? block.thinking : '');
            if (text) content.push({ type: 'thinking', thinking: text });
          } else if (block.type === 'tool-call') content.push({ type: 'toolCall', id: String(block.id || block.callId || ''), name: String(block.name || 'tool'), arguments: toArgs(block) });
        }
        if (content.length > 0) piMessages.push({ role: 'assistant', content, timestamp: Date.now() });
      }
    }
    if (systemParts.length > 0) piMessages.unshift({ role: 'system', content: joinLines(systemParts), timestamp: Date.now() });
    const context = { messages: piMessages };
    if (Array.isArray(options.tools) && options.tools.length > 0) {
      context.tools = options.tools.map((tool) => ({ name: String(tool.name), description: String(tool.description || ''), parameters: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } }));
    }
    const requestOptions = {};
    if (typeof options.temperature === 'number') requestOptions.temperature = options.temperature;
    if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) requestOptions.maxTokens = options.maxTokens;
    if (options.reasoningEffort && options.reasoningEffort !== 'off') requestOptions.reasoning = options.reasoningEffort;
    if (options.sessionId) requestOptions.sessionId = String(options.sessionId);
    if (options.toolChoice !== undefined) requestOptions.toolChoice = options.toolChoice;
    let endpoint = rawBase;
    while (endpoint.endsWith('/')) endpoint = endpoint.slice(0, -1);
    if (!endpoint.endsWith('/messages')) endpoint += '/messages';
    const sendHeaders = Object.assign({ accept: 'text/event-stream', 'content-type': 'application/json' }, headers);
    let hasAuth = false;
    for (const key of Object.keys(sendHeaders)) if (key.toLowerCase() === 'authorization') hasAuth = true;
    if (!hasAuth && apiKey) sendHeaders.authorization = 'Bearer ' + String(apiKey);
    let response;
    try { response = await fetch(endpoint, { method: 'POST', headers: sendHeaders, body: JSON.stringify({ model: String(options.model), context, options: requestOptions }), signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, sawOutput = false, finishKind = 'stop', streamError = null, terminal = false, usage = null;
    const blocks = new Map();
    const ensureBlock = (index, type, meta) => {
      let entry = blocks.get(index);
      if (entry) return entry;
      entry = Object.assign({ dshIndex: blockCount++, type, text: '', args: '', id: '', name: '', ended: false }, meta || {});
      blocks.set(index, entry);
      return entry;
    };
    const closeEntry = (entry, chunks) => {
      if (!entry || entry.ended) return;
      entry.ended = true;
      if (entry.type === 'text') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'text', text: entry.text } });
      else if (entry.type === 'reasoning') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'reasoning', text: entry.text } });
      else chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } });
    };
    const applyEvent = (obj) => {
      const chunks = [];
      if (!obj || typeof obj !== 'object') return chunks;
      const type = String(obj.type || '');
      const index = Number.isInteger(obj.contentIndex) ? obj.contentIndex : (Number.isInteger(obj.index) ? obj.index : 0);
      if (type === 'text_start') {
        const entry = ensureBlock(index, 'text');
        if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'text' });
      } else if (type === 'text_delta') {
        const entry = ensureBlock(index, 'text');
        const delta = typeof obj.delta === 'string' ? obj.delta : '';
        if (delta) { entry.text += delta; sawOutput = true; chunks.push({ type: 'text-delta', index: entry.dshIndex, text: delta }); }
      } else if (type === 'text_end') {
        const entry = ensureBlock(index, 'text');
        if (typeof obj.content === 'string') entry.text = obj.content;
        if (entry.text) sawOutput = true;
        closeEntry(entry, chunks);
      } else if (type === 'thinking_start') {
        const entry = ensureBlock(index, 'reasoning');
        if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'reasoning' });
      } else if (type === 'thinking_delta') {
        const entry = ensureBlock(index, 'reasoning');
        const delta = typeof obj.delta === 'string' ? obj.delta : '';
        if (delta) { entry.text += delta; sawOutput = true; chunks.push({ type: 'reasoning-delta', index: entry.dshIndex, text: delta }); }
      } else if (type === 'thinking_end') {
        const entry = ensureBlock(index, 'reasoning');
        if (typeof obj.content === 'string') entry.text = obj.content;
        if (entry.text) sawOutput = true;
        closeEntry(entry, chunks);
      } else if (type === 'toolcall_start') {
        const entry = ensureBlock(index, 'tool-call', { id: String(obj.id || ('call_' + index)), name: String(obj.toolName || 'tool') });
        if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'tool-call' });
      } else if (type === 'toolcall_delta') {
        const entry = ensureBlock(index, 'tool-call');
        const delta = typeof obj.delta === 'string' ? obj.delta : '';
        if (delta) { entry.args += delta; sawOutput = true; chunks.push({ type: 'tool-call-delta', index: entry.dshIndex, id: entry.id, ...(entry.name ? { name: entry.name } : {}), argumentsDelta: delta }); }
      } else if (type === 'toolcall_end') {
        const entry = ensureBlock(index, 'tool-call');
        const toolCall = obj.toolCall && typeof obj.toolCall === 'object' ? obj.toolCall : {};
        if (toolCall.id) entry.id = String(toolCall.id);
        if (toolCall.name) entry.name = String(toolCall.name);
        if (!entry.args && toolCall.arguments !== undefined) { try { entry.args = JSON.stringify(toolCall.arguments); } catch { entry.args = '{}'; } }
        sawOutput = true;
        closeEntry(entry, chunks);
      } else if (type === 'done') {
        terminal = true;
        finishKind = String(obj.reason || 'stop');
        if (obj.usage && typeof obj.usage === 'object') usage = obj.usage;
      } else if (type === 'error') {
        terminal = true;
        finishKind = 'error';
        streamError = typeof obj.errorMessage === 'string' && obj.errorMessage ? obj.errorMessage : 'pi-messages stream error';
        if (obj.usage && typeof obj.usage === 'object') usage = obj.usage;
      }
      return chunks;
    };
    const emitObject = (obj) => applyEvent(obj);
    const contentType = String(response.headers.get('content-type') || '').toLowerCase();
    if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
      const decoder = new TextDecoder();
      let buffer = '';
      const consume = (line) => {
        let clean = line;
        if (clean.endsWith('\\r')) clean = clean.slice(0, -1);
        if (!clean.startsWith('data:')) return [];
        const payload = clean.slice(5).trim();
        if (!payload || payload === '[DONE]') return [];
        let obj;
        try { obj = JSON.parse(payload); } catch { return []; }
        return emitObject(obj);
      };
      for await (const part of response.body) {
        buffer += decoder.decode(part, { stream: true });
        let lineIndex = buffer.indexOf('\\n');
        while (lineIndex >= 0) {
          const chunks = consume(buffer.slice(0, lineIndex));
          buffer = buffer.slice(lineIndex + 1);
          for (const chunk of chunks) yield chunk;
          if (terminal) break;
          lineIndex = buffer.indexOf('\\n');
        }
        if (terminal) break;
      }
      if (!terminal && buffer.trim()) for (const chunk of consume(buffer)) yield chunk;
    } else {
      const raw = await response.text();
      let parsed = null;
      try { parsed = JSON.parse(raw); } catch {}
      const events = Array.isArray(parsed) ? parsed : (parsed && Array.isArray(parsed.events) ? parsed.events : (parsed ? [parsed] : []));
      for (const event of events) for (const chunk of emitObject(event)) yield chunk;
    }
    if (!terminal) streamError = 'pi-messages stream ended without terminal event';
    if (usage && typeof usage === 'object') {
      const inputTokens = Number(usage.input || 0) || 0;
      const outputTokens = Number(usage.output || 0) || 0;
      const cached = Number(usage.cacheRead || 0) || 0;
      const cacheWrite = Number(usage.cacheWrite || 0) || 0;
      const total = Number(usage.totalTokens || 0) || (inputTokens + outputTokens + cached + cacheWrite);
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}), ...(cacheWrite > 0 ? { cacheWriteTokens: cacheWrite } : {}) } };
    }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    const kind = finishKind === 'toolUse' || finishKind === 'tool_use' || finishKind === 'tool-calls' ? 'tool-calls' : (finishKind === 'length' || finishKind === 'max_tokens' || finishKind === 'max-tokens') ? 'max-tokens' : (finishKind === 'aborted' ? 'aborted' : 'stop');
    if (kind === 'aborted') { yield { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: 'aborted' } } }; return; }
    for (const entry of Array.from(blocks.values()).sort((a, b) => a.dshIndex - b.dshIndex)) {
      if (!entry.ended) { const chunks = []; closeEntry(entry, chunks); for (const chunk of chunks) yield chunk; }
    }
    if (!sawOutput && kind !== 'tool-calls') { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (kind === 'tool-calls') yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (kind === 'max-tokens') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  async *googleInteractionsStream(options, model, rawBase, apiKey, headers) {
    const self = this;
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai google-interactions bridge failed') } } });
    const joinLines = (parts) => parts.join(String.fromCharCode(10).repeat(2));
    const toArgs = (block) => {
      if (block && block.arguments && typeof block.arguments === 'object') return block.arguments;
      if (block && typeof block.arguments === 'string' && block.arguments) { try { return JSON.parse(block.arguments); } catch { return {}; } }
      return {};
    };
    const toolNames = new Map();
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || message.role !== 'assistant') continue;
      for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'tool-call') toolNames.set(String(block.id || block.callId || ''), String(block.name || 'tool'));
    }
    const systemParts = [];
    if (typeof options.system === 'string' && options.system) systemParts.push(options.system);
    const steps = [];
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        if (typeof message.content === 'string' && message.content) systemParts.push(message.content);
        else for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'text' && typeof block.text === 'string' && block.text) systemParts.push(block.text);
      } else if (message.role === 'user') {
        const content = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block) content.push({ type: 'text', text: block }); }
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) content.push({ type: 'text', text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) content.push({ type: 'image', mime_type: img.mediaType, data: img.data });
            else content.push({ type: 'text', text: '[image]' });
          }
        }
        if (content.length > 0) steps.push({ type: 'user_input', content });
      } else if (message.role === 'tool') {
        const images = [];
        const textParts = [];
        const blocks = Array.isArray(message.content) ? message.content : (typeof message.content === 'string' ? [message.content] : []);
        for (const block of blocks) {
          if (!block) continue;
          if (typeof block === 'string') { if (block) textParts.push(block); }
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) textParts.push(block.text);
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) images.push({ type: 'image', mime_type: img.mediaType, data: img.data });
            else textParts.push('[image]');
          }
        }
        const text = textParts.join(String.fromCharCode(10));
        const callId = String(message.toolCallId || message.callId || '');
        const result = images.length > 0 ? [...(text ? [{ type: 'text', text }] : []), ...images] : (text || '(no output)');
        steps.push({ type: 'function_result', call_id: callId, name: String(message.toolName || toolNames.get(callId) || 'tool'), result, ...(message.isError ? { is_error: true } : {}) });
      } else if (message.role === 'assistant') {
        let signed = false;
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'reasoning' || block.type === 'thinking') {
            const text = typeof block.text === 'string' ? block.text : (typeof block.thinking === 'string' ? block.thinking : '');
            const signature = typeof block.signature === 'string' ? block.signature : (typeof block.thinkingSignature === 'string' ? block.thinkingSignature : '');
            if (signature) signed = true;
            steps.push({ type: 'thought', ...(signature ? { signature } : {}), ...(text.trim() ? { summary: [{ type: 'text', text }] } : {}) });
          } else if (block.type === 'text' && typeof block.text === 'string' && block.text) {
            const previous = steps.length > 0 ? steps[steps.length - 1] : null;
            const textStep = { type: 'text', text: block.text };
            if (previous && previous.type === 'model_output') previous.content = (previous.content || []).concat([textStep]);
            else steps.push({ type: 'model_output', content: [textStep] });
          } else if (block.type === 'tool-call') {
            if (!signed) { steps.push({ type: 'thought', signature: 'skip_thought_signature_validator' }); signed = true; }
            steps.push({ type: 'function_call', id: String(block.id || block.callId || ''), name: String(block.name || 'tool'), arguments: toArgs(block) });
          }
        }
      }
    }
    const body = { model: String(options.model), store: false, stream: true, input: steps };
    if (systemParts.length > 0) body.system_instruction = joinLines(systemParts);
    if (Array.isArray(options.tools) && options.tools.length > 0) {
      body.tools = options.tools.map((tool) => ({ type: 'function', name: String(tool.name), description: String(tool.description || ''), parameters: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } }));
    }
    const generationConfig = {};
    if (options.reasoningEffort && options.reasoningEffort !== 'off') {
      generationConfig.thinking_level = options.reasoningEffort;
      generationConfig.thinking_summaries = 'auto';
    }
    if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) generationConfig.max_output_tokens = options.maxTokens;
    if (options.toolChoice !== undefined) generationConfig.tool_choice = options.toolChoice;
    if (Object.keys(generationConfig).length > 0) body.generation_config = generationConfig;
    let endpoint = rawBase;
    while (endpoint.endsWith('/')) endpoint = endpoint.slice(0, -1);
    if (!endpoint.endsWith('/interactions:createPerUserQuota')) endpoint += '/interactions:createPerUserQuota';
    const sendHeaders = Object.assign({ accept: 'text/event-stream', 'content-type': 'application/json' }, headers);
    let hasAuth = false;
    for (const key of Object.keys(sendHeaders)) if (key.toLowerCase() === 'authorization') hasAuth = true;
    if (!hasAuth && apiKey) { sendHeaders.authorization = 'Bearer ' + String(apiKey); hasAuth = true; }
    if (!hasAuth) { yield errorFinish('MISSING_CREDENTIAL', 'No credentials for provider: ' + String(options.provider || model.provider || 'google-interactions')); return; }
    let response;
    try { response = await fetch(endpoint, { method: 'POST', headers: sendHeaders, body: JSON.stringify(body), signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, sawOutput = false, status = '', streamError = null, completed = false, usage = null;
    const blocks = new Map();
    const ensureBlock = (index, type, meta) => {
      let entry = blocks.get(index);
      if (entry) return entry;
      entry = Object.assign({ dshIndex: blockCount++, type, text: '', args: '', id: '', name: '', ended: false }, meta || {});
      blocks.set(index, entry);
      return entry;
    };
    const closeEntry = (entry, chunks) => {
      if (!entry || entry.ended) return;
      entry.ended = true;
      if (entry.type === 'text') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'text', text: entry.text } });
      else if (entry.type === 'reasoning') chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'reasoning', text: entry.text } });
      else chunks.push({ type: 'block-end', index: entry.dshIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } });
    };
    const applyEvent = (event) => {
      const chunks = [];
      if (!event || typeof event !== 'object') return chunks;
      const kind = String(event.event_type || '');
      const wireIndex = Number.isInteger(event.index) ? event.index : 0;
      if (kind === 'step.start') {
        const step = event.step && typeof event.step === 'object' ? event.step : {};
        if (step.type === 'thought') {
          const entry = ensureBlock(wireIndex, 'reasoning');
          if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'reasoning' });
        } else if (step.type === 'model_output') {
          const entry = ensureBlock(wireIndex, 'text');
          if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'text' });
        } else if (step.type === 'function_call') {
          const entry = ensureBlock(wireIndex, 'tool-call', { id: String(step.id || ('call_' + wireIndex)), name: String(step.name || 'tool') });
          if (!entry.ended) chunks.push({ type: 'block-start', index: entry.dshIndex, blockType: 'tool-call' });
        }
      } else if (kind === 'step.delta') {
        const delta = event.delta && typeof event.delta === 'object' ? event.delta : {};
        const entry = blocks.get(wireIndex);
        if (!entry || entry.ended) return chunks;
        if (delta.type === 'text' && entry.type === 'text') {
          const text = typeof delta.text === 'string' ? delta.text : '';
          if (text) { entry.text += text; sawOutput = true; chunks.push({ type: 'text-delta', index: entry.dshIndex, text }); }
        } else if (delta.type === 'thought_summary' && entry.type === 'reasoning') {
          const text = delta.content && delta.content.type === 'text' && typeof delta.content.text === 'string' ? delta.content.text : '';
          if (text) { entry.text += text; sawOutput = true; chunks.push({ type: 'reasoning-delta', index: entry.dshIndex, text }); }
        } else if (delta.type === 'thought_signature') {
          if (typeof delta.signature === 'string') entry.signature = (entry.signature || '') + delta.signature;
        } else if (delta.type === 'arguments_delta' && entry.type === 'tool-call') {
          const argsDelta = typeof delta.arguments === 'string' ? delta.arguments : '';
          if (argsDelta) { entry.args += argsDelta; sawOutput = true; chunks.push({ type: 'tool-call-delta', index: entry.dshIndex, id: entry.id, name: entry.name, argumentsDelta: argsDelta }); }
        }
      } else if (kind === 'step.stop') {
        const entry = blocks.get(wireIndex);
        if (entry) closeEntry(entry, chunks);
      } else if (kind === 'interaction.completed') {
        completed = true;
        const interaction = event.interaction && typeof event.interaction === 'object' ? event.interaction : {};
        if (typeof interaction.status === 'string') status = interaction.status;
        if (interaction.usage && typeof interaction.usage === 'object') usage = interaction.usage;
      } else if (kind === 'error') {
        streamError = event.error && typeof event.error.message === 'string' ? event.error.message : 'Google stream error';
      }
      return chunks;
    };
    const contentType = String(response.headers.get('content-type') || '').toLowerCase();
    if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
      const decoder = new TextDecoder();
      let buffer = '';
      const consume = (line) => {
        let clean = line;
        if (clean.endsWith('\\r')) clean = clean.slice(0, -1);
        if (!clean.startsWith('data:')) return [];
        const payload = clean.slice(5).trim();
        if (!payload || payload === '[DONE]') return [];
        let obj;
        try { obj = JSON.parse(payload); } catch { return []; }
        return applyEvent(obj);
      };
      for await (const part of response.body) {
        buffer += decoder.decode(part, { stream: true });
        let lineIndex = buffer.indexOf('\\n');
        while (lineIndex >= 0) {
          const chunks = consume(buffer.slice(0, lineIndex));
          buffer = buffer.slice(lineIndex + 1);
          for (const chunk of chunks) yield chunk;
          if (completed || streamError) break;
          lineIndex = buffer.indexOf('\\n');
        }
        if (completed || streamError) break;
      }
      if (!completed && !streamError && buffer.trim()) for (const chunk of consume(buffer)) yield chunk;
    } else {
      const raw = await response.text();
      let parsed = null;
      try { parsed = JSON.parse(raw); } catch {}
      const events = Array.isArray(parsed) ? parsed : (parsed && Array.isArray(parsed.events) ? parsed.events : (parsed ? [parsed] : []));
      for (const event of events) for (const chunk of applyEvent(event)) yield chunk;
    }
    for (const entry of Array.from(blocks.values()).sort((a, b) => a.dshIndex - b.dshIndex)) {
      if (!entry.ended) { const chunks = []; closeEntry(entry, chunks); for (const chunk of chunks) yield chunk; }
    }
    if (options.signal && options.signal.aborted && !completed) { yield { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: 'Request was aborted' } } }; return; }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    if (!completed) { yield errorFinish('LLM_STREAM_FAILED', 'Google stream ended before interaction.completed'); return; }
    if (usage && typeof usage === 'object') {
      const cached = Number(usage.total_cached_tokens || 0) || 0;
      const thought = Number(usage.total_thought_tokens || 0) || 0;
      const inputTokens = Math.max(0, (Number(usage.total_input_tokens || 0) || 0) - cached);
      const outputTokens = (Number(usage.total_output_tokens || 0) || 0) + thought;
      const total = Number(usage.total_tokens || 0) || (inputTokens + outputTokens + cached);
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}) } };
    }
    const finishKind = status === 'completed' ? 'stop' : status === 'requires_action' ? 'tool-calls' : status === 'incomplete' ? 'max-tokens' : 'error';
    if (finishKind === 'error') { yield errorFinish('LLM_STREAM_FAILED', 'Interaction ended with status ' + String(status || 'unknown')); return; }
    if (!sawOutput && finishKind !== 'tool-calls') { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (finishKind === 'tool-calls') yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (finishKind === 'max-tokens') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  async *googleStream(options, model, rawBase, apiKey, headers, vertex) {
    const self = this;
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai google bridge failed') } } });
    const toolNames = new Map();
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || message.role !== 'assistant') continue;
      for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'tool-call') toolNames.set(String(block.id || block.callId || ''), String(block.name || 'tool'));
    }
    const systemParts = [];
    if (typeof options.system === 'string' && options.system) systemParts.push(options.system);
    const contents = [];
    const pushContent = (role, parts) => {
      if (!parts || parts.length === 0) return;
      const last = contents[contents.length - 1];
      if (last && last.role === role) last.parts = last.parts.concat(parts);
      else contents.push({ role, parts: parts.slice() });
    };
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        for (const block of Array.isArray(message.content) ? message.content : []) if (block && block.type === 'text' && block.text) systemParts.push(String(block.text));
        if (typeof message.content === 'string' && message.content) systemParts.push(message.content);
      } else if (message.role === 'user') {
        const parts = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (typeof block === 'string') parts.push({ text: block });
          else if (block.type === 'text' && typeof block.text === 'string' && block.text) parts.push({ text: block.text });
          else if (block.type === 'image') {
            const img = await self.resolveImageBlock(block);
            if (img) parts.push({ inlineData: { mimeType: img.mediaType, data: img.data } });
            else parts.push({ text: '[image]' });
          }
        }
        pushContent('user', parts);
      } else if (message.role === 'tool') {
        const text = (Array.isArray(message.content) ? message.content : []).map((block) => block && typeof block.text === 'string' ? block.text : '').join('') || '(no output)';
        const callId = String(message.toolCallId || message.callId || '');
        pushContent('user', [{ functionResponse: { name: toolNames.get(callId) || 'tool', response: { result: text } } }]);
      } else if (message.role === 'assistant') {
        const parts = [];
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'text' && typeof block.text === 'string' && block.text) parts.push({ text: block.text });
          else if (block.type === 'tool-call') {
            let args = {};
            if (block.arguments && typeof block.arguments === 'object') args = block.arguments;
            else if (typeof block.arguments === 'string' && block.arguments) { try { args = JSON.parse(block.arguments); } catch { args = {}; } }
            parts.push({ functionCall: { name: String(block.name || 'tool'), args } });
          }
        }
        pushContent('model', parts);
      }
    }
    const body = { contents };
    if (systemParts.length > 0) body.systemInstruction = { parts: [{ text: systemParts.join('\\n\\n') }] };
    if (Array.isArray(options.tools) && options.tools.length > 0) {
      body.tools = [{ functionDeclarations: options.tools.map((tool) => ({ name: String(tool.name), description: String(tool.description || ''), parameters: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } })) }];
    }
    const generationConfig = {};
    if (typeof options.temperature === 'number') generationConfig.temperature = options.temperature;
    if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) generationConfig.maxOutputTokens = options.maxTokens;
    if (Array.isArray(options.stop) && options.stop.length > 0) generationConfig.stopSequences = options.stop;
    if (Object.keys(generationConfig).length > 0) body.generationConfig = generationConfig;
    if (options.reasoningEffort && options.reasoningEffort !== 'off' && model.reasoning) body.generationConfig = Object.assign(generationConfig, { thinkingConfig: { thinkingBudget: options.reasoningEffort === 'high' ? 4096 : 2048, includeThoughts: true } });
    let endpoint;
    let isVertexProject = false;
    if (vertex && vertex.vertex) {
      let vertexBase = vertex.template ? 'https://aiplatform.googleapis.com/v1' : rawBase;
      if (!(vertexBase.endsWith('/v1') || vertexBase.indexOf('/v1/') >= 0)) vertexBase += '/v1';
      if (vertex.project) {
        isVertexProject = true;
        endpoint = vertexBase + '/projects/' + encodeURIComponent(vertex.project) + '/locations/' + encodeURIComponent(vertex.location || 'us-central1') + '/publishers/google/models/' + encodeURIComponent(String(options.model)) + ':streamGenerateContent?alt=sse';
      } else {
        endpoint = vertexBase + '/publishers/google/models/' + encodeURIComponent(String(options.model)) + ':streamGenerateContent?alt=sse';
      }
    } else {
      endpoint = rawBase.indexOf('/models') >= 0 ? rawBase + '/' + encodeURIComponent(String(options.model)) + ':streamGenerateContent?alt=sse' : rawBase + '/models/' + encodeURIComponent(String(options.model)) + ':streamGenerateContent?alt=sse';
    }
    let hasAuth = false;
    for (const key of Object.keys(headers)) if (/^authorization$/i.test(key)) hasAuth = true;
    if (isVertexProject && apiKey && !hasAuth) { headers = Object.assign({}, headers, { authorization: 'Bearer ' + String(apiKey) }); hasAuth = true; }
    if (apiKey && !hasAuth) endpoint += '&key=' + encodeURIComponent(String(apiKey));
    if (options.sessionId) headers['x-session-id'] = String(options.sessionId);
    let response;
    try { response = await fetch(endpoint, { method: 'POST', headers, body: JSON.stringify(body), signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, sawOutput = false, streamError = null, finishReason = 'STOP', streamDone = false;
    let reasoningIndex = -1, reasoningText = '';
    let textIndex = -1, textText = '';
    const toolEntries = [];
    const pending = [];
    let latestUsage = null;
    const ensureReasoning = () => { if (reasoningIndex < 0) { reasoningIndex = blockCount++; pending.push({ type: 'block-start', index: reasoningIndex, blockType: 'reasoning' }); } };
    const ensureText = () => { if (textIndex < 0) { textIndex = blockCount++; pending.push({ type: 'block-start', index: textIndex, blockType: 'text' }); } };
    const handleChunk = (obj) => {
      if (!obj || typeof obj !== 'object') return;
      if (obj.error) { streamError = obj.error.message || JSON.stringify(obj.error).slice(0, 300); return; }
      if (obj.promptFeedback && obj.promptFeedback.blockReason) streamError = 'prompt blocked: ' + obj.promptFeedback.blockReason;
      if (obj.usageMetadata) latestUsage = obj.usageMetadata;
      const candidates = Array.isArray(obj.candidates) ? obj.candidates : [];
      const cand = candidates[0];
      if (!cand) return;
      if (cand.finishReason) finishReason = String(cand.finishReason);
      const parts = cand.content && Array.isArray(cand.content.parts) ? cand.content.parts : [];
      for (const part of parts) {
        if (!part) continue;
        if (part.functionCall) {
          const fc = part.functionCall;
          const index = blockCount++;
          const id = String(fc.id || ('call_' + index));
          const name = String(fc.name || 'tool');
          let args = '';
          try { args = JSON.stringify(fc.args === undefined ? {} : fc.args); } catch { args = '{}'; }
          pending.push({ type: 'block-start', index, blockType: 'tool-call' });
          pending.push({ type: 'tool-call-delta', index, id, name, argumentsDelta: args });
          pending.push({ type: 'block-end', index, block: { type: 'tool-call', id, name, arguments: args } });
          toolEntries.push({ id, name, args });
          sawOutput = true;
        } else if (part.thought && typeof part.text === 'string' && part.text) {
          ensureReasoning(); reasoningText += part.text; sawOutput = true; pending.push({ type: 'reasoning-delta', index: reasoningIndex, text: part.text });
        } else if (typeof part.text === 'string' && part.text) {
          ensureText(); textText += part.text; sawOutput = true; pending.push({ type: 'text-delta', index: textIndex, text: part.text });
        }
      }
    };
    const contentType = String(response.headers.get('content-type') || '').toLowerCase();
    if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
      const decoder = new TextDecoder(); let buffer = '';
      const processLine = (line) => {
        const clean = line.replace(/\\r$/, '');
        if (!clean.startsWith('data:')) return;
        const payload = clean.slice(5).trim();
        if (!payload || payload === '[DONE]') { if (payload === '[DONE]') streamDone = true; return; }
        try { const parsed = JSON.parse(payload); if (Array.isArray(parsed)) parsed.forEach(handleChunk); else handleChunk(parsed); } catch {}
      };
      for await (const part of response.body) {
        buffer += decoder.decode(part, { stream: true });
        let lineIndex = buffer.indexOf('\\n');
        while (lineIndex >= 0) { processLine(buffer.slice(0, lineIndex)); buffer = buffer.slice(lineIndex + 1); if (streamDone) break; lineIndex = buffer.indexOf('\\n'); }
        for (const item of pending.splice(0)) yield item;
        if (streamDone) break;
      }
      if (!streamDone && buffer.trim()) processLine(buffer);
    } else {
      const raw = await response.text(); let parsed = null;
      try { parsed = JSON.parse(raw); } catch {}
      if (parsed) { if (Array.isArray(parsed)) parsed.forEach(handleChunk); else handleChunk(parsed); }
      else streamError = 'unparseable google response: ' + raw.slice(0, 200);
    }
    for (const item of pending.splice(0)) yield item;
    if (reasoningIndex >= 0) yield { type: 'block-end', index: reasoningIndex, block: { type: 'reasoning', text: reasoningText } };
    if (textIndex >= 0) yield { type: 'block-end', index: textIndex, block: { type: 'text', text: textText } };
    if (latestUsage && typeof latestUsage === 'object') {
      const inputTokens = Number(latestUsage.promptTokenCount || 0) || 0;
      const outputTokens = Number(latestUsage.candidatesTokenCount || latestUsage.outputTokenCount || 0) || 0;
      const total = Number(latestUsage.totalTokenCount || 0) || (inputTokens + outputTokens);
      const cached = Number(latestUsage.cachedContentTokenCount || 0) || 0;
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}) } };
    }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    if (!sawOutput && toolEntries.length === 0) { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (/^(SAFETY|RECITATION|BLOCKLIST|PROHIBITED_CONTENT|SPII)$/.test(finishReason)) { yield errorFinish('CONTENT_FILTERED', 'google finishReason: ' + finishReason); return; }
    if (toolEntries.length > 0) yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (finishReason === 'MAX_TOKENS') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  async *responsesStream(options, model, endpoint, headers) {
    const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai responses bridge failed') } } });
    const blockText = (content) => {
      if (typeof content === 'string') return content;
      if (!Array.isArray(content)) return content && typeof content.text === 'string' ? content.text : '';
      const parts = [];
      for (const block of content) {
        if (!block) continue;
        if (typeof block === 'string') parts.push(block);
        else if (typeof block.text === 'string') parts.push(block.text);
        else if (block.type === 'image') parts.push('[image]');
      }
      return parts.join('');
    };
    const responsesContent = async (content) => {
      if (typeof content === 'string') return content;
      const blocks = Array.isArray(content) ? content : [];
      const parts = [];
      let hasImage = false;
      for (const block of blocks) {
        if (!block) continue;
        if (typeof block === 'string') { parts.push({ type: 'input_text', text: block }); continue; }
        if (block.type === 'text' && typeof block.text === 'string') { parts.push({ type: 'input_text', text: block.text }); continue; }
        if (block.type === 'image') {
          const img = await this.resolveImageBlock(block);
          if (img) { hasImage = true; parts.push({ type: 'input_image', image_url: 'data:' + img.mediaType + ';base64,' + img.data }); continue; }
          parts.push({ type: 'input_text', text: '[image]' });
          continue;
        }
        if (typeof block.text === 'string') parts.push({ type: 'input_text', text: block.text });
      }
      if (!hasImage) return parts.map((part) => part.text || '').join('');
      return parts;
    };
    const input = [];
    if (typeof options.system === 'string' && options.system.length > 0) input.push({ role: 'system', content: options.system });
    for (const message of Array.isArray(options.messages) ? options.messages : []) {
      if (!message || !message.role) continue;
      if (message.role === 'system' || message.role === 'developer') {
        const text = blockText(message.content);
        if (text) input.push({ role: 'system', content: text });
      } else if (message.role === 'user') {
        input.push({ role: 'user', content: await responsesContent(message.content) });
      } else if (message.role === 'tool') {
        input.push({ type: 'function_call_output', call_id: String(message.toolCallId || message.callId || ''), output: await responsesContent(message.content) });
      } else if (message.role === 'assistant') {
        let text = '';
        for (const block of Array.isArray(message.content) ? message.content : []) {
          if (!block) continue;
          if (block.type === 'text' && typeof block.text === 'string') text += block.text;
          else if (block.type === 'tool-call') {
            let args = block.arguments;
            if (typeof args !== 'string') { try { args = JSON.stringify(args === undefined ? {} : args); } catch { args = '{}'; } }
            input.push({ type: 'function_call', call_id: String(block.id || block.callId || 'call'), name: String(block.name || 'tool'), arguments: args || '{}' });
          }
        }
        if (text) input.push({ role: 'assistant', content: text });
      }
    }
    const body = { model: String(options.model), input, stream: true };
    if (Array.isArray(options.tools) && options.tools.length > 0) body.tools = options.tools.map((tool) => ({ type: 'function', name: String(tool.name), description: String(tool.description || ''), parameters: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } }));
    if (typeof options.temperature === 'number') body.temperature = options.temperature;
    if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) body.max_output_tokens = options.maxTokens;
    if (options.reasoningEffort && options.reasoningEffort !== 'off' && model.reasoning) body.reasoning = { effort: String(options.reasoningEffort) };
    let response;
    try { response = await fetch(endpoint, { method: 'POST', headers, body: JSON.stringify(body), signal: options.signal }); }
    catch (error) {
      const aborted = Boolean(options.signal && options.signal.aborted);
      yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
      return;
    }
    if (!response.ok) {
      let detail = '';
      try { detail = (await response.text()).slice(0, 1500); } catch {}
      const status = response.status;
      const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
      yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
      return;
    }
    let blockCount = 0, reasoningIndex = -1, reasoningText = '', textIndex = -1, textText = '';
    const toolCalls = new Map();
    const pending = [];
    let usage = null, rawFinish = 'stop', streamError = null, sawOutput = false;
    const ensureReasoning = () => { if (reasoningIndex < 0) { reasoningIndex = blockCount++; pending.push({ type: 'block-start', index: reasoningIndex, blockType: 'reasoning' }); } };
    const ensureText = () => { if (textIndex < 0) { textIndex = blockCount++; pending.push({ type: 'block-start', index: textIndex, blockType: 'text' }); } };
    const ensureTool = (itemId, callId, name) => {
      const key = String(itemId || callId || 'call_0');
      let entry = toolCalls.get(key);
      if (!entry) {
        entry = { blockIndex: blockCount++, id: String(callId || itemId || ('call_' + toolCalls.size)), name: String(name || 'tool'), args: '', itemId: itemId ? String(itemId) : '' };
        toolCalls.set(key, entry);
        pending.push({ type: 'block-start', index: entry.blockIndex, blockType: 'tool-call' });
      }
      if (callId) entry.id = String(callId);
      if (name) entry.name = String(name);
      return entry;
    };
    const addToolArgs = (entry, delta) => {
      if (typeof delta !== 'string' || !delta) return;
      entry.args += delta; sawOutput = true;
      pending.push({ type: 'tool-call-delta', index: entry.blockIndex, id: entry.id, name: entry.name, argumentsDelta: delta });
    };
    const handleEvent = (obj) => {
      if (!obj || typeof obj !== 'object') return;
      const type = String(obj.type || '');
      if (type === 'error' || type === 'response.failed') {
        const err = obj.error || (obj.response && obj.response.error) || {};
        streamError = err.message || JSON.stringify(err || obj).slice(0, 500);
        return;
      }
      if (type.indexOf('reasoning') >= 0 && type.endsWith('.delta') && typeof obj.delta === 'string' && obj.delta) {
        ensureReasoning(); reasoningText += obj.delta; sawOutput = true; pending.push({ type: 'reasoning-delta', index: reasoningIndex, text: obj.delta }); return;
      }
      if (type === 'response.output_text.delta' && typeof obj.delta === 'string' && obj.delta) {
        ensureText(); textText += obj.delta; sawOutput = true; pending.push({ type: 'text-delta', index: textIndex, text: obj.delta }); return;
      }
      if (type === 'response.output_item.added' && obj.item && obj.item.type === 'function_call') {
        const entry = ensureTool(obj.item.id, obj.item.call_id, obj.item.name);
        if (obj.item.arguments) addToolArgs(entry, String(obj.item.arguments));
        return;
      }
      if (type === 'response.function_call_arguments.delta') {
        const entry = ensureTool(obj.item_id, obj.call_id, '');
        addToolArgs(entry, obj.delta);
        return;
      }
      if (type === 'response.function_call_arguments.done') {
        const entry = ensureTool(obj.item_id, obj.call_id, obj.name || '');
        if (!entry.args && typeof obj.arguments === 'string') addToolArgs(entry, obj.arguments);
        return;
      }
      if (type === 'response.output_item.done' && obj.item && obj.item.type === 'function_call') {
        const entry = ensureTool(obj.item.id, obj.item.call_id, obj.item.name);
        if (!entry.args && typeof obj.item.arguments === 'string') addToolArgs(entry, obj.item.arguments);
        return;
      }
      if (type === 'response.completed' || type === 'response.incomplete') {
        const resp = obj.response || {};
        if (resp.usage && typeof resp.usage === 'object') usage = resp.usage;
        if (type === 'response.incomplete') rawFinish = String((resp.incomplete_details && resp.incomplete_details.reason) || 'incomplete');
        for (const item of Array.isArray(resp.output) ? resp.output : []) {
          if (item && item.type === 'function_call') {
            const entry = ensureTool(item.id, item.call_id, item.name);
            if (!entry.args && typeof item.arguments === 'string') addToolArgs(entry, item.arguments);
          }
        }
      }
    };
    const contentType = String(response.headers.get('content-type') || '').toLowerCase();
    if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
      const decoder = new TextDecoder(); let buffer = ''; let done = false;
      const processLine = (line) => {
        const clean = line.replace(/\\r$/, '');
        if (!clean.startsWith('data:')) return;
        const payload = clean.slice(5).trim();
        if (!payload || payload === '[DONE]') { if (payload === '[DONE]') done = true; return; }
        try { handleEvent(JSON.parse(payload)); } catch {}
      };
      for await (const part of response.body) {
        buffer += decoder.decode(part, { stream: true });
        let lineIndex = buffer.indexOf('\\n');
        while (lineIndex >= 0) { processLine(buffer.slice(0, lineIndex)); buffer = buffer.slice(lineIndex + 1); if (done) break; lineIndex = buffer.indexOf('\\n'); }
        if (pending.length > 0) for (const chunk of pending.splice(0)) yield chunk;
        if (done) break;
      }
      if (!done && buffer.trim()) processLine(buffer);
    } else {
      const raw = await response.text(); let parsed = null;
      try { parsed = JSON.parse(raw); } catch {}
      if (parsed) handleEvent({ type: 'response.completed', response: parsed });
      else streamError = 'unparseable provider response: ' + raw.slice(0, 200);
    }
    for (const chunk of pending.splice(0)) yield chunk;
    if (reasoningIndex >= 0) yield { type: 'block-end', index: reasoningIndex, block: { type: 'reasoning', text: reasoningText } };
    if (textIndex >= 0) yield { type: 'block-end', index: textIndex, block: { type: 'text', text: textText } };
    for (const entry of toolCalls.values()) yield { type: 'block-end', index: entry.blockIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } };
    if (usage && typeof usage === 'object') {
      const inputTokens = Number(usage.input_tokens !== undefined ? usage.input_tokens : (usage.prompt_tokens || 0)) || 0;
      const outputTokens = Number(usage.output_tokens !== undefined ? usage.output_tokens : (usage.completion_tokens || 0)) || 0;
      const total = Number(usage.total_tokens !== undefined ? usage.total_tokens : (inputTokens + outputTokens)) || (inputTokens + outputTokens);
      const details = usage.input_tokens_details || usage.prompt_tokens_details || {};
      const cached = Number(details.cached_tokens || 0) || 0;
      if (inputTokens || outputTokens || total) yield { type: 'usage', usage: { inputTokens, outputTokens, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}) } };
    }
    if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
    if (!sawOutput && toolCalls.size === 0) { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
    if (toolCalls.size > 0) yield { type: 'finish', reason: { kind: 'tool-calls' } };
    else if (rawFinish === 'max_output_tokens' || rawFinish === 'length') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
    else yield { type: 'finish', reason: { kind: 'stop' } };
  }

  stream(options) {
    const self = this;
    return (async function* () {
      const errorFinish = (code, message) => ({ type: 'finish', reason: { kind: 'error', failure: { code: code || 'LLM_STREAM_FAILED', message: String(message || 'pi-ai bridge failed') } } });
      try {
        if (!options || !options.provider || !options.model) { yield errorFinish('LLM_INVALID_REQUEST', 'llm.stream needs provider, model, and messages[]'); return; }
        const providerId = String(options.provider);
        const profiles = self.options && typeof self.options.profiles === 'function' ? self.options.profiles() : (self.options && self.options.profiles);
        const profile = profiles && typeof profiles.get === 'function' ? profiles.get(providerId) : undefined;
        const pi = profile && profile.piProvider;
        if (!pi) { yield errorFinish('LLM_UNKNOWN_PROVIDER', 'pi-ai provider profile is unavailable: ' + providerId); return; }
        const modelList = typeof pi.getModels === 'function' ? pi.getModels() : (Array.isArray(pi.models) ? pi.models : []);
        const model = (Array.isArray(modelList) ? modelList : []).find((item) => String(item && item.id) === String(options.model));
        if (!model) { yield errorFinish('LLM_UNKNOWN_MODEL', 'pi-ai model is unavailable: ' + options.model); return; }
        const protocol = String(model.api || 'openai-completions').toLowerCase();
        const isResponses = protocol.indexOf('responses') >= 0;
        const isAnthropic = protocol.indexOf('anthropic') >= 0;
        const isPiMessages = protocol.indexOf('pi-messages') >= 0;
        const isGoogleVertex = protocol.indexOf('vertex') >= 0;
        const isBedrock = protocol.indexOf('bedrock') >= 0;
        const isGoogleInteractions = protocol.indexOf('interactions') >= 0;
        const isGoogle = !isGoogleInteractions && (isGoogleVertex || protocol.indexOf('google') >= 0 || protocol.indexOf('gemini') >= 0);
        const isMistral = protocol.indexOf('mistral') >= 0;
        const isOpenAI = !isPiMessages && !isGoogleInteractions && !isBedrock && (!protocol || protocol.indexOf('openai') >= 0 || protocol.indexOf('completion') >= 0);
        const originalBase = String(model.baseUrl || pi.baseUrl || profile.baseUrl || '').replace(/\\/+$/, '');
        const vertexProject = String((profile && profile.project) || (model && model.project) || (pi && pi.project) || process.env.GOOGLE_CLOUD_PROJECT || process.env.GCLOUD_PROJECT || '').trim();
        const vertexLocation = String((profile && profile.location) || (model && model.location) || (self.options && self.options.location) || process.env.GOOGLE_CLOUD_LOCATION || 'us-central1').trim();
        const rawBase = originalBase.replace(/\\{location\\}/g, vertexLocation);
        if (!rawBase && !isBedrock) { yield errorFinish('LLM_INVALID_REQUEST', 'pi-ai model has no baseUrl'); return; }
        const endpoint = isAnthropic ? (/\\/messages$/.test(rawBase) ? rawBase : (/\\/v1$/.test(rawBase) ? rawBase + '/messages' : rawBase + '/v1/messages')) : isGoogle ? '' : isMistral ? (/\\/chat\\/completions$/.test(rawBase) ? rawBase : (/\\/v1$/.test(rawBase) ? rawBase + '/chat/completions' : rawBase + '/v1/chat/completions')) : isResponses ? (/\\/responses$/.test(rawBase) ? rawBase : rawBase + '/responses') : (/\\/chat\\/completions$/.test(rawBase) ? rawBase : rawBase + '/chat/completions');
        let apiKey = '';
        try { if (self.options && typeof self.options.resolveApiKey === 'function') apiKey = await self.options.resolveApiKey(providerId, profile, model); }
        catch (error) { yield errorFinish((error && error.code) || 'MISSING_CREDENTIAL', error && error.message ? error.message : error); return; }
        if (!apiKey) apiKey = model.apiKey || pi.apiKey || '';
        if (apiKey && typeof apiKey === 'object') apiKey = apiKey.apiKey || apiKey.key || '';
        if (isGoogleVertex && (apiKey === 'gcp-vertex-credentials' || /^<[^>]+>$/.test(String(apiKey)))) apiKey = '';
        if (isGoogleVertex && !apiKey) apiKey = String(process.env.GOOGLE_ACCESS_TOKEN || '').trim();
        const headers = Object.assign({ 'content-type': 'application/json', accept: 'text/event-stream' }, (profile && profile.headers) || {}, pi.headers || {}, model.headers || {});
        let hasAuthHeader = false;
        let hasAnthropicVersion = false;
        for (const headerName of Object.keys(headers)) { if (/^(authorization|x-api-key|api-key)$/i.test(headerName)) hasAuthHeader = true; if (/^anthropic-version$/i.test(headerName)) hasAnthropicVersion = true; }
        if (isAnthropic && !hasAnthropicVersion) headers['anthropic-version'] = '2023-06-01';
        if (!hasAuthHeader && apiKey) {
          if (isAnthropic) headers['x-api-key'] = String(apiKey);
          else if ((!isGoogle || isGoogleInteractions) && !isBedrock) headers.authorization = 'Bearer ' + String(apiKey);
        }
        if (!isOpenAI && !isResponses && !isAnthropic && !isGoogle && !isMistral && !isPiMessages && !isGoogleInteractions && !isBedrock) { yield errorFinish('LLM_STREAM_UNAVAILABLE', 'pi-ai protocol is not bridged: ' + protocol); return; }
        if (isBedrock) { yield* self.bedrockStream(options, model, rawBase, apiKey, headers); return; }
        if (isPiMessages) { yield* self.piMessagesStream(options, model, rawBase, apiKey, headers); return; }
        if (isGoogleInteractions) { yield* self.googleInteractionsStream(options, model, rawBase, apiKey, headers); return; }
        if (isAnthropic) { yield* self.anthropicStream(options, model, endpoint, headers); return; }
        if (isGoogle) { yield* self.googleStream(options, model, rawBase, apiKey, headers, { vertex: isGoogleVertex, project: vertexProject, location: vertexLocation, template: originalBase.indexOf('{location}') >= 0 }); return; }
        if (isResponses) { yield* self.responsesStream(options, model, endpoint, headers); return; }
        const mistralToolId = (rawId) => {
          if (!isMistral) return String(rawId || '');
          const text = String(rawId || '');
          if (/^[A-Za-z0-9]{9}$/.test(text)) return text;
          let h1 = 2166136261, h2 = 5381;
          for (let i = 0; i < text.length; i++) { h1 ^= text.charCodeAt(i); h1 = Math.imul(h1, 16777619) >>> 0; h2 = (Math.imul(h2, 33) + text.charCodeAt(i)) >>> 0; }
          const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
          let out = '';
          let a = h1, b = h2;
          for (let i = 0; i < 9; i++) { const v = (a + b + i * 7) >>> 0; out += alphabet[v % alphabet.length]; a = (Math.imul(a, 1103515245) + 12345) >>> 0; b = (Math.imul(b, 22695477) + 1) >>> 0; }
          return out;
        };
        const toText = (content) => {
          if (typeof content === 'string') return content;
          if (!Array.isArray(content)) return content && typeof content.text === 'string' ? content.text : '';
          const parts = [];
          for (const block of content) {
            if (!block) continue;
            if (typeof block === 'string') parts.push(block);
            else if (block.type === 'text' && typeof block.text === 'string') parts.push(block.text);
            else if (typeof block.text === 'string') parts.push(block.text);
            else if (block.type === 'image') parts.push('[image]');
          }
          return parts.join('');
        };
        const toChatContent = async (content, allowImage) => {
          if (typeof content === 'string') return content;
          const blocks = Array.isArray(content) ? content : [];
          const parts = [];
          let hasImage = false;
          for (const block of blocks) {
            if (!block) continue;
            if (typeof block === 'string') { parts.push({ type: 'text', text: block }); continue; }
            if (block.type === 'text' && typeof block.text === 'string') { parts.push({ type: 'text', text: block.text }); continue; }
            if (block.type === 'image') {
              if (allowImage) {
                const img = await self.resolveImageBlock(block);
                if (img) { hasImage = true; const dataUri = 'data:' + img.mediaType + ';base64,' + img.data; parts.push(isMistral ? { type: 'image_url', image_url: dataUri } : { type: 'image_url', image_url: { url: dataUri } }); continue; }
              }
              parts.push({ type: 'text', text: '[image]' });
              continue;
            }
            if (typeof block.text === 'string') parts.push({ type: 'text', text: block.text });
          }
          if (!hasImage) return parts.map((part) => part.text || '').join('');
          return parts;
        };
        const messages = [];
        if (typeof options.system === 'string' && options.system.length > 0) messages.push({ role: 'system', content: options.system });
        for (const message of Array.isArray(options.messages) ? options.messages : []) {
          if (!message || !message.role) continue;
          if (message.role === 'system' || message.role === 'developer') {
            const text = toText(message.content);
            if (text) messages.push({ role: 'system', content: text });
          } else if (message.role === 'user') {
            messages.push({ role: 'user', content: await toChatContent(message.content, true) });
          } else if (message.role === 'tool') {
            messages.push({ role: 'tool', tool_call_id: mistralToolId(message.toolCallId || message.callId || ''), content: await toChatContent(message.content, true) });
          } else if (message.role === 'assistant') {
            let text = '';
            const calls = [];
            for (const block of Array.isArray(message.content) ? message.content : []) {
              if (!block) continue;
              if (block.type === 'text' && typeof block.text === 'string') text += block.text;
              else if (block.type === 'tool-call') {
                let args = block.arguments;
                if (typeof args !== 'string') { try { args = JSON.stringify(args === undefined ? {} : args); } catch { args = '{}'; } }
                calls.push({ id: mistralToolId(block.id || block.callId || ('call_' + calls.length)), type: 'function', ...(isMistral ? { index: 0 } : {}), function: { name: String(block.name || 'tool'), arguments: args || '{}' } });
              }
            }
            const entry = { role: 'assistant', ...(isMistral ? { prefix: false } : {}), content: text || (calls.length > 0 ? null : '') };
            if (calls.length > 0) entry.tool_calls = calls;
            messages.push(entry);
          }
        }
        const body = { model: String(options.model), messages, stream: true };
        if (Array.isArray(options.tools) && options.tools.length > 0) {
          body.tools = options.tools.map((tool) => ({ type: 'function', function: { name: String(tool.name), description: String(tool.description || ''), parameters: tool.parameters && typeof tool.parameters === 'object' ? tool.parameters : { type: 'object', properties: {} } } }));
        }
        if (typeof options.temperature === 'number') body.temperature = options.temperature;
        if (Number.isInteger(options.maxTokens) && options.maxTokens > 0) body.max_tokens = options.maxTokens;
        if (Array.isArray(options.stop) && options.stop.length > 0) body.stop = options.stop;
        if (options.reasoningEffort && options.reasoningEffort !== 'off' && model.reasoning) {
          if (isMistral) {
            if (model.thinkingLevelMap) body.reasoning_effort = String(options.reasoningEffort);
            else body.prompt_mode = 'reasoning';
          } else body.reasoning_effort = String(options.reasoningEffort);
        }
        if (options.sessionId) { headers['x-session-id'] = String(options.sessionId); headers['x-session-affinity'] = String(options.sessionId); if (isMistral && !Object.keys(headers).some((name) => name.toLowerCase() === 'x-affinity')) headers['x-affinity'] = String(options.sessionId); }
        let response;
        try { response = await fetch(endpoint, { method: 'POST', headers, body: JSON.stringify(body), signal: options.signal }); }
        catch (error) {
          const aborted = Boolean(options.signal && options.signal.aborted);
          yield aborted ? { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } } : errorFinish('LLM_NETWORK_ERROR', error && error.message ? error.message : error);
          return;
        }
        if (!response.ok) {
          let detail = '';
          try { detail = (await response.text()).slice(0, 1500); } catch {}
          const status = response.status;
          const code = status === 401 || status === 403 ? 'AUTH' : status === 429 ? 'RATE_LIMIT' : (status === 400 || status === 404 || status === 413 || status === 422) ? 'INVALID_REQUEST' : status >= 500 ? 'SERVER' : 'LLM_STREAM_FAILED';
          yield errorFinish(code, 'HTTP ' + status + (detail ? ': ' + detail : ''));
          return;
        }
        let blockCount = 0;
        let reasoningIndex = -1;
        let reasoningText = '';
        let textIndex = -1;
        let textText = '';
        const toolCalls = new Map();
        const pending = [];
        let usage = null;
        let rawFinish = 'stop';
        let streamError = null;
        let sawOutput = false;
        const ensureReasoning = () => {
          if (reasoningIndex < 0) { reasoningIndex = blockCount++; pending.push({ type: 'block-start', index: reasoningIndex, blockType: 'reasoning' }); }
        };
        const ensureText = () => {
          if (textIndex < 0) { textIndex = blockCount++; pending.push({ type: 'block-start', index: textIndex, blockType: 'text' }); }
        };
        const addToolDelta = (openaiIndex, call) => {
          const key = Number.isFinite(Number(openaiIndex)) ? Number(openaiIndex) : 0;
          let entry = toolCalls.get(key);
          if (!entry) {
            entry = { blockIndex: blockCount++, id: '', name: '', args: '', started: false };
            toolCalls.set(key, entry);
            pending.push({ type: 'block-start', index: entry.blockIndex, blockType: 'tool-call' });
            entry.started = true;
          }
          const fn = call && (call.function || call);
          if (call && typeof call.id === 'string' && call.id) entry.id = call.id;
          if (fn && typeof fn.name === 'string' && fn.name) entry.name = fn.name;
          if (!entry.id) entry.id = 'call_' + key + '_' + Date.now().toString(36);
          if (!entry.name) entry.name = 'tool';
          let deltaArgs = '';
          if (fn && typeof fn.arguments === 'string') deltaArgs = fn.arguments;
          else if (call && typeof call.arguments === 'string') deltaArgs = call.arguments;
          else if (fn && fn.arguments && typeof fn.arguments === 'object') { try { deltaArgs = JSON.stringify(fn.arguments); } catch { deltaArgs = '{}'; } }
          if (deltaArgs) { entry.args += deltaArgs; sawOutput = true; pending.push({ type: 'tool-call-delta', index: entry.blockIndex, id: entry.id, ...(entry.name ? { name: entry.name } : {}), argumentsDelta: deltaArgs }); }
          else if (!entry.args) { sawOutput = true; }
        };
        const handleChunk = (obj) => {
          if (!obj || typeof obj !== 'object') return;
          if (obj.error) { streamError = typeof obj.error === 'string' ? obj.error : (obj.error.message || JSON.stringify(obj.error)); return; }
          if (obj.usage && typeof obj.usage === 'object') usage = obj.usage;
          const choice = Array.isArray(obj.choices) ? obj.choices[0] : undefined;
          if (!choice) return;
          const delta = choice.delta || choice.message || {};
          if (typeof delta.reasoning_content === 'string' && delta.reasoning_content) { ensureReasoning(); reasoningText += delta.reasoning_content; sawOutput = true; pending.push({ type: 'reasoning-delta', index: reasoningIndex, text: delta.reasoning_content }); }
          if (typeof delta.reasoning === 'string' && delta.reasoning) { ensureReasoning(); reasoningText += delta.reasoning; sawOutput = true; pending.push({ type: 'reasoning-delta', index: reasoningIndex, text: delta.reasoning }); }
          let contentText = '';
          if (typeof delta.content === 'string') contentText = delta.content;
          else if (Array.isArray(delta.content)) {
            for (const part of delta.content) {
              if (typeof part === 'string') { contentText += part; continue; }
              if (!part) continue;
              if (part.type === 'thinking') {
                let thinkingText = '';
                if (typeof part.thinking === 'string') thinkingText = part.thinking;
                else if (Array.isArray(part.thinking)) for (const item of part.thinking) if (item && typeof item.text === 'string') thinkingText += item.text;
                else if (typeof part.text === 'string') thinkingText = part.text;
                if (thinkingText) { ensureReasoning(); reasoningText += thinkingText; sawOutput = true; pending.push({ type: 'reasoning-delta', index: reasoningIndex, text: thinkingText }); }
                continue;
              }
              if (typeof part.text === 'string') contentText += part.text;
            }
          }
          if (contentText) { ensureText(); textText += contentText; sawOutput = true; pending.push({ type: 'text-delta', index: textIndex, text: contentText }); }
          if (Array.isArray(delta.tool_calls)) for (const call of delta.tool_calls) addToolDelta(call && call.index, call);
          if (choice.finish_reason !== undefined && choice.finish_reason !== null) rawFinish = String(choice.finish_reason);
        };
        const contentType = String(response.headers.get('content-type') || '').toLowerCase();
        if (contentType.indexOf('text/event-stream') >= 0 && response.body) {
          const decoder = new TextDecoder();
          let buffer = '';
          let done = false;
          const processLine = (line) => {
            const clean = line.replace(/\\r$/, '');
            if (!clean.startsWith('data:')) return;
            const payload = clean.slice(5).trim();
            if (!payload) return;
            if (payload === '[DONE]') { done = true; return; }
            try { handleChunk(JSON.parse(payload)); } catch {}
          };
          for await (const part of response.body) {
            buffer += decoder.decode(part, { stream: true });
            let lineIndex = buffer.indexOf('\\n');
            while (lineIndex >= 0) {
              processLine(buffer.slice(0, lineIndex));
              buffer = buffer.slice(lineIndex + 1);
              if (done) break;
              lineIndex = buffer.indexOf('\\n');
            }
            if (pending.length > 0) { for (const chunk of pending.splice(0)) yield chunk; }
            if (done) break;
          }
          if (!done && buffer.trim()) processLine(buffer);
        } else {
          const raw = await response.text();
          let parsed = null;
          try { parsed = JSON.parse(raw); } catch {}
          if (parsed) {
            const choice = Array.isArray(parsed.choices) ? parsed.choices[0] : undefined;
            if (choice) handleChunk({ choices: [{ delta: choice.message || choice.delta || {}, finish_reason: choice.finish_reason }], usage: parsed.usage });
            else if (parsed.error) streamError = typeof parsed.error === 'string' ? parsed.error : (parsed.error.message || JSON.stringify(parsed.error));
          } else { streamError = 'unparseable provider response: ' + raw.slice(0, 200); }
        }
        for (const chunk of pending.splice(0)) yield chunk;
        if (reasoningIndex >= 0) yield { type: 'block-end', index: reasoningIndex, block: { type: 'reasoning', text: reasoningText } };
        if (textIndex >= 0) yield { type: 'block-end', index: textIndex, block: { type: 'text', text: textText } };
        for (const entry of toolCalls.values()) yield { type: 'block-end', index: entry.blockIndex, block: { type: 'tool-call', id: entry.id, name: entry.name, arguments: entry.args || '{}' } };
        if (usage && typeof usage === 'object') {
          const input = Number(usage.prompt_tokens !== undefined ? usage.prompt_tokens : (usage.input_tokens || 0)) || 0;
          const output = Number(usage.completion_tokens !== undefined ? usage.completion_tokens : (usage.output_tokens || 0)) || 0;
          const total = Number(usage.total_tokens !== undefined ? usage.total_tokens : (input + output)) || (input + output);
          const details = usage.prompt_tokens_details || usage.input_tokens_details || {};
          const cached = Number(details.cached_tokens || usage.cached_tokens || (usage.prompt_tokens_details && usage.prompt_tokens_details.cache_read_input_tokens) || 0) || 0;
          if (input || output || total) yield { type: 'usage', usage: { inputTokens: input, outputTokens: output, totalTokens: total, ...(cached > 0 ? { cacheReadTokens: cached } : {}) } };
        }
        if (streamError) { yield errorFinish('LLM_STREAM_FAILED', streamError); return; }
        if (!sawOutput && toolCalls.size === 0) { yield errorFinish('EMPTY_RESPONSE', 'model returned a completed response with no content'); return; }
        if (toolCalls.size > 0) yield { type: 'finish', reason: { kind: 'tool-calls' } };
        else if (rawFinish === 'length' || rawFinish === 'max_tokens') yield { type: 'finish', reason: { kind: 'max-tokens', ...(options.maxTokens ? { maxTokens: options.maxTokens } : {}) } };
        else yield { type: 'finish', reason: { kind: 'stop' } };
      } catch (error) {
        if (options && options.signal && options.signal.aborted) yield { type: 'finish', reason: { kind: 'aborted', failure: { code: 'ABORTED', message: error && error.message ? error.message : 'aborted' } } };
        else yield errorFinish('LLM_STREAM_FAILED', error && error.message ? error.message : error);
      }
    })();
  }
}
`;
  return esm ? body + '\nexport { PiAiAdapter };\nexport default { PiAiAdapter };\n' : '\'use strict\';\n' + body + '\nmodule.exports = { PiAiAdapter };\nmodule.exports.default = module.exports;\n';
}
const DSH_LLM_PI_AI_SHIM_ESM = buildPiAiAdapterShimSource(true);
const DSH_LLM_PI_AI_SHIM_CJS = buildPiAiAdapterShimSource(false);
const PI_AI_SHIM_ESM = `
class AssistantMessageEventStream {
  constructor() { this.queue = []; this.waiters = []; this.ended = false; }
  push(event) { if (this.ended) return; const waiter = this.waiters.shift(); if (waiter) waiter({ value: event, done: false }); else this.queue.push(event); }
  end() { if (this.ended) return; this.ended = true; while (this.waiters.length > 0) this.waiters.shift()({ value: undefined, done: true }); }
  [Symbol.asyncIterator]() {
    return { next: () => {
      if (this.queue.length > 0) return Promise.resolve({ value: this.queue.shift(), done: false });
      if (this.ended) return Promise.resolve({ value: undefined, done: true });
      return new Promise((resolve) => this.waiters.push(resolve));
    } };
  }
}
function createAssistantMessageEventStream() { return new AssistantMessageEventStream(); }
function createProvider(definition) { return Object.assign({}, definition || {}); }
function isContextOverflow(error) {
  const parts = [];
  if (error && typeof error === 'object') { if (typeof error.errorMessage === 'string') parts.push(error.errorMessage); if (typeof error.message === 'string') parts.push(error.message); if (typeof error.content === 'string') parts.push(error.content); if (Array.isArray(error.content)) for (const part of error.content) if (part && typeof part.text === 'string') parts.push(part.text); }
  else if (typeof error === 'string') parts.push(error);
  return /context (?:length|window)|maximum context|too many tokens|prompt is too long/i.test(parts.join(' '));
}
class InMemoryCredentialStore {
  constructor(initial) { this.entries = new Map(Object.entries(initial || {})); }
  async read(key) { return this.entries.get(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key)); }
  async list() { return Array.from(this.entries.entries()).map(([key, credential]) => ({ key, credential })); }
  async modify(key, credential) { this.entries.set(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key), credential); }
  async delete(key) { this.entries.delete(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key)); }
}
export { AssistantMessageEventStream, createAssistantMessageEventStream, createProvider, isContextOverflow, InMemoryCredentialStore };
export default { AssistantMessageEventStream, createAssistantMessageEventStream, createProvider, isContextOverflow, InMemoryCredentialStore };
`;
const PI_AI_SHIM_CJS = `'use strict';
class AssistantMessageEventStream {
  constructor() { this.queue = []; this.waiters = []; this.ended = false; }
  push(event) { if (this.ended) return; const waiter = this.waiters.shift(); if (waiter) waiter({ value: event, done: false }); else this.queue.push(event); }
  end() { if (this.ended) return; this.ended = true; while (this.waiters.length > 0) this.waiters.shift()({ value: undefined, done: true }); }
  [Symbol.asyncIterator]() {
    return { next: () => {
      if (this.queue.length > 0) return Promise.resolve({ value: this.queue.shift(), done: false });
      if (this.ended) return Promise.resolve({ value: undefined, done: true });
      return new Promise((resolve) => this.waiters.push(resolve));
    } };
  }
}
function createAssistantMessageEventStream() { return new AssistantMessageEventStream(); }
function createProvider(definition) { return Object.assign({}, definition || {}); }
function isContextOverflow(error) {
  const parts = [];
  if (error && typeof error === 'object') { if (typeof error.errorMessage === 'string') parts.push(error.errorMessage); if (typeof error.message === 'string') parts.push(error.message); if (typeof error.content === 'string') parts.push(error.content); if (Array.isArray(error.content)) for (const part of error.content) if (part && typeof part.text === 'string') parts.push(part.text); }
  else if (typeof error === 'string') parts.push(error);
  return /context (?:length|window)|maximum context|too many tokens|prompt is too long/i.test(parts.join(' '));
}
class InMemoryCredentialStore {
  constructor(initial) { this.entries = new Map(Object.entries(initial || {})); }
  async read(key) { return this.entries.get(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key)); }
  async list() { return Array.from(this.entries.entries()).map(([key, credential]) => ({ key, credential })); }
  async modify(key, credential) { this.entries.set(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key), credential); }
  async delete(key) { this.entries.delete(typeof key === 'string' ? key : String(key && key.key !== undefined ? key.key : key)); }
}
module.exports = { AssistantMessageEventStream, createAssistantMessageEventStream, createProvider, isContextOverflow, InMemoryCredentialStore };
module.exports.default = module.exports;
`;
function makePiAiApiShimSource(fnName, esm) {
  const body = `class S { constructor() { this.q = []; this.w = []; this.ended = false; } push(e) { if (this.ended) return; const w = this.w.shift(); if (w) w({ value: e, done: false }); else this.q.push(e); } end() { if (this.ended) return; this.ended = true; while (this.w.length > 0) this.w.shift()({ value: undefined, done: true }); } [Symbol.asyncIterator]() { return { next: () => { if (this.q.length > 0) return Promise.resolve({ value: this.q.shift(), done: false }); if (this.ended) return Promise.resolve({ value: undefined, done: true }); return new Promise((resolve) => this.w.push(resolve)); } }; } }
function ${fnName}() {
  const api = {
    stream(model, context, options) { return api.streamSimple(model, context, options); },
    streamSimple() {
      const stream = new S();
      const error = Object.assign(new Error('Eta lightweight pi-ai compat: this legacy provider route is not bridged to the native Eta LLM pipeline'), { role: 'assistant', stopReason: 'error' });
      queueMicrotask(() => { stream.push({ type: 'error', error }); stream.end(); });
      return stream;
    }
  };
  return api;
}
${esm ? `export { ${fnName} };\nexport default { ${fnName} };` : `module.exports = { ${fnName} };\nmodule.exports.default = module.exports;`}`;
  return esm ? body : `'use strict';\n${body}`;
}
const PI_AI_OPENAI_SHIM_ESM = makePiAiApiShimSource('openAICompletionsApi', true);
const PI_AI_OPENAI_SHIM_CJS = makePiAiApiShimSource('openAICompletionsApi', false);
const PI_AI_RESPONSES_SHIM_ESM = makePiAiApiShimSource('openAIResponsesApi', true);
const PI_AI_RESPONSES_SHIM_CJS = makePiAiApiShimSource('openAIResponsesApi', false);
const DSH_SKILL_FS_SHIM_ESM = `
class FileSystemSkillProvider { constructor(ctx, control, options) { this.ctx = ctx; this.control = control; if (options && typeof options === 'object') this.options = options; else if (control && typeof control === 'object' && typeof control.providerName === 'string') this.options = control; else this.options = {}; this.name = this.options.providerName || this.options.name || 'filesystem'; } async list() { return []; } async load() { return undefined; } }
export { FileSystemSkillProvider };
export default { FileSystemSkillProvider };
`;
const DSH_SKILL_FS_SHIM_CJS = `'use strict';
class FileSystemSkillProvider { constructor(ctx, control, options) { this.ctx = ctx; this.control = control; if (options && typeof options === 'object') this.options = options; else if (control && typeof control === 'object' && typeof control.providerName === 'string') this.options = control; else this.options = {}; this.name = this.options.providerName || this.options.name || 'filesystem'; } async list() { return []; } async load() { return undefined; } }
module.exports = { FileSystemSkillProvider };
module.exports.default = module.exports;
`;
const DSH_APP_BOOT_SHIM_ESM = `
async function boot(options) { return options || {}; }
function installFailLoud() {}
function resolveConfigPath(value) { return value; }
function loadEnv() { return {}; }
export { boot, installFailLoud, resolveConfigPath, loadEnv };
export default { boot, installFailLoud, resolveConfigPath, loadEnv };
`;
const DSH_APP_BOOT_SHIM_CJS = `'use strict';
async function boot(options) { return options || {}; }
function installFailLoud() {}
function resolveConfigPath(value) { return value; }
function loadEnv() { return {}; }
module.exports = { boot, installFailLoud, resolveConfigPath, loadEnv };
module.exports.default = module.exports;
`;
const DSH_EMPTY_SHIM_ESM = `export default {};`;
const DSH_EMPTY_SHIM_CJS = `'use strict'; module.exports = {}; module.exports.default = module.exports;`;
const DSH_SESSION_STORE_EXTRA_ESM = `
class Session {
  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }
  static create(id, seed, header) { return new Session(id, seed, header); }
  static fromRestore(id, seed, header) { return new Session(id, seed, header); }
  get events() { return this._events.slice(); }
  get seq() { return this._events.length; }
  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }
  deriveMessages() { return this._events.slice(); }
}
function foldSurface(session) {
  try {
    if (session && typeof session.deriveMessages === 'function') return session.deriveMessages();
    if (session && Array.isArray(session.events)) return session.events.slice();
  } catch {}
  return [];
}
function appendPluginRecord(session, record) {
  if (session && typeof session.append === 'function') {
    try { return session.append('plugin.record', record); } catch {}
  }
  return record;
}
export { Session, foldSurface, appendPluginRecord };
`;
const DSH_SESSION_STORE_EXTRA_CJS = `'use strict';
class Session {
  constructor(id, seed, header) { this.id = id || ('session-' + Date.now().toString(36)); this._events = Array.isArray(seed) ? seed.slice() : []; this.header = header || {}; }
  static create(id, seed, header) { return new Session(id, seed, header); }
  static fromRestore(id, seed, header) { return new Session(id, seed, header); }
  get events() { return this._events.slice(); }
  get seq() { return this._events.length; }
  append(type, data) { const event = { type: String(type), seq: this._events.length + 1, time: Date.now(), data }; this._events.push(event); return event; }
  deriveMessages() { return this._events.slice(); }
}
function foldSurface(session) {
  try {
    if (session && typeof session.deriveMessages === 'function') return session.deriveMessages();
    if (session && Array.isArray(session.events)) return session.events.slice();
  } catch {}
  return [];
}
function appendPluginRecord(session, record) {
  if (session && typeof session.append === 'function') {
    try { return session.append('plugin.record', record); } catch {}
  }
  return record;
}
Object.assign(module.exports, { Session, foldSurface, appendPluginRecord });
`;
const DSH_TIMEOUT_EXTRA_ESM = `
function idleWatchdog(timeoutMs, code, onIdle) {
  const controller = new AbortController();
  const id = setTimeout(() => {
    const reason = new TimeoutReason(code || 'timeout', timeoutMs);
    controller.abort(reason);
    if (typeof onIdle === 'function') { try { onIdle(reason); } catch {} }
  }, Math.max(1, Number(timeoutMs) || 1));
  return { signal: controller.signal, dispose() { clearTimeout(id); }, [Symbol.dispose]() { clearTimeout(id); } };
}
export { idleWatchdog };
`;
const DSH_TIMEOUT_EXTRA_CJS = `'use strict';
function idleWatchdog(timeoutMs, code, onIdle) {
  const controller = new AbortController();
  const id = setTimeout(() => {
    const reason = new TimeoutReason(code || 'timeout', timeoutMs);
    controller.abort(reason);
    if (typeof onIdle === 'function') { try { onIdle(reason); } catch {} }
  }, Math.max(1, Number(timeoutMs) || 1));
  return { signal: controller.signal, dispose() { clearTimeout(id); }, [Symbol.dispose]() { clearTimeout(id); } };
}
module.exports.idleWatchdog = idleWatchdog;
`;
const DSH_COMPACT_EXTRA_ESM = `
function CompactionId(value) { return value === undefined || value === null ? '' : String(value); }
function compactCheckpointSource(value) { return value && (value.source || value.checkpointSource) || value || undefined; }
function toolPairingBalancedBefore() { return true; }
function toolPairingBalancedAfter() { return true; }
export { CompactionId, compactCheckpointSource, toolPairingBalancedBefore, toolPairingBalancedAfter };
`;
const DSH_COMPACT_EXTRA_CJS = `'use strict';
function CompactionId(value) { return value === undefined || value === null ? '' : String(value); }
function compactCheckpointSource(value) { return value && (value.source || value.checkpointSource) || value || undefined; }
function toolPairingBalancedBefore() { return true; }
function toolPairingBalancedAfter() { return true; }
Object.assign(module.exports, { CompactionId, compactCheckpointSource, toolPairingBalancedBefore, toolPairingBalancedAfter });
`;
const DSH_LLM_EXTRA_ESM = `
function resolveImageAttachmentAccess(attachment, options) { return Object.assign({ allowed: true, readable: true, mode: 'inline' }, options || {}, attachment && typeof attachment === 'object' ? {} : {}); }
function requestImageHandleText(handle) { return handle && typeof handle === 'object' ? (handle.text || handle.label || handle.name || '') : String(handle || ''); }
function projectOffloadedImages(content) { return content === undefined ? [] : content; }
function uniqueRequestImageRefs(content) {
  const out = []; const seen = new Set();
  const visit = (value) => {
    if (!value) return;
    if (Array.isArray(value)) { for (const item of value) visit(item); return; }
    if (typeof value !== 'object') return;
    const ref = value.attachmentId !== undefined ? value.attachmentId : (value.id !== undefined ? value.id : (value.ref !== undefined ? value.ref : undefined));
    if (ref !== undefined && (value.type === undefined || value.type === 'image' || value.type === 'image_ref' || value.type === 'file_ref' || value.type === 'attachment')) {
      const key = typeof ref === 'string' || typeof ref === 'number' ? String(ref) : JSON.stringify(ref);
      if (key && !seen.has(key)) { seen.add(key); out.push(value); }
    }
    if (value.content !== undefined) visit(value.content);
  };
  visit(content);
  return out;
}
export { resolveImageAttachmentAccess, requestImageHandleText, projectOffloadedImages, uniqueRequestImageRefs };
`;
const DSH_LLM_EXTRA_CJS = `'use strict';
function resolveImageAttachmentAccess(attachment, options) { return Object.assign({ allowed: true, readable: true, mode: 'inline' }, options || {}); }
function requestImageHandleText(handle) { return handle && typeof handle === 'object' ? (handle.text || handle.label || handle.name || '') : String(handle || ''); }
function projectOffloadedImages(content) { return content === undefined ? [] : content; }
function uniqueRequestImageRefs(content) {
  const out = []; const seen = new Set();
  const visit = (value) => {
    if (!value) return;
    if (Array.isArray(value)) { for (const item of value) visit(item); return; }
    if (typeof value !== 'object') return;
    const ref = value.attachmentId !== undefined ? value.attachmentId : (value.id !== undefined ? value.id : (value.ref !== undefined ? value.ref : undefined));
    if (ref !== undefined && (value.type === undefined || value.type === 'image' || value.type === 'image_ref' || value.type === 'file_ref' || value.type === 'attachment')) {
      const key = typeof ref === 'string' || typeof ref === 'number' ? String(ref) : JSON.stringify(ref);
      if (key && !seen.has(key)) { seen.add(key); out.push(value); }
    }
    if (value.content !== undefined) visit(value.content);
  };
  visit(content);
  return out;
}
Object.assign(module.exports, { resolveImageAttachmentAccess, requestImageHandleText, projectOffloadedImages, uniqueRequestImageRefs });
`;
const DSH_TYPERT_EXTRA_ESM = `
class Remote { constructor(target, options) { this.target = target; this.options = options || {}; } invoke() { return Promise.reject(new RemoteError('remote is unavailable in the sidecar', 'REMOTE_UNAVAILABLE')); } }
export { Remote };
`;
const DSH_TYPERT_EXTRA_CJS = `'use strict';
class Remote { constructor(target, options) { this.target = target; this.options = options || {}; } invoke() { return Promise.reject(new RemoteError('remote is unavailable in the sidecar', 'REMOTE_UNAVAILABLE')); } }
module.exports.Remote = Remote;
`;
const DSH_SETTINGS_EXTRA_ESM = `
class Config { constructor(value) { if (value && typeof value === 'object') Object.assign(this, value); } }
function x(value) { return value; }
export { Config, x };
`;
const DSH_SETTINGS_EXTRA_CJS = `'use strict';
class Config { constructor(value) { if (value && typeof value === 'object') Object.assign(this, value); } }
function x(value) { return value; }
Object.assign(module.exports, { Config, x });
`;

const DSH_SUBPROCESS_SHIM_ESM = `
const SENSITIVE_ENV_PATTERN = /KEY|PASSWORD|SECRET|TOKEN/i;
const DSH_ENV_PREFIX = 'DSH_';
function scrubbedParentEnv() {
  const env = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && !SENSITIVE_ENV_PATTERN.test(key) && !key.toUpperCase().startsWith(DSH_ENV_PREFIX)) env[key] = value;
  }
  return env;
}
class SubprocessRuntime {}
export { SENSITIVE_ENV_PATTERN, DSH_ENV_PREFIX, scrubbedParentEnv, SubprocessRuntime };
export default SubprocessRuntime;
`;
const DSH_SUBPROCESS_SHIM_CJS = `'use strict';
const SENSITIVE_ENV_PATTERN = /KEY|PASSWORD|SECRET|TOKEN/i;
const DSH_ENV_PREFIX = 'DSH_';
function scrubbedParentEnv() {
  const env = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && !SENSITIVE_ENV_PATTERN.test(key) && !key.toUpperCase().startsWith(DSH_ENV_PREFIX)) env[key] = value;
  }
  return env;
}
class SubprocessRuntime {}
module.exports = { SENSITIVE_ENV_PATTERN, DSH_ENV_PREFIX, scrubbedParentEnv, SubprocessRuntime };
module.exports.default = SubprocessRuntime;
`;
const DSH_LAUNCH_ENV_SHIM_ESM = `
const DSH_LAUNCH_ENVIRONMENT_KEY = 'launchEnvironment';
const ORDER = ['process', 'project-env', 'user-env'];
function createLaunchEnvironmentSnapshot(layers) {
  const map = new Map();
  for (const layer of Array.isArray(layers) ? layers : []) {
    if (!layer || typeof layer !== 'object') continue;
    map.set(layer.source, { path: layer.path, values: new Map(Object.entries(layer.values || {})) });
  }
  function getFrom(name, sources) {
    for (const source of ORDER) {
      if (Array.isArray(sources) && !sources.includes(source)) continue;
      const layer = map.get(source);
      if (!layer) continue;
      const value = layer.values.get(name);
      if (value === undefined) continue;
      const entry = { value, source };
      if (layer.path !== undefined) entry.path = layer.path;
      return entry;
    }
    return undefined;
  }
  return { get(name) { return getFrom(name, ORDER); }, getFrom };
}
function launchEnvironmentOf(ctx) {
  try {
    const snap = ctx && typeof ctx.get === 'function' ? ctx.get(DSH_LAUNCH_ENVIRONMENT_KEY) : ctx && ctx[DSH_LAUNCH_ENVIRONMENT_KEY];
    if (snap && typeof snap.get === 'function') return snap;
  } catch {}
  return createLaunchEnvironmentSnapshot([{ source: 'process', values: process.env }]);
}
function launchedThroughSsh(environment) {
  if (!environment || typeof environment.getFrom !== 'function') return false;
  return ['SSH_CONNECTION', 'SSH_TTY'].some((name) => {
    const entry = environment.getFrom(name, ['process']);
    return !!(entry && entry.value !== undefined && entry.value !== '');
  });
}
export { DSH_LAUNCH_ENVIRONMENT_KEY, createLaunchEnvironmentSnapshot, launchEnvironmentOf, launchedThroughSsh };
export default { DSH_LAUNCH_ENVIRONMENT_KEY, createLaunchEnvironmentSnapshot, launchEnvironmentOf, launchedThroughSsh };
`;
const DSH_LAUNCH_ENV_SHIM_CJS = `'use strict';
const DSH_LAUNCH_ENVIRONMENT_KEY = 'launchEnvironment';
const ORDER = ['process', 'project-env', 'user-env'];
function createLaunchEnvironmentSnapshot(layers) {
  const map = new Map();
  for (const layer of Array.isArray(layers) ? layers : []) {
    if (!layer || typeof layer !== 'object') continue;
    map.set(layer.source, { path: layer.path, values: new Map(Object.entries(layer.values || {})) });
  }
  function getFrom(name, sources) {
    for (const source of ORDER) {
      if (Array.isArray(sources) && !sources.includes(source)) continue;
      const layer = map.get(source);
      if (!layer) continue;
      const value = layer.values.get(name);
      if (value === undefined) continue;
      const entry = { value, source };
      if (layer.path !== undefined) entry.path = layer.path;
      return entry;
    }
    return undefined;
  }
  return { get(name) { return getFrom(name, ORDER); }, getFrom };
}
function launchEnvironmentOf(ctx) {
  try {
    const snap = ctx && typeof ctx.get === 'function' ? ctx.get(DSH_LAUNCH_ENVIRONMENT_KEY) : ctx && ctx[DSH_LAUNCH_ENVIRONMENT_KEY];
    if (snap && typeof snap.get === 'function') return snap;
  } catch {}
  return createLaunchEnvironmentSnapshot([{ source: 'process', values: process.env }]);
}
function launchedThroughSsh(environment) {
  if (!environment || typeof environment.getFrom !== 'function') return false;
  return ['SSH_CONNECTION', 'SSH_TTY'].some((name) => {
    const entry = environment.getFrom(name, ['process']);
    return !!(entry && entry.value !== undefined && entry.value !== '');
  });
}
module.exports = { DSH_LAUNCH_ENVIRONMENT_KEY, createLaunchEnvironmentSnapshot, launchEnvironmentOf, launchedThroughSsh };
module.exports.default = module.exports;
`;
const DSH_HOME_PATHS_SHIM_ESM = `
import os from 'node:os';
import path from 'node:path';
const DSH_HOME_DIR_NAME = '.dsh';
const DEFAULT_DSH_HOME_DISPLAY = '~/.dsh';
const DSH_HOME_ENV = 'DSH_HOME';
const AGENTS_HOME_DIR_NAME = '.agents';
const DEFAULT_AGENTS_HOME_DISPLAY = '~/.agents';
const AGENTS_HOME_ENV = 'DSH_AGENTS_HOME';
function defaultDshHome() { return path.join(os.homedir(), DSH_HOME_DIR_NAME); }
function defaultAgentsHome() { return path.join(os.homedir(), AGENTS_HOME_DIR_NAME); }
function expandHomePath(value) {
  if (value === '~') return os.homedir();
  if (typeof value === 'string' && (value.startsWith('~/') || value.startsWith('~\\\\'))) return path.join(os.homedir(), value.slice(2));
  return value;
}
function resolveRoot(configured, env, envName, fallback) {
  const fromEnv = env && env[envName];
  const selected = configured !== undefined ? configured : (typeof fromEnv === 'string' && fromEnv.trim() ? fromEnv : fallback());
  return path.resolve(expandHomePath(selected));
}
function resolveDshHome(configured, env) { return resolveRoot(configured, env || process.env, DSH_HOME_ENV, defaultDshHome); }
function resolveAgentsHome(configured, env) { return resolveRoot(configured, env || process.env, AGENTS_HOME_ENV, defaultAgentsHome); }
function dshHomePath(...segments) { return path.join(resolveDshHome(), ...segments); }
function dshCachePath(optionsOrSegment, ...segments) {
  let home = resolveDshHome();
  let parts = segments;
  if (typeof optionsOrSegment === 'string') parts = [optionsOrSegment, ...segments];
  else if (optionsOrSegment && typeof optionsOrSegment === 'object') {
    if (optionsOrSegment.dshHome) home = path.resolve(expandHomePath(optionsOrSegment.dshHome));
  }
  return path.join(home, 'cache', ...parts);
}
function dshPath(location, ...segments) {
  const base = typeof location === 'string' ? { category: location } : (location || {});
  const home = base.dshHome ? path.resolve(expandHomePath(base.dshHome)) : resolveDshHome();
  const category = base.category || 'data';
  const table = { config: 'config', data: 'data', state: 'state', cache: 'cache', backup: 'backup' };
  return path.join(home, table[category] || category, ...segments);
}
async function canonicalizeWatchPath(value) { return path.resolve(String(value || '.')); }
function dshHomeDisplay(resolvedHome) { return path.resolve(resolvedHome || defaultDshHome()) === path.resolve(defaultDshHome()) ? DEFAULT_DSH_HOME_DISPLAY : '$DSH_HOME'; }
function agentsHomeDisplay(resolvedHome) { return path.resolve(resolvedHome || defaultAgentsHome()) === path.resolve(defaultAgentsHome()) ? DEFAULT_AGENTS_HOME_DISPLAY : '$DSH_AGENTS_HOME'; }
export { DSH_HOME_DIR_NAME, DEFAULT_DSH_HOME_DISPLAY, DSH_HOME_ENV, AGENTS_HOME_DIR_NAME, DEFAULT_AGENTS_HOME_DISPLAY, AGENTS_HOME_ENV, defaultDshHome, defaultAgentsHome, expandHomePath, resolveDshHome, resolveAgentsHome, dshHomePath, dshCachePath, dshPath, canonicalizeWatchPath, dshHomeDisplay, agentsHomeDisplay };
export default { resolveDshHome, resolveAgentsHome, defaultDshHome, defaultAgentsHome, expandHomePath };
`;
const DSH_HOME_PATHS_SHIM_CJS = `'use strict';
const os = require('node:os');
const path = require('node:path');
const DSH_HOME_DIR_NAME = '.dsh';
const DEFAULT_DSH_HOME_DISPLAY = '~/.dsh';
const DSH_HOME_ENV = 'DSH_HOME';
const AGENTS_HOME_DIR_NAME = '.agents';
const DEFAULT_AGENTS_HOME_DISPLAY = '~/.agents';
const AGENTS_HOME_ENV = 'DSH_AGENTS_HOME';
function defaultDshHome() { return path.join(os.homedir(), DSH_HOME_DIR_NAME); }
function defaultAgentsHome() { return path.join(os.homedir(), AGENTS_HOME_DIR_NAME); }
function expandHomePath(value) {
  if (value === '~') return os.homedir();
  if (typeof value === 'string' && (value.startsWith('~/') || value.startsWith('~\\\\'))) return path.join(os.homedir(), value.slice(2));
  return value;
}
function resolveRoot(configured, env, envName, fallback) {
  const fromEnv = env && env[envName];
  const selected = configured !== undefined ? configured : (typeof fromEnv === 'string' && fromEnv.trim() ? fromEnv : fallback());
  return path.resolve(expandHomePath(selected));
}
function resolveDshHome(configured, env) { return resolveRoot(configured, env || process.env, DSH_HOME_ENV, defaultDshHome); }
function resolveAgentsHome(configured, env) { return resolveRoot(configured, env || process.env, AGENTS_HOME_ENV, defaultAgentsHome); }
function dshHomePath(...segments) { return path.join(resolveDshHome(), ...segments); }
function dshCachePath(optionsOrSegment, ...segments) {
  let home = resolveDshHome();
  let parts = segments;
  if (typeof optionsOrSegment === 'string') parts = [optionsOrSegment, ...segments];
  else if (optionsOrSegment && typeof optionsOrSegment === 'object' && optionsOrSegment.dshHome) home = path.resolve(expandHomePath(optionsOrSegment.dshHome));
  return path.join(home, 'cache', ...parts);
}
function dshPath(location, ...segments) {
  const base = typeof location === 'string' ? { category: location } : (location || {});
  const home = base.dshHome ? path.resolve(expandHomePath(base.dshHome)) : resolveDshHome();
  const category = base.category || 'data';
  return path.join(home, category, ...segments);
}
async function canonicalizeWatchPath(value) { return path.resolve(String(value || '.')); }
function dshHomeDisplay(resolvedHome) { return path.resolve(resolvedHome || defaultDshHome()) === path.resolve(defaultDshHome()) ? DEFAULT_DSH_HOME_DISPLAY : '$DSH_HOME'; }
function agentsHomeDisplay(resolvedHome) { return path.resolve(resolvedHome || defaultAgentsHome()) === path.resolve(defaultAgentsHome()) ? DEFAULT_AGENTS_HOME_DISPLAY : '$DSH_AGENTS_HOME'; }
module.exports = { DSH_HOME_DIR_NAME, DEFAULT_DSH_HOME_DISPLAY, DSH_HOME_ENV, AGENTS_HOME_DIR_NAME, DEFAULT_AGENTS_HOME_DISPLAY, AGENTS_HOME_ENV, defaultDshHome, defaultAgentsHome, expandHomePath, resolveDshHome, resolveAgentsHome, dshHomePath, dshCachePath, dshPath, canonicalizeWatchPath, dshHomeDisplay, agentsHomeDisplay };
module.exports.default = module.exports;
`;
const DSH_ATOMIC_WRITE_SHIM_ESM = `
import { randomBytes } from 'node:crypto';
import { mkdir, rename, rm, writeFile } from 'node:fs/promises';
import path from 'node:path';
class FileLockError extends Error {
  constructor(lockPath, message) { super(message || 'file lock timeout: ' + lockPath); this.name = 'FileLockError'; this.code = 'FILE_LOCK_TIMEOUT'; this.lockPath = lockPath; }
}
async function writeFileAtomic(filename, content, options) {
  await mkdir(path.dirname(filename), { recursive: true, mode: options && options.dirMode });
  const temp = filename + '.' + randomBytes(6).toString('hex') + '.tmp';
  try {
    await writeFile(temp, content, { mode: options && options.mode !== undefined ? options.mode : 0o600, flag: 'wx' });
    await rename(temp, filename);
  } catch (error) {
    await rm(temp, { force: true });
    throw error;
  }
}
async function withFileLock(filename, operation, options) {
  const lockPath = filename + '.lock';
  const waitMs = options && typeof options.waitMs === 'number' ? options.waitMs : 5000;
  const deadline = Date.now() + waitMs;
  let acquired = false;
  while (!acquired) {
    try {
      await writeFile(lockPath, String(process.pid) + '\\n', { mode: 0o600, flag: 'wx' });
      acquired = true;
    } catch (error) {
      if (error && error.code !== 'EEXIST') throw error;
      if (Date.now() >= deadline) throw new FileLockError(lockPath);
      await new Promise((resolve) => setTimeout(resolve, 25));
    }
  }
  try { return await operation(); } finally { await rm(lockPath, { force: true }); }
}
export { FileLockError, writeFileAtomic, withFileLock };
export default { FileLockError, writeFileAtomic, withFileLock };
`;
const DSH_ATOMIC_WRITE_SHIM_CJS = `'use strict';
const crypto = require('node:crypto');
const fsp = require('node:fs/promises');
const path = require('node:path');
class FileLockError extends Error {
  constructor(lockPath, message) { super(message || 'file lock timeout: ' + lockPath); this.name = 'FileLockError'; this.code = 'FILE_LOCK_TIMEOUT'; this.lockPath = lockPath; }
}
async function writeFileAtomic(filename, content, options) {
  await fsp.mkdir(path.dirname(filename), { recursive: true, mode: options && options.dirMode });
  const temp = filename + '.' + crypto.randomBytes(6).toString('hex') + '.tmp';
  try {
    await fsp.writeFile(temp, content, { mode: options && options.mode !== undefined ? options.mode : 0o600, flag: 'wx' });
    await fsp.rename(temp, filename);
  } catch (error) {
    await fsp.rm(temp, { force: true });
    throw error;
  }
}
async function withFileLock(filename, operation, options) {
  const lockPath = filename + '.lock';
  const waitMs = options && typeof options.waitMs === 'number' ? options.waitMs : 5000;
  const deadline = Date.now() + waitMs;
  let acquired = false;
  while (!acquired) {
    try { await fsp.writeFile(lockPath, String(process.pid) + '\\n', { mode: 0o600, flag: 'wx' }); acquired = true; }
    catch (error) {
      if (error && error.code !== 'EEXIST') throw error;
      if (Date.now() >= deadline) throw new FileLockError(lockPath);
      await new Promise((resolve) => setTimeout(resolve, 25));
    }
  }
  try { return await operation(); } finally { await fsp.rm(lockPath, { force: true }); }
}
module.exports = { FileLockError, writeFileAtomic, withFileLock };
module.exports.default = module.exports;
`;
const DSH_HTTP_PROXY_SHIM_ESM = `
const LOOPBACK_NO_PROXY = ['localhost', '127.0.0.1', '::1', '[::1]'];
const POLICY_ENV_NAMES = { httpProxy: ['http_proxy', 'HTTP_PROXY'], httpsProxy: ['https_proxy', 'HTTPS_PROXY'], noProxy: ['no_proxy', 'NO_PROXY'] };
const PROXY_ENV_NAMES = ['http_proxy', 'HTTP_PROXY', 'https_proxy', 'HTTPS_PROXY', 'no_proxy', 'NO_PROXY', 'all_proxy', 'ALL_PROXY'];
const DIRECT_POLICY = { noProxy: '', source: 'none' };
function envGet(env, name) { if (!env) return undefined; if (typeof env.get === 'function') return env.get(name); return env[name] !== undefined ? { value: env[name] } : undefined; }
function resolveProxyPolicy(env) {
  const http = envGet(env, 'http_proxy') || envGet(env, 'HTTP_PROXY');
  const https = envGet(env, 'https_proxy') || envGet(env, 'HTTPS_PROXY');
  const no = envGet(env, 'no_proxy') || envGet(env, 'NO_PROXY');
  const policy = { noProxy: no && no.value ? no.value : '', source: http || https ? 'env' : 'none' };
  if (http && /^https?:\\/\\//i.test(http.value)) policy.httpProxy = http.value;
  if (https && /^https?:\\/\\//i.test(https.value)) policy.httpsProxy = https.value;
  return { policy, diagnostics: [] };
}
function isSupportedProxyUrl(value) { return typeof value === 'string' && /^https?:\\/\\//i.test(value); }
function isLoopbackHost(hostname) { return ['localhost', '127.0.0.1', '::1', '[::1]'].includes(String(hostname || '').toLowerCase()); }
function bypassesProxy(noProxy, url) { if (!noProxy) return false; const host = url && url.hostname ? url.hostname.toLowerCase() : ''; return String(noProxy).split(',').some((item) => { const p = item.trim().toLowerCase(); return p && (host === p || host.endsWith('.' + p.replace(/^\\./, ''))); }); }
function proxyForUrl(policy, url) { if (!policy || policy.source !== 'env' || !url) return undefined; if (isLoopbackHost(url.hostname) || bypassesProxy(policy.noProxy, url)) return undefined; return url.protocol === 'https:' ? (policy.httpsProxy || policy.httpProxy) : policy.httpProxy; }
function proxyRouteFor(url) { const result = resolveProxyPolicy((name) => process.env[name] !== undefined ? { value: process.env[name] } : undefined); return { policy: result.policy, proxy: proxyForUrl(result.policy, url), diagnostics: result.diagnostics }; }
function proxyEnvironmentForChild() { const out = {}; for (const name of PROXY_ENV_NAMES) out[name] = process.env[name]; return out; }
function clearedProxyEnv() { const out = {}; for (const name of PROXY_ENV_NAMES) out[name] = undefined; return out; }
async function installProxyFromEnvironment() { return undefined; }
async function createRouteDispatcher() { return { close: async () => {} }; }
export { LOOPBACK_NO_PROXY, POLICY_ENV_NAMES, PROXY_ENV_NAMES, DIRECT_POLICY, resolveProxyPolicy, isSupportedProxyUrl, isLoopbackHost, bypassesProxy, proxyForUrl, proxyRouteFor, proxyEnvironmentForChild, clearedProxyEnv, installProxyFromEnvironment, createRouteDispatcher };
export default { resolveProxyPolicy, proxyForUrl, proxyRouteFor, proxyEnvironmentForChild, clearedProxyEnv, installProxyFromEnvironment, createRouteDispatcher };
`;
const DSH_HTTP_PROXY_SHIM_CJS = `'use strict';
const LOOPBACK_NO_PROXY = ['localhost', '127.0.0.1', '::1', '[::1]'];
const POLICY_ENV_NAMES = { httpProxy: ['http_proxy', 'HTTP_PROXY'], httpsProxy: ['https_proxy', 'HTTPS_PROXY'], noProxy: ['no_proxy', 'NO_PROXY'] };
const PROXY_ENV_NAMES = ['http_proxy', 'HTTP_PROXY', 'https_proxy', 'HTTPS_PROXY', 'no_proxy', 'NO_PROXY', 'all_proxy', 'ALL_PROXY'];
const DIRECT_POLICY = { noProxy: '', source: 'none' };
function envGet(env, name) { if (!env) return undefined; if (typeof env.get === 'function') return env.get(name); return env[name] !== undefined ? { value: env[name] } : undefined; }
function resolveProxyPolicy(env) {
  const http = envGet(env, 'http_proxy') || envGet(env, 'HTTP_PROXY');
  const https = envGet(env, 'https_proxy') || envGet(env, 'HTTPS_PROXY');
  const no = envGet(env, 'no_proxy') || envGet(env, 'NO_PROXY');
  const policy = { noProxy: no && no.value ? no.value : '', source: http || https ? 'env' : 'none' };
  if (http && /^https?:\\/\\//i.test(http.value)) policy.httpProxy = http.value;
  if (https && /^https?:\\/\\//i.test(https.value)) policy.httpsProxy = https.value;
  return { policy, diagnostics: [] };
}
function isSupportedProxyUrl(value) { return typeof value === 'string' && /^https?:\\/\\//i.test(value); }
function isLoopbackHost(hostname) { return ['localhost', '127.0.0.1', '::1', '[::1]'].includes(String(hostname || '').toLowerCase()); }
function bypassesProxy(noProxy, url) { if (!noProxy) return false; const host = url && url.hostname ? url.hostname.toLowerCase() : ''; return String(noProxy).split(',').some((item) => { const p = item.trim().toLowerCase(); return p && (host === p || host.endsWith('.' + p.replace(/^\\./, ''))); }); }
function proxyForUrl(policy, url) { if (!policy || policy.source !== 'env' || !url) return undefined; if (isLoopbackHost(url.hostname) || bypassesProxy(policy.noProxy, url)) return undefined; return url.protocol === 'https:' ? (policy.httpsProxy || policy.httpProxy) : policy.httpProxy; }
function proxyRouteFor(url) { const result = resolveProxyPolicy((name) => process.env[name] !== undefined ? { value: process.env[name] } : undefined); return { policy: result.policy, proxy: proxyForUrl(result.policy, url), diagnostics: result.diagnostics }; }
function proxyEnvironmentForChild() { const out = {}; for (const name of PROXY_ENV_NAMES) out[name] = process.env[name]; return out; }
function clearedProxyEnv() { const out = {}; for (const name of PROXY_ENV_NAMES) out[name] = undefined; return out; }
async function installProxyFromEnvironment() { return undefined; }
async function createRouteDispatcher() { return { close: async () => {} }; }
module.exports = { LOOPBACK_NO_PROXY, POLICY_ENV_NAMES, PROXY_ENV_NAMES, DIRECT_POLICY, resolveProxyPolicy, isSupportedProxyUrl, isLoopbackHost, bypassesProxy, proxyForUrl, proxyRouteFor, proxyEnvironmentForChild, clearedProxyEnv, installProxyFromEnvironment, createRouteDispatcher };
module.exports.default = module.exports;
`;
const DSH_SESSION_TITLE_SHIM_ESM = `
function cleanTitleText(input) {
  return String(input == null ? '' : input).replace(/[\\u0000-\\u001f\\u007f]+/g, ' ').replace(/\\s+/g, ' ').trim();
}
function truncateTitleUtf8(input, maxBytes) {
  const text = String(input == null ? '' : input);
  const limit = Math.max(1, Number(maxBytes) || 64);
  let out = '';
  let bytes = 0;
  for (const ch of text) {
    const size = Buffer.byteLength(ch, 'utf8');
    if (bytes + size > limit) break;
    out += ch; bytes += size;
  }
  return out;
}
function normalizeSessionTitle(input, maxBytes) { return truncateTitleUtf8(cleanTitleText(input), maxBytes).trimEnd(); }
function fallbackSessionTitle(input, maxWords, maxBytes) {
  const words = cleanTitleText(input).split(' ').filter(Boolean).slice(0, Math.max(1, Number(maxWords) || 8));
  return truncateTitleUtf8(words.join(' '), maxBytes).trimEnd();
}
export { normalizeSessionTitle, fallbackSessionTitle, truncateTitleUtf8 };
export default { normalizeSessionTitle, fallbackSessionTitle, truncateTitleUtf8 };
`;
const DSH_SESSION_TITLE_SHIM_CJS = `'use strict';
function cleanTitleText(input) { return String(input == null ? '' : input).replace(/[\\u0000-\\u001f\\u007f]+/g, ' ').replace(/\\s+/g, ' ').trim(); }
function truncateTitleUtf8(input, maxBytes) { const text = String(input == null ? '' : input); const limit = Math.max(1, Number(maxBytes) || 64); let out = ''; let bytes = 0; for (const ch of text) { const size = Buffer.byteLength(ch, 'utf8'); if (bytes + size > limit) break; out += ch; bytes += size; } return out; }
function normalizeSessionTitle(input, maxBytes) { return truncateTitleUtf8(cleanTitleText(input), maxBytes).trimEnd(); }
function fallbackSessionTitle(input, maxWords, maxBytes) { const words = cleanTitleText(input).split(' ').filter(Boolean).slice(0, Math.max(1, Number(maxWords) || 8)); return truncateTitleUtf8(words.join(' '), maxBytes).trimEnd(); }
module.exports = { normalizeSessionTitle, fallbackSessionTitle, truncateTitleUtf8 };
module.exports.default = module.exports;
`;
const DSH_MCP_CLIENT_SHIM_ESM = `
class McpLocalError extends Error { constructor(message, code) { super(message || 'MCP error'); this.name = 'McpLocalError'; this.code = code || 'MCP_ERROR'; } }
class McpToolError extends Error { constructor(message, code) { super(message || 'MCP tool error'); this.name = 'McpToolError'; this.code = code || 'MCP_TOOL_ERROR'; } }
function createMcpToolDefinition(ctx, options) {
  const opts = options || {};
  const rawName = opts.rawName || opts.name || 'mcp_tool';
  return {
    name: opts.name || rawName,
    description: opts.description || '',
    parameters: opts.inputSchema || opts.parameters || { type: 'object', properties: {} },
    async execute(args, exec) {
      if (typeof opts.rawResult === 'function') return await opts.rawResult(args, exec);
      if (typeof opts.call === 'function') return await opts.call(args, exec);
      if (typeof opts.execute === 'function') return await opts.execute(args, exec);
      throw new McpToolError('MCP client is not connected in Eta sidecar', 'MCP_NOT_CONNECTED');
    },
    projectContent() { return undefined; },
  };
}
class McpClientHost { constructor() { this.servers = new Map(); } }
export { McpLocalError, McpToolError, createMcpToolDefinition, McpClientHost };
export const name = 'mcp-client';
export const inject = ['tools'];
export async function apply() {}
export default { name, inject, apply, createMcpToolDefinition, McpClientHost };
`;
const DSH_MCP_CLIENT_SHIM_CJS = `'use strict';
class McpLocalError extends Error { constructor(message, code) { super(message || 'MCP error'); this.name = 'McpLocalError'; this.code = code || 'MCP_ERROR'; } }
class McpToolError extends Error { constructor(message, code) { super(message || 'MCP tool error'); this.name = 'McpToolError'; this.code = code || 'MCP_TOOL_ERROR'; } }
function createMcpToolDefinition(ctx, options) {
  const opts = options || {};
  const rawName = opts.rawName || opts.name || 'mcp_tool';
  return {
    name: opts.name || rawName,
    description: opts.description || '',
    parameters: opts.inputSchema || opts.parameters || { type: 'object', properties: {} },
    async execute(args, exec) {
      if (typeof opts.rawResult === 'function') return await opts.rawResult(args, exec);
      if (typeof opts.call === 'function') return await opts.call(args, exec);
      if (typeof opts.execute === 'function') return await opts.execute(args, exec);
      throw new McpToolError('MCP client is not connected in Eta sidecar', 'MCP_NOT_CONNECTED');
    },
    projectContent() { return undefined; },
  };
}
class McpClientHost { constructor() { this.servers = new Map(); } }
module.exports = { McpLocalError, McpToolError, createMcpToolDefinition, McpClientHost, name: 'mcp-client', inject: ['tools'], apply: async function apply() {} };
module.exports.default = module.exports;
`;
const COSMOKIT_SHIM_ESM = `
const VOLATILE = Symbol.for('cosmokit.volatile');
function noop() {}
function isNullable(v) { return v === null || v === undefined; }
function isNonNullable(v) { return !isNullable(v); }
function isPlainObject(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }
function filterKeys(object, filter) { return Object.fromEntries(Object.entries(object || {}).filter(([key, value]) => filter(key, value))); }
function mapValues(object, transform) { return Object.fromEntries(Object.entries(object || {}).map(([key, value]) => [key, transform(value, key)])); }
function pick(source, keys, forced) { if (!keys) return { ...(source || {}) }; const out = {}; for (const key of keys) if (forced || source[key] !== undefined) out[key] = source[key]; return out; }
function omit(source, keys) { const out = { ...(source || {}) }; for (const key of keys || []) delete out[key]; return out; }
function defineProperty(object, key, value) { return Object.defineProperty(object, key, { writable: true, value, enumerable: false }); }
function contain(a, b) { return b.every((item) => a.includes(item)); }
function intersection(a, b) { return a.filter((item) => b.includes(item)); }
function difference(a, b) { return a.filter((item) => !b.includes(item)); }
function union(a, b) { return Array.from(new Set([...a, ...b])); }
function deduplicate(array, key) { const seen = new Set(); return array.filter((item) => { const k = key ? key(item) : item; if (seen.has(k)) return false; seen.add(k); return true; }); }
function makeArray(value) { return Array.isArray(value) ? value : (value === undefined || value === null ? [] : [value]); }
function is(a, b) { return Object.is(a, b); }
function clone(value) { try { return structuredClone(value); } catch { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } } }
function deepEqual(a, b) { if (Object.is(a, b)) return true; try { return JSON.stringify(a) === JSON.stringify(b); } catch { return false; } }
function createVolatile(value) { let current = value; const ref = { get() { return current; } }; ref[VOLATILE] = true; ref[Symbol.for('cosmokit.volatile.write')] = (next) => { current = next; }; return Object.freeze(ref); }
function isVolatile(value) { return !!(value && typeof value === 'object' && value[VOLATILE]); }
function updateVolatile(target, key, value) { if (target && typeof target === 'object') target[key] = value; return target; }
function volatileEntries(object) { const out = []; const visit = (value, p) => { if (isVolatile(value)) { out.push({ path: p, ref: value }); return; } if (!value || typeof value !== 'object') return; for (const [k, child] of Object.entries(value)) visit(child, [...p, k]); }; visit(object, []); return out; }
function sanitize(value) { return String(value == null ? '' : value).replace(/[^A-Za-z0-9_.-]/g, '_'); }
function camelize(s) { return String(s || '').replace(/[-_\\s]+(.)?/g, (_, c) => c ? c.toUpperCase() : ''); }
function hyphenate(s) { return String(s || '').replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase(); }
function capitalize(s) { const t = String(s || ''); return t ? t[0].toUpperCase() + t.slice(1) : t; }
function uncapitalize(s) { const t = String(s || ''); return t ? t[0].toLowerCase() + t.slice(1) : t; }
function paramCase(s) { return hyphenate(String(s || '').replace(/[_\\s]+/g, '-')); }
function snakeCase(s) { return hyphenate(s).replace(/-/g, '_'); }
function clone2(v) { return clone(v); }
export { noop, isNullable, isNonNullable, isPlainObject, filterKeys, mapValues, mapValues as valueMap, pick, omit, defineProperty, contain, intersection, difference, union, deduplicate, makeArray, is, clone, deepEqual, createVolatile, isVolatile, updateVolatile, volatileEntries, sanitize, camelize, camelize as camelCase, hyphenate, capitalize, uncapitalize, paramCase, snakeCase };
export default { isVolatile, createVolatile };
`;
const COSMOKIT_SHIM_CJS = `'use strict';
const VOLATILE = Symbol.for('cosmokit.volatile');
function noop() {}
function isNullable(v) { return v === null || v === undefined; }
function isNonNullable(v) { return !isNullable(v); }
function isPlainObject(v) { return !!v && typeof v === 'object' && !Array.isArray(v); }
function filterKeys(object, filter) { return Object.fromEntries(Object.entries(object || {}).filter(([key, value]) => filter(key, value))); }
function mapValues(object, transform) { return Object.fromEntries(Object.entries(object || {}).map(([key, value]) => [key, transform(value, key)])); }
function pick(source, keys, forced) { if (!keys) return { ...(source || {}) }; const out = {}; for (const key of keys) if (forced || source[key] !== undefined) out[key] = source[key]; return out; }
function omit(source, keys) { const out = { ...(source || {}) }; for (const key of keys || []) delete out[key]; return out; }
function defineProperty(object, key, value) { return Object.defineProperty(object, key, { writable: true, value, enumerable: false }); }
function contain(a, b) { return b.every((item) => a.includes(item)); }
function intersection(a, b) { return a.filter((item) => b.includes(item)); }
function difference(a, b) { return a.filter((item) => !b.includes(item)); }
function union(a, b) { return Array.from(new Set([...a, ...b])); }
function deduplicate(array, key) { const seen = new Set(); return array.filter((item) => { const k = key ? key(item) : item; if (seen.has(k)) return false; seen.add(k); return true; }); }
function makeArray(value) { return Array.isArray(value) ? value : (value === undefined || value === null ? [] : [value]); }
function is(a, b) { return Object.is(a, b); }
function clone(value) { try { return structuredClone(value); } catch { try { return JSON.parse(JSON.stringify(value)); } catch { return value; } } }
function deepEqual(a, b) { if (Object.is(a, b)) return true; try { return JSON.stringify(a) === JSON.stringify(b); } catch { return false; } }
function createVolatile(value) { let current = value; const ref = { get() { return current; } }; ref[VOLATILE] = true; ref[Symbol.for('cosmokit.volatile.write')] = (next) => { current = next; }; return Object.freeze(ref); }
function isVolatile(value) { return !!(value && typeof value === 'object' && value[VOLATILE]); }
function updateVolatile(target, key, value) { if (target && typeof target === 'object') target[key] = value; return target; }
function volatileEntries(object) { const out = []; const visit = (value, p) => { if (isVolatile(value)) { out.push({ path: p, ref: value }); return; } if (!value || typeof value !== 'object') return; for (const [k, child] of Object.entries(value)) visit(child, [...p, k]); }; visit(object, []); return out; }
function sanitize(value) { return String(value == null ? '' : value).replace(/[^A-Za-z0-9_.-]/g, '_'); }
function camelize(s) { return String(s || '').replace(/[-_\\s]+(.)?/g, (_, c) => c ? c.toUpperCase() : ''); }
function hyphenate(s) { return String(s || '').replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase(); }
function capitalize(s) { const t = String(s || ''); return t ? t[0].toUpperCase() + t.slice(1) : t; }
function uncapitalize(s) { const t = String(s || ''); return t ? t[0].toLowerCase() + t.slice(1) : t; }
function paramCase(s) { return hyphenate(String(s || '').replace(/[_\\s]+/g, '-')); }
function snakeCase(s) { return hyphenate(s).replace(/-/g, '_'); }
module.exports = { noop, isNullable, isNonNullable, isPlainObject, filterKeys, mapValues, valueMap: mapValues, pick, omit, defineProperty, contain, intersection, difference, union, deduplicate, makeArray, is, clone, deepEqual, createVolatile, isVolatile, updateVolatile, volatileEntries, sanitize, camelize, camelCase: camelize, hyphenate, capitalize, uncapitalize, paramCase, snakeCase };
module.exports.default = module.exports;
`;

const DSH_SHIM_PACKAGES = [
  { name: '@deepseek-ai/dsh-tools', esm: DSH_TOOLS_SHIM_ESM, cjs: DSH_TOOLS_SHIM_CJS, force: true, wildcard: true, subpaths: { './pipeline': { esm: DSH_TOOLS_PIPELINE_SHIM_ESM, cjs: DSH_TOOLS_PIPELINE_SHIM_CJS } } },
  { name: '@deepseek-ai/cordis', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true, wildcard: true },
  { name: 'cordis', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true, wildcard: true },
  { name: '@cordisjs/core', esm: CORDIS_SHIM_ESM, cjs: CORDIS_SHIM_CJS, force: true, wildcard: true },
  { name: 'schemastery', esm: SCHEMASTERY_SHIM_ESM, cjs: SCHEMASTERY_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/schemastery', esm: SCHEMASTERY_SHIM_ESM, cjs: SCHEMASTERY_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-llm', esm: DSH_LLM_SHIM_ESM + DSH_LLM_EXTRA_ESM, cjs: DSH_LLM_SHIM_CJS + '\n' + DSH_LLM_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-system-prompt', esm: DSH_SYSTEM_PROMPT_SHIM_ESM, cjs: DSH_SYSTEM_PROMPT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-user-approval', esm: DSH_APPROVAL_SHIM_ESM, cjs: DSH_APPROVAL_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-invariants', esm: DSH_INVARIANTS_SHIM_ESM, cjs: DSH_INVARIANTS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-skill', esm: DSH_SKILL_SHIM_ESM, cjs: DSH_SKILL_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-attachment', esm: DSH_ATTACHMENT_SHIM_ESM, cjs: DSH_ATTACHMENT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session', esm: DSH_SESSION_SHIM_ESM, cjs: DSH_SESSION_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-agent', esm: DSH_AGENT_SHIM_ESM, cjs: DSH_AGENT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-scope', esm: DSH_SCOPE_SHIM_ESM, cjs: DSH_SCOPE_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-error', esm: DSH_ERROR_SHIM_ESM, cjs: DSH_ERROR_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-brand', esm: DSH_BRAND_SHIM_ESM, cjs: DSH_BRAND_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-util-values', esm: DSH_VALUES_SHIM_ESM, cjs: DSH_VALUES_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-util-time', esm: DSH_TIME_SHIM_ESM, cjs: DSH_TIME_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session-projection', esm: DSH_PROJECTION_SHIM_ESM, cjs: DSH_PROJECTION_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-commands', esm: DSH_COMMANDS_SHIM_ESM, cjs: DSH_COMMANDS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-working-directory', esm: DSH_WORKDIR_SHIM_ESM, cjs: DSH_WORKDIR_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-subagent', esm: DSH_SUBAGENT_SHIM_ESM, cjs: DSH_SUBAGENT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-user-questions', esm: DSH_USER_QUESTIONS_SHIM_ESM, cjs: DSH_USER_QUESTIONS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session-store', esm: DSH_SESSION_STORE_SHIM_ESM + DSH_SESSION_STORE_EXTRA_ESM, cjs: DSH_SESSION_STORE_SHIM_CJS + '\n' + DSH_SESSION_STORE_EXTRA_CJS, force: true, wildcard: true },
  { name: 'zod', esm: ZOD_SHIM_ESM, cjs: ZOD_SHIM_CJS, force: false, wildcard: true },
  { name: '@deepseek-ai/dsh-user-interaction', esm: DSH_USER_INTERACTION_SHIM_ESM, cjs: DSH_USER_INTERACTION_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-compact', esm: DSH_COMPACT_SHIM_ESM + DSH_COMPACT_EXTRA_ESM, cjs: DSH_COMPACT_SHIM_CJS + '\n' + DSH_COMPACT_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-compaction', esm: DSH_COMPACT_SHIM_ESM + DSH_COMPACT_EXTRA_ESM, cjs: DSH_COMPACT_SHIM_CJS + '\n' + DSH_COMPACT_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-sandbox', esm: DSH_SANDBOX_SHIM_ESM, cjs: DSH_SANDBOX_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-bash', esm: DSH_BASH_SHIM_ESM, cjs: DSH_BASH_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-shell', esm: DSH_BASH_SHIM_ESM, cjs: DSH_BASH_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-fs', esm: DSH_FS_SHIM_ESM, cjs: DSH_FS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-output-retention', esm: DSH_OUTPUT_RETENTION_SHIM_ESM, cjs: DSH_OUTPUT_RETENTION_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-jobs', esm: DSH_JOBS_SHIM_ESM, cjs: DSH_JOBS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-timeout', esm: DSH_TIMEOUT_SHIM_ESM + DSH_TIMEOUT_EXTRA_ESM, cjs: DSH_TIMEOUT_SHIM_CJS + '\n' + DSH_TIMEOUT_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-retention', esm: DSH_OUTPUT_RETENTION_SHIM_ESM, cjs: DSH_OUTPUT_RETENTION_SHIM_CJS, force: true, wildcard: true },
  { name: '@vscode/ripgrep', esm: VSCODE_RIPGREP_SHIM_ESM, cjs: VSCODE_RIPGREP_SHIM_CJS, force: true, wildcard: true },
  { name: 'diff', esm: DIFF_SHIM_ESM, cjs: DIFF_SHIM_CJS, force: false, wildcard: true },
  { name: 'turndown', esm: TURNDOWN_SHIM_ESM, cjs: TURNDOWN_SHIM_CJS, force: true, wildcard: true },
  { name: '@joplin/turndown-plugin-gfm', esm: TURNDOWN_GFM_SHIM_ESM, cjs: TURNDOWN_GFM_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-workspace', esm: DSH_WORKSPACE_SHIM_ESM, cjs: DSH_WORKSPACE_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session-query', esm: DSH_SESSION_QUERY_SHIM_ESM, cjs: DSH_SESSION_QUERY_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-goal', esm: DSH_GOAL_SHIM_ESM, cjs: DSH_GOAL_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-terminal', esm: DSH_TERMINAL_SHIM_ESM, cjs: DSH_TERMINAL_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-agent-team', esm: DSH_AGENT_TEAM_SHIM_ESM, cjs: DSH_AGENT_TEAM_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-office-kit', esm: DSH_OFFICE_KIT_SHIM_ESM, cjs: DSH_OFFICE_KIT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-credentials', esm: DSH_CREDENTIALS_SHIM_ESM, cjs: DSH_CREDENTIALS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-tool-web', esm: DSH_TOOL_WEB_SHIM_ESM, cjs: DSH_TOOL_WEB_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-storage-domain', esm: DSH_STORAGE_DOMAIN_SHIM_ESM, cjs: DSH_STORAGE_DOMAIN_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-typert-protocol', esm: DSH_TYPERT_SHIM_ESM + DSH_TYPERT_EXTRA_ESM, cjs: DSH_TYPERT_SHIM_CJS + '\n' + DSH_TYPERT_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session-data', esm: DSH_SESSION_DATA_SHIM_ESM, cjs: DSH_SESSION_DATA_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-web', esm: DSH_WEB_SHIM_ESM, cjs: DSH_WEB_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-settings', esm: DSH_SETTINGS_SHIM_ESM + DSH_SETTINGS_EXTRA_ESM, cjs: DSH_SETTINGS_SHIM_CJS + '\n' + DSH_SETTINGS_EXTRA_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-llm-pi-ai', esm: DSH_LLM_PI_AI_SHIM_ESM, cjs: DSH_LLM_PI_AI_SHIM_CJS, force: true, wildcard: true },
  { name: '@earendil-works/pi-ai', esm: PI_AI_SHIM_ESM, cjs: PI_AI_SHIM_CJS, force: true, wildcard: true, subpaths: { './api/openai-completions.lazy': { esm: PI_AI_OPENAI_SHIM_ESM, cjs: PI_AI_OPENAI_SHIM_CJS }, './api/openai-responses.lazy': { esm: PI_AI_RESPONSES_SHIM_ESM, cjs: PI_AI_RESPONSES_SHIM_CJS } } },
  { name: '@deepseek-ai/dsh-skill-filesystem', esm: DSH_SKILL_FS_SHIM_ESM, cjs: DSH_SKILL_FS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-app-boot', esm: DSH_APP_BOOT_SHIM_ESM, cjs: DSH_APP_BOOT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-compaction-image-offload', esm: DSH_EMPTY_SHIM_ESM, cjs: DSH_EMPTY_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-subprocess', esm: DSH_SUBPROCESS_SHIM_ESM, cjs: DSH_SUBPROCESS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-launch-environment', esm: DSH_LAUNCH_ENV_SHIM_ESM, cjs: DSH_LAUNCH_ENV_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-home-paths', esm: DSH_HOME_PATHS_SHIM_ESM, cjs: DSH_HOME_PATHS_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-atomic-write', esm: DSH_ATOMIC_WRITE_SHIM_ESM, cjs: DSH_ATOMIC_WRITE_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-http-proxy', esm: DSH_HTTP_PROXY_SHIM_ESM, cjs: DSH_HTTP_PROXY_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-session-title', esm: DSH_SESSION_TITLE_SHIM_ESM, cjs: DSH_SESSION_TITLE_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/dsh-mcp-client', esm: DSH_MCP_CLIENT_SHIM_ESM, cjs: DSH_MCP_CLIENT_SHIM_CJS, force: true, wildcard: true },
  { name: '@deepseek-ai/cosmokit', esm: COSMOKIT_SHIM_ESM, cjs: COSMOKIT_SHIM_CJS, force: true, wildcard: true },
];

function installShimPackages(shadowDir) {
  const modulesDir = path.join(shadowDir, 'node_modules');
  for (const shim of DSH_SHIM_PACKAGES) {
    const dir = path.join(modulesDir, ...shim.name.split('/'));
    if (!shim.force && fs.existsSync(path.join(dir, 'package.json'))) continue;
    // 先解除 node_modules 的硬链接再落 shim，避免改写插件源目录里的真实包。
    if (shim.force && fs.existsSync(dir)) fs.rmSync(dir, { recursive: true, force: true });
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
    if (shim.wildcard) packageJson.exports['./*'] = { import: './index.mjs', require: './index.cjs', default: './index.mjs' };
    for (const [subpath, module] of Object.entries(shim.subpaths || {})) {
      const base = String(subpath).replace(/^\.\//, '').replace(/[^A-Za-z0-9._-]/g, '_') || 'subpath';
      fs.writeFileSync(path.join(dir, base + '.mjs'), module.esm);
      fs.writeFileSync(path.join(dir, base + '.cjs'), module.cjs);
      packageJson.exports = Object.assign({}, Object.fromEntries(Object.entries(packageJson.exports).filter(([key]) => key !== './*')), { [subpath]: { import: './' + base + '.mjs', require: './' + base + '.cjs', default: './' + base + '.mjs' } }, packageJson.exports['./*'] ? { './*': packageJson.exports['./*'] } : {});
    }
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
  const sourceDir = meta.dir || path.dirname(meta.entryPath);
  ensurePluginDependencies(sourceDir, meta);
  await prepareDshPackage(meta);
  try {
    const declaredManifest = JSON.parse(fs.readFileSync(path.join(sourceDir, 'package.json'), 'utf8'));
    const zodSpec = declaredManifest && declaredManifest.dependencies && declaredManifest.dependencies.zod;
    if (typeof zodSpec === 'string' && zodSpec && !fs.existsSync(path.join(sourceDir, 'node_modules', 'zod', 'package.json'))) {
      await installNpmTree(sourceDir, 'zod', zodSpec);
    }
  } catch {}
  registerGlobalNpmPath(sourceDir);
  let shadowDir = null;
  let mod = null;
  let bundleModules = [];
  let lastImportError = null;
  for (let attempt = 0; attempt < 5; attempt++) {
    shadowDir = createPluginShadow(meta);
    const relativeEntry = path.relative(sourceDir, meta.entryPath).split(path.sep).join('/');
    const shadowEntry = path.join(shadowDir, ...relativeEntry.split('/'));
    bundleModules = [];
    try {
      mod = await import(`${pathToFileURL(shadowEntry).href}?v=${++moduleLoadEpoch}`);
      const defaultObject = mod && mod.default && typeof mod.default === 'object' ? mod.default : null;
      const hasCordisApply = typeof mod.apply === 'function'
        || (defaultObject && typeof defaultObject.apply === 'function')
        || (mod && typeof mod.default === 'function' && meta.compat === 'cordis')
        || (defaultObject && typeof defaultObject.setup === 'function');
      const dshEntries = meta.dshPackage && Array.isArray(meta.dshPackage.bundleEntries) ? meta.dshPackage.bundleEntries : [];
      if (!hasCordisApply && dshEntries.length > 0) {
        for (const entry of dshEntries) {
          const rel = path.relative(sourceDir, entry.entryPath).split(path.sep).join('/');
          const shadowEntryPath = path.join(shadowDir, ...rel.split('/'));
          const entryModule = await import(`${pathToFileURL(shadowEntryPath).href}?v=${++moduleLoadEpoch}`);
          bundleModules.push({ entry, mod: entryModule });
        }
        mod = null;
      }
      lastImportError = null;
      break;
    } catch (error) {
      lastImportError = error;
      removeShadow(shadowDir);
      shadowDir = null;
      if (attempt < 4 && await ensureOnDemandNpmImport(sourceDir, error)) { registerGlobalNpmPath(sourceDir); continue; }
      const nativeFailure = nativeLoadFailure(error);
      if (nativeFailure) throw nativeFailure;
      throw codedError('PLUGIN_IMPORT_FAILED', String(error && error.message ? error.message : error));
    }
  }
  if (lastImportError) {
    const nativeFailure = nativeLoadFailure(lastImportError);
    if (nativeFailure) throw nativeFailure;
    throw codedError('PLUGIN_IMPORT_FAILED', String(lastImportError && lastImportError.message ? lastImportError.message : lastImportError));
  }
  if (!shadowDir) throw codedError('PLUGIN_SHADOW_FAILED', 'plugin shadow was not created');
  try {
    const defaultObject = mod && mod.default && typeof mod.default === 'object' ? mod.default : null;
    const setup = mod && typeof mod.default === 'function' ? mod.default
      : (mod && typeof mod.setup === 'function' ? mod.setup
        : (defaultObject && typeof defaultObject.setup === 'function' ? defaultObject.setup.bind(defaultObject) : null));
    const hasCordisApply = mod && (typeof mod.apply === 'function' || (defaultObject && typeof defaultObject.apply === 'function') || (meta.compat === 'cordis' && typeof mod.default === 'function'));
    let runtime;
    if (meta.compat === 'cordis' || (!setup && hasCordisApply)) {
      if (mod) {
        runtime = await instantiateCordisPlugin(meta, mod, serviceValues, eventBus);
      } else if (bundleModules.length > 0) {
        const subRuntimes = [];
        for (const item of bundleModules) {
          const entryMeta = Object.assign({}, meta, {
            entryPath: item.entry.entryPath,
            config: Object.assign({}, meta.config || {}, item.entry.config || {}),
            dshPackage: meta.dshPackage ? Object.assign({}, meta.dshPackage, { bundleEntries: [] }) : meta.dshPackage,
          });
          try {
            subRuntimes.push(await instantiateCordisPlugin(entryMeta, item.mod, serviceValues, eventBus));
          } catch (error) {
            for (const sub of subRuntimes) { try { await sub.dispose(); } catch {} }
            throw error;
          }
        }
        const tools = new Map();
        const promptSections = [];
        const provided = new Map();
        const dependencies = new Set();
        const guards = [];
        for (const sub of subRuntimes) {
          for (const [key, value] of sub.tools) tools.set(key, value);
          promptSections.push(...sub.promptSections);
          for (const [key, value] of sub.provided) if (!provided.has(key)) provided.set(key, value);
          for (const dep of sub.dependencies || []) dependencies.add(dep);
          if (Array.isArray(sub.guards)) guards.push(...sub.guards);
        }
        runtime = {
          meta,
          methods: new Map(),
          provided,
          tools,
          promptSections,
          compat: 'cordis',
          config: meta.config || {},
          dependencies,
          guards,
          resolvePromptText(text) {
            let current = text;
            for (const sub of subRuntimes) if (typeof sub.resolvePromptText === 'function') current = sub.resolvePromptText(current);
            return current;
          },
          retryPending() {
            for (const sub of subRuntimes) if (typeof sub.retryPending === 'function') sub.retryPending();
          },
          async dispose() {
            for (const sub of subRuntimes.slice().reverse()) {
              try { await sub.dispose(); } catch {}
            }
          },
        };
      } else {
        throw codedError('PLUGIN_ENTRY_INVALID', 'cordis entry must export apply(ctx, config)');
      }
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
      applyPluginConfigOverlay(meta);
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

let pluginManagerDisabledIds = null;
const pluginManagerCatalog = new Map();
const pluginManagerStatePath = () => path.join(dataDir, 'dshgo-plugin-manager.json');
function pluginManagerDisabledSet() {
  if (pluginManagerDisabledIds) return pluginManagerDisabledIds;
  const result = new Set();
  try {
    const raw = JSON.parse(fs.readFileSync(pluginManagerStatePath(), 'utf8'));
    if (Array.isArray(raw)) for (const item of raw) if (typeof item === 'string' && item) result.add(item);
  } catch {}
  pluginManagerDisabledIds = result;
  return result;
}
function persistPluginManagerDisabled() {
  try {
    fs.mkdirSync(dataDir, { recursive: true });
    fs.writeFileSync(pluginManagerStatePath(), JSON.stringify(Array.from(pluginManagerDisabledSet()).sort()));
  } catch {}
}
function pluginManagerPackageName(meta) {
  if (!meta) return '';
  if (meta.dshPackage && meta.dshPackage.name) return meta.dshPackage.name;
  if (meta.packageName) return meta.packageName;
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(meta.dir || '', 'package.json'), 'utf8'));
    if (pkg && typeof pkg.name === 'string' && pkg.name.trim()) return pkg.name.trim();
  } catch {}
  return meta.name || meta.id || '';
}
function writeVirtualDshProfile(candidates) {
  const dshHome = process.env.DSH_HOME || path.join(dataDir, 'dsh-home');
  const profileDir = path.join(dshHome, 'profiles', 'web');
  try {
    fs.mkdirSync(profileDir, { recursive: true });
    const names = [];
    const dependencies = {};
    for (const candidate of candidates) {
      const meta = candidate && candidate.meta ? candidate.meta : candidate;
      if (!meta || !meta.id) continue;
      const name = pluginManagerPackageName(meta);
      if (!name || names.includes(name)) continue;
      names.push(name);
      dependencies[name] = typeof meta.version === 'string' && meta.version ? meta.version : '*';
    }
    const profilePath = path.join(profileDir, 'package.json');
    const next = { name: 'eta-dsh-virtual-profile', private: true, type: 'module', dsh: { profile: { bundles: names } }, dependencies };
    let previous = '';
    try { previous = fs.readFileSync(profilePath, 'utf8'); } catch {}
    const nextText = JSON.stringify(next, null, 2) + '\n';
    if (previous !== nextText) fs.writeFileSync(profilePath, nextText);
  } catch (error) {
    console.warn('[eta-sidecar] virtual DSH profile write failed: ' + String(error && error.message ? error.message : error).slice(0, 120));
  }
}
const PLUGIN_CONFIG_LIMIT = 262144;
let pluginConfigOverrides = null;
const pluginLoaderEntries = new WeakMap();
function pluginConfigStatePath() { return path.join(dataDir, 'dshgo-plugin-config.json'); }
function snapshotPluginConfig(value) {
  try { return JSON.parse(JSON.stringify(value && typeof value === 'object' && !Array.isArray(value) ? value : {})); } catch { return {}; }
}
function pluginConfigOverridesMap() {
  if (pluginConfigOverrides) return pluginConfigOverrides;
  const result = new Map();
  try {
    const raw = JSON.parse(fs.readFileSync(pluginConfigStatePath(), 'utf8'));
    if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
      for (const [id, config] of Object.entries(raw)) {
        if (typeof id === 'string' && id && config && typeof config === 'object' && !Array.isArray(config)) result.set(id, snapshotPluginConfig(config));
      }
    }
  } catch {}
  pluginConfigOverrides = result;
  return result;
}
function persistPluginConfigOverrides() {
  try {
    fs.mkdirSync(dataDir, { recursive: true });
    const rows = Array.from(pluginConfigOverridesMap().entries()).sort((left, right) => left[0].localeCompare(right[0]));
    const temp = pluginConfigStatePath() + '.tmp';
    fs.writeFileSync(temp, JSON.stringify(Object.fromEntries(rows), null, 2));
    fs.renameSync(temp, pluginConfigStatePath());
  } catch (error) {
    console.warn('[eta-sidecar] plugin config persist failed: ' + String(error && error.message ? error.message : error).slice(0, 160));
  }
}
function applyPluginConfigOverlay(meta) {
  if (!meta) return;
  const defaults = snapshotPluginConfig(meta.config || {});
  meta.defaultConfig = defaults;
  const override = pluginConfigOverridesMap().get(meta.id);
  if (override !== undefined) meta.config = snapshotPluginConfig(override);
}
function pluginDshEntryId(meta) {
  if (!meta) return '';
  const pkgName = pluginManagerPackageName(meta);
  try {
    const bundle = meta.dshPackage && Array.isArray(meta.dshPackage.bundleEntries) ? meta.dshPackage.bundleEntries : null;
    if (bundle && bundle.length > 0) {
      for (const item of bundle) if (item && typeof item.id === 'string' && item.id) return item.id;
    }
    const paths = meta.dshPackage && Array.isArray(meta.dshPackage.bundlePatchPaths) ? meta.dshPackage.bundlePatchPaths : [];
    for (const relative of paths) {
      const file = path.resolve(meta.dir || '', relative);
      if (!file.startsWith(path.resolve(meta.dir || '') + path.sep)) continue;
      let text;
      try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
      const rows = parseCordisPatchRows(text);
      for (const row of rows) {
        if (!row || row.disabled || !row.id || !row.name) continue;
        if (row.name === pkgName || row.name.startsWith(pkgName + '/') || row.name.startsWith('.')) return row.id;
      }
    }
  } catch {}
  return meta.id;
}
function pluginLoaderEntry(meta) {
  let entry = pluginLoaderEntries.get(meta);
  if (entry) return entry;
  const id = meta.id;
  const entryId = pluginDshEntryId(meta) || id;
  const runtime = pluginRuntimes.get(id);
  const config = snapshotPluginConfig(meta.config || {});
  const options = { id: entryId, name: pluginManagerPackageName(meta) || meta.name || id, config: snapshotPluginConfig(config) };
  entry = {
    id: entryId,
    metaId: id,
    options,
    config: snapshotPluginConfig(config),
    fiber: runtime ? { entry: { id: entryId }, state: 'active' } : undefined,
    parent: { tree: { ctx: { fiber: { entry: { id: 'include' } } } } },
    meta,
  };
  pluginLoaderEntries.set(meta, entry);
  return entry;
}
function resolveLoaderMeta(target) {
  const raw = String(target === undefined || target === null ? '' : target).trim();
  if (!raw) return null;
  for (const meta of pluginManagerCatalog.values()) {
    if (meta.id === raw || meta.name === raw || pluginManagerPackageName(meta) === raw || pluginDshEntryId(meta) === raw || path.basename(meta.dir || '') === raw) return meta;
  }
  return null;
}
function resolveEditorMeta(entry) {
  if (!entry) return null;
  if (typeof entry === 'object') {
    const metaId = entry.metaId;
    if (metaId !== undefined && metaId !== null && pluginManagerCatalog.has(String(metaId))) return pluginManagerCatalog.get(String(metaId));
  }
  const id = typeof entry === 'string' ? entry : (entry.options && entry.options.id) || entry.id;
  if (id === undefined || id === null) return null;
  return pluginManagerCatalog.get(String(id)) || resolveLoaderMeta(id);
}
let sharedLoaderService = null;
function getLoaderService() {
  if (sharedLoaderService) return sharedLoaderService;
  const entries = () => Array.from(pluginManagerCatalog.values()).map(pluginLoaderEntry);
  sharedLoaderService = {
    config: { baseUrl: dataDir + path.sep },
    entries,
    [Symbol.iterator]() { return entries()[Symbol.iterator](); },
    list() { return entries(); },
    get(target) { const meta = resolveLoaderMeta(target); return meta ? pluginLoaderEntry(meta) : undefined; },
    locate(fiber) {
      if (!fiber) return undefined;
      if (fiber.entry && typeof fiber.entry.id === 'string') return fiber.entry.id;
      if (fiber.meta && typeof fiber.meta.id === 'string') return fiber.meta.id;
      if (typeof fiber.id === 'string') return fiber.id;
      return undefined;
    },
    register() { return () => {}; },
    load() { return Promise.resolve(undefined); },
    resolve() { return undefined; },
    async reload() { await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); }); return entries(); },
  };
  return sharedLoaderService;
}
let sharedSessionPersistenceService = null;
const sessionPersistenceActiveWriters = new Set();
const sessionPersistenceReservedIds = new Set();
function sessionPersistenceRootDir() { return path.join(dataDir, 'sessions'); }
function sessionPersistencePath(id) { return path.join(sessionPersistenceRootDir(), 'sess-' + crypto.createHash('sha256').update(String(id)).digest('hex').slice(0, 40) + '.json'); }
function sessionPersistenceClone(value) {
  try { return JSON.parse(JSON.stringify(value)); } catch { return value; }
}
function sessionPersistenceError(name, message, extra) {
  const error = new Error(message);
  error.name = name;
  if (extra && typeof extra === 'object') Object.assign(error, extra);
  return error;
}
function sessionPersistenceLoadById(id) {
  const file = sessionPersistencePath(id);
  let raw;
  try { raw = fs.readFileSync(file, 'utf8'); } catch (error) { if (error && error.code === 'ENOENT') return null; throw error; }
  let parsed;
  try { parsed = JSON.parse(raw); } catch { throw sessionPersistenceError('SessionPersistenceCorruptionError', 'stored session is not valid JSON: ' + id, { sessionId: String(id) }); }
  if (!parsed || typeof parsed !== 'object' || !parsed.header || typeof parsed.header !== 'object') throw sessionPersistenceError('SessionPersistenceCorruptionError', 'stored session header is invalid: ' + id, { sessionId: String(id) });
  const events = Array.isArray(parsed.events) ? parsed.events : [];
  return {
    header: parsed.header,
    inheritedEventCount: Number.isInteger(parsed.inheritedEventCount) && parsed.inheritedEventCount >= 0 ? parsed.inheritedEventCount : 0,
    events,
    revision: typeof parsed.revision === 'string' && parsed.revision ? parsed.revision : 'rev-0',
    file,
  };
}
function sessionPersistenceWriteRecord(record) {
  try {
    fs.mkdirSync(sessionPersistenceRootDir(), { recursive: true });
    const text = JSON.stringify({ format: 1, header: record.header, inheritedEventCount: record.inheritedEventCount, events: record.events, revision: record.revision }, null, 2) + '\n';
    const temp = record.file + '.tmp-' + process.pid + '-' + Math.random().toString(36).slice(2, 8);
    fs.writeFileSync(temp, text);
    fs.renameSync(temp, record.file);
  } catch (error) {
    throw sessionPersistenceError('SessionPersistenceWriteFailed', error && error.message ? error.message : String(error));
  }
}
function sessionPersistenceSnapshot(record) {
  let sizeBytes;
  let revision = record.revision || 'rev-0';
  try {
    const raw = fs.readFileSync(record.file);
    sizeBytes = raw.length;
    revision = 'v1:' + crypto.createHash('sha1').update(raw).digest('hex').slice(0, 24);
  } catch {}
  return {
    header: sessionPersistenceClone(record.header),
    formatStatus: 'current',
    revision,
    eventCount: record.events.length,
    ...(sizeBytes !== undefined ? { sizeBytes } : {}),
    location: { kind: 'json', path: record.file },
  };
}
function sessionPersistenceNormalizeEvents(events, expectedStart) {
  if (!Array.isArray(events)) throw codedError('SESSION_EVENTS_INVALID', 'events must be an array');
  const result = [];
  let expected = expectedStart;
  for (const raw of events) {
    if (!raw || typeof raw !== 'object') throw codedError('SESSION_EVENTS_INVALID', 'each event must be an object');
    const event = sessionPersistenceClone(raw);
    if (event.seq === undefined || event.seq === null) event.seq = expected;
    if (!Number.isInteger(event.seq) || event.seq !== expected) throw codedError('SESSION_SEQUENCE_MISMATCH', 'event seq must be contiguous at ' + expected + ' (got ' + String(event.seq) + ')');
    result.push(event);
    expected++;
  }
  return result;
}
function sessionPersistenceUpdateRevision(record) {
  record.revision = 'rev-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8);
}
function createSessionPersistenceHandle(record, access) {
  const id = String(record.header.id);
  let closed = false;
  const ensureOpen = (operation) => {
    if (closed) throw sessionPersistenceError('SessionHandleClosedError', 'session "' + id + '": ' + operation + ' on a closed handle', { sessionId: id });
  };
  const ensureWrite = (operation) => {
    ensureOpen(operation);
    if (access !== 'write') throw sessionPersistenceError('SessionReadOnlyError', 'session "' + id + '": ' + operation + ' is not available on a read handle', { sessionId: id, operation });
    if (!sessionPersistenceActiveWriters.has(id) || sessionPersistenceReservedIds.has(id)) throw sessionPersistenceError('SessionOwnershipLostError', 'session "' + id + '": write ownership was lost; close this handle and reopen', { sessionId: id });
  };
  const handle = {
    id,
    header: sessionPersistenceClone(record.header),
    inheritedEventCount: record.inheritedEventCount,
    access,
    async read(offset = 0, length, options) {
      ensureOpen('read');
      const data = sessionPersistenceLoadById(id);
      if (!data) throw sessionPersistenceError('SessionPersistenceNotFoundError', 'session "' + id + '" not found', { sessionId: id });
      const start = Number.isFinite(Number(offset)) ? Math.max(0, Math.floor(Number(offset))) : 0;
      const count = length === undefined || length === null ? data.events.length - start : Math.max(0, Math.floor(Number(length)));
      const events = data.events.slice(start, start + count).map(sessionPersistenceClone);
      return { eventState: 'detached', events };
    },
    async append(events, options) {
      ensureWrite('append');
      const data = sessionPersistenceLoadById(id);
      if (!data) throw sessionPersistenceError('SessionPersistenceNotFoundError', 'session "' + id + '" not found', { sessionId: id });
      const normalized = sessionPersistenceNormalizeEvents(events, data.events.length);
      if (normalized.length === 0) return;
      data.events = data.events.concat(normalized);
      sessionPersistenceUpdateRevision(data);
      sessionPersistenceWriteRecord(data);
    },
    async flush(options) {
      ensureWrite('flush');
      const data = sessionPersistenceLoadById(id);
      if (!data) throw sessionPersistenceError('SessionPersistenceNotFoundError', 'session "' + id + '" not found', { sessionId: id });
      sessionPersistenceWriteRecord(data);
    },
    async close() {
      if (closed) return;
      closed = true;
      if (access === 'write') sessionPersistenceActiveWriters.delete(id);
    },
    async [Symbol.asyncDispose]() { await handle.close(); },
  };
  return handle;
}
function getSessionPersistenceService() {
  if (sharedSessionPersistenceService) return sharedSessionPersistenceService;
  const ensureId = (raw) => {
    const id = typeof raw === 'string' ? raw : (raw && typeof raw === 'object' && raw.id !== undefined ? String(raw.id) : String(raw === undefined || raw === null ? '' : raw));
    if (!id) throw codedError('SESSION_ID_REQUIRED', 'session id is required');
    return id;
  };
  const service = {
    root: sessionPersistenceRootDir(),
    name: 'eta-sidecar',
    identity: Symbol('sessionPersistence'),
    persistenceId: 'eta-json:' + sessionPersistenceRootDir(),
    async create(header, options = {}) {
      if (!header || typeof header !== 'object' || Array.isArray(header)) throw codedError('SESSION_HEADER_INVALID', 'session header must be an object');
      const id = ensureId(header.id);
      if (sessionPersistenceLoadById(id)) throw sessionPersistenceError('SessionAlreadyExistsError', 'session "' + id + '" already exists', { sessionId: id });
      if (sessionPersistenceReservedIds.has(id)) throw sessionPersistenceError('SessionAlreadyOwnedError', 'session "' + id + '" is already owned by an active write handle', { sessionId: id });
      if (sessionPersistenceActiveWriters.has(id)) throw sessionPersistenceError('SessionAlreadyOwnedError', 'session "' + id + '" is already owned by an active write handle', { sessionId: id });
      const copyHeader = sessionPersistenceClone(header);
      copyHeader.id = id;
      let inheritedEventCount = Number.isInteger(options.inheritedEventCount) && options.inheritedEventCount >= 0 ? options.inheritedEventCount : 0;
      let events = [];
      const parentSource = options.parentSource;
      if (parentSource && typeof parentSource === 'object') {
        const parentId = ensureId(parentSource.sessionId);
        const endSeq = Number.isInteger(parentSource.endSeq) && parentSource.endSeq >= 0 ? parentSource.endSeq : -1;
        if (endSeq < 0) throw codedError('SESSION_FORK_PREFIX_INVALID', 'parentSource.endSeq must be a non-negative integer');
        if (copyHeader.isSeeded && inheritedEventCount !== endSeq) throw codedError('SESSION_FORK_INHERITED_COUNT_MISMATCH', 'inheritedEventCount must equal parentSource.endSeq for a seeded header');
        const parent = sessionPersistenceLoadById(parentId);
        if (!parent) throw sessionPersistenceError('SessionPersistenceNotFoundError', 'session "' + parentId + '" not found', { sessionId: parentId });
        if (parent.events.length < endSeq) throw codedError('SESSION_FORK_PREFIX_NOT_PERSISTED', 'parent session stores fewer than ' + endSeq + ' events');
        const continuation = sessionPersistenceNormalizeEvents(parentSource.continuation || [], endSeq);
        events = parent.events.slice(0, endSeq).map(sessionPersistenceClone).concat(continuation);
        inheritedEventCount = endSeq;
      } else {
        if (copyHeader.isSeeded && options.inheritedEventCount === undefined) throw codedError('SESSION_FORK_INHERITED_COUNT_MISMATCH', 'inheritedEventCount is required for a seeded header');
      }
      const record = { header: copyHeader, inheritedEventCount, events, revision: 'rev-0', file: sessionPersistencePath(id) };
      sessionPersistenceUpdateRevision(record);
      sessionPersistenceWriteRecord(record);
      sessionPersistenceActiveWriters.add(id);
      try { return createSessionPersistenceHandle(record, 'write'); }
      catch (error) { sessionPersistenceActiveWriters.delete(id); throw error; }
    },
    async open(rawId, access = 'read', options = {}) {
      const id = ensureId(rawId);
      if (access !== 'read' && access !== 'write') throw codedError('SESSION_ACCESS_INVALID', 'access must be read or write');
      const record = sessionPersistenceLoadById(id);
      if (!record) throw sessionPersistenceError('SessionPersistenceNotFoundError', 'session "' + id + '" not found', { sessionId: id });
      if (access === 'write') {
        if (sessionPersistenceReservedIds.has(id) || sessionPersistenceActiveWriters.has(id)) throw sessionPersistenceError('SessionAlreadyOwnedError', 'session "' + id + '" is already owned by an active write handle', { sessionId: id });
        sessionPersistenceActiveWriters.add(id);
      }
      return createSessionPersistenceHandle(record, access);
    },
    async flush() {},
    async stat(rawId, options = {}) {
      const id = ensureId(rawId);
      const record = sessionPersistenceLoadById(id);
      return record ? sessionPersistenceSnapshot(record) : undefined;
    },
    async list(options = {}) {
      const dir = sessionPersistenceRootDir();
      let names = [];
      try { names = fs.readdirSync(dir).filter((name) => name.startsWith('sess-') && name.endsWith('.json')); } catch (error) { if (!error || error.code !== 'ENOENT') throw error; return []; }
      const rows = [];
      for (const name of names) {
        const file = path.join(dir, name);
        try {
          const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
          if (!parsed || !parsed.header) continue;
          const record = { header: parsed.header, inheritedEventCount: Number.isInteger(parsed.inheritedEventCount) ? parsed.inheritedEventCount : 0, events: Array.isArray(parsed.events) ? parsed.events : [], revision: typeof parsed.revision === 'string' ? parsed.revision : 'rev-0', file };
          rows.push(sessionPersistenceSnapshot(record));
        } catch {}
      }
      return rows;
    },
    capabilities() { return { delete: true }; },
    async reserveDeletion(rawId, options = {}) {
      const id = ensureId(rawId);
      if (sessionPersistenceReservedIds.has(id) || sessionPersistenceActiveWriters.has(id)) throw sessionPersistenceError('SessionAlreadyOwnedError', 'session "' + id + '" is already owned by an active write handle', { sessionId: id });
      sessionPersistenceReservedIds.add(id);
      let released = false;
      const reservation = {
        async delete() {
          if (released) throw codedError('SESSION_RESERVATION_RELEASED', 'deletion reservation has already been released');
          try { fs.rmSync(sessionPersistencePath(id), { force: true }); } catch (error) { sessionPersistenceReservedIds.delete(id); released = true; throw error; }
          sessionPersistenceReservedIds.delete(id);
          released = true;
        },
        async release() {
          if (released) return;
          released = true;
          sessionPersistenceReservedIds.delete(id);
        },
        async [Symbol.asyncDispose]() { await reservation.release(); },
      };
      return reservation;
    },
    drainFlushed() {},
  };
  sharedSessionPersistenceService = service;
  return service;
}
const DEFAULT_MODEL_STATE_FILE = 'dshgo-default-model.json';
let sharedAgentDefaultModelService = null;
function defaultModelStatePath() { return path.join(dataDir, DEFAULT_MODEL_STATE_FILE); }
function readSavedDefaultModel() {
  try {
    const raw = JSON.parse(fs.readFileSync(defaultModelStatePath(), 'utf8'));
    if (raw && typeof raw === 'object' && !Array.isArray(raw) && typeof raw.provider === 'string' && typeof raw.model === 'string') {
      return { provider: raw.provider, model: raw.model, ...(typeof raw.reasoningEffort === 'string' && raw.reasoningEffort ? { reasoningEffort: raw.reasoningEffort } : {}) };
    }
  } catch {}
  return null;
}
function getAgentDefaultModelService() {
  if (sharedAgentDefaultModelService) return sharedAgentDefaultModelService;
  let current = readSavedDefaultModel() || { provider: '', model: '' };
  sharedAgentDefaultModelService = {
    currentSelection() { return { ...current }; },
    async saveSelection(next) {
      if (!next || typeof next !== 'object') throw codedError('DEFAULT_MODEL_INVALID', 'selection must be an object');
      const provider = typeof next.provider === 'string' ? next.provider.trim() : '';
      const model = typeof next.model === 'string' ? next.model.trim() : '';
      if (!provider || !model) throw codedError('DEFAULT_MODEL_INVALID', 'provider and model are required');
      const reasoningEffort = typeof next.reasoningEffort === 'string' && next.reasoningEffort.trim() ? next.reasoningEffort.trim() : undefined;
      const saved = { provider, model, ...(reasoningEffort ? { reasoningEffort } : {}) };
      try {
        fs.mkdirSync(dataDir, { recursive: true });
        const temp = defaultModelStatePath() + '.tmp';
        fs.writeFileSync(temp, JSON.stringify(saved, null, 2) + '\n');
        fs.renameSync(temp, defaultModelStatePath());
      } catch (error) {
        throw codedError('DEFAULT_MODEL_PERSIST_FAILED', error && error.message ? error.message : String(error));
      }
      current = saved;
      try { sharedAgentDefaultModelService.onChange && sharedAgentDefaultModelService.onChange.forEach((listener) => { try { listener({ ...saved }); } catch {} }); } catch {}
    },
    subscribe(listener) { if (typeof listener !== 'function') return () => {}; if (!sharedAgentDefaultModelService.onChange) sharedAgentDefaultModelService.onChange = new Set(); sharedAgentDefaultModelService.onChange.add(listener); return () => { sharedAgentDefaultModelService.onChange.delete(listener); }; },
    onChange: null,
  };
  return sharedAgentDefaultModelService;
}
let sharedConfigEditorService = null;
function getConfigEditorService() {
  if (sharedConfigEditorService) return sharedConfigEditorService;
  const editConfig = async (entry, change) => {
    if (typeof change !== 'function') throw codedError('CONFIG_EDITOR_CHANGE_INVALID', 'change must be a function');
    const meta = resolveEditorMeta(entry);
    if (!meta) throw codedError('CONFIG_EDITOR_ENTRY_UNAVAILABLE', 'Configuration entry is no longer available');
    const requestedId = typeof entry === 'string' ? entry : (entry && (entry.metaId || (entry.options && entry.options.id) || entry.id));
    if (requestedId !== undefined && requestedId !== null && String(requestedId) !== meta.id && String(requestedId) !== pluginDshEntryId(meta)) {
      throw codedError('CONFIG_EDITOR_ENTRY_UNAVAILABLE', 'Configuration entry is no longer available');
    }
    const id = meta.id;
    const overrides = pluginConfigOverridesMap();
    const hadPrevious = overrides.has(id);
    const previousOverride = hadPrevious ? snapshotPluginConfig(overrides.get(id)) : undefined;
    let next = await change(snapshotPluginConfig(meta.config || {}), snapshotPluginConfig(meta.defaultConfig || {}));
    if (!next || typeof next !== 'object' || Array.isArray(next)) throw codedError('CONFIG_EDITOR_CONFIG_INVALID', 'config must be a plain object');
    let serialized;
    try { serialized = JSON.stringify(next); } catch { throw codedError('CONFIG_EDITOR_CONFIG_INVALID', 'config is not JSON serializable'); }
    if (!serialized || Buffer.byteLength(serialized, 'utf8') > PLUGIN_CONFIG_LIMIT) throw codedError('CONFIG_EDITOR_CONFIG_INVALID', 'config is too large or not JSON serializable');
    next = JSON.parse(serialized);
    const restore = async () => {
      if (hadPrevious) overrides.set(id, previousOverride); else overrides.delete(id);
      persistPluginConfigOverrides();
    };
    overrides.set(id, next);
    persistPluginConfigOverrides();
    meta.config = snapshotPluginConfig(next);
    pluginLoaderEntries.delete(meta);
    if (pluginManagerDisabledSet().has(id)) return;
    const reloadWithConfig = async () => {
      try { await disposeRuntime(id); } catch {}
      await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
    };
    try {
      await reloadWithConfig();
    } catch (error) {
      await restore();
      try { await reloadWithConfig(); } catch {}
      throw error;
    }
    const state = pluginStates.find((item) => item.id === id);
    if (state && state.state !== 'loaded') {
      const reason = String(state.error || state.state || 'failed').slice(0, 240);
      await restore();
      try { await reloadWithConfig(); } catch {}
      throw codedError('CONFIG_EDITOR_CONFIG_REJECTED', 'plugin rejected configuration: ' + reason);
    }
  };
  sharedConfigEditorService = {
    get documentPath() { return pluginConfigStatePath(); },
    entries() {
      const seen = new Set();
      const list = [];
      for (const meta of pluginManagerCatalog.values()) {
        if (seen.has(meta.id)) continue;
        seen.add(meta.id);
        list.push(pluginLoaderEntry(meta));
      }
      return list;
    },
    configuration() {
      const overrides = pluginConfigOverridesMap();
      return Array.from(pluginManagerCatalog.values()).map((meta) => {
        const saved = overrides.get(meta.id);
        return {
          entry: pluginLoaderEntry(meta),
          inherited: snapshotPluginConfig(meta.defaultConfig || {}),
          override: snapshotPluginConfig(saved !== undefined ? saved : (meta.config || {})),
          inserted: true,
        };
      });
    },
    canWrite(entry) { return resolveEditorMeta(entry) !== null; },
    edit(entry, change) { return editConfig(entry, change); },
    editRow(entry, change) { return editConfig(entry, change); },
    async insert() { throw codedError('CONFIG_EDITOR_INSERT_UNSUPPORTED', 'install plugins with the Eta plugin installer before configuring them'); },
    async remove() { throw codedError('CONFIG_EDITOR_REMOVE_UNSUPPORTED', 'remove plugins with the Eta plugin manager'); },
  };
  return sharedConfigEditorService;
}

function parsePluginManagerSpec(raw) {
  let spec = String(raw === undefined || raw === null ? '' : raw).trim();
  if (!spec || spec.length > 300) throw codedError('PLUGIN_SPEC_INVALID', 'plugin spec is empty or too long');
  if (spec.startsWith('npm:')) spec = spec.slice(4);
  let match = /^github:([^/#\s]+)\/([^/#\s]+?)(?:#(.+))?$/.exec(spec);
  if (match) return { kind: 'github', owner: match[1], repo: match[2].replace(/\.git$/, ''), ref: (match[3] || '').trim() };
  match = /^https?:\/\/github\.com\/([^/#\s]+)\/([^/#\s]+?)(?:\.git)?(?:\/tree\/([^/#\s]+))?\/?$/.exec(spec);
  if (match) return { kind: 'github', owner: match[1], repo: match[2].replace(/\.git$/, ''), ref: (match[3] || '').trim() };
  if (/^[a-z][a-z0-9+.-]*:/i.test(spec)) throw codedError('PLUGIN_SPEC_UNSUPPORTED', 'only registry package names, npm: and GitHub specs are supported');
  let name = spec;
  let versionSpec = 'latest';
  const at = spec.lastIndexOf('@');
  if (at > 0) { name = spec.slice(0, at); versionSpec = spec.slice(at + 1).trim() || 'latest'; }
  if (!/^(@[A-Za-z0-9._-]+\/)?[A-Za-z0-9._-]+$/.test(name)) throw codedError('PLUGIN_SPEC_INVALID', 'invalid npm package name');
  return { kind: 'npm', name, spec: versionSpec };
}
function pluginInstallDirId(pkgName) {
  const base = String(pkgName || '').replace(/^@/, '').replace(/[^a-zA-Z0-9]+/g, '-').replace(/^-+|-+$/g, '').toLowerCase().slice(0, 36) || 'plugin';
  const hash = crypto.createHash('sha1').update(String(pkgName || '')).digest('hex').slice(0, 6);
  return ('pkg-' + base + '-' + hash).slice(0, 64);
}
async function downloadGithubPluginTo(tmpDir, owner, repo, ref) {
  const safeOwner = encodeURIComponent(owner);
  const safeRepo = encodeURIComponent(repo);
  const safeRef = encodeURIComponent(ref || 'HEAD');
  const url = `https://codeload.github.com/${safeOwner}/${safeRepo}/tar.gz/${safeRef}`;
  const buffer = await fetchBufferLimited(url, 24 * 1024 * 1024, 30000);
  const stage = tmpDir + '-gh';
  try {
    extractNpmTarball(buffer, stage, { maxFiles: 2000, maxTotal: 64 * 1024 * 1024 });
    let source = stage;
    const entries = fs.readdirSync(stage, { withFileTypes: true });
    if (!fs.existsSync(path.join(stage, 'package.json')) && entries.length === 1 && entries[0].isDirectory()) source = path.join(stage, entries[0].name);
    fs.cpSync(source, tmpDir, { recursive: true });
  } finally {
    try { fs.rmSync(stage, { recursive: true, force: true }); } catch {}
  }
}
async function checkInstallablePluginDir(dir, directoryId, expectedName) {
  let pkg;
  try { pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')); } catch { throw codedError('PLUGIN_NOT_BUNDLE', 'package.json is missing or invalid'); }
  if (!pkg || typeof pkg !== 'object' || typeof pkg.name !== 'string' || !pkg.name.trim()) throw codedError('PLUGIN_NOT_BUNDLE', 'package.json has no package name');
  const name = pkg.name.trim();
  if (expectedName && name !== expectedName) throw codedError('PLUGIN_UNEXPECTED_PACKAGE', `package name mismatch: expected ${expectedName}, got ${name}`);
  if (name.startsWith('@deepseek-ai/')) throw codedError('PLUGIN_SPEC_UNSUPPORTED', 'host-shipped @deepseek-ai packages are not installable here');
  const dshMeta = readDshPackageManifest(dir, directoryId);
  if (!dshMeta) throw codedError('PLUGIN_NOT_BUNDLE', 'package does not declare a DSH/Cordis plugin');
  return { name, version: typeof pkg.version === 'string' ? pkg.version : dshMeta.version };
}
async function fetchNpmPluginToDir(name, versionSpec, tmpDir) {
  const packument = await fetchNpmPackument(name);
  const versions = packument && packument.versions && typeof packument.versions === 'object' ? packument.versions : {};
  const version = pickNpmVersion(packument, versionSpec || 'latest');
  if (!version || !versions[version]) throw codedError('PLUGIN_VERSION_NOT_FOUND', `no published version for ${name}@${versionSpec || 'latest'}`);
  const exact = parseSemverParts(versionSpec);
  if (exact && String(versionSpec).trim() !== version) throw codedError('PLUGIN_VERSION_NOT_FOUND', `version ${versionSpec} is not published for ${name}`);
  await fetchNpmPackageToDir(name, version, tmpDir, versions[version]);
  return { name, version };
}
function pluginChangeError(code, diagnostic, target, stage) {
  return { changed: false, application: 'failed', stage: stage || 'install', target: target || '', error: { code: code || 'operation-error', diagnostic: String(diagnostic || 'plugin manager operation failed').slice(0, 300) } };
}
async function installPluginBundle(rawSpec, options) {
  const opts = options && typeof options === 'object' ? options : {};
  let tmpDir = '';
  try {
    const parsed = parsePluginManagerSpec(rawSpec);
    let resolvedName = parsed.kind === 'npm' ? parsed.name : '';
    let resolvedVersion = '';
    tmpDir = fs.mkdtempSync(path.join(dataDir, '.plugin-install-'));
    if (parsed.kind === 'npm') {
      const got = await fetchNpmPluginToDir(parsed.name, parsed.spec, tmpDir);
      resolvedName = got.name;
      resolvedVersion = got.version;
    } else {
      await downloadGithubPluginTo(tmpDir, parsed.owner, parsed.repo, parsed.ref);
      let pkg = null;
      try { pkg = JSON.parse(fs.readFileSync(path.join(tmpDir, 'package.json'), 'utf8')); } catch {}
      if (!pkg || typeof pkg.name !== 'string') throw codedError('PLUGIN_NOT_BUNDLE', 'GitHub repository root has no valid package.json');
      resolvedName = pkg.name.trim();
      resolvedVersion = typeof pkg.version === 'string' ? pkg.version : '';
    }
    if (opts.expected && typeof opts.expected === 'object') {
      if (opts.expected.name && resolvedName !== opts.expected.name) throw codedError('PLUGIN_UNEXPECTED_PACKAGE', 'installed package does not match expected name');
      if (opts.expected.version && resolvedVersion !== opts.expected.version) throw codedError('PLUGIN_UNEXPECTED_PACKAGE', 'installed package does not match expected version');
    }
    for (const meta of pluginManagerCatalog.values()) {
      if (pluginManagerPackageName(meta) === resolvedName) return pluginChangeError('already-installed', `${resolvedName} is already installed`, rawSpec || resolvedName, 'install');
    }
    const targetId = pluginInstallDirId(resolvedName);
    const checked = await checkInstallablePluginDir(tmpDir, targetId, resolvedName);
    fs.mkdirSync(pluginsDir, { recursive: true });
    let targetDir = path.join(pluginsDir, targetId);
    let suffix = 1;
    while (fs.existsSync(targetDir)) { targetDir = path.join(pluginsDir, `${targetId}-${++suffix}`); if (suffix > 20) throw codedError('PLUGIN_INSTALL_FAILED', 'cannot allocate plugin directory'); }
    const finalId = path.basename(targetDir);
    fs.cpSync(tmpDir, targetDir, { recursive: true });
    const enabled = opts.enabled !== false && opts.enabled !== 'false';
    const disabled = pluginManagerDisabledSet();
    if (!enabled) { disabled.add(finalId); persistPluginManagerDisabled(); }
    try {
      await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
    } catch (error) {
      try { if (fs.existsSync(targetDir)) fs.rmSync(targetDir, { recursive: true, force: true }); } catch {}
      disabled.delete(finalId); persistPluginManagerDisabled();
      try { await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); }); } catch {}
      return pluginChangeError((error && error.code) || 'operation-error', error && error.message ? error.message : error, resolvedName, 'enable');
    }
    const state = pluginStates.find((item) => item.id === finalId);
    if (enabled && (!state || state.state !== 'loaded')) {
      const reason = state && state.error ? state.error : 'plugin failed to load';
      try { if (fs.existsSync(targetDir)) fs.rmSync(targetDir, { recursive: true, force: true }); } catch {}
      disabled.delete(finalId); persistPluginManagerDisabled();
      try { await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); }); } catch {}
      return pluginChangeError('operation-error', reason, resolvedName, 'enable');
    }
    return { changed: true, application: 'applied', stage: 'enable', target: resolvedName, bundle: resolvedName, version: checked.version || resolvedVersion, enabled, id: finalId };
  } catch (error) {
    return pluginChangeError((error && error.code) || 'operation-error', error && error.message ? error.message : error, rawSpec, 'install');
  } finally {
    if (tmpDir) { try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {} }
  }
}
async function removePluginBundle(target) {
  const meta = resolveLoaderMeta(target);
  if (!meta) return pluginChangeError('unknown-plugin', `plugin not found: ${String(target || '')}`, target, 'remove');
  const root = path.resolve(pluginsDir);
  const dir = path.resolve(meta.dir || '');
  if (!dir.startsWith(root + path.sep) || path.basename(dir) !== meta.id) return pluginChangeError('not-removable', 'plugin directory is outside the managed plugin folder', target, 'remove');
  const name = pluginManagerPackageName(meta) || meta.name || meta.id;
  try {
    await disposeRuntime(meta.id);
    fs.rmSync(dir, { recursive: true, force: true });
    const disabled = pluginManagerDisabledSet();
    if (disabled.delete(meta.id)) persistPluginManagerDisabled();
    const overrides = pluginConfigOverridesMap();
    if (overrides.delete(meta.id)) persistPluginConfigOverrides();
    await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
    return { changed: true, application: 'applied', stage: 'remove', target: name, enabled: false, id: meta.id };
  } catch (error) {
    return pluginChangeError((error && error.code) || 'operation-error', error && error.message ? error.message : error, name, 'remove');
  }
}
async function updatePluginBundle(target, version, options) {
  const opts = options && typeof options === 'object' ? options : {};
  const meta = resolveLoaderMeta(target);
  if (!meta) return { from: '', to: String(version || ''), step: 'check', result: pluginChangeError('unknown-plugin', `plugin not found: ${String(target || '')}`, target, 'install') };
  const name = pluginManagerPackageName(meta);
  const fromVersion = String(meta.version || '');
  if (!name || name.startsWith('@deepseek-ai/')) return { from: fromVersion, to: String(version || ''), step: 'check', result: pluginChangeError('not-removable', 'plugin is not a registry-installed bundle', name || meta.id, 'install') };
  let tmpDir = '';
  let backupDir = '';
  let movedOriginal = false;
  try {
    tmpDir = fs.mkdtempSync(path.join(dataDir, '.plugin-update-'));
    const got = await fetchNpmPluginToDir(name, version && String(version).trim() ? String(version).trim() : 'latest', tmpDir);
    const toVersion = got.version;
    if (toVersion === fromVersion) {
      return { from: fromVersion, to: toVersion, step: 'check', result: { changed: false, application: 'applied', stage: 'install', target: name, bundle: name, version: fromVersion, enabled: !pluginManagerDisabledSet().has(meta.id), id: meta.id } };
    }
    await checkInstallablePluginDir(tmpDir, meta.id, name);
    const pluginsRoot = path.resolve(pluginsDir);
    const originalDir = path.resolve(meta.dir || '');
    if (!originalDir.startsWith(pluginsRoot + path.sep) || path.basename(originalDir) !== meta.id) throw codedError('not-removable', 'plugin directory is outside the managed plugin folder');
    backupDir = fs.mkdtempSync(path.join(dataDir, '.plugin-update-backup-'));
    fs.cpSync(originalDir, path.join(backupDir, 'plugin'), { recursive: true });
    await disposeRuntime(meta.id);
    fs.rmSync(originalDir, { recursive: true, force: true });
    fs.cpSync(tmpDir, originalDir, { recursive: true });
    movedOriginal = true;
    await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
    const enabled = !pluginManagerDisabledSet().has(meta.id);
    const state = pluginStates.find((item) => item.id === meta.id);
    if (enabled && (!state || state.state !== 'loaded')) {
      const reason = state && state.error ? state.error : 'updated plugin failed to load';
      fs.rmSync(originalDir, { recursive: true, force: true });
      fs.cpSync(path.join(backupDir, 'plugin'), originalDir, { recursive: true });
      try { await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); }); } catch {}
      return { from: fromVersion, to: toVersion, step: 'install', result: pluginChangeError('operation-error', reason, name, 'install'), restore: { changed: true, application: 'applied', stage: 'install', target: name, bundle: name, version: fromVersion, enabled } };
    }
    return { from: fromVersion, to: toVersion, step: 'install', result: { changed: true, application: 'applied', stage: 'enable', target: name, bundle: name, version: toVersion, enabled, id: meta.id } };
  } catch (error) {
    if (movedOriginal && backupDir) {
      try {
        const originalDir = path.resolve(meta.dir || '');
        fs.rmSync(originalDir, { recursive: true, force: true });
        fs.cpSync(path.join(backupDir, 'plugin'), originalDir, { recursive: true });
        await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
      } catch {}
    }
    return { from: fromVersion, to: String(version || ''), step: 'install', result: pluginChangeError((error && error.code) || 'operation-error', error && error.message ? error.message : error, name, 'install') };
  } finally {
    if (tmpDir) { try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {} }
    if (backupDir) { try { fs.rmSync(backupDir, { recursive: true, force: true }); } catch {} }
  }
}
async function listPluginRegistryVersions(target) {
  const meta = resolveLoaderMeta(target);
  if (!meta) return { status: 'refused', problem: 'not-found', reason: 'plugin is not installed', attempts: [] };
  const name = pluginManagerPackageName(meta);
  if (!name || name.startsWith('@deepseek-ai/')) return { status: 'refused', problem: 'not-updatable', reason: 'plugin is not a registry-installed bundle', attempts: [] };
  const registry = npmRegistryBase();
  try {
    const packument = await fetchNpmPackument(name);
    const installed = String(meta.version || '');
    const installedParts = parseSemverParts(installed);
    const versions = packument && packument.versions && typeof packument.versions === 'object' ? packument.versions : {};
    const tags = packument && packument['dist-tags'] && typeof packument['dist-tags'] === 'object' ? packument['dist-tags'] : {};
    const time = packument && packument.time && typeof packument.time === 'object' ? packument.time : {};
    const newer = [];
    for (const [version, doc] of Object.entries(versions)) {
      const parts = parseSemverParts(version);
      if (!parts || (installedParts && compareSemver(parts, installedParts) <= 0)) continue;
      const dshMeta = doc && doc.dsh && typeof doc.dsh === 'object' ? doc.dsh : null;
      newer.push({
        version,
        ...(typeof time[version] === 'string' ? { publishedAt: time[version] } : {}),
        tags: Object.entries(tags).filter(([, value]) => value === version).map(([tag]) => tag),
        prerelease: !!parts.pre,
        ...(doc && typeof doc.deprecated === 'string' && doc.deprecated ? { deprecated: doc.deprecated } : {}),
        bundle: !!(dshMeta && dshMeta.bundle && dshMeta.bundle.patch),
      });
    }
    newer.sort((left, right) => compareSemver(parseSemverParts(right.version), parseSemverParts(left.version)));
    const limited = newer.slice(0, 50);
    return { status: 'listed', installed, registry, attempts: [{ registry }], versions: limited, omitted: Math.max(0, newer.length - limited.length) };
  } catch (error) {
    return { status: 'refused', problem: 'network', reason: String(error && error.message ? error.message : error).slice(0, 200), attempts: [{ registry, problem: 'network' }] };
  }
}
function createPluginManagerService() {
  const resolveEntry = (target) => {
    const raw = String(target === undefined || target === null ? '' : target).trim();
    if (!raw) return null;
    for (const meta of pluginManagerCatalog.values()) {
      if (meta.id === raw || meta.name === raw || pluginManagerPackageName(meta) === raw || pluginDshEntryId(meta) === raw || path.basename(meta.dir || '') === raw) return meta;
    }
    return null;
  };
  const entryOf = (meta) => {
    const enabled = !pluginManagerDisabledSet().has(meta.id);
    const state = pluginStates.find((item) => item.id === meta.id);
    const moduleName = pluginManagerPackageName(meta);
    const dependencies = [];
    for (const runtime of pluginRuntimes.values()) {
      if (runtime && runtime.meta && runtime.meta.id === meta.id) for (const dep of runtime.dependencies || []) dependencies.push(String(dep));
    }
    return {
      id: meta.id,
      entryId: meta.id,
      name: meta.name || meta.id,
      moduleName,
      packageName: moduleName,
      bundle: moduleName,
      target: moduleName,
      version: meta.version || '0.0.0',
      description: meta.description || '',
      enabled,
      state: enabled ? ((state && state.state) || 'failed') : 'disabled',
      error: enabled && state ? (state.error || null) : null,
      provides: Array.isArray(meta.provides) ? meta.provides.slice() : [],
      requires: Array.isArray(meta.requires) ? meta.requires.slice() : [],
      config: snapshotPluginConfig(meta.config || {}),
      dependencies,
      dir: meta.dir || null,
    };
  };
  const listEntries = () => Array.from(pluginManagerCatalog.values()).map(entryOf);
  const setEnabled = async (target, enabled) => {
    const meta = resolveEntry(target);
    if (!meta) return { error: { code: 'PLUGIN_NOT_FOUND', diagnostic: 'plugin not found: ' + String(target || '') } };
    const want = enabled !== false && enabled !== 'false';
    const disabled = pluginManagerDisabledSet();
    if (want) disabled.delete(meta.id); else disabled.add(meta.id);
    persistPluginManagerDisabled();
    try {
      await enqueueReload(async () => { await rebuildPluginGraph(pluginsDir); });
      return { ok: true, application: 'reloaded', id: meta.id, enabled: want, plugin: entryOf(meta) };
    } catch (error) {
      return { error: { code: (error && error.code) || 'PLUGIN_TOGGLE_FAILED', diagnostic: String(error && error.message ? error.message : error) } };
    }
  };
  return {
    list: listEntries,
    listPlugins: listEntries,
    listBundles: listEntries,
    get(target) { const meta = resolveEntry(target); return meta ? entryOf(meta) : undefined; },
    inspect(target) { const meta = resolveEntry(target); return meta ? entryOf(meta) : undefined; },
    readBundleDetail(target) { const meta = resolveEntry(target); return meta ? entryOf(meta) : null; },
    setPluginEnabled(target, enabled) { return setEnabled(target, enabled); },
    setBundleEnabled(target, enabled) { return setEnabled(target, enabled); },
    register() { return () => {}; },
    registerBundle() { return () => {}; },
    registries() { return []; },
    listRegistries() { return []; },
    listVersions(target) { return listPluginRegistryVersions(target); },
    listVersionExemptions() { return []; },
    async setVersionExemption() { return { ok: true }; },
    async waitForInstall() { return null; },
    async cancelInstall() { return { ok: true, cancelled: false }; },
    async installBundle(spec, options) { return installPluginBundle(spec, options); },
    async removeBundle(target) { return removePluginBundle(target); },
    async updateBundle(target, version, options) { return updatePluginBundle(target, version, options); },
  };
}

async function rebuildPluginGraph(root) {
  const { candidates, manifestFailures } = scanPluginGraph(root);
  pluginManagerCatalog.clear();
  for (const candidate of candidates) pluginManagerCatalog.set(candidate.meta.id, candidate.meta);
  const disabled = pluginManagerDisabledSet();
  const enabledCandidates = candidates.filter((candidate) => !disabled.has(candidate.meta.id));
  const serviceProviders = new Map();
  for (const candidate of enabledCandidates) {
    for (const service of candidate.meta.provides) if (!serviceProviders.has(service)) serviceProviders.set(service, candidate.meta.id);
  }
  const candidateIds = new Set(enabledCandidates.map((candidate) => candidate.meta.id));
  for (const pluginId of Array.from(pluginRuntimes.keys())) {
    if (!candidateIds.has(pluginId)) await disposeRuntime(pluginId);
  }
  const loadedServices = new Map();
  for (const runtime of pluginRuntimes.values()) {
    runtime.provided.forEach((value, service) => loadedServices.set(service, value));
  }
  const pending = enabledCandidates.filter((candidate) => !pluginRuntimes.has(candidate.meta.id));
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
        if (process.env.ETA_DEBUG_STACK === '1' && error && error.stack) console.warn('[eta-debug-stack] ' + String(error.stack).split('\n').slice(0, 8).join(' | ').slice(0, 1200));
        if (process.env.ETA_DEBUG_STACK === '1' && error && error.stack) console.warn(String(error.stack).split('\n').slice(0, 6).join(' | '));
        failedIds.add(candidate.meta.id);
        loadFailures.set(candidate.meta.id, { candidate, code });
      }
    }
  }

  pluginStates.length = 0;
  for (const candidate of enabledCandidates) {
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
  writeVirtualDshProfile(candidates);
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

function createToolInvocationAgent(pluginId, toolName, params) {
  const requestedId = params && typeof params.sessionId === 'string' && PLUGIN_ID_PATTERN.test(params.sessionId) ? params.sessionId : '';
  const sessionId = requestedId || `${pluginId}:${toolName}`;
  if (pluginInvocationAgents.has(sessionId)) return pluginInvocationAgents.get(sessionId);
  const existing = pluginHostStore.sessions.get(sessionId) || pluginInvocationSessions.get(sessionId);
  if (existing) {
    const cached = { id: sessionId, status: 'idle', session: existing, inject() {}, requestHeader() { return undefined; }, requestContext() { return undefined; } };
    cached.ctx = { effect(fn) { try { const disposer = typeof fn === 'function' ? fn() : undefined; return typeof disposer === 'function' ? disposer : () => {}; } catch { return () => {}; } }, on() {} };
    pluginInvocationAgents.set(sessionId, cached);
    return cached;
  }
  const events = [];
  const session = {
    id: sessionId,
    header: { id: sessionId, cwd: process.cwd(), createdAt: Date.now() },
    meta: { cwd: process.cwd() },
    createdAt: Date.now(),
    append(type, data) {
      if (events.length >= 512) events.shift();
      const event = { type: String(type || 'event').slice(0, 80), seq: events.length + 1, time: Date.now(), data: JSON.parse(JSON.stringify(data === undefined ? null : data)) };
      events.push(event);
      return event;
    },
    get events() { return events.slice(); },
    get seq() { return events.length; },
    requestHeader() { return undefined; },
    requestContext() { return undefined; },
    deriveMessages() { return events.slice(); },
  };
  const agent = {
    id: sessionId,
    status: 'idle',
    session,
    inject() {},
    requestHeader() { return undefined; },
    requestContext() { return undefined; },
  };
  agent.ctx = { effect(fn) { try { const disposer = typeof fn === 'function' ? fn() : undefined; return typeof disposer === 'function' ? disposer : () => {}; } catch { return () => {}; } }, on() {} };
  pluginInvocationSessions.set(sessionId, session);
  pluginInvocationAgents.set(sessionId, agent);
  return agent;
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
  let exec = null;
  try {
    for (const guard of (runtime.guards || []).slice()) {
      let reason = null;
      try { reason = guard({ callId: `sidecar-${Date.now()}`, name: toolName, arguments: args, signal: controller.signal }); } catch (error) { reason = String(error && error.message ? error.message : error); }
      if (typeof reason === 'string' && reason) throw codedError('PLUGIN_TOOL_DENIED', reason.slice(0, 300));
    }
    const invocationAgent = createToolInvocationAgent(pluginId, toolName, params);
    exec = { signal: controller.signal, pluginId, tool: toolName, callId: `sidecar-${Date.now()}`, agent: invocationAgent, deferContext() {}, concludeTurn() {} };
    const result = await withTimeout(
      Promise.resolve().then(() => tool.execute(args, exec)),
      runtime.meta.timeoutMs,
      'PLUGIN_TIMEOUT',
    );
    let serialized;
    try {
      serialized = JSON.parse(JSON.stringify(result === undefined ? null : result));
    } catch {
      throw codedError('PLUGIN_RESULT_INVALID', 'plugin tool result is not JSON serializable');
    }
    try { pluginEventBus.emit(pluginId, 'tools/result', [exec, { isError: false, value: serialized }]); } catch (eventError) { console.warn(`[eta-sidecar:${pluginId}] tools/result listener failed`, String(eventError)); }
    finishPluginCall(pluginId, startedAt, null);
    return serialized;
  } catch (error) {
    const normalized = error && error.code
      ? error
      : codedError('PLUGIN_EXECUTION_FAILED', String(error && error.message ? error.message : error));
    try { if (exec) pluginEventBus.emit(pluginId, 'tools/result', [exec, { isError: true, error: normalized }]); } catch {}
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

function dshGoRecordFor(params) {
  const key = typeof params.pluginId === 'string' && params.pluginId ? params.pluginId
    : (typeof params.pkg === 'string' && params.pkg ? params.pkg : '');
  if (!key) return undefined;
  if (dshGoHostStore.has(key)) return dshGoHostStore.get(key);
  for (const record of dshGoHostStore.values()) {
    if (record.pkg === key || record.manifest?.pkg === key || record.pluginId === key || record.pluginId.endsWith(`.${key}`)) return record;
  }
  return undefined;
}

function dshGoContributionsSnapshot(params = {}) {
  const locale = typeof params.locale === 'string' ? params.locale : 'zh-CN';
  const plugins = [];
  for (const record of dshGoHostStore.values()) {
    const manifest = record.manifest || dshGoReadManifest({ dir: record.dir, id: record.pluginId, name: record.pkg });
    const contributes = manifest?.contributes || {};
    plugins.push({
      pluginId: record.pluginId,
      pkg: record.pkg,
      title: manifest?.title,
      icon: manifest?.icon,
      capabilities: manifest?.capabilities || [],
      wants: manifest?.wants || [],
      contributes,
      locale,
      registered: {
        panels: Array.from(record.panels.keys()).sort(),
        strips: Array.from(record.strips.keys()).sort(),
        handlers: Array.from(record.handlers.keys()).sort(),
        turnNotes: Array.from(record.turnNotes.keys()).sort(),
        media: Array.from(record.media.keys()).sort(),
        micro: Array.from(record.micro.keys()).sort(),
        mcpServers: Array.from(record.mcpServers.values()).map((entry) => ({ ...entry })),
      },
      issues: record.issues.slice(0, 16),
    });
  }
  plugins.sort((left, right) => left.pluginId.localeCompare(right.pluginId));
  return { v: 1, rev: dshGoRevision, plugins };
}

function dshGoResolveRelativeFile(dir, relative) {
  if (typeof relative !== 'string' || !relative) return '';
  const clean = relative.replace(/\\/g, '/').replace(/^\.\//, '');
  if (!clean || clean.startsWith('/') || clean.split('/').some((part) => !part || part === '.' || part === '..')) return '';
  const base = path.resolve(dir);
  const target = path.resolve(base, clean);
  if (target !== base && !target.startsWith(base + path.sep)) return '';
  return target;
}

function dshGoClientFor(params = {}) {
  const record = dshGoRecordFor(params);
  if (!record) throw codedError('DSH_GO_PLUGIN_NOT_FOUND', 'DSH Go native plugin is not registered');
  let pkg = null;
  try { pkg = JSON.parse(fs.readFileSync(path.join(record.dir, 'package.json'), 'utf8')); } catch {}
  if (!pkg || typeof pkg !== 'object') return { v: 1, pluginId: record.pluginId, pkg: record.pkg, hasClient: false };
  const clientExport = pkg.exports && typeof pkg.exports === 'object' ? pkg.exports['./client'] : undefined;
  let relative = '';
  if (typeof clientExport === 'string') relative = clientExport;
  else if (clientExport && typeof clientExport === 'object') {
    relative = clientExport.default || clientExport.import || clientExport.require || clientExport.browser || '';
    if (relative && typeof relative === 'object') relative = relative.default || relative.import || relative.browser || '';
  }
  if (!relative && pkg.dsh && pkg.dsh.client && typeof pkg.dsh.client === 'object') {
    relative = pkg.dsh.client.entry || pkg.dsh.client.main || pkg.dsh.client.bundle || '';
  }
  if (!relative && pkg.dshGo && pkg.dshGo.client && typeof pkg.dshGo.client === 'string') relative = pkg.dshGo.client;
  const target = dshGoResolveRelativeFile(record.dir, typeof relative === 'string' ? relative : '');
  if (!target) return { v: 1, pluginId: record.pluginId, pkg: record.pkg, title: record.manifest?.title, hasClient: false };
  try {
    const stat = fs.statSync(target);
    if (!stat.isFile() || stat.size > 2 * 1024 * 1024) return { v: 1, pluginId: record.pluginId, pkg: record.pkg, hasClient: false, reason: 'client bundle missing or too large' };
    const source = fs.readFileSync(target, 'utf8');
    return {
      v: 1,
      pluginId: record.pluginId,
      pkg: typeof pkg.name === 'string' ? pkg.name : record.pkg,
      title: record.manifest?.title || pkg.dshGo?.title || pkg.name,
      version: typeof pkg.version === 'string' ? pkg.version : '',
      entry: path.relative(path.resolve(record.dir), target),
      hasClient: true,
      source,
      inject: Array.isArray(pkg.dsh?.client?.inject) ? pkg.dsh.client.inject.filter((item) => typeof item === 'string').slice(0, 24) : [],
    };
  } catch {
    return { v: 1, pluginId: record.pluginId, pkg: record.pkg, hasClient: false };
  }
}

function dshGoMcpServers() {
  const servers = [];
  for (const record of dshGoHostStore.values()) {
    for (const entry of record.mcpServers.values()) {
      servers.push({ pluginId: record.pluginId, pkg: record.pkg, id: entry.id, name: entry.name, command: entry.command, args: entry.args.slice(0, 16), trusted: false });
    }
  }
  return { v: 1, servers };
}

function dshGoMediaFor(params = {}) {
  const record = dshGoRecordFor(params);
  if (!record) throw codedError('DSH_GO_PLUGIN_NOT_FOUND', 'DSH Go native plugin is not registered');
  const id = dshGoSafeId(params.id, '');
  const handler = id ? record.media.get(id) : undefined;
  if (typeof handler !== 'function') throw codedError('DSH_GO_MEDIA_NOT_FOUND', 'no media handler registered');
  return Promise.resolve(handler(dshGoParseEventScope(params.scope), {
    key: typeof params.key === 'string' ? params.key.slice(0, 128) : undefined,
    locale: typeof params.locale === 'string' ? params.locale : 'zh-CN',
    signal: new AbortController().signal,
  })).then((value) => {
    if (!value || typeof value !== 'object') throw codedError('DSH_GO_MEDIA_INVALID', 'media handler returned no body');
    const body = Buffer.isBuffer(value.body) || value.body instanceof Uint8Array ? Buffer.from(value.body) : null;
    if (!body || body.length < 1 || body.length > 16 * 1024 * 1024) throw codedError('DSH_GO_MEDIA_INVALID', 'invalid media body');
    const allowed = new Set(['audio/mpeg', 'audio/wav', 'audio/ogg', 'audio/mp4', 'audio/aac']);
    const contentType = allowed.has(value.contentType) ? value.contentType : 'audio/mpeg';
    return { v: 1, pluginId: record.pluginId, id, contentType, bytes: body.length, base64: body.toString('base64') };
  });
}

function dshGoStaticView(record, panelId) {
  const manifest = record.manifest || dshGoReadManifest({ dir: record.dir, id: record.pluginId, name: record.pkg });
  const panels = manifest?.contributes?.panels;
  if (!Array.isArray(panels)) return undefined;
  const declared = panels.find((entry) => entry && entry.id === panelId);
  if (!declared || typeof declared.view !== 'string' || !declared.view) return undefined;
  const relative = declared.view.replace(/\\/g, '/').replace(/^\.\//, '');
  if (!relative || relative.startsWith('/') || relative.split('/').some((part) => !part || part === '.' || part === '..')) return undefined;
  try {
    const file = path.resolve(record.dir, relative);
    const root = path.resolve(record.dir) + path.sep;
    if (!file.startsWith(root)) return undefined;
    const stat = fs.statSync(file);
    if (!stat.isFile() || stat.size > 32 * 1024) return undefined;
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return undefined;
  }
}

const dshGoLiveDataStore = new Map();
const DSH_GO_DATA_IDLE_MS = 15000;

function dshGoDataKeyId(surface, id) {
  return !surface || surface === 'panel' ? id : `${surface}:${id}`;
}

function dshGoDataKey(pluginId, id, scope) {
  const normalized = dshGoParseEventScope(scope);
  const pairs = Object.keys(normalized).sort().map((key) => [key, normalized[key]]);
  return `${pluginId}::${id}::${JSON.stringify(pairs)}`;
}

function dshGoNormalizeStripValue(value) {
  if (!value || typeof value !== 'object') return { text: null };
  const rawText = typeof value.text === 'string' ? value.text : '';
  const text = rawText.replace(/[\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 24);
  const out = { text: text || null };
  if (typeof value.icon === 'string' && /^[a-z][a-z0-9-]{0,31}$/.test(value.icon)) out.icon = value.icon;
  if (['good', 'warn', 'bad', 'info', 'muted'].includes(value.tone)) out.tone = value.tone;
  return out;
}

function dshGoNormalizeTurnNotes(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
  const out = {};
  const keys = Object.keys(value).sort((a, b) => Number(a) - Number(b)).slice(-64);
  for (const key of keys) {
    const item = value[key];
    if (!item || typeof item !== 'object') continue;
    const text = String(item.text == null ? '' : item.text).replace(/[\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 80);
    if (!text) continue;
    const note = { text };
    if (['good', 'warn', 'bad', 'info', 'muted'].includes(item.tone)) note.tone = item.tone;
    out[key] = note;
  }
  return out;
}

function dshGoCloneJson(value, maxBytes = 32 * 1024) {
  try {
    const cleaned = value === undefined ? null : value;
    const text = JSON.stringify(cleaned);
    if (text === undefined) return null;
    if (Buffer.byteLength(text) > maxBytes) return undefined;
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

function dshGoDisposeLiveData(key) {
  const entry = dshGoLiveDataStore.get(key);
  if (!entry) return;
  clearTimeout(entry.timer);
  try { if (typeof entry.cancel === 'function') entry.cancel(); } catch {}
  dshGoLiveDataStore.delete(key);
}

function dshGoTouchLiveData(entry) {
  entry.updatedAt = Date.now();
  clearTimeout(entry.timer);
  entry.timer = setTimeout(() => {
    if (entry.cancelKey && dshGoLiveDataStore.get(entry.cancelKey) === entry) dshGoDisposeLiveData(entry.cancelKey);
  }, DSH_GO_DATA_IDLE_MS);
  if (entry.timer && typeof entry.timer.unref === 'function') entry.timer.unref();
}

async function dshGoCollectData(record, id, dataFn, scope, caps, timeoutMs = 1500) {
  if (typeof dataFn !== 'function') return null;
  const key = dshGoDataKey(record.pluginId, id, scope);
  dshGoDisposeLiveData(key);
  return await new Promise((resolve) => {
    let settled = false;
    let firstTimer;
    const entry = {
      pluginId: record.pluginId,
      id,
      scope: dshGoParseEventScope(scope),
      data: null,
      updatedAt: 0,
      cancel: null,
      timer: null,
      cancelKey: key,
    };
    const finishFirst = (value) => {
      if (settled) return;
      settled = true;
      clearTimeout(firstTimer);
      resolve(value);
    };
    const emit = (value) => {
      const clean = dshGoCloneJson(value);
      if (clean !== undefined) {
        entry.data = clean;
        dshGoTouchLiveData(entry);
      }
      finishFirst(entry.data);
    };
    dshGoLiveDataStore.set(key, entry);
    dshGoTouchLiveData(entry);
    firstTimer = setTimeout(() => finishFirst(entry.data), timeoutMs);
    if (firstTimer && typeof firstTimer.unref === 'function') firstTimer.unref();
    try {
      const result = dataFn(entry.scope, emit, caps);
      if (typeof result === 'function') entry.cancel = result;
      else if (result && typeof result.then === 'function') {
        result.then((maybeCancel) => {
          if (typeof maybeCancel !== 'function') return;
          if (dshGoLiveDataStore.get(key) === entry) entry.cancel = maybeCancel;
          else { try { maybeCancel(); } catch {} }
        }).catch(() => {});
      }
    } catch {
      finishFirst(null);
    }
  });
}

async function dshGoLiveDataSnapshot(params = {}) {
  const record = dshGoRecordFor(params);
  if (!record) throw codedError('DSH_GO_PLUGIN_NOT_FOUND', 'DSH Go native plugin is not registered');
  const id = dshGoSafeId(params.id, '');
  if (!id) throw codedError('DSH_GO_VIEW_ID_INVALID', 'panel id is required');
  const surface = typeof params.surface === 'string' && params.surface ? params.surface : 'panel';
  const keyId = dshGoDataKeyId(surface, id);
  const key = dshGoDataKey(record.pluginId, keyId, params.scope);
  if (!dshGoLiveDataStore.has(key)) {
    const scope = dshGoParseEventScope(params.scope);
    const caps = { protocol: 1, app: 'eta-sidecar', locale: typeof params.locale === 'string' ? params.locale : 'zh-CN', surfaces: [], components: [] };
    if (surface === 'strip') {
      const registered = record.strips.get(id);
      if (registered && typeof registered.data === 'function') {
        await dshGoCollectData(record, keyId, (dataScope, emit, dataCaps) => registered.data(dataScope, (value) => emit(dshGoNormalizeStripValue(value)), dataCaps), scope, caps);
      }
    } else if (surface === 'turnNote') {
      const dataFn = record.turnNotes.get(id);
      if (typeof dataFn === 'function') {
        await dshGoCollectData(record, keyId, (dataScope, emit, dataCaps) => {
          const push = (value) => emit(dshGoNormalizeTurnNotes(value));
          const result = dataFn(dataScope, push, dataCaps);
          if (result && typeof result.then === 'function') {
            return result.then((resolved) => {
              if (typeof resolved === 'function') return resolved;
              if (resolved && typeof resolved === 'object') push(resolved);
              return undefined;
            });
          }
          if (result && typeof result === 'object' && typeof result !== 'function') push(result);
          return typeof result === 'function' ? result : undefined;
        }, scope, caps);
      }
    } else if (surface === 'micro') {
      const registered = record.micro.get(id);
      if (registered && typeof registered.data === 'function') {
        await dshGoCollectData(record, keyId, registered.data, scope, caps);
      }
    }
  }
  const entry = dshGoLiveDataStore.get(key);
  if (!entry) return { v: 1, active: false, data: null, updatedAt: 0, rev: dshGoRevision };
  dshGoTouchLiveData(entry);
  return { v: 1, active: true, data: entry.data, updatedAt: entry.updatedAt, rev: dshGoRevision };
}

async function dshGoView(params = {}) {
  const record = dshGoRecordFor(params);
  if (!record) throw codedError('DSH_GO_PLUGIN_NOT_FOUND', 'DSH Go native plugin is not registered');
  const id = dshGoSafeId(params.id, '');
  if (!id) throw codedError('DSH_GO_VIEW_ID_INVALID', 'panel id is required');
  const panel = record.panels.get(id);
  const scope = dshGoParseEventScope(params.scope);
  const locale = typeof params.locale === 'string' ? params.locale : 'zh-CN';
  const caps = {
    protocol: 1,
    app: 'eta-sidecar',
    locale,
    surfaces: Array.isArray(params.surfaces) ? params.surfaces.slice(0, 64) : [],
    components: Array.isArray(params.components) ? params.components.slice(0, 128) : [],
  };
  let view = panel?.view;
  if (typeof view === 'function') {
    try { view = await view(scope, caps); } catch (error) { throw codedError('DSH_GO_VIEW_FAILED', String(error && error.message ? error.message : error)); }
  }
  if (view === undefined || view === null) view = dshGoStaticView(record, id);
  if (view === undefined || view === null) throw codedError('DSH_GO_VIEW_NOT_FOUND', 'no view registered for panel');
  const data = panel?.data ? await dshGoCollectData(record, dshGoDataKeyId('panel', id), panel.data, scope, caps) : null;
  return { v: 1, pluginId: record.pluginId, pkg: record.pkg, id, view: JSON.parse(JSON.stringify(view)), data, rev: dshGoRevision };
}


const dshGoPendingStore = new Map();

function dshGoClampText(value, max) {
  const text = typeof value === 'string' ? value : (value === undefined || value === null ? '' : String(value));
  return text.length > max ? text.slice(0, max) : text;
}

function dshGoNormalizeEffects(raw, options = {}) {
  const deferred = options.deferred === true;
  const list = Array.isArray(raw) ? raw : (raw === undefined || raw === null ? [] : [raw]);
  const out = [];
  const pushShorthand = (key, value) => {
    if (key === 'insert') out.push({ type: 'insert', text: dshGoClampText(value, 2000) });
    else if (key === 'toast') out.push({ type: 'toast', text: dshGoClampText(value, 40) });
    else if (key === 'copy') out.push({ type: 'copy', text: dshGoClampText(value, 8000) });
    else if (key === 'link') {
      const url = typeof value === 'string' ? value : '';
      if (/^https:\/\//i.test(url) && url.length <= 2048) out.push({ type: 'link', url });
    } else if (key === 'open') {
      if (!deferred && typeof value === 'string' && value.length <= 128) out.push({ type: 'open', page: value });
    } else if (key === 'command') {
      if (!deferred) {
        if (typeof value === 'string') out.push({ type: 'command', name: value.slice(0, 64) });
        else if (value && typeof value === 'object' && typeof value.name === 'string') {
          const effect = { type: 'command', name: value.name.slice(0, 64) };
          if (typeof value.args === 'string') effect.args = value.args.slice(0, 500);
          out.push(effect);
        }
      }
    } else if (key === 'refresh') {
      if (!deferred) {
        const effect = { type: 'refresh' };
        if (typeof value === 'string' && value) effect.id = value.slice(0, 64);
        out.push(effect);
      }
    } else if (key === 'patch') {
      if (value && typeof value === 'object') {
        try {
          if (Buffer.byteLength(JSON.stringify(value)) <= 16 * 1024) out.push({ type: 'patch', data: value });
        } catch {}
      }
    }
  };
  for (const item of list) {
    if (!item || typeof item !== 'object') continue;
    if (typeof item.type === 'string') {
      const type = item.type;
      if (type === 'insert') out.push({ type, text: dshGoClampText(item.text, 2000) });
      else if (type === 'toast') out.push({ type, text: dshGoClampText(item.text, 40) });
      else if (type === 'copy') out.push({ type, text: dshGoClampText(item.text, 8000) });
      else if (type === 'link') {
        if (!deferred && typeof item.url === 'string' && /^https:\/\//i.test(item.url) && item.url.length <= 2048) out.push({ type, url: item.url });
      } else if (type === 'open') {
        if (!deferred && typeof item.page === 'string' && item.page.length <= 128) out.push({ type, page: item.page });
      } else if (type === 'command') {
        if (!deferred && typeof item.name === 'string') {
          const effect = { type, name: item.name.slice(0, 64) };
          if (typeof item.args === 'string') effect.args = item.args.slice(0, 500);
          out.push(effect);
        }
      } else if (type === 'refresh') {
        if (!deferred) {
          const effect = { type };
          if (typeof item.id === 'string' && item.id) effect.id = item.id.slice(0, 64);
          out.push(effect);
        }
      } else if (type === 'audio') {
        if (!deferred && (item.op === 'play' || item.op === 'stop')) {
          const effect = { type: 'audio', op: item.op };
          if (typeof item.instance === 'string' && item.instance) effect.instance = item.instance.slice(0, 64);
          if (typeof item.src === 'string' && item.src.startsWith('media:')) effect.src = item.src.slice(0, 96);
          if (typeof item.key === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(item.key)) effect.key = item.key;
          out.push(effect);
        }
      } else if (type === 'patch') {
        if (item.data && typeof item.data === 'object') {
          try {
            if (Buffer.byteLength(JSON.stringify(item.data)) <= 16 * 1024) {
              const effect = { type, data: item.data };
              if (typeof item.id === 'string' && item.id) effect.id = item.id.slice(0, 64);
              out.push(effect);
            }
          } catch {}
        }
      }
    } else {
      for (const key of Object.keys(item)) pushShorthand(key, item[key]);
    }
    if (out.length >= 4) break;
  }
  return out.slice(0, 4);
}

function dshGoSettlePending(record, pendingId, raw) {
  const entry = dshGoPendingStore.get(pendingId);
  if (!entry || entry.settled) return;
  entry.settled = true;
  try {
    const effects = dshGoNormalizeEffects(raw, { deferred: true });
    entry.result = { status: 'done', pending: pendingId, effects };
  } catch {
    entry.result = { status: 'void', pending: pendingId, reason: 'error' };
  }
  const timer = setTimeout(() => dshGoPendingStore.delete(pendingId), 60_000);
  if (timer && typeof timer.unref === 'function') timer.unref();
}

function dshGoPendingFor(params = {}) {
  const record = dshGoRecordFor(params);
  const pendingId = typeof params.pending === 'string' ? params.pending : (typeof params.id === 'string' ? params.id : '');
  const entry = dshGoPendingStore.get(pendingId);
  if (!entry || (record && entry.owner !== record.pluginId)) return { v: 1, done: false };
  if (!entry.settled) return { v: 1, done: false, pending: pendingId, label: entry.label };
  dshGoPendingStore.delete(pendingId);
  return { v: 1, done: true, ...entry.result };
}

async function dshGoInvoke(params = {}) {
  const record = dshGoRecordFor(params);
  if (!record) throw codedError('DSH_GO_PLUGIN_NOT_FOUND', 'DSH Go native plugin is not registered');
  const id = dshGoSafeId(params.id || params.contributionId, '');
  if (!id) throw codedError('DSH_GO_INVOKE_ID_INVALID', 'contribution id is required');
  const panel = record.panels.get(id);
  const action = typeof params.action === 'string' ? params.action : '';
  const handler = action && panel?.actions && typeof panel.actions[action] === 'function'
    ? panel.actions[action]
    : record.handlers.get(id);
  if (typeof handler !== 'function') {
    const declared = dshGoContributionsSnapshot().plugins.find((item) => item.pluginId === record.pluginId);
    const staticEffect = declared ? ['composer.actions', 'message.actions', 'composer.tools', 'session.actions']
      .flatMap((surface) => (Array.isArray(declared.contributes[surface]) ? declared.contributes[surface] : []))
      .find((entry) => entry && entry.id === id)?.effect : undefined;
    if (staticEffect !== undefined) return { v: 1, pluginId: record.pluginId, id, effects: dshGoNormalizeEffects(staticEffect) };
    throw codedError('DSH_GO_HANDLER_NOT_FOUND', 'no handler registered for contribution');
  }
  const scope = dshGoParseEventScope(params.scope);
  if (typeof params.draft === 'string') scope.draft = params.draft.slice(0, 16 * 1024);
  if (typeof params.clipboard === 'string') scope.clipboard = params.clipboard.slice(0, 16 * 1024);
  if (typeof params.message === 'string') scope.message = params.message.slice(0, 16 * 1024);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3000);
  const event = {
    surface: typeof params.surface === 'string' ? params.surface : 'composer.actions',
    id,
    action: action || undefined,
    value: params.value,
    locale: typeof params.locale === 'string' ? params.locale : 'zh-CN',
    signal: controller.signal,
  };
  try {
    const raw = await Promise.race([
      Promise.resolve(handler(scope, event)),
      new Promise((_, reject) => {
        controller.signal.addEventListener('abort', () => reject(codedError('DSH_GO_INVOKE_TIMEOUT', 'native plugin handler timed out')), { once: true });
      }),
    ]);
    if (raw === undefined || raw === null) return { v: 1, pluginId: record.pluginId, id, effects: [] };
    if (raw && typeof raw === 'object' && !Array.isArray(raw) && raw.pending !== undefined && raw.result !== undefined) {
      const pendingSpec = raw.pending === true ? {} : (raw.pending && typeof raw.pending === 'object' ? raw.pending : {});
      const pendingId = 'p' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);
      const label = dshGoClampText(pendingSpec.label || '处理中', 16);
      const timeoutMs = Math.max(1000, Math.min(60000, Number(pendingSpec.timeoutMs) || 30000));
      const entry = { owner: record.pluginId, label, settled: false, result: null };
      dshGoPendingStore.set(pendingId, entry);
      const pendingController = new AbortController();
      const pendingTimer = setTimeout(() => {
        if (entry.settled) return;
        entry.settled = true;
        entry.result = { status: 'void', pending: pendingId, reason: 'timeout' };
        try { pendingController.abort(); } catch {}
        const cleanup = setTimeout(() => dshGoPendingStore.delete(pendingId), 60_000);
        if (cleanup && typeof cleanup.unref === 'function') cleanup.unref();
      }, timeoutMs);
      if (pendingTimer && typeof pendingTimer.unref === 'function') pendingTimer.unref();
      const finishPending = (value) => {
        if (entry.settled) return;
        clearTimeout(pendingTimer);
        dshGoSettlePending(record, pendingId, value);
      };
      Promise.resolve().then(() => {
        if (typeof raw.result === 'function') return raw.result(pendingController.signal);
        return raw.result;
      }).then(finishPending).catch(() => {
        if (entry.settled) return;
        clearTimeout(pendingTimer);
        entry.settled = true;
        entry.result = { status: 'void', pending: pendingId, reason: 'error' };
      });
      return { v: 1, pluginId: record.pluginId, id, effects: [], pending: { id: pendingId, label, timeoutMs } };
    }
    const effects = dshGoNormalizeEffects(raw);
    return { v: 1, pluginId: record.pluginId, id, effects: JSON.parse(JSON.stringify(effects)) };
  } finally {
    clearTimeout(timer);
  }
}

async function dshGoHook(params = {}) {
  const action = typeof params.action === 'string' ? params.action : '';
  if (action === 'before-send') {
    const text = typeof params.text === 'string' ? params.text : '';
    for (const record of dshGoHostStore.values()) {
      for (const handler of record.beforeSendHandlers) {
        try {
          const result = await Promise.race([
            Promise.resolve(handler({ text })),
            new Promise((resolve) => setTimeout(() => resolve(undefined), 120)),
          ]);
          if (result && typeof result === 'object' && result.allow === false) {
            return { allow: false, warning: typeof result.warning === 'string' ? result.warning : undefined };
          }
        } catch {}
      }
    }
    return { allow: true, text };
  }
  if (action === 'event') {
    const name = typeof params.event === 'string' ? params.event : '';
    const scope = dshGoParseEventScope(params.scope);
    for (const record of dshGoHostStore.values()) {
      const handlers = record.eventHandlers.get(name) || [];
      for (const handler of handlers) {
        try { await Promise.resolve(handler({ ...scope, event: name })); } catch {}
      }
    }
    return { ok: true };
  }
  throw codedError('DSH_GO_HOOK_INVALID', 'unsupported hook action');
}

const server = http.createServer((req, res) => {
  const pathname = (req.url || '').split('?')[0];
  if (dshGoWebServer.handle(req, res)) return;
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
  const isLlmStream = req.method === 'POST' && pathname === '/llm/stream';
  if (req.method !== 'POST' || (pathname !== '/rpc' && !isLlmStream)) {
    send(res, 404, { ok: false, error: { code: 'SIDECAR_NOT_FOUND', message: 'not found' } });
    return;
  }
  if ((req.headers['x-eta-sidecar-token'] || '') !== token) {
    send(res, 401, { ok: false, error: { code: 'SIDECAR_UNAUTHORIZED', message: 'invalid token' } });
    return;
  }
  if (isLlmStream) {
    let streamSize = 0;
    const streamChunks = [];
    let streamAborted = false;
    req.on('data', (chunk) => {
      if (streamAborted) return;
      streamSize += chunk.length;
      if (streamSize > MAX_LLM_REQUEST) {
        streamAborted = true;
        send(res, 413, { ok: false, error: { code: 'SIDECAR_REQUEST_TOO_LARGE', message: 'request too large' } });
        req.destroy();
        return;
      }
      streamChunks.push(chunk);
    });
    req.on('end', () => {
      if (streamAborted || res.writableEnded) return;
      let options;
      try {
        options = JSON.parse(Buffer.concat(streamChunks).toString('utf8'));
      } catch {
        fail(res, 'SIDECAR_REQUEST_INVALID', 'request must be JSON');
        return;
      }
      if (!options || typeof options !== 'object' || Array.isArray(options)) {
        fail(res, 'SIDECAR_REQUEST_INVALID', 'request must be a JSON object');
        return;
      }
      res.writeHead(200, {
        'Content-Type': 'application/x-ndjson; charset=utf-8',
        'Cache-Control': 'no-cache',
        'X-Accel-Buffering': 'no',
      });
      if (typeof res.flushHeaders === 'function') res.flushHeaders();
      const controller = new AbortController();
      let finished = false;
      res.on('close', () => { if (!finished) controller.abort(); });
      const writeLine = (payload) => {
        if (finished || res.writableEnded) return;
        res.write(`${JSON.stringify(payload)}\n`);
      };
      (async () => {
        try {
          const streamOptions = { ...options, signal: controller.signal };
          for await (const chunk of streamSidecarLlm(streamOptions)) {
            if (controller.signal.aborted) break;
            writeLine({ type: 'chunk', chunk });
          }
          writeLine({ type: 'done' });
        } catch (error) {
          writeLine({ type: 'error', error: { code: (error && error.code) || 'LLM_STREAM_FAILED', message: error && error.message ? String(error.message) : String(error) } });
        } finally {
          finished = true;
          try { res.end(); } catch {}
        }
      })();
    });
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
      } else if (method === 'llm.providers') {
        send(res, 200, { ok: true, result: {
          routes: Array.from(sidecarLlmAdapters.keys()),
          providers: Array.from(sidecarLlmAdapters.values()).map((registration) => ({ ...registration.provider })),
          configurableProviders: Array.from(sidecarLlmConfigurableProviders.values()).map((entry) => cloneLlmJson(entry)),
          revision: sidecarLlmRevision,
          discovery: sidecarLlmDiscovery.size,
        } });
      } else if (method === 'llm.models') {
        const route = typeof params.provider === 'string' && params.provider ? params.provider : (sidecarLlmAdapters.keys().next().value || '');
        if (!sidecarLlmAdapters.has(route)) fail(res, 'LLM_NO_ADAPTER', `no adapter registered for provider "${route}"`);
        else send(res, 200, { ok: true, result: { provider: route, models: await llmListModels(route) } });
      } else if (method === 'plugins.reload') {
        send(res, 200, { ok: true, result: await enqueueReload(() => reloadPlugins(params)) });
      } else if (method === 'dshgo.contributions') {
        send(res, 200, { ok: true, result: dshGoContributionsSnapshot(params) });
      } else if (method === 'dshgo.view') {
        send(res, 200, { ok: true, result: await dshGoView(params) });
      } else if (method === 'dshgo.invoke') {
        send(res, 200, { ok: true, result: await dshGoInvoke(params) });
      } else if (method === 'dshgo.hooks') {
        send(res, 200, { ok: true, result: await dshGoHook(params) });
      } else if (method === 'dshgo.data') {
        send(res, 200, { ok: true, result: await dshGoLiveDataSnapshot(params) });
      } else if (method === 'dshgo.pending') {
        send(res, 200, { ok: true, result: dshGoPendingFor(params) });
      } else if (method === 'dshgo.client') {
        send(res, 200, { ok: true, result: dshGoClientFor(params) });
      } else if (method === 'dshgo.media') {
        send(res, 200, { ok: true, result: await dshGoMediaFor(params) });
      } else if (method === 'dshgo.mcpServers') {
        send(res, 200, { ok: true, result: dshGoMcpServers() });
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

const shutdownSidecarPty = () => {
  for (const child of sidecarPtyChildren) { try { child.kill('SIGKILL'); } catch {} }
  sidecarPtyChildren.clear();
};
process.once('exit', shutdownSidecarPty);
for (const signalName of ['SIGTERM', 'SIGINT']) {
  process.once(signalName, () => { shutdownSidecarPty(); process.exit(0); });
}
server.on('upgrade', (req, socket, head) => {
  if (!dshGoWebServer.handleUpgrade(req, socket, head)) { try { socket.destroy(); } catch {} }
});
server.listen(port, '127.0.0.1', () => {
  const actualPort = server.address() && typeof server.address() === 'object' ? server.address().port : port;
  dshGoWebServer.setListeningPort(actualPort);
  console.log(`[eta-sidecar] listening on http://127.0.0.1:${port} (protocol 1)`);
});