// 运行：node --test sidecar/node/cordis-scope.test.mjs
// r92 Cordis 作用域、嵌套 Fiber 生命周期、共享 DSH 宿主服务与宿主回调协议回归。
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

function writePlugin(root, id, files, plugin = {}) {
  const dir = path.join(root, id);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'plugin.json'), JSON.stringify({
    id,
    name: id,
    version: '1.0.0',
    entry: 'index.mjs',
    compat: 'cordis',
    ...plugin,
  }));
  for (const [name, content] of Object.entries(files)) fs.writeFileSync(path.join(dir, name), content);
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
    const timer = setTimeout(() => reject(new Error(`sidecar did not start: ${output}`)), 6000);
    const onData = (chunk) => {
      output += chunk.toString('utf8');
      if (output.includes('[eta-sidecar] listening on')) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => { clearTimeout(timer); reject(new Error(`sidecar exited early (${code}): ${output}`)); });
  });
}

async function startSidecar(pluginsDir, extraArgs = []) {
  const port = await freePort();
  const token = 'scope-test-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', pluginsDir, ...extraArgs], {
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
  await waitForListening(child);
  return { child, endpoint: `http://127.0.0.1:${port}`, token, rpc, stop: async () => { child.kill('SIGTERM'); await new Promise((resolve) => child.once('exit', resolve)); } };
}

