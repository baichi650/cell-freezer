const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

globalThis.localStorage = globalThis.sessionStorage = { getItem: () => null };

test('health and login probes do not replace the active server, and offline writes never reach it', async () => {
  const { ApiClient } = await import('../deploy-package/mobile/js/api.js');
  const client = new ApiClient();
  client.configure('https://active.example', 'session');
  const fetch = globalThis.fetch;
  const calls = [];
  let resolveProbe;
  globalThis.fetch = async (url) => {
    calls.push(url);
    if (url.endsWith('/api/health')) await new Promise(resolve => { resolveProbe = resolve; });
    return Response.json({ ok: true });
  };
  try {
    const pending = client.health('https://probe.example');
    await client.bootstrap();
    resolveProbe();
    await pending;
    assert.deepEqual(calls, ['https://probe.example/api/health', 'https://active.example/api/bootstrap']);
    client.canWrite = () => false;
    await assert.rejects(client.commitCell({ boxId: 'box' }), { kind: 'readonly' });
    await assert.rejects(client.saveState({}), { kind: 'readonly' });
    assert.equal(calls.length, 2);
  } finally {
    globalThis.fetch = fetch;
  }
});

test('APK connection checks pass timeouts to the Android HTTP bridge', async () => {
  const { ApiClient } = await import('../deploy-package/mobile/js/api.js');
  const calls = [];
  const originalWindow = globalThis.window;
  globalThis.window = { Capacitor: {
    isNativePlatform: () => true,
    Plugins: { CapacitorHttp: { async request(options) {
      calls.push(options);
      return { status: 200, data: { ok: true } };
    } } },
  } };
  try {
    const client = new ApiClient();
    client.configure('https://active.example', 'session');
    assert.deepEqual(await client.health('https://probe.example'), { ok: true, storageReady: false });
    assert.deepEqual(await client.bootstrap(), { ok: true });
    assert.equal(calls[0].connectTimeout, 8000);
    assert.equal(calls[0].readTimeout, 8000);
    assert.equal(calls[0].headers.Authorization, undefined);
    assert.equal(calls[1].connectTimeout, client.timeoutMs);
    assert.equal(calls[1].headers.Authorization, 'Bearer session');
  } finally {
    if (originalWindow === undefined) delete globalThis.window;
    else globalThis.window = originalWindow;
  }
});

test('brief mobile disconnect silently recovers and clears the warning timer', async () => {
  const { context, state, timers, runTimer, requests, renders, setHealthy } = mobileRecoveryHarness();
  vm.runInContext('markConnectionFailed(new Error("offline"))', context);
  assert.equal(state.offline, true);
  assert.equal(renders(), 0);
  assert.equal(state.connectionWarning, false);
  setHealthy(true);
  await runTimer(1200);
  assert.equal(requests(), 1);
  assert.equal(state.offline, false);
  assert.equal(state.connectionWarning, false);
  assert.equal(timers.size, 0);
});

test('mobile keeps retrying before showing the offline warning', async () => {
  const { context, state, timers, runTimer, requests, setHealthy } = mobileRecoveryHarness();
  vm.runInContext('markConnectionFailed(new Error("offline"))', context);
  await runTimer(1200);
  assert.equal(requests(), 1);
  assert.equal(state.connectionWarning, false);
  await runTimer(2800);
  assert.equal(requests(), 2);
  assert.equal(state.offline, true);
  assert.equal(state.connectionWarning, true);
  assert.equal(timers.size, 0);
  setHealthy(true);
  await vm.runInContext('refresh({ bootstrap: true, silent: true })', context);
  assert.equal(state.offline, false);
  assert.equal(state.connectionWarning, false);
});

function mobileRecoveryHarness() {
  const app = fs.readFileSync(path.join(__dirname, '../deploy-package/mobile/js/app.js'), 'utf8');
  const source = app.slice(app.indexOf('function clearConnectionRecovery()'), app.indexOf('async function logout('));
  let sequence = 0;
  let requestCount = 0;
  let renderCount = 0;
  let healthy = false;
  const timers = new Map();
  const state = { offline: false, connectionWarning: false };
  const context = vm.createContext({
    state,
    store: { session: {} },
    document: { hidden: false },
    navigator: { onLine: true },
    CONNECTION_RETRY_DELAYS: [1200, 2800],
    CONNECTION_WARNING_DELAY: 12000,
    connectionRetryTimer: 0,
    connectionWarningTimer: 0,
    refreshing: null,
    parseRoute: () => ({ name: 'home' }),
    async refreshBootstrap() {
      requestCount += 1;
      if (!healthy) throw new Error('offline');
    },
    render() { renderCount += 1; },
    setDisplayTranslationPaused() {},
    resumeDisplayTranslation() {},
    friendlyError: error => error.message,
    toast() { assert.fail('A background retry produced a toast'); },
    setTimeout(fn, delay) {
      timers.set(++sequence, { fn, delay });
      return sequence;
    },
    clearTimeout: id => timers.delete(id),
  });
  vm.runInContext(source, context);
  return {
    context, state, timers,
    async runTimer(delay) {
      const entry = [...timers].find(([, timer]) => timer.delay === delay);
      assert.ok(entry, `Expected a retry after ${delay}ms`);
      timers.delete(entry[0]);
      await entry[1].fn();
    },
    setHealthy(value) { healthy = value; },
    requests: () => requestCount,
    renders: () => renderCount,
  };
}

