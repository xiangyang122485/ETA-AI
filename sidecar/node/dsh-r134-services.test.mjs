// 运行：node --test sidecar/node/dsh-r134-services.test.mjs
// r134 回归：DSH Go 市场剩余服务门面、ctx.inject 延迟回调避免 TDZ、
// ArraySessionData(log, service) 形态、RetryPolicySchema 链式方法、兼容宿主目录标记。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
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

test('r134 host services, deferred inject, session data array and pi-ai schema shims work', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-r134-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-r134-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-r134-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
import fs from 'node:fs';
import path from 'node:path';
import z from '@deepseek-ai/schemastery';
import { RetryPolicySchema } from '@deepseek-ai/dsh-llm';
import { ArraySessionData } from '@deepseek-ai/dsh-session-data';
import { createProvider } from '@earendil-works/pi-ai';

export const name = 'eta-r134-probe';
export const inject = ['workspaceController', 'settingsController', 'credentialsController', 'agentPresets', 'sessionData', 'deepseekAuth', 'connection.authentication', 'settings', 'tools'];
export const Config = z.object({ retryPolicy: RetryPolicySchema.default(z.object({})) });

export function apply(ctx) {
  let deferredMarker = null;
  ctx.inject(['settings'], () => { deferredMarker = accessesLater(); });
  const accessesLater = () => 'deferred-ok';

  ctx.tools.register({
    name: 'r134_probe',
    description: 'probe r134 services',
    parameters: { type: 'object', properties: {} },
    async execute() {
      const hostDir = process.env.DSH_HOST_NODE_MODULES;
      const hostMarkers = !!hostDir
        && fs.existsSync(path.join(hostDir, '@deepseek-ai', 'dsh-llm', 'package.json'))
        && fs.existsSync(path.join(hostDir, '@earendil-works', 'pi-ai', 'package.json'));
      const created = await ctx.workspaceController.create({ path: path.join(hostDir ? path.dirname(hostDir) : '/tmp', 'r134-workspace') });
      await ctx.workspaceController.archiveSession({ sessionId: 'session-r134' });
      await ctx.workspaceController.pinSession({ sessionId: 'session-r134' });
      const workspaceTitle = await ctx.workspaceController.rename({ workspaceId: created.workspace.workspaceId, title: 'r134 workspace' });
      await ctx.settingsController.mutate('probe-r134', [{ op: 'set', path: ['enabled'], value: true }]);
      const settingsRows = ctx.get('settings').describe();
      const controllerNamespaces = ctx.settingsController.describe().namespaces;
      await ctx.credentialsController.set('ETA_R134_KEY', 'sk-r134');
      const credentialRows = await ctx.credentialsController.describe(['ETA_R134_KEY']);
      const candidates = ctx.deepseekAuth.candidates({ accepts: ['deepseek'], connections: { deepseek: { reference: 'ETA_R134_KEY' } } });
      const authorized = await ctx.deepseekAuth.authorize({ accepts: ['deepseek'], connections: { deepseek: { reference: 'ETA_R134_KEY' } } });

      const ready = ctx.sessionData.register({ key: 'r134-counter', init: () => 0, apply: (value, event) => value + (event.delta || 0), stateVersion: 1 });
      const handle = await ready;
      const data = new ArraySessionData({ header: { id: 'r134-session' }, inheritedEventCount: 0, events: [{ seq: 0, delta: 2 }, { seq: 1, delta: 3 }] }, ctx.sessionData);
      const state = data.getState('r134-counter');
      const stateOf = handle.stateOf(data);
      await handle.dispose();

      const disposePreset = await ctx.agentPresets.register({ id: 'r134-preset', title: 'R134' });
      const presetSelected = await ctx.agentPresets.select({ id: 'agent-1' }, 'r134-preset');
      const presetList = ctx.agentPresets.list();
      await disposePreset();
      await handle.dispose();

      const provider = createProvider({ id: 'p', models: [] });
      let authRegistered = false;
      const disposeAuth = ctx.get('connection').authentication.register({ authenticate: (req) => req.token === 'ok' ? null : undefined });
      const authResult = ctx.get('connection').authentication.authenticate({ token: 'ok' });
      authRegistered = typeof ctx.get('connection').authentication.authenticate === 'function' && 'peer' in authResult;
      await disposeAuth();

      return {
        deferredMarker,
        hostMarkers,
        workspaceId: created.workspace.workspaceId,
        workspaceTitle: workspaceTitle.workspace.title,
        archived: ctx.workspaceController.archivedSessionIds.includes('session-r134'),
        pinned: ctx.workspaceController.pinnedSessionIds.includes('session-r134'),
        settingsEnabled: settingsRows.find((row) => row.ns === 'probe-r134')?.value?.enabled === true,
        controllerSettingsEnabled: controllerNamespaces.some((row) => row.ns === 'probe-r134' && row.value?.enabled === true),
        credentialConfigured: credentialRows.ETA_R134_KEY.configured === true,
        candidateSource: candidates[0] && candidates[0].source,
        authorizedHeader: authorized && authorized.headers && Object.values(authorized.headers)[0],
        state: state && state.value,
        stateOf,
        presetSelected,
        presetListed: presetList.some((row) => row.id === 'r134-preset'),
        authRegistered,
        providerId: provider.id,
        retrySchemaCallable: typeof RetryPolicySchema === 'function',
      };
    },
  });
}
`);
  const port = await freePort();
  const token = 'r134-token';
  const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], {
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
    const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'r134_probe', args: {} });
    assert.equal(result.ok, true, JSON.stringify(result));
    assert.deepEqual(result.result, {
      deferredMarker: 'deferred-ok',
      hostMarkers: true,
      workspaceId: 'workspace:' + path.join(root, 'data', 'r134-workspace'),
      workspaceTitle: 'r134 workspace',
      archived: true,
      pinned: true,
      settingsEnabled: true,
      controllerSettingsEnabled: true,
      credentialConfigured: true,
      candidateSource: 'eta-sidecar',
      authorizedHeader: 'sk-r134',
      state: 5,
      stateOf: 5,
      presetSelected: 'r134-preset',
      presetListed: true,
      authRegistered: true,
      providerId: 'p',
      retrySchemaCallable: true,
    });
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});