test('cordis isolate, extend, intercept and nested fiber lifecycle work', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-scope-'));
  writePlugin(root, 'demo.scope', {
    'index.mjs': `export async function apply(ctx) {
  ctx.provide('greeting', { value: 'root' });
  ctx.provide('math', { inc(n) { return n + 1; } });
  const isoA = ctx.isolate('greeting', 'a');
  isoA.provide('greeting', { value: 'A' });
  const isoB = ctx.isolate('greeting', 'b');
  isoB.provide('greeting', { value: 'B' });
  const ext = ctx.extend({ tag: 'custom' });
  const doubled = ctx.intercept('math', { inc: (next, n) => next(n) * 2 });
  const after = ctx.intercept('math', { inc: { after(res) { return res + 1; } } });
  let childReady = false;
  const child = ctx.plugin({
    name: 'child',
    inject: ['late'],
    apply(childCtx) {
      childCtx.provide('childSvc', { ok: true });
      childCtx.tools.register({ name: 'child_tool', description: 'child', parameters: {}, execute: () => ({ late: childCtx.late.value }) });
      childReady = true;
    },
  });
  ctx.provide('late', { value: 'ready' });
  await child;
  let activeChild = child;
  ctx.tools.register({ name: 'scope_probe', description: 'probe scopes', parameters: {}, execute: () => ({
    root: ctx.greeting.value,
    isoA: isoA.greeting.value,
    isoB: isoB.greeting.value,
    again: ctx.get('greeting').value,
    tag: ext.tag,
    base: ctx.math.inc(3),
    doubled: doubled.math.inc(3),
    after: after.math.inc(3),
    childSvc: ctx.get('childSvc').ok,
    childReady,
  }) });
  ctx.tools.register({ name: 'dispose_child', description: 'dispose child fiber', parameters: {}, execute: async () => {
    await activeChild.dispose();
    const toolGone = ctx.tools.list().every((tool) => tool.name !== 'child_tool');
    const svcGone = ctx.get('childSvc') === undefined;
    return { toolGone, svcGone };
  } });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const listed = await sidecar.rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.equal(listed.result.plugins[0].state, 'loaded', JSON.stringify(listed.result.plugins));
    const probe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.scope', tool: 'scope_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result, {
      root: 'root', isoA: 'A', isoB: 'B', again: 'root', tag: 'custom',
      base: 4, doubled: 8, after: 5, childSvc: true, childReady: true,
    });
    const disposed = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.scope', tool: 'dispose_child', args: {} });
    assert.equal(disposed.ok, true, JSON.stringify(disposed));
    assert.deepEqual(disposed.result, { toolGone: true, svcGone: true });
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('shared DSH host services are visible across plugins and cleaned on dispose', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-hoststore-'));
  writePlugin(root, 'host.a', {
    'index.mjs': `export function apply(ctx) {
  ctx.skills.register({ name: 'skill-a', description: 'shared skill' });
  ctx.agents.register({ id: 'agent-a', name: 'Agent A' });
  ctx.sessions.create({ id: 'session-a', meta: { owner: 'host.a' } });
  ctx.subagents.registerProvider({ name: 'provider-a', spawn: async () => ({ ok: true }) });
  ctx.tools.register({ name: 'host_a', description: 'host a', parameters: {}, execute: () => ({ ok: true }) });
}`,
  });
  writePlugin(root, 'host.b', {
    'index.mjs': `export function apply(ctx) {
  ctx.tools.register({ name: 'host_b_list', description: 'list host state', parameters: {}, execute: () => ({
    skills: ctx.skills.list().map((skill) => skill.name),
    agents: ctx.agents.list().map((agent) => agent.id),
    sessions: ctx.sessions.list().map((session) => session.id),
    providers: ctx.subagents.list(),
  }) });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const listed = await sidecar.rpc('plugins.list', {});
    assert.equal(listed.ok, true, JSON.stringify(listed));
    assert.deepEqual(listed.result.hostServices.counts, { sessions: 1, agents: 1, skills: 1, subagentProviders: 1, skillProviders: 0, attachments: 0, connectors: 0, projections: 0, commands: 0 });
    assert.deepEqual(listed.result.hostServices.skills, ['skill-a']);
    const before = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(before.ok, true, JSON.stringify(before));
    assert.deepEqual(before.result, { skills: ['skill-a'], agents: ['agent-a'], sessions: ['session-a'], providers: ['provider-a'] });

    const reloaded = await sidecar.rpc('plugins.reload', { plugins: ['host.a'] });
    assert.equal(reloaded.ok, true, JSON.stringify(reloaded));
    assert.equal(reloaded.result.mode, 'incremental');
    const afterReload = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(afterReload.ok, true, JSON.stringify(afterReload));
    assert.deepEqual(afterReload.result, { skills: ['skill-a'], agents: ['agent-a'], sessions: ['session-a'], providers: ['provider-a'] });
    const listedAfter = await sidecar.rpc('plugins.list', {});
    assert.deepEqual(listedAfter.result.hostServices.counts, { sessions: 1, agents: 1, skills: 1, subagentProviders: 1, skillProviders: 0, attachments: 0, connectors: 0, projections: 0, commands: 0 });

    fs.rmSync(path.join(root, 'host.a'), { recursive: true, force: true });
    const removed = await sidecar.rpc('plugins.reload', { plugins: ['host.a'] });
    assert.equal(removed.ok, true, JSON.stringify(removed));
    const afterRemove = await sidecar.rpc('plugins.invokeTool', { plugin: 'host.b', tool: 'host_b_list', args: {} });
    assert.equal(afterRemove.ok, true, JSON.stringify(afterRemove));
    assert.deepEqual(afterRemove.result, { skills: [], agents: [], sessions: [], providers: [] });
    assert.deepEqual(afterRemove.result.skills, []);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('ctx.host.call, host catalog hydration and registration mirroring use the loopback bridge', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-hostcall-'));
  const requests = [];
  const callbackPort = await freePort();
  const callbackServer = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk.toString('utf8'); });
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      requests.push({
        token: req.headers['x-eta-host-token'],
        pluginId: req.headers['x-eta-plugin-id'],
        owner: req.headers['x-eta-plugin-owner'],
        payload,
      });
      res.writeHead(200, { 'content-type': 'application/json' });
      if (payload.method === 'host.snapshot') {
        res.end(JSON.stringify({ ok: true, result: {
          skills: [{ name: 'eta-builtin', description: 'From Eta', body: 'Eta installed skill' }],
          agents: [{ id: 'eta-agent', name: 'Eta Agent', description: 'From Eta profile' }],
          sessions: [{ id: 'eta-session', description: 'Active subagent session' }],
        } }));
        return;
      }
      res.end(JSON.stringify({ ok: true, result: { method: payload.method, value: payload.params.value } }));
    });
  });
  await new Promise((resolve) => callbackServer.listen(callbackPort, '127.0.0.1', resolve));
  writePlugin(root, 'demo.host', {
    'index.mjs': `export function apply(ctx) {
  ctx.tools.register({ name: 'host_probe', description: 'call host bridge', parameters: {}, execute: async () => ({
    available: ctx.host.available(),
    reply: await ctx.host.call('skills.lookup', { value: 'abc' }),
    hostSkills: ctx.skills.list().map((skill) => skill.name),
    hostSkillBody: ctx.skills.get('eta-builtin').body,
    hostAgents: ctx.agents.list().map((agent) => agent.id),
    hostSessions: ctx.sessions.list().map((session) => session.id),
  }) });
  ctx.tools.register({ name: 'register_host_entities', description: 'mirror registrations', parameters: {}, execute: () => {
    ctx.skills.register({ name: 'plugin-skill', description: 'From plugin', body: 'plugin skill body' });
    ctx.agents.register({ id: 'plugin-agent', name: 'Plugin Agent', description: 'plugin agent prompt' });
    ctx.connectors.register({ id: 'plugin-conn', name: 'Plugin Conn', description: 'Connector from plugin', category: 'dev', auth: 'headers', endpoint: 'https://example.com/mcp', keywords: ['plugin'] });
    return { registered: true };
  } });
}`,
  }, { owner: 'owner.demo' });
  const sidecar = await startSidecar(root, ['--host-callback', `http://127.0.0.1:${callbackPort}/host`, '--host-token', 'host-secret']);
  try {
    const probe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.host', tool: 'host_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result, {
      available: true,
      reply: { method: 'skills.lookup', value: 'abc' },
      hostSkills: ['eta-builtin'],
      hostSkillBody: 'Eta installed skill',
      hostAgents: ['eta-agent'],
      hostSessions: ['eta-session'],
    });
    const registered = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.host', tool: 'register_host_entities', args: {} });
    assert.equal(registered.ok, true, JSON.stringify(registered));
    const deadline = Date.now() + 2000;
    while (Date.now() < deadline && !requests.some((item) => item.payload.method === 'connectors.register')) {
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    const snapshotRequest = requests.find((item) => item.payload.method === 'host.snapshot');
    assert.ok(snapshotRequest);
    assert.equal(snapshotRequest.token, 'host-secret');
    assert.equal(snapshotRequest.pluginId, undefined);
    const lookup = requests.find((item) => item.payload.method === 'skills.lookup');
    assert.equal(lookup.token, 'host-secret');
    assert.equal(lookup.pluginId, 'demo.host');
    assert.equal(lookup.owner, 'owner.demo');
    assert.deepEqual(lookup.payload, { method: 'skills.lookup', params: { value: 'abc' } });
    const skillRegister = requests.find((item) => item.payload.method === 'skills.register');
    assert.equal(skillRegister.owner, 'owner.demo');
    assert.equal(skillRegister.payload.params.skill.name, 'plugin-skill');
    const agentRegister = requests.find((item) => item.payload.method === 'agents.register');
    assert.equal(agentRegister.payload.params.agent.id, 'plugin-agent');
    const connectorRegister = requests.find((item) => item.payload.method === 'connectors.register');
    assert.equal(connectorRegister.owner, 'owner.demo');
    assert.equal(connectorRegister.payload.params.connector.id, 'plugin-conn');
    assert.equal(connectorRegister.payload.params.connector.category, 'dev');
    const reconfigured = await sidecar.rpc('host.configure', { callbackUrl: `http://127.0.0.1:${callbackPort}/host`, token: 'host-secret' });
    assert.equal(reconfigured.ok, true, JSON.stringify(reconfigured));
    assert.equal(reconfigured.result.configured, true);
    const invalid = await sidecar.rpc('host.configure', { callbackUrl: 'http://192.168.1.5:1/host', token: 'x' });
    assert.equal(invalid.ok, false);
    assert.equal(invalid.error.code, 'HOST_CALLBACK_INVALID');
  } finally {
    await sidecar.stop();
    await new Promise((resolve) => callbackServer.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('real DSH plugin APIs: systemPrompt orders, zod config, userInteraction bridge and exec.agent', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-real-plugin-api-'));
  writePlugin(root, 'demo.real', {
    'index.mjs': `import { z } from "zod";
import { UserInteractionError } from "@deepseek-ai/dsh-user-interaction";
import { defineTool } from "@deepseek-ai/dsh-tools";
import { assertSubagentMaxDepth, settleRun } from "@deepseek-ai/dsh-subagent";
import { DSH_ENV_PREFIX, parseExitStatus } from "@deepseek-ai/dsh-bash";
import { canonicalPath, ESCALATION_TARGETS, sandboxDenialMarker, validateEscalationArgs } from "@deepseek-ai/dsh-sandbox";
import { FsError, FsTargetKey, FileSystem } from "@deepseek-ai/dsh-fs";
import { structuredPatch } from "diff";
import { SessionId } from "@deepseek-ai/dsh-session";
import { promises as fsPromises } from "node:fs";
import path from "node:path";
export const inject = ["tools", "systemPrompt"];
export const Config = z.object({ allowParallelInProgress: z.boolean().required() });
export function apply(ctx) {
  const order = ctx.systemPrompt.getSectionOrder("BEHAVIOR_PROGRESS_UPDATES");
  const contextOrder = ctx.systemPrompt.getContextOrder("WORKING_DIRECTORY");
  let providerEvents = 0;
  const subagentControl = { followups: [], interrupts: [] };
  ctx.on("subagent/provider-added", () => { providerEvents += 1; });
  ctx.subagents.registerProvider({
    name: "demo-provider",
    capabilities: { depthLimit: true },
    async start(request) {
      return {
        id: "run-demo",
        result: Promise.resolve({ stopReason: "completed", output: [{ type: "text", text: "subagent ok " + request.label }] }),
        dispose: async () => {},
      };
    },
    followup(parent, sessionId, message, options) {
      subagentControl.followups.push([parent && parent.id, sessionId, message[0].text, options.source.kind]);
      return "msg-demo";
    },
    interrupt(sessionId, authority) {
      subagentControl.interrupts.push([sessionId, authority.kind, authority.agent && authority.agent.id]);
    },
  });
  ctx.tools.register(defineTool({
    name: "subagent_probe",
    description: "probe subagent seam",
    parameters: {},
    execute: async () => {
      assertSubagentMaxDepth(2);
      const settled = await settleRun(await ctx.subagents.start("demo-provider", { label: "probe", prompt: [] }));
      const messageId = await ctx.subagents.followup({ id: "parent-1" }, SessionId("run-demo"), [{ type: "text", text: "continue" }], { source: { kind: "coordinator" } });
      ctx.subagents.interrupt(SessionId("run-demo"), { kind: "ancestor", agent: { id: "parent-1" } });
      return { text: settled.output[0].text, providerEvents, messageId, followups: subagentControl.followups, interrupts: subagentControl.interrupts };
    },
  }));
  ctx.tools.register(defineTool({
    name: "bash_probe",
    description: "probe bash seam and sandbox shims",
    parameters: {},
    execute: async () => {
      validateEscalationArgs({});
      const result = await ctx.bash.run(ctx.bash.resolve({ command: "printf ok-bash", timeoutMs: 5000 }));
      return {
        text: result.stdout.text,
        exitCode: result.exitCode,
        prefix: DSH_ENV_PREFIX,
        parsedExit: parseExitStatus("body\\n[exit code: 3]").exitCode,
        canonical: canonicalPath("relative"),
        targets: ESCALATION_TARGETS.length,
        marker: sandboxDenialMarker("workspace-write"),
        env: ctx.bashEnv.collect({}),
      };
    },
  }));
  ctx.tools.register(defineTool({
    name: "fs_probe",
    description: "probe fs service and fs/diff shims",
    parameters: {},
    execute: async () => {
      const target = await ctx.fs.resolve("/tmp/eta-real-fs-probe-" + process.pid);
      const before = await ctx.fs.stat(target);
      const written = await ctx.fs.writeText(target, "a\\nb\\n", null, undefined, undefined);
      const read = await ctx.fs.readText(target);
      const edited = await ctx.fs.editText(target, { oldString: "a", newString: "A", replaceAll: false }, null, undefined, undefined);
      const after = await ctx.fs.stat(target);
      let streamed = "";
      for await (const chunk of ctx.fs.streamText(target)) streamed += chunk;
      let createExistingCode = null;
      try { await ctx.fs.writeText(target, "x", { kind: "createIfAbsent" }); } catch (error) { createExistingCode = error.code; }
      let staleCode = null;
      try { await ctx.fs.writeText(target, "x", { kind: "replaceIfVersion", version: "stale" }); } catch (error) { staleCode = error.code; }
      const guarded = await ctx.fs.writeText(target, "guarded\\n", { kind: "replaceIfVersion", version: after.version });
      const listRoot = await ctx.fs.resolve("/tmp/eta-real-fs-dir-" + process.pid);
      await fsPromises.mkdir(path.join(listRoot.path, "sub"), { recursive: true });
      await fsPromises.writeFile(path.join(listRoot.path, "file.txt"), "hi");
      const listed = await ctx.fs.listDir(listRoot);
      const child = listed.find((entry) => entry.name === "file.txt");
      const listInfo = {
        names: listed.map((entry) => entry.name + ":" + entry.type),
        childContains: ctx.fs.contains(listRoot, child.target),
        childProcessPath: ctx.fs.processPath(child.target).endsWith("/file.txt"),
        fileUrl: ctx.fs.fileUrl(child.target).startsWith("file://"),
        lstatType: (await ctx.fs.lstat(path.join(listRoot.path, "file.txt"))).type,
      };
      let waterfallResult = null;
      let fallbackArgs = -1;
      ctx.on("probe/waterfall", async (value, next) => {
        if (value !== "outer") throw new Error("bad waterfall args");
        const inner = await next();
        return inner + ":outer";
      });
      waterfallResult = await ctx.waterfall("probe/waterfall", "outer", (...args) => { fallbackArgs = args.length; return "inner"; });
      await fsPromises.rm(target.path, { force: true });
      await fsPromises.rm(listRoot.path, { recursive: true, force: true });
      const error = new FsError("probe", "FS_PROBE");
      return {
        missingIsUndefined: before === undefined,
        operation: written.operation,
        read,
        afterEdit: edited.after,
        streamed,
        type: after.type,
        errorCode: error.code,
        isFsError: error instanceof FsError,
        targetKey: FsTargetKey("k"),
        hasFileSystem: typeof FileSystem === "function",
        diffHunks: structuredPatch("", "", "a", "b").hunks.length,
        createExistingCode,
        staleCode,
        guardedAfter: guarded.after,
        listInfo,
        waterfallResult,
        fallbackArgs,
      };
    },
  }));
  ctx.systemPrompt.section({ name: "real:dynamic", order, text: (context) => context.agent ? "dynamic section" : "" });
  ctx.tools.register(defineTool({
    name: "real_probe",
    description: "probe real plugin APIs",
    parameters: {},
    execute: async (_args, exec) => {
      const askError = await ctx.userInteraction.ask({ questions: [] }).catch((error) => error);
      exec.agent.session.append("todo/write", { todos: [] });
      const assembled = await ctx.systemPrompt.assemble({ agent: exec.agent });
      return {
        order,
        contextOrder,
        askCode: askError.code,
        interactionError: askError instanceof UserInteractionError,
        eventCount: exec.agent.session.events.length,
        sectionText: assembled.sections.find((section) => section.name === "real:dynamic")?.text,
        estimatedTokens: ctx.tokenMeter.estimateMessage({ content: [{ type: "text", text: "12345678" }] }),
      };
    },
  }));
}`,
  }, { config: { allowParallelInProgress: false } });
  writePlugin(root, 'demo.schema', {
    'index.mjs': `import { z } from "zod";
export const Config = z.object({ requiredFlag: z.boolean() });
export function apply() {}`,
  }, { config: {} });
  const sidecar = await startSidecar(root);
  try {
    const listed = await sidecar.rpc('plugins.list', {});
    const real = listed.result.plugins.find((plugin) => plugin.id === 'demo.real');
    const schema = listed.result.plugins.find((plugin) => plugin.id === 'demo.schema');
    assert.equal(real.state, 'loaded', real.error);
    assert.equal(schema.state, 'failed');
    assert.equal(schema.error, 'PLUGIN_CONFIG_INVALID');
    const probe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.real', tool: 'real_probe', args: {} });
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.deepEqual(probe.result, {
      order: 100,
      contextOrder: 100,
      askCode: 'ASK_UNAVAILABLE',
      interactionError: true,
      eventCount: 1,
      sectionText: 'dynamic section',
      estimatedTokens: 2,
    });
    const subagent = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.real', tool: 'subagent_probe', args: {} });
    assert.equal(subagent.ok, true, JSON.stringify(subagent));
    assert.deepEqual(subagent.result, {
      text: 'subagent ok probe',
      providerEvents: 1,
      messageId: 'msg-demo',
      followups: [['parent-1', 'run-demo', 'continue', 'coordinator']],
      interrupts: [['run-demo', 'ancestor', 'parent-1']],
    });
    const bash = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.real', tool: 'bash_probe', args: {} });
    assert.equal(bash.ok, true, JSON.stringify(bash));
    assert.equal(bash.result.text, 'ok-bash');
    assert.equal(bash.result.exitCode, 0);
    assert.equal(bash.result.prefix, 'DSH_');
    assert.equal(bash.result.parsedExit, 3);
    assert.equal(bash.result.canonical, 'relative');
    assert.equal(bash.result.targets, 0);
    assert.match(bash.result.marker, /sandbox: file access denied/);
    assert.deepEqual(bash.result.env, {});
    const fsProbe = await sidecar.rpc('plugins.invokeTool', { plugin: 'demo.real', tool: 'fs_probe', args: {} });
    assert.equal(fsProbe.ok, true, JSON.stringify(fsProbe));
    assert.deepEqual({
      missingIsUndefined: fsProbe.result.missingIsUndefined,
      operation: fsProbe.result.operation,
      read: fsProbe.result.read,
      afterEdit: fsProbe.result.afterEdit,
      streamed: fsProbe.result.streamed,
      type: fsProbe.result.type,
      errorCode: fsProbe.result.errorCode,
      isFsError: fsProbe.result.isFsError,
      targetKey: fsProbe.result.targetKey,
      hasFileSystem: fsProbe.result.hasFileSystem,
      diffHunks: fsProbe.result.diffHunks,
      createExistingCode: fsProbe.result.createExistingCode,
      staleCode: fsProbe.result.staleCode,
      guardedAfter: fsProbe.result.guardedAfter,
      listInfo: fsProbe.result.listInfo,
      waterfallResult: fsProbe.result.waterfallResult,
      fallbackArgs: fsProbe.result.fallbackArgs,
    }, {
      missingIsUndefined: true,
      operation: 'create',
      read: 'a\nb\n',
      afterEdit: 'A\nb\n',
      streamed: 'A\nb\n',
      type: 'file',
      errorCode: 'FS_PROBE',
      isFsError: true,
      targetKey: 'k',
      hasFileSystem: true,
      diffHunks: 1,
      createExistingCode: 'FS_NOT_OBSERVED',
      staleCode: 'FS_STALE_VERSION',
      guardedAfter: 'guarded\n',
      listInfo: {
        names: ['file.txt:file', 'sub:directory'],
        childContains: true,
        childProcessPath: true,
        fileUrl: true,
        lstatType: 'file',
      },
      waterfallResult: 'inner:outer',
      fallbackArgs: 0,
    });
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('session header, turnBoundary projection and tools/result events work for present-style plugins', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-present-'));
  writePlugin(root, 'present.probe', {
    'index.mjs': `export function apply(ctx) {
  const s = ctx.sessions.create({ id: 'present.session', meta: { cwd: '/tmp' } });
  s.append('turn/start', { turn: 1 });
  const seen = [];
  ctx.on('tools/result', (exec, result) => { seen.push(exec.name + ':' + result.isError); });
  ctx.tools.register({ name: 'probe_inner', description: 'inner', parameters: {}, execute: () => 'ok' });
  ctx.tools.register({
    name: 'present_probe', description: 'probe present seams', parameters: {},
    execute: async () => {
      const inner = await ctx.tools.execute({ name: 'probe_inner', arguments: {}, agent: { id: 'agent-a' } });
      return {
        header: { id: s.header.id, cwd: s.header.cwd },
        boundary: ctx.sessionProjections.stateOf(s, 'turnBoundary'),
        readerBoundary: ctx.sessionProjections.readerFor(s, 'turnBoundary')(),
        innerOk: inner.isError === false,
        seen,
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'present.probe', tool: 'present_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.deepEqual(result.result, {
      header: { id: 'present.session', cwd: '/tmp' },
      boundary: { openTurnStartSeq: 1, lastStepStartSeq: null, lastStepBoundary: null, lastTurn: 1 },
      readerBoundary: { openTurnStartSeq: 1, lastStepStartSeq: null, lastStepBoundary: null, lastTurn: 1 },
      innerOk: true,
      seen: ['probe_inner:false'],
    });
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('generator effects register commands and compact service compacts sidecar sessions', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-compact-'));
  writePlugin(root, 'compact.command', {
    'index.mjs': `export const inject = ['commands', 'compact'];
export function apply(ctx) {
  let cleaned = false;
  ctx.effect(function* () {
    yield async () => { cleaned = true; };
    yield ctx.commands.register({
      name: 'compact', description: 'Compact older history',
      handler: async (invocation) => {
        if (invocation.rawInput.trim()) return { kind: 'error', text: 'Usage: /compact (no arguments)' };
        const result = await ctx.compact.compactNow(invocation.agent, invocation.signal, invocation.commandId);
        return result === null ? { kind: 'success', text: 'No compactable history yet.' } : { kind: 'success', text: 'Compacted ' + result.shadowedSeqs.length, sourceEventSeq: result.summarySeq };
      },
    });
  });
  ctx.tools.register({ name: 'cleanup_state', description: 'cleanup', parameters: {}, execute: () => cleaned });
}`,
  });
  writePlugin(root, 'compact.caller', {
    'index.mjs': `export const inject = ['commands', 'sessions'];
export function apply(ctx) {
  const s = ctx.sessions.create('compact.session');
  s.append('user/message', { content: [{ type: 'text', text: 'hello compact history' }] });
  s.append('assistant/message', { content: [{ type: 'text', text: 'hello response' }] });
  const empty = ctx.sessions.create('empty.session');
  ctx.tools.register({
    name: 'run_compact', description: 'run compact', parameters: {},
    execute: async () => {
      const ok = await ctx.commands.execute({ id: 'agent-a', session: s }, 'compact', '', { commandId: 'c1' });
      const usage = await ctx.commands.execute({ id: 'agent-a', session: s }, 'compact', 'extra', { commandId: 'c2' });
      const none = await ctx.commands.execute({ id: 'agent-b', session: empty }, 'compact', '', { commandId: 'c3' });
      return { ok, usage, none, events: s.events.map((event) => event.type), summary: s.events[s.events.length - 1].data.summary };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'compact.caller', tool: 'run_compact', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.ok.kind, 'success');
    assert.equal(result.result.ok.text, 'Compacted 2');
    assert.equal(result.result.ok.sourceEventSeq, 3);
    assert.deepEqual(result.result.usage, { kind: 'error', text: 'Usage: /compact (no arguments)' });
    assert.deepEqual(result.result.none, { kind: 'success', text: 'No compactable history yet.' });
    assert.deepEqual(result.result.events, ['user/message', 'assistant/message', 'compaction/summary']);
    assert.match(result.result.summary, /hello compact history/);
    const reloaded = await sidecar.rpc('plugins.reload', { plugins: ['compact.command'] });
    assert.equal(reloaded.ok, true, JSON.stringify(reloaded));
    const after = await sidecar.rpc('plugins.invokeTool', { plugin: 'compact.caller', tool: 'run_compact', args: {} });
    assert.equal(after.ok, true, JSON.stringify(after));
    assert.equal(after.result.ok.kind, 'success');
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('cordis fiber.await/inject/state and reflect/registry introspection stay aligned with official semantics', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-cordis-fiber-'));
  writePlugin(root, 'fiber.probe', {
    'index.mjs': `export const inject = ['tools'];
export async function apply(ctx) {
  const child = ctx.plugin({
    name: 'fiber-child',
    inject: ['tools'],
    apply(childCtx) {
      childCtx.tools.register({ name: 'fiber_child_tool', description: 'child tool', parameters: {}, execute: () => 'child-ok' });
    },
  });
  const settledChild = await child.await();
  const waiting = ctx.plugin({ name: 'fiber-waiting', inject: ['late-svc'], apply() {} });
  const settledWaiting = await waiting.await();
  ctx.tools.register({
    name: 'fiber_probe', description: 'probe fiber API', parameters: {},
    execute: () => ({
      sameChild: settledChild && settledChild.fiber === child,
      childState: child.state,
      childStatus: child.status,
      childInject: Object.keys(child.inject),
      thenable: typeof child.then,
      waitingSame: settledWaiting && settledWaiting.fiber === waiting,
      waitingState: waiting.state,
      waitingInject: Object.keys(waiting.inject),
      storeNames: Object.getOwnPropertySymbols(ctx.reflect.store).map((key) => ctx.reflect.store[key].name),
      registryFibers: [...ctx.registry.values()].flatMap((runtime) => runtime.fibers).map((fiber) => fiber.name),
      childToolVisible: ctx.tools.has('fiber_child_tool'),
      missingService: ctx.get('late-svc') === undefined,
    }),
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'fiber.probe', tool: 'fiber_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.sameChild, true);
    assert.equal(result.result.childState, 2);
    assert.equal(result.result.childStatus, 'active');
    assert.deepEqual(result.result.childInject, ['tools']);
    assert.equal(result.result.thenable, 'function');
    assert.equal(result.result.waitingSame, true);
    assert.equal(result.result.waitingState, 0);
    assert.deepEqual(result.result.waitingInject, ['late-svc']);
    assert.ok(result.result.storeNames.includes('tools'));
    assert.ok(result.result.storeNames.includes('fs'));
    assert.ok(result.result.registryFibers.includes('fiber-child'));
    assert.ok(result.result.registryFibers.includes('fiber-waiting'));
    assert.equal(result.result.childToolVisible, true);
    assert.equal(result.result.missingService, true);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('jobs service runs producer handles, consumes output once, and reports settlement', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-jobs-service-'));
  writePlugin(root, 'jobs.probe', {
    'index.mjs': `export const inject = ['jobs', 'tools'];
export function apply(ctx) {
  const completed = [];
  ctx.jobs.attachController('jobs-probe');
  ctx.jobs.onJobDone((snapshot, owner) => completed.push({ id: snapshot.id, status: snapshot.status, reported: snapshot.reported, owner: owner && owner.id }));
  ctx.tools.register({
    name: 'jobs_start', description: 'start job', parameters: {},
    async execute(_args, exec) {
      return ctx.jobs.start({
        kind: 'probe', label: 'probe job', owner: exec.agent, description: 'demo description', outputLimitBytes: 4096,
        run(handle) {
          handle.append('one');
          handle.append('two');
          handle.updateProgress('1/1');
          return { cancel() {}, done: Promise.resolve({ status: 'completed', detail: 'ok', result: 'final', exitCode: 0 }) };
        },
      });
    },
  });
  ctx.tools.register({
    name: 'jobs_read', description: 'read job', parameters: {},
    async execute(args, exec) {
      await new Promise((resolve) => setTimeout(resolve, 10));
      const first = ctx.jobs.read(args.id, exec.agent);
      const second = ctx.jobs.read(args.id, exec.agent);
      let foreign = false;
      try { ctx.jobs.read(args.id, {}); } catch (error) { foreign = error.code === 'JOB_FOREIGN_SESSION'; }
      return { first, second, foreign, completed, listCount: ctx.jobs.list(exec.agent).length, snapshot: ctx.jobs.get(args.id, exec.agent) };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const sessionId = 'jobs-probe-session';
    const started = await sidecar.rpc('plugins.invokeTool', { plugin: 'jobs.probe', tool: 'jobs_start', args: {}, sessionId });
    assert.equal(started.ok, true, JSON.stringify(started));
    assert.match(started.result, /^probe-[a-z0-9]+$/);
    const read = await sidecar.rpc('plugins.invokeTool', { plugin: 'jobs.probe', tool: 'jobs_read', args: { id: started.result }, sessionId });
    assert.equal(read.ok, true, JSON.stringify(read));
    assert.equal(read.result.first.text, 'onetwo');
    assert.equal(read.result.first.result, 'final');
    assert.equal(read.result.first.job.status, 'completed');
    assert.equal(read.result.first.job.detail, 'ok');
    assert.equal(read.result.first.job.exitCode, 0);
    assert.equal(read.result.second.text, '');
    assert.equal(read.result.second.result, undefined);
    assert.equal(read.result.foreign, true);
    assert.equal(read.result.listCount, 1);
    assert.equal(read.result.snapshot.id, started.result);
    assert.equal(read.result.completed.length, 1);
    assert.equal(read.result.completed[0].id, started.result);
    assert.equal(read.result.completed[0].status, 'completed');
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('tasks service bridges legacy background bash handles into jobs visibility and output reads', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-tasks-bash-'));
  writePlugin(root, 'tasks.probe', {
    'index.mjs': `export const inject = ['jobs', 'tasks', 'bash', 'tools'];
export function apply(ctx) {
  ctx.jobs.attachController('tasks-probe');
  ctx.tools.register({
    name: 'task_start', description: 'start task', parameters: {},
    async execute(_args, exec) {
      return ctx.tasks.start({
        kind: 'bash', label: 'probe bg', owner: exec.agent,
        run() {
          const proc = ctx.bash.start({ command: 'printf first; sleep 0.5; printf second' });
          return {
            cancel: () => proc.kill(),
            done: proc.done.then(() => ({ status: proc.status === 'killed' ? 'killed' : 'completed', detail: proc.signal ? 'signal: ' + proc.signal : 'exit code: ' + (proc.exitCode ?? 0) })),
            readOutput: () => proc.readOutput().delta,
          };
        },
      });
    },
  });
  ctx.tools.register({
    name: 'task_read', description: 'read task', parameters: {},
    async execute(args, exec) {
      if (args.wait) await ctx.tasks.wait(args.id, args.timeout || 3000, exec.agent);
      const read = ctx.tasks.read(args.id, exec.agent);
      return { text: read.text, job: read.snapshot, visibleInJobs: ctx.jobs.list(exec.agent).some((item) => item.id === args.id) };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const sessionId = 'tasks-probe-session';
    const started = await sidecar.rpc('plugins.invokeTool', { plugin: 'tasks.probe', tool: 'task_start', args: {}, sessionId });
    assert.equal(started.ok, true, JSON.stringify(started));
    assert.match(started.result, /^bash-[a-z0-9]+$/);
    await new Promise((resolve) => setTimeout(resolve, 200));
    const first = await sidecar.rpc('plugins.invokeTool', { plugin: 'tasks.probe', tool: 'task_read', args: { id: started.result }, sessionId });
    assert.equal(first.ok, true, JSON.stringify(first));
    const final = await sidecar.rpc('plugins.invokeTool', { plugin: 'tasks.probe', tool: 'task_read', args: { id: started.result, wait: true }, sessionId });
    assert.equal(final.ok, true, JSON.stringify(final));
    assert.equal(first.result.text + final.result.text, 'firstsecond');
    assert.equal(final.result.job.status, 'completed');
    assert.equal(final.result.job.detail, 'exit code: 0');
    assert.equal(final.result.visibleInJobs, true);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('subprocess service runs ripgrep shim searches and reports collected output', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-subproc-'));
  const workspace = path.join(root, 'workspace');
  fs.mkdirSync(workspace, { recursive: true });
  fs.writeFileSync(path.join(workspace, 'hello.txt'), 'first\nneedle line\n');
  writePlugin(root, 'subproc.probe', {
    'index.mjs': `import { rgPath } from '@vscode/ripgrep';
export const inject = ['subprocess', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'search_probe', description: 'probe subprocess', parameters: {},
    async execute(args, exec) {
      const run = (argv, maxBytes = 1024 * 1024) => {
        const handle = ctx.subprocess.spawn({
          argv, cwd: args.cwd, stdio: { stdin: 'ignore', stdout: { maxBytes }, stderr: { maxBytes: 4096 } }, graceMs: 100, signal: exec.signal,
        });
        return handle.done.then((outcome) => ({
          outcome,
          stdout: handle.collected.stdout.readFrom(0),
          stderr: handle.collected.stderr.readFrom(0),
        }));
      };
      return {
        files: await run([rgPath, '--no-config', '--files', '--glob=*.txt']),
        grep: await run([rgPath, '--no-config', '--json', '--regexp=needle']),
        invalid: await run([rgPath, '--no-config', '--json', '--regexp=[']),
        capped: await run([rgPath, '--no-config', '--json', '--regexp=needle'], 8),
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'subproc.probe', tool: 'search_probe', args: { cwd: workspace } });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.files.outcome.exitCode, 0);
    assert.equal(result.result.files.stdout.text, 'hello.txt\n');
    assert.equal(result.result.files.stdout.lossy, false);
    assert.equal(result.result.grep.outcome.exitCode, 0);
    assert.match(result.result.grep.stdout.text, /"type":"match"/);
    assert.match(result.result.grep.stdout.text, /hello\.txt/);
    assert.match(result.result.grep.stdout.text, /needle line/);
    assert.equal(result.result.invalid.outcome.exitCode, 2);
    assert.match(result.result.invalid.stderr.text, /regex parse error/i);
    assert.equal(result.result.capped.stdout.lossy, true);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('web service delegates search/fetch to host bridge and falls back to sidecar fetch with turndown shims', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-web-'));
  const pageServer = http.createServer((req, res) => {
    res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
    res.end('<h1>Local Page</h1><p>Hello <a href="https://example.com/a">link</a></p><script>bad()</script>');
  });
  await new Promise((resolve) => pageServer.listen(0, '127.0.0.1', resolve));
  const localUrl = `http://127.0.0.1:${pageServer.address().port}/page`;
  let hostMode = 'ok';
  const hostServer = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk; });
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      const send = (value) => { res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify(value)); };
      if (req.headers['x-eta-host-token'] !== 'host-secret') return send({ ok: false, error: { code: 'HOST_CALL_FORBIDDEN', message: 'bad token' } });
      if (payload.method === 'host.snapshot') return send({ ok: true, result: { host: {}, skills: [], agents: [], sessions: [] } });
      if (payload.method === 'web.search') {
        if (hostMode !== 'ok') return send({ ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: 'unknown host method' } });
        return send({ ok: true, result: { ok: true, results: [
          { url: 'https://example.com/one', title: 'One', summary: 'First result', date: '2026-12-27' },
          { url: 'https://example.com/two', title: 'Two', snippet: 'Second result' },
        ], truncated: false } });
      }
      if (payload.method === 'web.fetch') {
        if (hostMode !== 'ok') return send({ ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: 'unknown host method' } });
        return send({ ok: true, result: { ok: true, final_url: 'https://example.com/host', http_status: 200, text: 'Host fetched body', truncated: false } });
      }
      return send({ ok: false, error: { code: 'HOST_METHOD_UNKNOWN', message: 'unknown host method' } });
    });
  });
  await new Promise((resolve) => hostServer.listen(0, '127.0.0.1', resolve));
  const hostUrl = `http://127.0.0.1:${hostServer.address().port}/host`;
  writePlugin(root, 'web.probe', {
    'index.mjs': `import TurndownService from 'turndown';
import { gfm } from '@joplin/turndown-plugin-gfm';
export const inject = ['web', 'tools'];
export function apply(ctx) {
  const td = new TurndownService({ headingStyle: 'atx' });
  td.use(gfm);
  td.remove(['script', 'style', 'noscript']);
  ctx.tools.register({
    name: 'web_probe', description: 'probe ctx.web', parameters: {},
    async execute(args) {
      const search = args.skipSearch ? null : await ctx.web.search({ query: 'eta web probe', maxResults: 3 }, args.signal);
      const fetched = await ctx.web.fetch({ url: args.url }, args.signal);
      return {
        search,
        fetched,
        markdown: fetched.body.kind === 'html' ? td.turndown(fetched.body.content) : fetched.body.content,
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root, ['--host-callback', hostUrl, '--host-token', 'host-secret']);
  try {
    const hostCall = await sidecar.rpc('plugins.invokeTool', { plugin: 'web.probe', tool: 'web_probe', args: { url: 'https://example.com/host' } });
    assert.equal(hostCall.ok, true, JSON.stringify(hostCall));
    assert.equal(hostCall.result.search.sources.length, 2);
    assert.equal(hostCall.result.search.sources[0].url, 'https://example.com/one');
    assert.equal(hostCall.result.search.sources[0].publishedAt, '2026-12-27');
    assert.equal(hostCall.result.fetched.url, 'https://example.com/host');
    assert.equal(hostCall.result.fetched.statusCode, 200);
    assert.equal(hostCall.result.fetched.body.kind, 'text');
    assert.equal(hostCall.result.markdown, 'Host fetched body');
    hostMode = 'legacy';
    const localCall = await sidecar.rpc('plugins.invokeTool', { plugin: 'web.probe', tool: 'web_probe', args: { url: localUrl, skipSearch: true } });
    assert.equal(localCall.ok, true, JSON.stringify(localCall));
    assert.equal(localCall.result.fetched.url, localUrl);
    assert.equal(localCall.result.fetched.statusCode, 200);
    assert.equal(localCall.result.fetched.body.kind, 'html');
    assert.match(localCall.result.markdown, /^# Local Page/m);
    assert.match(localCall.result.markdown, /\[link\]\(https:\/\/example\.com\/a\)/);
    assert.doesNotMatch(localCall.result.markdown, /bad\(\)/);
  } finally {
    await sidecar.stop();
    hostServer.close();
    pageServer.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('workspace registry, session query and projection snapshot expose sidecar sessions', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-session-list-'));
  const workspace = path.join(root, 'ws');
  fs.mkdirSync(workspace, { recursive: true });
  writePlugin(root, 'session.list.probe', {
    'index.mjs': `export const inject = ['sessions', 'workspaceRegistry', 'sessionQuery', 'sessionProjections', 'tools'];
export function apply(ctx) {
  const session = ctx.sessions.create({ id: 'seed-session', meta: { cwd: ${JSON.stringify(workspace)}, title: 'Seed title' } });
  session.append('user/message', { content: [{ type: 'text', text: 'hello' }] });
  ctx.tools.register({
    name: 'list_probe', description: 'probe session listing services', parameters: {},
    async execute() {
      const workspaces = ctx.workspaceRegistry.list();
      const headers = await ctx.sessionQuery.listSessions(new AbortController().signal);
      const live = ctx.sessions.get('seed-session');
      return {
        workspaces: workspaces.map((item) => ({ id: item.id, path: item.path, headers: item.getSessionHeaders().length })),
        headers: headers.map((item) => item.header.id),
        metadata: ctx.sessionQuery.getListMetadata(live),
        snapshot: ctx.sessionProjections.snapshot(live, ['title', 'missing']),
        archived: Array.from(ctx.workspaceRegistry.archivedSessionIds),
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'session.list.probe', tool: 'list_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.workspaces.length, 1);
    assert.equal(result.result.workspaces[0].path, workspace);
    assert.equal(result.result.workspaces[0].headers, 1);
    assert.deepEqual(result.result.headers, ['seed-session']);
    assert.equal(typeof result.result.metadata.lastPromptAt, 'number');
    assert.equal(result.result.snapshot.values.title, 'Seed title');
    assert.equal(result.result.snapshot.values.missing, null);
    assert.deepEqual(result.result.archived, []);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('session controller resolves active sidecar sessions and steers user messages', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-session-control-'));
  writePlugin(root, 'session.control.probe', {
    'index.mjs': `import { createUserMessage } from '@deepseek-ai/dsh-llm';
export const inject = ['sessions', 'sessionController', 'workspaceRegistry', 'tools'];
export function apply(ctx) {
  const session = ctx.sessions.create('control.target');
  ctx.tools.register({
    name: 'control_probe', description: 'probe session controller', parameters: {},
    async execute() {
      const found = await ctx.sessionController.resolveAgent('control.target');
      const missing = await ctx.sessionController.resolveAgent('missing.target');
      if ('error' in found) return { found: found.error.code, missing: missing.error.code };
      const message = createUserMessage({ content: [{ type: 'text', text: 'steer hello' }], source: { kind: 'agent-message', form: 'relay', senderSessionId: 'probe.caller' } });
      const returned = found.agent.steer(message);
      return {
        agentId: found.agent.id,
        sessionId: found.agent.session.id,
        messageId: returned.id,
        missing: missing.error.code,
        events: session.events.map((event) => ({ type: event.type, text: event.data.content[0].text, source: event.data.source })),
        archivedSupportsIncludes: Array.isArray(ctx.workspaceRegistry.archivedSessionIds) && typeof ctx.workspaceRegistry.archivedSessionIds.includes === 'function',
        archived: Array.from(ctx.workspaceRegistry.archivedSessionIds),
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'session.control.probe', tool: 'control_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.agentId, 'control.target');
    assert.equal(result.result.sessionId, 'control.target');
    assert.equal(result.result.missing, 'SESSION_NOT_FOUND');
    assert.match(result.result.messageId, /^msg-/);
    assert.equal(result.result.events.length, 1);
    assert.equal(result.result.events[0].type, 'user/message');
    assert.equal(result.result.events[0].text, 'steer hello');
    assert.equal(result.result.events[0].source.kind, 'agent-message');
    assert.equal(result.result.archivedSupportsIncludes, true);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('session query exposes filters, full-text search, traces, and event windows', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-session-query-'));
  writePlugin(root, 'session.query.probe', {
    'index.mjs': `export const inject = ['sessions', 'sessionQuery', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'query_probe', description: 'probe session query', parameters: {},
    async execute() {
      const rootSession = ctx.sessions.create('query.root', { meta: { cwd: '/work', title: 'Root title' } });
      rootSession.append('turn/start', {});
      rootSession.append('user/message', { content: [{ type: 'text', text: 'find needle alpha' }] });
      const child = ctx.sessions.create('query.child', { meta: { cwd: '/work', parentSession: 'query.root', origin: 'subagent' } });
      child.append('user/message', { content: [{ type: 'text', text: 'child task' }] });
      const other = ctx.sessions.create('query.other', { meta: { cwd: '/other' } });
      other.append('assistant/message', { content: [{ type: 'text', text: 'needle alpha elsewhere' }] });
      const filtered = await ctx.sessionQuery.filterSessions([{ kind: 'id', values: ['query.root', 'query.child'] }, { kind: 'cwd', values: ['/work'] }]);
      const search = await ctx.sessionQuery.searchSessions({ query: 'needle alpha', sessionFilters: [{ kind: 'cwd', values: ['/work'] }], eventFilters: [] });
      const events = await ctx.sessionQuery.searchEvents({ sessionId: 'query.root', query: 'needle', filters: [{ kind: 'type', values: ['user/message'] }] });
      const trace = await ctx.sessionQuery.traceSession('query.root');
      const eventTrace = await ctx.sessionQuery.traceEvent({ sessionId: 'query.root', seq: 2 });
      const read = await ctx.sessionQuery.readEvent({ sessionId: 'query.root', seq: 2, before: 1 });
      const titles = await ctx.sessionQuery.readTitleSnapshots(['query.root', 'query.missing']);
      let missingCode = '';
      try { await ctx.sessionQuery.traceSession('query.missing'); } catch (error) { missingCode = error.code; }
      let badCursorCode = '';
      try { await ctx.sessionQuery.searchSessions({ query: 'needle', cursor: 'bad' }); } catch (error) { badCursorCode = error.code; }
      return {
        filtered: filtered.map((item) => item.header.id).sort(),
        searchItems: search.items.map((hit) => ({ id: hit.header.id, seq: hit.bestMatch.seq, type: hit.bestMatch.type, snippet: hit.bestMatch.snippet })),
        eventItems: events.items.map((hit) => [hit.seq, hit.type]),
        trace: {
          target: trace.target.header.id,
          ancestors: trace.ancestors.map((item) => item.header.id),
          descendants: trace.descendants.map((node) => ({ id: node.session.header.id, children: node.descendants.length })),
          complete: trace.complete,
        },
        eventTrace: { seq: eventTrace.target.seq, type: eventTrace.target.type, chain: eventTrace.replacementChain },
        read: { targetSeq: read.target.seq, types: read.events.map((event) => event.type) },
        titles: titles.map((item) => ({ status: item.status, sessionId: item.sessionId, title: item.status === 'ok' ? item.value.title?.title : item.reason })),
        missingCode, badCursorCode,
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'session.query.probe', tool: 'query_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.deepEqual(result.result.filtered, ['query.child', 'query.root']);
    assert.equal(result.result.searchItems.length, 1);
    assert.equal(result.result.searchItems[0].id, 'query.root');
    assert.equal(result.result.searchItems[0].seq, 2);
    assert.match(result.result.searchItems[0].snippet, /needle alpha/);
    assert.deepEqual(result.result.eventItems, [[2, 'user/message']]);
    assert.deepEqual(result.result.trace, {
      target: 'query.root',
      ancestors: [],
      descendants: [{ id: 'query.child', children: 0 }],
      complete: true,
    });
    assert.deepEqual(result.result.eventTrace, { seq: 2, type: 'user/message', chain: [] });
    assert.deepEqual(result.result.read, { targetSeq: 2, types: ['turn/start', 'user/message'] });
    assert.deepEqual(result.result.titles, [
      { status: 'ok', sessionId: 'query.root', title: 'Root title' },
      { status: 'rejected', sessionId: 'query.missing', title: 'SESSION_QUERY_SESSION_NOT_FOUND' },
    ]);
    assert.equal(result.result.missingCode, 'SESSION_QUERY_SESSION_NOT_FOUND');
    assert.equal(result.result.badCursorCode, 'SESSION_QUERY_INVALID_CURSOR');
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('pty service runs a persistent shell with scrollback and clean kill', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-pty-'));
  writePlugin(root, 'pty.probe', {
    'index.mjs': `export const inject = ['pty', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'pty_probe', description: 'probe pty service', parameters: {},
    async execute() {
      const owner = { id: 'owner-probe' };
      const spawned = await ctx.pty.spawn(owner, { cwd: ${JSON.stringify(root)} });
      const send = (text, submit) => {
        let op = ctx.pty.startSend(owner, spawned.sessionId, { text, submit });
        return op.done;
      };
      await send("PS1='PROMPT> '", true);
      await send('export ETA_PTY_STATE=keep-me; cd /tmp; printf "line-one\\\\nline-two\\\\n"', true);
      let snapshot = ctx.pty.read(owner, spawned.sessionId, { offset: 0, count: 1000 });
      for (let i = 0; i < 60 && !snapshot.text.includes('line-two'); i += 1) {
        await new Promise((resolve) => setTimeout(resolve, 25));
        snapshot = ctx.pty.read(owner, spawned.sessionId, { offset: 0, count: 1000 });
      }
      const afterFirst = { text: snapshot.text, totalLines: snapshot.totalLines, lineEnd: snapshot.lineEnd, listed: ctx.pty.list(owner).map((item) => item.sessionId) };
      await send('printf "STATE=%s CWD=%s\\\\n" "$ETA_PTY_STATE" "$PWD"', true);
      snapshot = ctx.pty.read(owner, spawned.sessionId, { offset: 0, count: 1000 });
      for (let i = 0; i < 60 && !snapshot.text.includes('STATE=keep-me CWD=/tmp'); i += 1) {
        await new Promise((resolve) => setTimeout(resolve, 25));
        snapshot = ctx.pty.read(owner, spawned.sessionId, { offset: 0, count: 1000 });
      }
      const killed = await ctx.pty.kill(owner, spawned.sessionId, 'probe done');
      return { sessionId: spawned.sessionId, afterFirst, stateLine: snapshot.text.includes('STATE=keep-me CWD=/tmp'), killed, listedAfterKill: ctx.pty.list(owner).length };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'pty.probe', tool: 'pty_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.match(result.result.sessionId, /^pty-/);
    assert.match(result.result.afterFirst.text, /line-one/);
    assert.match(result.result.afterFirst.text, /line-two/);
    assert.equal(result.result.afterFirst.totalLines, result.result.afterFirst.lineEnd);
    assert.deepEqual(result.result.afterFirst.listed, [result.result.sessionId]);
    assert.equal(result.result.stateLine, true);
    assert.equal(result.result.killed, true);
    assert.equal(result.result.listedAfterKill, 0);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('goals service supports create, edit, pause, resume, block and complete with revision checks', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-goals-'));
  writePlugin(root, 'goals.probe', {
    'index.mjs': `import { GoalId } from '@deepseek-ai/dsh-goal';
export const inject = ['goals', 'agents', 'sessions', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'goals_probe', description: 'probe goals service', parameters: {},
    execute() {
      const session = ctx.sessions.create('goal.session');
      const agent = { id: 'goal.session', session, status: 'idle' };
      const empty = ctx.goals.get(agent) ?? null;
      const created = ctx.goals.create(agent, { objective: 'ship plugin compat', maxGoalRounds: 4 });
      const edited = ctx.goals.edit(agent, { id: GoalId(created.id), revision: created.revision }, { objective: 'ship full compat', maxGoalRounds: 6 });
      const paused = ctx.goals.pause(agent, { id: edited.id, revision: edited.revision });
      const resumed = ctx.goals.resume(agent, { id: paused.id, revision: paused.revision });
      const blocked = ctx.goals.block(agent, { id: resumed.id, revision: resumed.revision }, { code: 'model-reported', message: 'needs credentials' });
      const completed = ctx.goals.complete(agent, { id: blocked.id, revision: blocked.revision });
      let staleCode = '';
      try { ctx.goals.complete(agent, { id: completed.id, revision: blocked.revision }); } catch (error) { staleCode = error.code; }
      let duplicateCode = '';
      try { ctx.goals.create(agent, { objective: 'second' }); } catch (error) { duplicateCode = error.code; }
      return {
        empty, created, edited, paused, resumed, blocked, completed, staleCode, duplicateCode,
        currentInitiator: ctx.agents.currentInitiator() ?? null,
        roots: ctx.agents.roots().length,
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'goals.probe', tool: 'goals_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.empty, null);
    assert.equal(result.result.created.phase, 'active');
    assert.equal(result.result.created.activation, 'armed');
    assert.equal(result.result.edited.objective, 'ship full compat');
    assert.equal(result.result.edited.maxGoalRounds, 6);
    assert.equal(result.result.edited.revision, 2);
    assert.equal(result.result.paused.phase, 'paused');
    assert.equal(result.result.resumed.phase, 'active');
    assert.deepEqual(result.result.blocked.blockedReason, { code: 'model-reported', message: 'needs credentials' });
    assert.equal(result.result.completed.phase, 'complete');
    assert.equal(result.result.completed.revision, 6);
    assert.equal(result.result.staleCode, 'GOAL_REVISION_CONFLICT');
    assert.equal(result.result.duplicateCode, 'GOAL_EXISTS');
    assert.equal(result.result.currentInitiator, null);
    assert.equal(result.result.roots, 0);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('terminals service exposes snapshot-based lifecycle over lightweight pty', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-terminals-'));
  writePlugin(root, 'terminals.probe', {
    'index.mjs': `export const inject = ['terminals', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'terminals_probe', description: 'probe terminals service', parameters: {},
    async execute() {
      const owner = { id: 'term-owner' };
      const opened = await ctx.terminals.spawn(owner, { type: 'shell', name: 'probe' });
      const op = ctx.terminals.startSend(owner, opened.sessionId, { text: 'export TERM_P=ok; printf "term-visible\\\\n"', submit: true });
      const sent = await op.done;
      const listed = ctx.terminals.list(owner);
      let page = ctx.terminals.read(owner, opened.sessionId, { offset: 0, count: 100 });
      for (let i = 0; i < 40 && !page.text.includes('term-visible'); i += 1) {
        await new Promise((resolve) => setTimeout(resolve, 25));
        page = ctx.terminals.read(owner, opened.sessionId, { offset: 0, count: 100 });
      }
      const op2 = ctx.terminals.startSend(owner, opened.sessionId, { text: 'printf "TERM_STATE=%s\\\\n" "$TERM_P"', submit: true });
      const sent2 = await op2.done;
      for (let i = 0; i < 40; i += 1) {
        page = ctx.terminals.read(owner, opened.sessionId, { offset: 0, count: 100 });
        if (page.text.includes('TERM_STATE=ok')) break;
        await new Promise((resolve) => setTimeout(resolve, 25));
      }
      const closed = await ctx.terminals.kill(owner, opened.sessionId);
      return {
        opened,
        waitReason: sent.waitReason,
        statusKind: sent.sessionStatus.kind,
        listed,
        hasVisible: page.text.includes('term-visible'),
        hasState: page.text.includes('TERM_STATE=ok'),
        lineBegin: page.lineBegin, lineEnd: page.lineEnd, totalLines: page.totalLines,
        closed,
        listedAfter: ctx.terminals.list(owner).length,
      };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'terminals.probe', tool: 'terminals_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.match(result.result.opened.sessionId, /^pty-/);
    assert.equal(result.result.opened.name, 'probe');
    assert.equal(result.result.opened.type, 'shell');
    assert.equal(result.result.opened.status.kind, 'running');
    assert.equal(typeof result.result.opened.pid, 'number');
    assert.equal(result.result.opened.motd, '');
    assert.equal(result.result.waitReason, 'inferred_idle');
    assert.equal(result.result.statusKind, 'running');
    assert.equal(result.result.listed.length, 1);
    assert.equal(result.result.listed[0].sessionId, result.result.opened.sessionId);
    assert.equal(result.result.hasVisible, true);
    assert.equal(result.result.hasState, true);
    assert.equal(result.result.lineEnd, result.result.totalLines);
    assert.equal(result.result.closed, true);
    assert.equal(result.result.listedAfter, 0);
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('agent teams service provides shared task board with revision checks', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-agent-teams-'));
  writePlugin(root, 'teams.probe', {
    'index.mjs': `import { TeamTaskId } from '@deepseek-ai/dsh-agent-team';
export const inject = ['agentTeams', 'subagents', 'sessions', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'teams_probe', description: 'probe agent teams service', parameters: {},
    async execute() {
      const session = ctx.sessions.create('team.session');
      const caller = { id: 'team.session', session, status: 'idle' };
      const enabled = ctx.agentTeams.isEnabled(caller);
      const first = await ctx.agentTeams.createTask(caller, { subject: 'task one', description: 'first task', writeScopes: ['src/'] });
      const second = await ctx.agentTeams.createTask(caller, { subject: 'task two', description: 'blocked task', blockedBy: [TeamTaskId(first.id)] });
      const blockedReady = second.ready;
      const claimed = await ctx.agentTeams.updateTask(caller, { taskId: first.id, expectedRevision: first.revision, action: 'claim' });
      const completed = await ctx.agentTeams.updateTask(caller, { taskId: first.id, expectedRevision: claimed.revision, action: 'complete' });
      const afterComplete = ctx.agentTeams.listTasks(caller).find((task) => task.id === second.id);
      const get = ctx.agentTeams.getTask(caller, second.id);
      const resolved = await ctx.subagents.resolveName(caller, 'teammate-1');
      let conflictCode = '';
      try { await ctx.agentTeams.updateTask(caller, { taskId: first.id, expectedRevision: first.revision, action: 'reopen' }); } catch (error) { conflictCode = error.code; }
      let missingCode = '';
      try { ctx.agentTeams.getTask(caller, 'missing'); } catch (error) { missingCode = error.code; }
      const released = await ctx.agentTeams.updateTask(caller, { taskId: second.id, expectedRevision: afterComplete.revision, action: 'delete' });
      return { enabled, blockedReady, first, second, claimed: { status: claimed.status, owner: claimed.ownerId }, completed: completed.status, afterCompleteReady: afterComplete.ready, afterCompleteStatus: afterComplete.status, getOwner: get.ownerId ?? null, resolved, conflictCode, missingCode, releasedStatus: released.status };
    },
  });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'teams.probe', tool: 'teams_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.equal(result.result.enabled, true);
    assert.equal(result.result.blockedReady, false);
    assert.equal(result.result.first.ready, true);
    assert.equal(result.result.second.ready, false);
    assert.deepEqual(result.result.second.blockedBy, [result.result.first.id]);
    assert.deepEqual(result.result.claimed, { status: 'in_progress', owner: 'team.session' });
    assert.equal(result.result.completed, 'completed');
    assert.equal(result.result.afterCompleteReady, true);
    assert.equal(result.result.afterCompleteStatus, 'pending');
    assert.equal(result.result.getOwner, null);
    assert.equal(result.result.resolved, 'teammate-1');
    assert.equal(result.result.conflictCode, 'TEAM_TASK_REVISION_CONFLICT');
    assert.equal(result.result.missingCode, 'TEAM_TASK_NOT_FOUND');
    assert.equal(result.result.releasedStatus, 'deleted');
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('tools facade accepts root registries and included agent registries', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-tools-root-'));
  writePlugin(root, 'tools.root.probe', {
    'index.mjs': `export const inject = ['tools'];
export function apply(ctx) {
  const disposeInclude = ctx.tools.include({ get() { return undefined; }, getAll() { return []; } });
  const disposeRoot = ctx.tools.setRoot({ register() { return () => {}; }, get() { return undefined; }, getAll() { return []; } });
  ctx.tools.register({ name: 'root_probe', description: 'root probe', parameters: {}, execute: () => ({ ok: true, included: typeof disposeInclude === 'function', root: typeof disposeRoot === 'function' }) });
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const result = await sidecar.rpc('plugins.invokeTool', { plugin: 'tools.root.probe', tool: 'root_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.deepEqual(result.result, { ok: true, included: true, root: true });
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('llm service registers DSH model adapters, streams chunks, and exposes models over RPC', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-llm-service-'));
  writePlugin(root, 'provider.demo', {
    'index.mjs': `export const inject = ['llm'];
export function apply(ctx) {
  const adapter = {
    providerInfo(provider) { return { id: provider, name: provider === 'demo-main' ? 'Demo Models' : 'Demo Region' }; },
    providerRetryPolicy() { return { retryableCodes: ['TIMEOUT'] }; },
    async listModels(provider) {
      return [{ provider, id: 'demo-model', name: 'Demo Model', contextWindow: 8192, maxOutput: 1024, inputModalities: ['text', 'image'] }];
    },
    async resolveModel(provider, model) {
      return { provider, id: model, name: 'Demo Model', context: { contextWindow: 8192 }, defaultMaxTokens: 1024 };
    },
    async prepareCall(provider, model) {
      return { model: await adapter.resolveModel(provider, model), stream: (options) => adapter.stream(options) };
    },
    async *stream(options) {
      globalThis.__lastDemoLlmRequest = options;
      yield { type: 'block-start', index: 0, blockType: 'reasoning' };
      yield { type: 'reasoning-delta', index: 0, text: 'think' };
      yield { type: 'block-end', index: 0, block: { type: 'reasoning', text: 'think' } };
      yield { type: 'block-start', index: 1, blockType: 'text' };
      yield { type: 'text-delta', index: 1, text: 'Hello ' };
      yield { type: 'text-delta', index: 1, text: 'DSH' };
      yield { type: 'block-end', index: 1, block: { type: 'text', text: 'Hello DSH' } };
      yield { type: 'usage', usage: { inputTokens: 12, outputTokens: 4, totalTokens: 16, cacheReadTokens: 2 } };
      yield { type: 'finish', reason: { kind: 'stop' } };
    },
  };
  const registration = ctx.llm.registerAdapter(['demo-main', 'demo-region'], adapter);
  registration.replace(['demo-main']);
  const configurable = ctx.llm.registerConfigurableProviders([{ provider: 'demo-main', displayName: 'Demo Models', settingsNs: 'provider.demo', settingsPath: [] }]);
  ctx.llm.registerModelDiscovery('provider.demo', async () => adapter.listModels('demo-main'));
  ctx.llm.emitAdaptersUpdated();
}`,
  });
  const sidecar = await startSidecar(root);
  try {
    const providers = await sidecar.rpc('llm.providers', {});
    assert.equal(providers.ok, true, JSON.stringify(providers));
    assert.deepEqual(providers.result.routes, ['demo-main']);
    assert.equal(providers.result.providers[0].name, 'Demo Models');
    assert.equal(providers.result.configurableProviders[0].displayName, 'Demo Models');
    assert.equal(providers.result.discovery, 1);
    const models = await sidecar.rpc('llm.models', { provider: 'demo-main' });
    assert.equal(models.ok, true, JSON.stringify(models));
    assert.equal(models.result.models[0].id, 'demo-model');
    assert.equal(models.result.models[0].contextWindow, 8192);
    const response = await fetch(`${sidecar.endpoint}/llm/stream`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': sidecar.token },
      body: JSON.stringify({
        provider: 'demo-main',
        model: 'demo-model',
        messages: [{ id: 'u1', role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: 'hi' }] }],
        tools: [{ name: 'ping', description: 'Ping tool', parameters: { type: 'object', properties: {} } }],
      }),
    });
    assert.equal(response.status, 200);
    const lines = (await response.text()).trim().split('\n').map((line) => JSON.parse(line));
    const chunks = lines.filter((line) => line.type === 'chunk').map((line) => line.chunk);
    assert.ok(chunks.some((chunk) => chunk.type === 'text-delta' && chunk.text === 'DSH'));
    assert.ok(chunks.some((chunk) => chunk.type === 'finish' && chunk.reason.kind === 'stop'));
    assert.ok(lines.some((line) => line.type === 'done'));
  } finally {
    await sidecar.stop();
    fs.rmSync(root, { recursive: true, force: true });
  }
});