test('readiness resolution keeps storageReady authoritative and never defaults to ready', async () => {
  const { resolveStorageReady, withStorageReady } = await import('../deploy-package/mobile/js/api.js');
  // New server: both fields present, storageReady wins in both directions.
  assert.equal(resolveStorageReady({ storageReady: true, webdavReady: true }), true);
  assert.equal(resolveStorageReady({ storageReady: true, webdavReady: false }), true);
  // The one that matters: an explicit modern `false` must not be overridden by
  // a stale legacy `true`.
  assert.equal(resolveStorageReady({ storageReady: false, webdavReady: true }), false);
  // Old server / old reader: only the legacy alias is on the wire.
  assert.equal(resolveStorageReady({ webdavReady: true }), true);
  assert.equal(resolveStorageReady({ webdavReady: false }), false);
  // Neither field: not ready, never "assume fine".
  assert.equal(resolveStorageReady({ ok: true }), false);
  assert.equal(resolveStorageReady({}), false);
  assert.equal(resolveStorageReady(null), false);
  assert.equal(resolveStorageReady(undefined), false);
  assert.equal(resolveStorageReady('ready'), false);
  assert.deepEqual(withStorageReady({ ok: true }), { ok: true, storageReady: false });
  assert.equal(withStorageReady(null), null);
});

test('health and login payloads reach callers with storageReady resolved', async () => {
  const { ApiClient } = await import('../deploy-package/mobile/js/api.js');
  const fetch = globalThis.fetch;
  const bodies = [
    { ok: true, storageReady: false, webdavReady: true }, // current server, storage not ready
    { ok: true, webdavReady: true }, // old server, legacy alias only
    { ok: true }, // neither field
  ];
  let index = 0;
  globalThis.fetch = async () => Response.json(bodies[index]);
  try {
    const client = new ApiClient();
    client.configure('https://active.example', '');
    assert.equal((await client.health()).storageReady, false,
      'storageReady=false must survive a legacy webdavReady=true');
    index = 1;
    assert.equal((await client.health()).storageReady, true, 'legacy alias still works for old servers');
    index = 2;
    assert.equal((await client.health()).storageReady, false, 'a payload without either field is not ready');
    index = 1;
    assert.equal((await client.login('https://active.example', 'alice', 'pw')).storageReady, true);
    index = 0;
    assert.equal((await client.login('https://active.example', 'alice', 'pw')).storageReady, false);
  } finally {
    globalThis.fetch = fetch;
  }
});

test('desktop reconnect distinguishes expired login from server outage', async () => {
  // The shipped desktop page is freezer-web.html; freezer-mobile.html is only a
  // redirect stub now, so the live retry function must be read from there.
  const html = fs.readFileSync(path.join(__dirname, '../deploy-package/docker/freezer-web.html'), 'utf8');
  const source = html.slice(html.indexOf('async function retryServerConnection()'), html.indexOf('function serverReLogin()'));
  let shown = 0;
  const prompts = [];
  let requests = 0;
  const context = vm.createContext({
    serverAuthToken: null,
    sampleQueue: [],
    // Page state the real function reads/writes on the paths behind the three
    // assertions. They are inert here so the assertions themselves stay as-is.
    serverUnsynced: false,
    serverConsecutiveFailures: 3,
    showServerLogin: () => { shown += 1; },
    currentBatchOwner: () => 'audit',
    snapshotUnsyncedBatchIds: () => [],
    clearUnsyncedBatchIds: () => {},
    setServerConnectionState: () => {},
    serverSaveState: async () => ({ ok: false }),
    showToast: () => {},
    openActionMessageModal: message => prompts.push(message),
    t: key => key,
    serverApi: async () => {
      requests += 1;
      context.serverAuthToken = null;
      context.showServerLogin();
      return { ok: false, status: 401 };
    },
  });
  await vm.runInContext(source + '\nretryServerConnection()', context);
  assert.equal(shown, 1);
  assert.equal(requests, 0);
  context.serverAuthToken = 'expired';
  await vm.runInContext('retryServerConnection()', context);
  assert.equal(shown, 2);
  assert.deepEqual(prompts, []);
  context.serverAuthToken = 'valid';
  context.serverApi = async () => ({ ok: false, status: 503, data: { message: 'Inventory storage not ready' } });
  await vm.runInContext('retryServerConnection()', context);
  assert.deepEqual(prompts, ['Inventory storage not ready']);
});
