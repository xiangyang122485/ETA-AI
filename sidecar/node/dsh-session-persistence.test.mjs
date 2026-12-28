// 运行：node --test sidecar/node/dsh-session-persistence.test.mjs
// r142 回归：sessionPersistence 真实文件持久化、句柄读写、写独占、fork 与删除预约。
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

test('sessionPersistence persists handles, enforces ownership and supports fork/delete reservations', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'eta-session-persistence-'));
  const pluginDir = path.join(root, 'plugins', 'pkg01');
  fs.mkdirSync(path.join(pluginDir, 'lib'), { recursive: true });
  fs.writeFileSync(path.join(pluginDir, 'package.json'), JSON.stringify({
    name: 'eta-session-persistence-probe', version: '1.0.0', type: 'module', main: 'lib/index.js',
    peerDependencies: { '@deepseek-ai/cordis': '^4.0.0', '@deepseek-ai/schemastery': '^4.0.0' },
  }));
  fs.writeFileSync(path.join(pluginDir, 'plugin.json'), JSON.stringify({
    id: 'pkg01', name: 'eta-session-persistence-probe', version: '1.0.0', entry: 'lib/index.js', compat: 'cordis', config: {},
  }));
  fs.writeFileSync(path.join(pluginDir, 'lib/index.js'), `
const sp = (ctx) => ctx.sessionPersistence;
const errName = async (fn) => { try { await fn(); return null; } catch (error) { return error && (error.code || error.name) || 'error'; } };
export const name = 'eta-session-persistence-probe';
export const inject = ['sessionPersistence', 'tools'];
export function apply(ctx) {
  ctx.tools.register({
    name: 'session_persistence_probe',
    description: 'probe sessionPersistence',
    parameters: { type: 'object', properties: {} },
    async execute(args) {
      const service = sp(ctx);
      if (args && args.action === 'read_a') {
        const handle = await service.open('sess-a', 'read');
        const slice = await handle.read(0, 10);
        const stat = await service.stat('sess-a');
        const list = await service.list();
        await handle.close();
        return { events: slice.events, eventState: slice.eventState, stat: { eventCount: stat.eventCount, hasLocation: !!stat.location, revision: stat.revision }, listIds: list.map((row) => row.header.id), capabilities: service.capabilities() };
      }
      const busy = 'sess-busy';
      const service2 = service;
      const header = { id: 'sess-a', version: 4, cwd: '/tmp/eta-demo', createdAt: 1700000000000, isSeeded: false };
      const writer = await service.create(header);
      const duplicate = await errName(() => service.create(header));
      const secondWriter = await errName(() => service.open('sess-a', 'write'));
      await writer.append([
        { seq: 0, type: 'user/message', time: 1, data: { text: 'hello' } },
        { type: 'assistant/message', time: 2, data: { text: 'world' } },
      ]);
      await writer.flush();
      const reader = await service.open('sess-a', 'read');
      const firstRead = await reader.read();
      const sliceRead = await reader.read(1, 1);
      const readOnlyAppend = await errName(() => reader.append([{ seq: 2, type: 'x', time: 3, data: {} }]));
      const readOnlyFlush = await errName(() => reader.flush());
      const stat = await service.stat('sess-a');
      const list = await service.list();
      await reader.close();
      await writer.close();
      const reopened = await service.open('sess-a', 'write');
      await reopened.append([{ seq: 2, type: 'assistant/message', time: 3, data: { text: '!' } }]);
      await reopened.close();

      const childHeader = { id: 'sess-child', version: 4, cwd: '/tmp/eta-demo', createdAt: 1700000001000, isSeeded: true, parentSession: 'sess-a' };
      const mismatch = await errName(() => service.create(childHeader, { inheritedEventCount: 0, parentSource: { sessionId: 'sess-a', endSeq: 1, continuation: [{ seq: 1, type: 'child/ok', time: 4, data: {} }] } }));
      const child = await service.create(childHeader, { inheritedEventCount: 1, parentSource: { sessionId: 'sess-a', endSeq: 1, continuation: [{ seq: 1, type: 'child/ok', time: 4, data: {} }] } });
      const childRead = await child.read();
      const childInherited = child.inheritedEventCount;
      await child.close();
      const missingParent = await errName(() => service.create({ id: 'sess-orphan', version: 4, isSeeded: false }, { parentSource: { sessionId: 'nope', endSeq: 0, continuation: [] } }));

      const reservation = await service.reserveDeletion('sess-child');
      const blockedWrite = await errName(() => service.open('sess-child', 'write'));
      const pendingReservation = await service.reserveDeletion('sess-pending');
      const blockedCreate = await errName(() => service.create({ id: 'sess-pending', version: 4, isSeeded: false }));
      await pendingReservation.release();
      const readableWhileReserved = await service.open('sess-child', 'read');
      await readableWhileReserved.close();
      await reservation.delete();
      const deletedStat = await service.stat('sess-child');
      const deletedOpen = await errName(() => service.open('sess-child', 'read'));
      const reservationAgain = await service.reserveDeletion('sess-a');
      await reservationAgain.release();
      const afterRelease = await service.open('sess-a', 'write');
      await afterRelease.close();
      return {
        duplicate, secondWriter, readOnlyAppend, readOnlyFlush, mismatch, missingParent, childInherited,
        blockedWrite, blockedCreate, deletedOpen,
        firstRead: firstRead.events.map((event) => [event.seq, event.type, event.data.text || null]),
        sliceRead: sliceRead.events.map((event) => event.seq),
        eventState: firstRead.eventState,
        stat: { eventCount: stat.eventCount, hasLocation: !!stat.location && stat.location.kind === 'json', hasRevision: typeof stat.revision === 'string' && stat.revision.length > 0 },
        listIds: list.map((row) => row.header.id).sort(),
        childEvents: childRead.events.map((event) => [event.seq, event.type]),
        deletedStat: deletedStat === undefined,
        reopenedRead: await (async () => { const h = await service.open('sess-a', 'read'); const r = await h.read(); await h.close(); return r.events.length; })(),
        unusedBusy: busy,
      };
    },
  });
}
`);

  const start = async () => {
    const port = await freePort();
    const token = 'session-persistence-token';
    const child = spawn(process.execPath, [sidecarPath, '--port', String(port), '--token', token, '--plugins', path.join(root, 'plugins'), '--data-dir', path.join(root, 'data')], { stdio: ['ignore', 'pipe', 'pipe'] });
    await waitForListening(child);
    const rpc = async (method, params) => {
      const response = await fetch(`http://127.0.0.1:${port}/rpc`, { method: 'POST', headers: { 'content-type': 'application/json', 'x-eta-sidecar-token': token }, body: JSON.stringify({ method, params }) });
      return await response.json();
    };
    const invoke = async (args) => {
      const result = await rpc('plugins.invokeTool', { plugin: 'pkg01', tool: 'session_persistence_probe', args });
      assert.equal(result.ok, true, JSON.stringify(result));
      return result.result;
    };
    return { child, invoke };
  };

  let running;
  try {
    running = await start();
    const result = await running.invoke({ action: 'basic' });
    assert.equal(result.duplicate, 'SessionAlreadyExistsError');
    assert.equal(result.secondWriter, 'SessionAlreadyOwnedError');
    assert.equal(result.readOnlyAppend, 'SessionReadOnlyError');
    assert.equal(result.readOnlyFlush, 'SessionReadOnlyError');
    assert.equal(result.mismatch, 'SESSION_FORK_INHERITED_COUNT_MISMATCH');
    assert.equal(result.missingParent, 'SessionPersistenceNotFoundError');
    assert.equal(result.childInherited, 1);
    assert.equal(result.blockedWrite, 'SessionAlreadyOwnedError');
    assert.equal(result.blockedCreate, 'SessionAlreadyOwnedError');
    assert.equal(result.deletedOpen, 'SessionPersistenceNotFoundError');
    assert.deepEqual(result.firstRead, [[0, 'user/message', 'hello'], [1, 'assistant/message', 'world']]);
    assert.equal(result.eventState, 'detached');
    assert.deepEqual(result.sliceRead, [1]);
    assert.deepEqual(result.stat, { eventCount: 2, hasLocation: true, hasRevision: true });
    assert.deepEqual(result.listIds, ['sess-a']);
    assert.deepEqual(result.childEvents, [[0, 'user/message'], [1, 'child/ok']]);
    assert.equal(result.deletedStat, true);
    assert.equal(result.reopenedRead, 3);
    running.child.kill('SIGTERM');
    await new Promise((resolve) => running.child.once('exit', resolve));

    running = await start();
    const afterRestart = await running.invoke({ action: 'read_a' });
    assert.deepEqual(afterRestart.events.map((event) => event.seq), [0, 1, 2]);
    assert.deepEqual(afterRestart.listIds, ['sess-a']);
    assert.deepEqual(afterRestart.capabilities, { delete: true });
  } finally {
    if (running && running.child.exitCode === null) {
      running.child.kill('SIGTERM');
      await new Promise((resolve) => running.child.once('exit', resolve));
    }
    fs.rmSync(root, { recursive: true, force: true });
  }
});
