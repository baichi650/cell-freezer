/**
 * Real-browser test for the independent phone PWA update flow.
 *
 * Loads the real deploy-package/mobile page against a throwaway local server with
 * a real service worker, a real Cache Storage and a real second tab. The server
 * can serve a different `sw.js` build to create a genuine old -> new worker.
 *
 * Covered (product branches, not string checks):
 *   1. first install: the worker takes control, no fake update banner, no reload;
 *   2. a new worker installs and waits; the banner appears; repeated init keeps a
 *      single registration;
 *   3. an open editable sheet, queued operation logs and an active write each
 *      block activation without reloading or discarding state;
 *   4. an unresponsive waiting worker times out / fails without reloading, and
 *      keeps the banner for a retry;
 *   5. a clean confirm activates for real and reloads exactly once, after the
 *      browser reported controllerchange, with the new worker in control;
 *   6. another open tab keeps its typed input across that controllerchange;
 *   7. the Capacitor shell never registers a worker and keeps the APK check;
 *   8. cache cleanup keeps the desktop prefix and replaces only its own.
 *
 * Usage: node tests/test_mobile_pwa_update.cjs
 * Skips (exit 0) when no Chromium / playwright-core is available.
 */
'use strict';

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..');
const SITE = path.join(ROOT, 'deploy-package', 'mobile');
const APP_VERSION = /versionName:\s*'([^']+)'/.exec(fs.readFileSync(path.join(SITE, 'js', 'util.js'), 'utf8'))[1];

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
};

const failures = [];
function check(condition, message, detail) {
  if (condition) console.log('OK   ' + message);
  else {
    failures.push(message);
    console.log('FAIL ' + message + (detail === undefined ? '' : ' :: ' + JSON.stringify(detail)));
  }
}

function chromiumExecutable() {
  if (process.env.PLAYWRIGHT_CHROMIUM) return process.env.PLAYWRIGHT_CHROMIUM;
  const cache = path.join(process.env.LOCALAPPDATA || '', 'ms-playwright');
  if (fs.existsSync(cache)) {
    for (const entry of fs.readdirSync(cache).filter((x) => x.startsWith('chromium-')).sort().reverse()) {
      for (const rel of [['chrome-win64', 'chrome.exe'], ['chrome-linux', 'chrome'], ['chrome-mac', 'Chromium.app', 'Contents', 'MacOS', 'Chromium']]) {
        const candidate = path.join(cache, entry, ...rel);
        if (fs.existsSync(candidate)) return candidate;
      }
    }
  }
  for (const candidate of [
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
    '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser',
  ]) {
    if (fs.existsSync(candidate)) return candidate;
  }
  return null;
}

function loadPlaywright() {
  for (const candidate of [
    path.join(ROOT, '.tmp', 'pw', 'node_modules', 'playwright-core'),
    'playwright-core',
  ]) {
    try {
      return require(candidate);
    } catch {
      /* try the next location */
    }
  }
  return null;
}

/* ------------------------------------------------------------------ server */

const OLD40_WORKER = path.join(ROOT, '.local-validation', 'windows-repair-2026-11-28',
  'candidate', 'Freezer-2.3.37-onedir', '_internal', 'mobile', 'sw.js');
const FIXTURES = path.join(ROOT, 'tests', 'fixtures');
const OLD35_WORKER = path.join(FIXTURES, 'mobile-sw-1.3.35.js');
const LEGACY_INDEX = path.join(FIXTURES, 'mobile-index-legacy.html');

// 从产品 worker 读当前 shell 版本，测试不再写死版本号：顶版本只改 sw.js。
const SHELL_VERSION = (/freezer-mobile-shell-v\d+(?:\.\d+)*/.exec(
  fs.readFileSync(path.join(SITE, 'sw.js'), 'utf8'),
) || ['freezer-mobile-shell-v0.0.0'])[0];
const NEXT_SHELL_VERSION = SHELL_VERSION.replace(/\.(\d+)$/, (m, n) => `.${Number(n) + 1}`);

const state = {
  build: 'a',
  worker: 'new',
  index: 'new',
  held: null,
  commitHits: 0,
};

const BUILD_CACHE = {
  a: SHELL_VERSION,
  b: NEXT_SHELL_VERSION,
};

function workerSource(build) {
  let base = fs.readFileSync(path.join(SITE, 'sw.js'), 'utf8');
  if (BUILD_CACHE[build]) {
    base = base.split(SHELL_VERSION).join(BUILD_CACHE[build]);
  }
  return base + `

// ---- test-only worker marker (served by the test, never in the product) ----
self.addEventListener('message', (event) => {
  const data = event.data || {};
  if (data.type === 'TEST_BUILD') {
    const port = event.ports && event.ports[0];
    if (port) port.postMessage({ type: 'TEST_BUILD_REPLY', build: '${build}' });
  }
});
`;
}

function startServer() {
  return new Promise((resolve, reject) => {
    const server = http.createServer((request, response) => {
      const url = new URL(request.url, 'http://127.0.0.1');
      const pathname = decodeURIComponent(url.pathname);
      if (pathname === '/sw.js') {
        response.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-store' });
        if (state.worker === 'old40') {
          response.end(fs.readFileSync(OLD40_WORKER, 'utf8'));
          return;
        }
        if (state.worker === 'old35') {
          response.end(fs.readFileSync(OLD35_WORKER, 'utf8'));
          return;
        }
        response.end(workerSource(state.build));
        return;
      }
      if (pathname === '/downloads/apk.json') {
        response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
        response.end(JSON.stringify({ versionName: '9.9.9', versionCode: 99, file: 'Freezer.apk' }));
        return;
      }
      if (pathname.startsWith('/api/')) {
        if (pathname === '/api/cells/commit' && request.method === 'POST') {
          state.commitHits += 1;
          // Hold the write open so the page really has an active write.
          state.held = { response, request };
          return;
        }
        response.writeHead(503, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ ok: false, message: 'offline test server' }));
        return;
      }
      const relative = pathname === '/' ? '/index.html' : pathname;
      if (relative === '/index.html' && state.index === 'legacy') {
        response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
        fs.createReadStream(LEGACY_INDEX).pipe(response);
        return;
      }
      const target = path.join(SITE, relative);
      if (!target.startsWith(SITE) || !fs.existsSync(target) || !fs.statSync(target).isFile()) {
        response.writeHead(404, { 'Content-Type': 'text/plain' });
        response.end('not found');
        return;
      }
      response.writeHead(200, { 'Content-Type': MIME[path.extname(target)] || 'application/octet-stream', 'Cache-Control': 'no-store' });
      fs.createReadStream(target).pipe(response);
    });
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => resolve({ server, base: 'http://127.0.0.1:' + server.address().port }));
  });
}

/* --------------------------------------------------------------- helpers */

const INIT_SCRIPT = `
window.__docId = (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : String(Math.random());
try { sessionStorage.setItem('__loads', String(Number(sessionStorage.getItem('__loads') || 0) + 1)); } catch (e) {}
`;

async function newContext(browser, extraInit) {
  const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
  await context.addInitScript(INIT_SCRIPT);
  if (extraInit) await context.addInitScript(extraInit);
  return context;
}

/** Bounded polling for predicates that need an await inside the page. */
async function waitForMaybe(page, predicate, { timeout = 15000, interval = 100 } = {}) {
  const deadline = Date.now() + timeout;
  for (;;) {
    if (await page.evaluate(predicate)) return true;
    if (Date.now() > deadline) throw new Error('waitForMaybe timed out');
    await page.waitForTimeout(interval);
  }
}

async function openPage(context, base) {
  const page = await context.newPage();
  await page.goto(base + '/index.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForFunction('typeof window.__docId === "string"', null, { timeout: 30000 });
  await page.waitForTimeout(300);
  return page;
}

async function waitForController(page, timeout = 30000) {
  await page.waitForFunction('!!navigator.serviceWorker.controller', null, { timeout });
  return page.evaluate(() => navigator.serviceWorker.controller.scriptURL);
}

async function bannerState(page) {
  return page.evaluate(() => {
    const root = document.getElementById('update-root');
    const pwa = root && root.querySelector('[data-pwa-update-banner]');
    const apk = root && root.querySelector('[data-update-download]');
    return {
      pwa: Boolean(pwa),
      apk: Boolean(apk),
      text: (root && root.textContent) ? root.textContent.trim().slice(0, 120) : '',
    };
  });
}

async function askBuild(page) {
  return page.evaluate(() => new Promise((resolve) => {
    const channel = new MessageChannel();
    const timer = setTimeout(() => resolve('timeout'), 4000);
    channel.port1.onmessage = (event) => {
      clearTimeout(timer);
      resolve(event.data && event.data.build);
    };
    navigator.serviceWorker.controller.postMessage({ type: 'TEST_BUILD' }, [channel.port2]);
  }));
}

async function clickBannerUpdate(page) {
  await page.evaluate(() => document.querySelector('[data-pwa-update-now]').click());
  await page.waitForTimeout(200);
}

async function confirmSheet(page) {
  return page.evaluate(() => {
    const overlays = Array.from(document.querySelectorAll('#overlay-root .overlay'));
    const top = overlays[overlays.length - 1];
    if (!top) return { found: false };
    const buttons = Array.from(top.querySelectorAll('.sheet-foot button'));
    const confirm = buttons.find((button) => button.classList.contains('btn-primary'));
    return { found: Boolean(confirm), label: confirm ? confirm.textContent : '' };
  });
}

async function clickConfirm(page) {
  await page.evaluate(() => {
    const overlays = Array.from(document.querySelectorAll('#overlay-root .overlay'));
    const top = overlays[overlays.length - 1];
    const confirm = Array.from(top.querySelectorAll('.sheet-foot button')).find((button) => button.classList.contains('btn-primary'));
    confirm.click();
  });
  await page.waitForTimeout(350);
}

async function toastText(page) {
  return page.evaluate(() => (document.getElementById('toast-root') || {}).textContent || '');
}

/* ------------------------------------------------------------------ tests */

async function run() {
  const executablePath = chromiumExecutable();
  const playwright = loadPlaywright();
  if (!executablePath || !playwright) {
    console.log('SKIP no Chromium or playwright-core available');
    return 0;
  }
  const { server, base } = await startServer();
  const browser = await playwright.chromium.launch({ executablePath, headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage'] });

  try {
    const context = await newContext(browser, null);
    const page = await openPage(context, base);
    const controllerUrl = await waitForController(page);
    check(controllerUrl === base + '/sw.js', 'first install registers and controls the page', controllerUrl);

    const loginVersion = await page.evaluate(() => (document.getElementById('login-version') || {}).textContent || '');
    check(loginVersion.includes(APP_VERSION),
      'the login footer shows the real app version', loginVersion);

    const first = await page.evaluate(async () => {
      const registration = await navigator.serviceWorker.getRegistration();
      const docId = window.__docId;
      await new Promise((resolve) => setTimeout(resolve, 800));
      return {
        docId, after: window.__docId,
        scope: registration.scope,
        banner: Boolean(document.querySelector('[data-pwa-update-banner]')),
      };
    });
    check(first.docId === first.after, 'first install does not reload the page', first);
    check(first.banner === false, 'first install shows no update banner', first);
    check(first.scope === base + '/', 'worker scope stays inside the app root', first.scope);

    // The worker answers its own version query (scope-limited, own cache name).
    const workerVersion = await page.evaluate(() => new Promise((resolve) => {
      const channel = new MessageChannel();
      const timer = setTimeout(() => resolve(null), 4000);
      channel.port1.onmessage = (event) => { clearTimeout(timer); resolve(event.data); };
      navigator.serviceWorker.controller.postMessage({ type: 'GET_VERSION' }, [channel.port2]);
    }));
    check(workerVersion && workerVersion.version === SHELL_VERSION
      && workerVersion.scope === base + '/',
      'the worker reports its own version and scope', workerVersion);

    // Same worker version on both sides: the manual check must say "up to date"
    // instead of pretending to download.
    const sameVersion = await page.evaluate(async () => {
      const module = await import('/js/update.js');
      const result = await module.checkForPwaUpdate({ manual: true, waitMs: 500 });
      await new Promise((resolve) => setTimeout(resolve, 200));
      return {
        result,
        toast: (document.getElementById('toast-root') || {}).textContent || '',
        banner: Boolean(document.querySelector('[data-pwa-update-banner]')),
      };
    });
    check(sameVersion.result && sameVersion.result.status === 'current',
      'a same-version manual check reports up to date', sameVersion.result);
    check(sameVersion.toast.includes('已是最新'), 'the up-to-date answer uses the real version', sameVersion.toast);
    check(sameVersion.banner === false, 'an up-to-date check shows no update banner', sameVersion.banner);

    // Repeating init must not register a second worker or a second listener set.
    const registrations = await page.evaluate(async () => {
      const module = await import('/js/update.js');
      module.initPwaUpdates();
      module.initPwaUpdates();
      return (await navigator.serviceWorker.getRegistrations()).length;
    });
    check(registrations === 1, 'repeated init keeps one registration', registrations);

    // A second build becomes available and the browser's own check finds it:
    // no manual call, the updatefound path must announce it by itself.
    state.build = 'b';
    await page.evaluate(() => navigator.serviceWorker.getRegistration().then((registration) => registration.update()));
    await page.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 15000 });
    check((await bannerState(page)).pwa === true, 'a future updatefound shows the banner without a manual check', true);

    const manual = await page.evaluate(async () => {
      const module = await import('/js/update.js');
      return module.checkForPwaUpdate({ manual: true, waitMs: 6000 });
    });
    await page.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 15000 });
    const waiting = await page.evaluate(async () => {
      const registration = await navigator.serviceWorker.getRegistration();
      return Boolean(registration.waiting);
    });
    check(manual.waiting === true && waiting === true, 'a new worker installs and waits', { manual, waiting });
    const banner = await bannerState(page);
    check(banner.pwa === true && banner.apk === false, 'the same banner announces the waiting worker', banner);

    // Closing the banner only hides it; the manual entry brings it back.
    await page.evaluate(() => document.querySelector('[data-pwa-update-hide]').click());
    let hidden = (await bannerState(page)).pwa;
    check(hidden === false, 'closing the banner hides it without activating', hidden);
    await page.evaluate(async () => {
      const module = await import('/js/update.js');
      await module.checkForPwaUpdate({ manual: true, waitMs: 1000 });
    });
    await page.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 8000 });
    check((await bannerState(page)).pwa === true, 'manual check brings the banner back', true);

    // 1) an open editable sheet blocks activation.
    await page.evaluate(async () => {
      const ui = await import('/js/ui.js');
      window.__editable = ui.openSheet({ title: '编辑样本', body: '<input id="edit-field" />' });
    });
    await clickBannerUpdate(page);
    const confirm = await confirmSheet(page);
    check(confirm.found, 'the banner opens the update confirmation', confirm);
    await clickConfirm(page);
    let after = await page.evaluate(() => ({
      docId: window.__docId,
      banner: Boolean(document.querySelector('[data-pwa-update-banner]')),
      waiting: Boolean(navigator.serviceWorker.controller),
    }));
    check(after.docId === first.docId, 'an open editable sheet does not reload the page', after);
    check((await toastText(page)).includes('请先保存'), 'the sheet block explains what to do', await toastText(page));
    check(after.banner === true, 'the waiting banner survives a blocked attempt', after);
    await page.evaluate(() => window.__editable.close('test'));

    // 2) queued operation logs block activation.
    await page.evaluate(async () => {
      const { store } = await import('/js/store.js');
      store.account = 'pwa-test';
      await store.addPendingLogs([{ action: 'store', at: Date.now() }]);
    });
    await clickBannerUpdate(page);
    await clickConfirm(page);
    const logsBlocked = await page.evaluate(async () => {
      const { store } = await import('/js/store.js');
      const rows = await store.pendingLogs();
      await store.replacePendingLogs([]);
      return { rows: rows.length, docId: window.__docId };
    });
    check(logsBlocked.rows === 1 && logsBlocked.docId === first.docId, 'queued operation logs block activation and survive', logsBlocked);
    check((await toastText(page)).includes('同步'), 'the log block explains syncing first', await toastText(page));

    // 3) an active inventory write blocks activation.
    const write = await page.evaluate(async () => {
      const { applyBootstrap } = await import('/js/model.js');
      const { api } = await import('/js/api.js');
      const { saveCell, pendingWriteCount } = await import('/js/write.js');
      applyBootstrap({
        folders: [{ id: 'f', name: 'F', parentId: null }],
        boxesFull: { 'box-a': { id: 'box-a', name: 'A', folderId: 'f', rows: 4, cols: 4, boxRev: 1, contentHash: 'h', vials: {} } },
      });
      api.configure(location.origin, 'test-token');
      api.canWrite = () => true;
      window.__save = saveCell({ boxId: 'box-a', pos: '1-1', record: { type: 'plasmid', name: 'BUSY' } });
      await new Promise((resolve) => setTimeout(resolve, 200));
      return { pending: pendingWriteCount() };
    });
    check(write.pending > 0, 'a real inventory write is active', write);
    await clickBannerUpdate(page);
    await clickConfirm(page);
    const busyDoc = await page.evaluate(() => window.__docId);
    check(busyDoc === first.docId, 'an active write blocks activation without reloading', busyDoc);
    // Release the held request and let the write settle.
    if (state.held) {
      state.held.response.writeHead(200, { 'Content-Type': 'application/json' });
      state.held.response.end(JSON.stringify({ ok: true, boxRev: 2, contentHash: 'h2', vials: {} }));
      state.held = null;
    }
    await page.evaluate(async () => { try { await window.__save; } catch (error) { /* expected shape */ } });
    await page.waitForTimeout(200);

    // 4) a draft that is scheduled or still being written blocks activation.
    const draftDebounce = await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { pendingDraftTaskCount, store } = await import('/js/store.js');
      const module = await import('/js/update.js');
      store.account = 'draft-account';
      const saver = createDraftSaver({
        boxId: 'draft-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'DRAFT-A' }),
      });
      saver.schedule();
      const immediate = { reason: module.pwaUpdateBlockReason(), count: pendingDraftTaskCount() };
      await new Promise((resolve) => setTimeout(resolve, 650));
      const settled = { reason: module.pwaUpdateBlockReason(), count: pendingDraftTaskCount() };
      const draft = await store.loadDraft('draft-box', '1-1');
      return { immediate, settled, name: draft && draft.record && draft.record.name };
    });
    check(draftDebounce.immediate.reason === 'draft' && draftDebounce.immediate.count === 1,
      'scheduling the draft debounce counts as busy immediately', draftDebounce.immediate);
    check(draftDebounce.settled.reason === '' && draftDebounce.settled.count === 0,
      'the draft task clears once the write settles', draftDebounce.settled);
    check(draftDebounce.name === 'DRAFT-A', 'the debounced draft really reached IndexedDB', draftDebounce.name);

    const draftSlow = await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { store } = await import('/js/store.js');
      const module = await import('/js/update.js');
      const original = store.saveDraft.bind(store);
      window.__restoreDraft = () => { store.saveDraft = original; };
      store.saveDraft = (...args) => new Promise((resolve) => {
        window.__releaseDraft = () => resolve(original(...args));
      });
      const saver = createDraftSaver({
        boxId: 'draft-box', pos: '2-2', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'DRAFT-SLOW' }),
      });
      saver.schedule();
      await new Promise((resolve) => setTimeout(resolve, 600));
      const during = module.pwaUpdateBlockReason();
      // A user confirming now must be told to wait, and no reload may happen.
      const before = window.__docId;
      await module.requestPwaUpdate({ timeoutMs: 300 });
      const blocked = { during, docId: window.__docId, before, toast: (document.getElementById('toast-root') || {}).textContent || '' };
      if (window.__releaseDraft) window.__releaseDraft();
      await new Promise((resolve) => setTimeout(resolve, 300));
      const after = module.pwaUpdateBlockReason();
      window.__restoreDraft();
      return { blocked, after };
    });
    check(draftSlow.blocked.during === 'draft', 'a draft write in progress counts as busy', draftSlow.blocked);
    check(draftSlow.blocked.docId === draftSlow.blocked.before, 'a pending draft blocks the update without reloading', draftSlow.blocked);
    check(draftSlow.blocked.toast.includes('草稿') || draftSlow.blocked.toast.includes('保存'), 'the draft block explains itself', draftSlow.blocked.toast);
    check(draftSlow.after === '', 'the draft task clears after the delayed write completes', draftSlow.after);

    const draftAccountSwitch = await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { store, pendingDraftTaskCount } = await import('/js/store.js');
      store.account = 'account-a';
      const saver = createDraftSaver({
        boxId: 'draft-box', pos: '3-3', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'DRAFT-OLD-ACCOUNT' }),
      });
      saver.schedule();
      store.account = 'account-b';
      await new Promise((resolve) => setTimeout(resolve, 650));
      const leaked = await store.loadDraft('draft-box', '3-3');
      return { leaked: leaked ? leaked.record && leaked.record.name : null, count: pendingDraftTaskCount() };
    });
    check(draftAccountSwitch.leaked === null && draftAccountSwitch.count === 0,
      'a draft scheduled for an old account is never written into the new one', draftAccountSwitch);

    // 4b) the latest input must be the record that finally reaches storage, and
    // an older write finishing must never clear the newer queued generation.
    const race = await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { pendingDraftTaskCount, store } = await import('/js/store.js');
      const module = await import('/js/update.js');
      store.account = 'race-account';
      const original = store.saveDraft.bind(store);
      let releaseFirst = null;
      let firstBlocked = false;
      store.saveDraft = (boxId, pos, record, base) => {
        if (record.name === 'RACE-A' && !firstBlocked) {
          firstBlocked = true;
          return new Promise((resolve) => {
            releaseFirst = () => resolve(original(boxId, pos, record, base));
          });
        }
        return original(boxId, pos, record, base);
      };
      let name = 'RACE-A';
      const saver = createDraftSaver({
        boxId: 'race-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name }),
      });
      saver.schedule();                       // generation 1 = RACE-A
      await new Promise((resolve) => setTimeout(resolve, 600)); // first write held
      const held = { count: pendingDraftTaskCount(), reason: module.pwaUpdateBlockReason() };
      name = 'RACE-B';
      saver.schedule();                       // generation 2 = RACE-B, queued
      const queued = { count: pendingDraftTaskCount() };
      releaseFirst();                         // let generation 1 finish early
      await new Promise((resolve) => setTimeout(resolve, 120));
      const afterOldWrite = {
        count: pendingDraftTaskCount(),
        reason: module.pwaUpdateBlockReason(),
        disk: ((await store.loadDraft('race-box', '1-1')) || {}).record,
      };
      // While generation 2 is still queued/writing, the guard must block.
      const beforeNew = pendingDraftTaskCount();
      await new Promise((resolve) => setTimeout(resolve, 700));
      const settled = { count: pendingDraftTaskCount(), reason: module.pwaUpdateBlockReason() };
      const finalDraft = await store.loadDraft('race-box', '1-1');
      store.saveDraft = original;
      return {
        held, queued, afterOldWrite, beforeNew, settled,
        finalName: finalDraft && finalDraft.record && finalDraft.record.name,
      };
    });
    check(race.held.reason === 'draft', 'a held draft write blocks the update', race.held);
    check(race.afterOldWrite.count > 0 && race.afterOldWrite.reason === 'draft',
      'an older write finishing cannot clear the newer queued draft', race.afterOldWrite);
    check(race.beforeNew > 0, 'the guard stays blocked until the newer generation persists', race.beforeNew);
    check(race.settled.count === 0 && race.settled.reason === '',
      'the newest draft generation clears the guard once persisted', race.settled);
    check(race.finalName === 'RACE-B',
      'storage ends with the latest input (B), not the older record (A)', race.finalName);

    // 4c) an older failure must not win over a newer snapshot, including retry.
    const latestWins = await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { pendingDraftTaskCount, retryPendingDrafts, store } = await import('/js/store.js');
      store.account = 'latest-account';
      const original = store.saveDraft.bind(store);
      let failedFirst = false;
      store.saveDraft = (boxId, pos, record, base) => {
        if (record.name === 'LATEST-A' && !failedFirst) {
          failedFirst = true;
          return Promise.resolve({ ok: false, message: 'quota' });
        }
        return original(boxId, pos, record, base);
      };
      let name = 'LATEST-A';
      const saver = createDraftSaver({
        boxId: 'latest-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name }),
      });
      saver.schedule();                        // generation 1 fails
      await new Promise((resolve) => setTimeout(resolve, 650));
      const failedA = { count: pendingDraftTaskCount(), failed: saver.failed };
      name = 'LATEST-B';
      saver.schedule();                        // generation 2 queued
      const retried = await retryPendingDrafts(); // must retry the newest snapshot
      const afterRetry = { count: pendingDraftTaskCount() };
      await new Promise((resolve) => setTimeout(resolve, 700));
      const finalDraft = await store.loadDraft('latest-box', '1-1');
      store.saveDraft = original;
      return {
        failedA, retried, afterRetry,
        finalName: finalDraft && finalDraft.record && finalDraft.record.name,
        finalCount: pendingDraftTaskCount(),
        failedNow: saver.failed,
      };
    });
    check(latestWins.failedA.failed === true && latestWins.failedA.count > 0,
      'a failed generation keeps the draft blocked', latestWins.failedA);
    check(latestWins.retried === true && latestWins.afterRetry.count > 0,
      'a retry persists the newest snapshot but does not clear the queued slot', latestWins);
    check(latestWins.finalName === 'LATEST-B' && latestWins.finalCount === 0 && latestWins.failedNow === false,
      'the newest snapshot wins and the guard clears only after it is stored', latestWins);

    // 4d) the invariant an external probe misread: once the counter returns to 0
    // after a busy phase, the draft must already be readable (memory-first KV),
    // and it must be the newest record. Poll from Node, not via an async
    // waitForFunction (this playwright-core build resolves those immediately).
    await page.evaluate(async () => {
      const { createDraftSaver } = await import('/js/write.js');
      const { store } = await import('/js/store.js');
      store.account = 'settle-account';
      window.__settleSaver = createDraftSaver({
        boxId: 'settle-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'SETTLE-DRAFT' }),
      });
      window.__settleSaver.schedule();
    });
    const settleObservations = [];
    const settleDeadline = Date.now() + 4000;
    let settleBusySeen = false;
    for (;;) {
      settleObservations.push(await page.evaluate(async () => {
        const { pendingDraftTaskCount, store } = await import('/js/store.js');
        const draft = await store.loadDraft('settle-box', '1-1');
        return { count: pendingDraftTaskCount(), name: (draft && draft.record && draft.record.name) || null };
      }));
      const last = settleObservations[settleObservations.length - 1];
      if (last.count > 0) settleBusySeen = true;
      if (settleBusySeen && last.count === 0) break;
      if (Date.now() > settleDeadline) break;
      await page.waitForTimeout(25);
    }
    const settleAfterBusy = settleObservations.slice(
      settleObservations.findIndex((item) => item.count > 0));
    const zeroWithNull = settleAfterBusy.filter((item) => item.count === 0 && item.name === null);
    const lastSettle = settleAfterBusy[settleAfterBusy.length - 1];
    check(zeroWithNull.length === 0,
      'a zero draft counter after a busy phase always has the draft readable', zeroWithNull.slice(0, 3));
    check(lastSettle.count === 0 && lastSettle.name === 'SETTLE-DRAFT',
      'the settled draft is the newest record and the counter is zero', lastSettle);

    // 5) an unresponsive waiting worker fails without reloading; the banner stays.
    await page.evaluate(() => {
      const registrationPromise = navigator.serviceWorker.getRegistration();
      return registrationPromise.then((registration) => {
        Object.defineProperty(registration, 'waiting', {
          configurable: true,
          get: () => ({ postMessage() { /* never answers */ } }),
        });
      });
    });
    await page.evaluate(async () => {
      const module = await import('/js/update.js');
      window.__timeoutResult = await module.requestPwaUpdate({ timeoutMs: 600 });
    });
    const timeout = await page.evaluate(() => ({ result: window.__timeoutResult, docId: window.__docId }));
    check(timeout.result && timeout.result.ok === false && timeout.docId === first.docId,
      'an unresponsive worker times out without reloading', timeout);
    check((await toastText(page)).includes('更新未完成'), 'the timeout tells the user to retry', await toastText(page));

    // 5) a clean confirm on a fresh page activates for real, once.
    const second = await openPage(context, base);
    await waitForController(second);
    await second.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 15000 });
    const beforeDoc = await second.evaluate(() => window.__docId);

    // Keep a desktop cache around to prove cleanup scope.
    await second.evaluate(() => caches.open('freezer-static-test').then((cache) => cache.put('/probe', new Response('desk'))));

    // A second tab with typed input must survive the controller change.
    const other = await openPage(context, base);
    await other.waitForFunction('!!document.querySelector("#login-host")', null, { timeout: 20000 });
    await other.evaluate(() => { document.querySelector('#login-host').value = 'unfinished-edit'; });
    const otherDoc = await other.evaluate(() => window.__docId);

    // A draft that cannot be persisted must pause the update instead of being
    // treated as saved; the guard retries locally, and only success continues.
    await second.evaluate(async () => {
      const { store } = await import('/js/store.js');
      store.account = 'retry-account';
      window.__realSaveDraft = store.saveDraft.bind(store);
      store.saveDraft = async () => ({ ok: false, message: 'quota' });
      const { createDraftSaver } = await import('/js/write.js');
      window.__retrySaver = createDraftSaver({
        boxId: 'retry-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'RETRY-DRAFT' }),
      });
      window.__retrySaver.schedule();
    });
    await second.waitForTimeout(700);
    const failedDraft = await second.evaluate(async () => {
      const { pendingDraftTaskCount } = await import('/js/store.js');
      const module = await import('/js/update.js');
      return {
        count: pendingDraftTaskCount(),
        reason: module.pwaUpdateBlockReason(),
        failed: window.__retrySaver.failed,
        toast: (document.getElementById('toast-root') || {}).textContent || '',
      };
    });
    check(failedDraft.failed === true && failedDraft.reason === 'draft', 'a failed draft write keeps blocking', failedDraft);
    check(failedDraft.toast.includes('草稿'), 'the failed draft shows a visible message', failedDraft.toast);

    const paused = await second.evaluate(async () => {
      const module = await import('/js/update.js');
      const before = window.__docId;
      const result = await module.requestPwaUpdate({ timeoutMs: 800 });
      return { result, before, after: window.__docId, toast: (document.getElementById('toast-root') || {}).textContent || '' };
    });
    check(paused.result && paused.result.ok === false && paused.before === paused.after,
      'a failed draft retry pauses the update without reloading', paused);
    check(paused.toast.includes('草稿'), 'the paused update explains the draft problem', paused.toast);
    await second.evaluate(async () => {
      const { store } = await import('/js/store.js');
      store.saveDraft = window.__realSaveDraft;
    });

    const loadsBefore = await second.evaluate(() => Number(sessionStorage.getItem('__loads') || 0));
    // Two concurrent confirmations must share one in-flight activation.
    await second.evaluate(async () => {
      const registration = await navigator.serviceWorker.getRegistration();
      const real = registration.waiting;
      window.__skipSends = 0;
      Object.defineProperty(registration, 'waiting', {
        configurable: true,
        get: () => ({
          postMessage(message) {
            window.__skipSends += 1;
            localStorage.setItem('__skipSends', String(window.__skipSends));
            if (real) real.postMessage(message);
          },
        }),
      });
      const module = await import('/js/update.js');
      const first = module.requestPwaUpdate({ timeoutMs: 8000 });
      const second = module.requestPwaUpdate({ timeoutMs: 8000 });
      localStorage.setItem('__sharedRequest', String(first === second));
      try {
        await Promise.all([first, second]);
      } catch (error) {
        /* the reload destroys this context, which is the expected success path */
      }
    }).catch(() => null);
    await second.waitForFunction((old) => window.__docId !== old, beforeDoc, { timeout: 20000 });
    await second.waitForTimeout(400);
    const afterReload = await second.evaluate(() => ({
      docId: window.__docId,
      controller: Boolean(navigator.serviceWorker.controller),
      skips: Number(localStorage.getItem('__skipSends') || 0),
      shared: localStorage.getItem('__sharedRequest') === 'true',
      loads: Number(sessionStorage.getItem('__loads') || 0),
    }));
    check(afterReload.docId !== beforeDoc && afterReload.controller, 'a clean confirm reloads once into the new worker', afterReload);
    check(afterReload.skips === 1, 'two concurrent requests send exactly one activation message', afterReload.skips);
    check(afterReload.loads === loadsBefore + 1, 'two concurrent requests reload the page exactly once', {
      before: loadsBefore, after: afterReload.loads,
    });
    check(afterReload.shared === true, 'concurrent requests share one in-flight promise', afterReload.shared);
    check((await askBuild(second)) === 'b', 'the reload runs under the new worker build', await askBuild(second));

    const caches = await second.evaluate(async () => {
      const keys = await caches.keys();
      return {
        keys,
        desktopKept: keys.includes('freezer-static-test'),
        mobile: keys.filter((name) => name.startsWith('freezer-mobile-shell-')),
      };
    });
    check(caches.desktopKept, 'activation keeps desktop caches', caches.keys);
    check(caches.mobile.length === 1 && caches.mobile[0] === BUILD_CACHE.b, 'only its own mobile cache remains', caches.mobile);

    const otherState = await other.evaluate(() => ({
      docId: window.__docId,
      value: document.querySelector('#login-host').value,
    }));
    check(otherState.docId === otherDoc && otherState.value === 'unfinished-edit',
      'another open tab keeps its input across controllerchange', otherState);
    await other.close();

    // 5b) IndexedDB and localStorage both unavailable: the draft write reports a
    // real failure, the newest record stays in memory, the guard keeps blocking,
    // and a local retry persists it once storage works again.
    const brokenContext = await browser.newContext({ viewport: { width: 390, height: 844 } });
    await brokenContext.addInitScript(INIT_SCRIPT);
    await brokenContext.addInitScript(`
      (function () {
        var originalOpen = indexedDB.open.bind(indexedDB);
        var originalSetItem = Storage.prototype.setItem;
        indexedDB.open = function () {
          var request = { onsuccess: null, onerror: null, onupgradeneeded: null, onblocked: null, result: null };
          setTimeout(function () { if (request.onerror) request.onerror(); }, 0);
          return request;
        };
        Storage.prototype.setItem = function () { throw new Error('quota'); };
        window.__restoreStorage = function () {
          indexedDB.open = originalOpen;
          Storage.prototype.setItem = originalSetItem;
        };
      })();
    `);
    const brokenPage = await openPage(brokenContext, base);
    const broken = await brokenPage.evaluate(async () => {
      const { store, pendingDraftTaskCount, retryPendingDrafts } = await import('/js/store.js');
      const { createDraftSaver } = await import('/js/write.js');
      const module = await import('/js/update.js');
      store.account = 'broken-account';
      const saver = createDraftSaver({
        boxId: 'broken-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
        collect: () => ({ type: 'plasmid', name: 'BROKEN-DRAFT' }),
      });
      saver.schedule();
      await new Promise((resolve) => setTimeout(resolve, 800));
      const failed = {
        count: pendingDraftTaskCount(),
        reason: module.pwaUpdateBlockReason(),
        failed: saver.failed,
        toast: (document.getElementById('toast-root') || {}).textContent || '',
      };
      const inMemory = await store.loadDraft('broken-box', '1-1');
      const retriedWhileBroken = await retryPendingDrafts();
      const still = {
        retriedWhileBroken,
        count: pendingDraftTaskCount(),
        reason: module.pwaUpdateBlockReason(),
      };
      window.__restoreStorage();
      const retried = await retryPendingDrafts();
      const after = {
        retried,
        count: pendingDraftTaskCount(),
        reason: module.pwaUpdateBlockReason(),
      };
      const stored = Object.keys(localStorage).some((key) => key.indexOf('drafts:broken-account') >= 0);
      return { failed, name: inMemory && inMemory.record && inMemory.record.name, still, after, stored };
    });
    check(broken.failed.failed === true && broken.failed.reason === 'draft' && broken.failed.count > 0,
      'both storage layers failing keeps the draft task blocking', broken.failed);
    check(broken.failed.toast.includes('草稿'), 'a storage failure is visible to the user', broken.failed.toast);
    check(broken.name === 'BROKEN-DRAFT', 'the newest draft stays in memory after a failed write', broken.name);
    check(broken.still.retriedWhileBroken === false && broken.still.reason === 'draft',
      'a retry that still fails keeps the guard blocking', broken.still);
    check(broken.after.retried === true && broken.after.count === 0 && broken.after.reason === '',
      'a local retry clears the guard after storage recovers', broken.after);
    check(broken.stored === true, 'the retried draft really reached local storage', broken.stored);
    await brokenContext.close();

    // 6) native shell: no worker, APK check still works.
    const nativeContext = await newContext(browser, `
      window.Capacitor = { isNativePlatform: () => true, Plugins: {} };
    `);
    const nativePage = await openPage(nativeContext, base);
    await nativePage.waitForTimeout(800);
    const native = await nativePage.evaluate(async () => {
      const registrations = (await navigator.serviceWorker.getRegistrations()).length;
      const module = await import('/js/update.js');
      const started = module.initPwaUpdates();
      return { registrations, started };
    });
    check(native.registrations === 0 && native.started === false, 'the native shell never registers a worker', native);
    await nativePage.evaluate(async () => {
      const { api } = await import('/js/api.js');
      api.configure(location.origin, 'native-test');
      const update = await import('/js/update.js');
      await update.checkForUpdate({ manual: true });
    });
    await nativePage.waitForFunction('!!document.querySelector("[data-update-download]")', null, { timeout: 8000 });
    const nativeBanner = await bannerState(nativePage);
    check(nativeBanner.apk === true && nativeBanner.pwa === false && nativeBanner.text.includes('9.9.9'),
      'native keeps the APK download banner', nativeBanner);
    await nativeContext.close();

    // 7) real previous worker (v1.3.40 from the built candidate) controls the
    // page, the new worker waits unconfirmed, then the network goes away: the
    // old offline shell must still serve the whole current module graph and the
    // cached snapshot, without auto-activating the new worker.
    check(fs.existsSync(OLD40_WORKER), 'the previous published mobile worker is available for the migration test', OLD40_WORKER);
    if (fs.existsSync(OLD40_WORKER)) {
      state.worker = 'old40';
      const legacyContext = await newContext(browser, null);
      const legacyPage = await openPage(legacyContext, base);
      await legacyPage.waitForFunction('!!navigator.serviceWorker.controller', null, { timeout: 30000 });
      const legacy = await legacyPage.evaluate(async () => {
        const { store } = await import('/js/store.js');
        const version = await new Promise((resolve) => {
          const channel = new MessageChannel();
          const timer = setTimeout(() => resolve(''), 3000);
          channel.port1.onmessage = (event) => { clearTimeout(timer); resolve((event.data || {}).version || ''); };
          navigator.serviceWorker.controller.postMessage({ type: 'GET_VERSION' }, [channel.port2]);
        });
        store.account = 'legacy-account';
        await store.saveSnapshot({ folders: [{ id: 'legacy-folder', name: 'Legacy folder', parentId: null }], boxesFull: {} });
        const cachesNow = await caches.keys();
        return { version, caches: cachesNow };
      });
      check(legacy.caches.includes('freezer-mobile-shell-v1.3.40'),
        'the previous worker (v1.3.40) installed its own shell cache', legacy.caches);
      // Keep one controlled client open so the waiting worker cannot auto-activate
      // just because the last tab closed; this is the state the P1 report saw.
      const anchor = await openPage(legacyContext, base);
      await anchor.waitForFunction('!!navigator.serviceWorker.controller', null, { timeout: 15000 });

      // Publish the new worker while the old one still controls the page.
      state.worker = 'new';
      state.build = 'a';
      await legacyPage.evaluate(() => navigator.serviceWorker.getRegistration()
        .then((registration) => registration.update()));
      // async predicate: poll explicitly (waitForFunction in this bundled
      // playwright-core treats a returned Promise as truthy and returns at once)
      await waitForMaybe(legacyPage,
        () => navigator.serviceWorker.getRegistration().then((registration) => Boolean(registration && registration.waiting)));
      await legacyPage.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 10000 });
      const waitingNotActive = await legacyPage.evaluate(async () => {
        const registration = await navigator.serviceWorker.getRegistration();
        return { waiting: Boolean(registration.waiting), banner: Boolean(document.querySelector('[data-pwa-update-banner]')) };
      });
      check(waitingNotActive.waiting && waitingNotActive.banner,
        'the new worker waits and the banner shows before any confirmation', waitingNotActive);

      // Network gone, page closed and reopened: no confirmation happened, so the
      // old worker must still boot the new page from its own cache.
      await legacyPage.close();
      await legacyContext.setOffline(true);
      const reopenErrors = [];
      const reopened = await legacyContext.newPage();
      reopened.on('console', (message) => { if (message.type() === 'error') reopenErrors.push(message.text()); });
      reopened.on('pageerror', (error) => reopenErrors.push(String(error && error.message || error)));
      await reopened.goto(base + '/index.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
      await reopened.waitForFunction('typeof window.__docId === "string"', null, { timeout: 30000 });
      await reopened.waitForTimeout(1200);
      const offlineState = await reopened.evaluate(async () => {
        const { store } = await import('/js/store.js');
        // Dynamic imports prove the whole module graph is available offline from
        // the previous worker's cache (no mock, no forced ready).
        const modules = {
          update: await import('/js/update.js').then((m) => typeof m.initPwaUpdates).catch(() => 'fail'),
          write: await import('/js/write.js').then((m) => typeof m.createDraftSaver).catch(() => 'fail'),
        };
        const boot = document.getElementById('boot');
        const login = document.getElementById('login-screen');
        let registration = null;
        try { registration = await navigator.serviceWorker.getRegistration(); } catch (e) { registration = null; }
        const version = await new Promise((resolve) => {
          const channel = new MessageChannel();
          const timer = setTimeout(() => resolve(''), 3000);
          channel.port1.onmessage = (event) => { clearTimeout(timer); resolve((event.data || {}).version || ''); };
          if (!navigator.serviceWorker.controller) { clearTimeout(timer); resolve(''); return; }
          navigator.serviceWorker.controller.postMessage({ type: 'GET_VERSION' }, [channel.port2]);
        });
        store.account = 'legacy-account';
        const snapshot = await store.loadSnapshot();
        return {
          wordLoaded: typeof window.msCheckForUpdate === 'function' || typeof window.FreezerUpdate === 'object',
          bootHidden: !boot || boot.classList.contains('hidden') || getComputedStyle(boot).display === 'none',
          loginVisible: !!login && !login.classList.contains('hidden'),
          controllerVersion: version,
          waiting: Boolean(registration && registration.waiting),
          banner: Boolean(document.querySelector('[data-pwa-update-banner]')),
          snapshot: snapshot ? (snapshot.folders && snapshot.folders[0] ? snapshot.folders[0].id : '') : '',
          modules,
          caches: await caches.keys(),
        };
      });
      check(offlineState.bootHidden && offlineState.loginVisible,
        'offline reopen boots past the splash under the previous worker', offlineState);
      check(offlineState.snapshot === 'legacy-folder',
        'offline reopen reads the cached snapshot', offlineState.snapshot);
      check(offlineState.controllerVersion === '',
        'the unconfirmed new worker did not take control while offline', offlineState.controllerVersion);
      check(offlineState.caches.includes('freezer-mobile-shell-v1.3.40'),
        'the offline page is served by the previous worker cache', offlineState.caches);
      check(offlineState.modules.update === 'function' && offlineState.modules.write === 'function',
        'update and draft modules load offline from the previous shell', offlineState.modules);
      check(offlineState.waiting && offlineState.banner,
        'the waiting update and its banner survive the offline reopen', offlineState);
      const moduleErrors = reopenErrors.filter((line) => /pwa-update|draft-save|\.js\b|module script|imported module/i.test(line));
      check(moduleErrors.length === 0, 'no module failed to load from the previous worker cache', moduleErrors);

      await legacyContext.setOffline(false);
      await anchor.close().catch(() => {});
      await legacyContext.close();
      state.worker = 'new';
    }

    // 8) real production worker v1.3.35: its shell whitelist predates
    // js/version.js and js/update.js, and the real legacy index still imports
    // version.js. The new page must boot from the 35 cache offline, and the 35
    // cached INDEX must be upgraded to the new static shell first.
    check(fs.existsSync(OLD35_WORKER) && fs.existsSync(LEGACY_INDEX),
      'the real 1.3.35 worker and legacy index fixtures are available', OLD35_WORKER);
    if (fs.existsSync(OLD35_WORKER) && fs.existsSync(LEGACY_INDEX)) {
      const shellMatch = fs.readFileSync(OLD35_WORKER, 'utf8').match(/const SHELL = \[([\s\S]*?)\];/);
      const shell35 = new Set((shellMatch ? shellMatch[1] : '').match(/'\.\/(js\/[^']+)'/g)
        .map((item) => '/' + item.slice(3, -1)));
      state.worker = 'old35';
      state.index = 'legacy';
      const context35 = await newContext(browser, null);
      const page35 = await context35.newPage();
      const scriptRequests = [];
      page35.on('request', (request) => {
        if (request.resourceType() !== 'script') return;
        try {
          const pathname = new URL(request.url()).pathname;
          if (pathname.endsWith('.js') && pathname !== '/sw.js') scriptRequests.push(pathname);
        } catch { /* ignore */ }
      });
      await page35.goto(base + '/index.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
      const debug35 = [];
      page35.on('console', (message) => debug35.push(message.type() + ':' + message.text().slice(0, 160)));
      page35.on('pageerror', (error) => debug35.push('pageerror:' + String(error).slice(0, 200)));
      page35.on('requestfailed', (request) => debug35.push('failed:' + request.url() + ' ' + (request.failure() && request.failure().errorText)));
      await page35.waitForFunction('typeof window.__docId === "string"', null, { timeout: 30000 });
      try {
        await waitForMaybe(page35, () => Boolean(navigator.serviceWorker.controller), { timeout: 8000 });
      } catch (error) {
        const diag = await page35.evaluate(async () => ({
          href: location.href,
          regs: (await navigator.serviceWorker.getRegistrations()).map((r) => ({ scope: r.scope, active: r.active && r.active.state, installing: r.installing && r.installing.state, waiting: r.waiting && r.waiting.state })),
          caches: await caches.keys(),
          scripts: Array.from(document.scripts).map((s) => s.src || s.type),
          resources: performance.getEntriesByType('resource').map((e) => e.name.split('/').pop()).slice(0, 40),
          bodyText: document.body.innerText.slice(0, 80),
        }));
        console.log('DEBUG35', JSON.stringify(diag), JSON.stringify(debug35.slice(0, 6)));
        throw error;
      }
      const legacyCache = await page35.evaluate(async () => {
        const cache = await caches.open('freezer-mobile-shell-v1.3.35');
        const index = await cache.match(location.origin + '/index.html');
        const text = index ? await index.text() : '';
        return { legacy: /src=["']\.\/js\/version\.js["']/.test(text), app: /src=["']\.\/js\/app\.js["']/.test(text) };
      });
      check(legacyCache.legacy && legacyCache.app,
        'the 35 cache starts with the real legacy index (version.js + app.js)', legacyCache);

      // Keep a tab that stays controlled by 35, then publish the new worker.
      const keeper = await context35.newPage();
      await keeper.goto(base + '/index.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
      await keeper.waitForFunction('!!navigator.serviceWorker.controller', null, { timeout: 20000 });
      await keeper.evaluate(() => { window.__keep = 'legacy35'; });

      state.index = 'new';
      state.worker = 'new';
      state.build = 'a';
      scriptRequests.length = 0;
      await page35.reload({ waitUntil: 'domcontentloaded', timeout: 60000 });
      await page35.waitForFunction('!!document.querySelector("[data-pwa-update-banner]")', null, { timeout: 25000 });
      await waitForMaybe(page35, () => caches.open('freezer-mobile-shell-v1.3.35')
        .then((cache) => cache.match(location.origin + '/index.html'))
        .then((response) => (response ? response.text() : ''))
        .then((text) => /src=["']\.\/js\/app\.js["']/.test(text) && !/src=["']\.\/js\/version\.js["']/.test(text)));
      const upgradedIndex = await page35.evaluate(async () => {
        const cache = await caches.open('freezer-mobile-shell-v1.3.35');
        const response = await cache.match(location.origin + '/index.html');
        const text = response ? await response.text() : '';
        return { hasApp: /src=["']\.\/js\/app\.js["']/.test(text), hasVersion: /src=["']\.\/js\/version\.js["']/.test(text) };
      });
      check(upgradedIndex.hasApp && !upgradedIndex.hasVersion,
        'the 35 cached INDEX is replaced with the new static shell', upgradedIndex);
      const outside = [...new Set(scriptRequests)].filter((pathname) => !shell35.has(pathname));
      check(outside.length === 0 && !scriptRequests.some((pathname) => pathname.endsWith('/js/version.js')),
        'the new page requests only modules the 35 shell cached', outside);

      const draft35 = await page35.evaluate(async () => {
        const { createDraftSaver } = await import('/js/write.js');
        const { store } = await import('/js/store.js');
        const module = await import('/js/screens/account.js');
        store.account = 'legacy35-account';
        const saver = createDraftSaver({
          boxId: 'legacy35-box', pos: '1-1', box: { boxRev: 1, contentHash: 'h' },
          collect: () => ({ type: 'plasmid', name: 'LEGACY35-DRAFT' }),
        });
        saver.schedule();
        // Confirm while the 450 ms debounce is still queued: the guard must block.
        const before = window.__docId;
        const result = await module.requestPwaUpdate({ timeoutMs: 500 });
        const after = window.__docId;
        // Then let the draft settle and verify the newest record was kept.
        const deadline = Date.now() + 4000;
        let draft = null;
        while (Date.now() < deadline) {
          draft = await store.loadDraft('legacy35-box', '1-1');
          if (draft && draft.record && draft.record.name === 'LEGACY35-DRAFT') break;
          await new Promise((resolve) => setTimeout(resolve, 50));
        }
        return { result, before, after, name: draft && draft.record && draft.record.name };
      });
      check(draft35.result && draft35.result.ok === false && draft35.before === draft35.after,
        'a pending draft blocks the 35-to-42 update without reloading', draft35);
      check(draft35.name === 'LEGACY35-DRAFT', 'the draft survives the blocked update under 35', draft35.name);
      await page35.evaluate(async () => {
        const { store } = await import('/js/store.js');
        await store.deleteDraft('legacy35-box', '1-1');
      });

      const snapshot35 = await page35.evaluate(async () => {
        const { api } = await import('/js/api.js');
        const { store } = await import('/js/store.js');
        const { pendingSnapshotSaveCount, refreshBootstrap } = await import('/js/write.js');
        const module = await import('/js/screens/account.js');
        store.account = 'legacy35-account';
        store.session = { origin: location.origin, token: 'guard', user: { username: 'guard', displayName: 'Guard', role: 'admin' } };
        api.bootstrap = async () => ({
          ok: true,
          folders: [{ id: 'legacy35-folder', name: 'Legacy 35', parentId: null }],
          boxesFull: {},
          user: { username: 'guard', displayName: 'Guard', role: 'admin', permissions: {} },
          manifestRevision: 1, indexRevision: 1, indexHash: 'h', syncToken: 't',
        });
        const original = store.saveSnapshot.bind(store);
        store.saveSnapshot = () => new Promise((resolve) => {
          window.__releaseSnapshot35 = () => resolve(original({ folders: [{ id: 'legacy35-folder', name: 'Legacy 35', parentId: null }], boxesFull: {} }));
        });
        const job = refreshBootstrap({ bootstrap: true });
        const deadline = Date.now() + 4000;
        while (pendingSnapshotSaveCount() === 0 && Date.now() < deadline) {
          await new Promise((resolve) => setTimeout(resolve, 25));
        }
        const counted = pendingSnapshotSaveCount() > 0;
        const before = window.__docId;
        const result = await module.requestPwaUpdate({ timeoutMs: 500 });
        const after = window.__docId;
        if (window.__releaseSnapshot35) window.__releaseSnapshot35();
        await job.catch(() => {});
        store.saveSnapshot = original;
        return { counted, result, before, after };
      });
      check(snapshot35.counted && snapshot35.result && snapshot35.result.ok === false
        && snapshot35.before === snapshot35.after,
        'a pending snapshot save blocks the 35-to-42 update without reloading', snapshot35);

      await page35.close();
      await context35.setOffline(true);
      const reopenErrors = [];
      const reopened35 = await context35.newPage();
      reopened35.on('console', (message) => {
        if (message.type() === 'error') {
          let url = '';
          try { url = message.location().url || ''; } catch { /* ignore */ }
          reopenErrors.push({ text: message.text(), url });
        }
      });
      reopened35.on('pageerror', (error) => reopenErrors.push({ text: String(error && error.message || error), url: '' }));
      const offlineScripts = [];
      reopened35.on('request', (request) => {
        if (request.resourceType() !== 'script') return;
        try {
          const pathname = new URL(request.url()).pathname;
          if (pathname.endsWith('.js') && pathname !== '/sw.js') offlineScripts.push(pathname);
        } catch { /* ignore */ }
      });
      await reopened35.goto(base + '/index.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
      await reopened35.waitForFunction('typeof window.__docId === "string"', null, { timeout: 30000 });
      await reopened35.waitForTimeout(1200);
      const offline35 = await reopened35.evaluate(async () => {
        const { store } = await import('/js/store.js');
        const boot = document.getElementById('boot');
        const login = document.getElementById('login-screen');
        const registration = await navigator.serviceWorker.getRegistration();
        store.account = 'legacy35-account';
        const snapshot = await store.loadSnapshot();
        return {
          bootHidden: !boot || boot.classList.contains('hidden') || getComputedStyle(boot).display === 'none',
          loginVisible: !!login && !login.classList.contains('hidden'),
          controller: Boolean(navigator.serviceWorker.controller),
          waiting: Boolean(registration && registration.waiting),
          banner: Boolean(document.querySelector('[data-pwa-update-banner]')),
          caches: await caches.keys(),
          snapshotKept: Boolean(snapshot && Array.isArray(snapshot.folders) && snapshot.folders.length),
        };
      });
      const offlineOutside = [...new Set(offlineScripts)].filter((pathname) => !shell35.has(pathname));
      const moduleFailures = reopenErrors.filter((entry) => /\.js\b/i.test(entry.url) || /module script|imported module/i.test(entry.text));
      check(offline35.bootHidden && offline35.loginVisible && offline35.controller,
        'offline cold start under 35 boots the new page', offline35);
      check(offline35.caches.includes('freezer-mobile-shell-v1.3.35'),
        'the offline page is served by the 35 cache', offline35.caches);
      check(offlineOutside.length === 0 && !offlineScripts.some((pathname) => pathname.endsWith('/js/version.js')),
        'offline boot requests only modules inside the 35 whitelist', offlineOutside);
      check(moduleFailures.length === 0, 'no module failed to load offline from the 35 cache', moduleFailures);
      check(offline35.waiting && offline35.banner,
        'the waiting 42 update and banner survive the offline cold start', offline35);
      check(await keeper.evaluate(() => window.__keep === 'legacy35'),
        'the old 35-controlled tab is retained without reloading', true);

      await context35.setOffline(false);
      const loadsBefore35 = await reopened35.evaluate(() => Number(sessionStorage.getItem('__loads') || 0));
      await clickBannerUpdate(reopened35);
      await clickConfirm(reopened35);
      // The confirmation reloads the page, so every read here must tolerate the
      // navigation (context destroyed) and be retried.
      let afterCaches35 = [];
      let loadsAfter35 = loadsBefore35;
      for (let attempt = 0; attempt < 80; attempt += 1) {
        try {
          afterCaches35 = await reopened35.evaluate(() => caches.keys());
          if (afterCaches35.includes(SHELL_VERSION) && !afterCaches35.includes('freezer-mobile-shell-v1.3.35')) {
            loadsAfter35 = await reopened35.evaluate(() => Number(sessionStorage.getItem('__loads') || 0));
            break;
          }
        } catch {
          /* the reload destroys the execution context; retry */
        }
        await reopened35.waitForTimeout(250);
      }
      check(afterCaches35.includes(SHELL_VERSION) && loadsAfter35 === loadsBefore35 + 1,
        'confirming under 35 reloads exactly once into the current shell', { loadsBefore: loadsBefore35, loadsAfter: loadsAfter35, caches: afterCaches35 });
      check(await keeper.evaluate(() => window.__keep === 'legacy35'),
        'another 35-controlled tab keeps its document', true);

      await context35.close();
      state.worker = 'new';
      state.index = 'new';
      state.build = 'a';
    }

    await context.close();
  } finally {
    await browser.close();
    server.close();
  }

  console.log('');
  if (failures.length) {
    console.log(failures.length + ' failed');
    failures.forEach((name) => console.log('  FAIL ' + name));
    return 1;
  }
  console.log('all checks passed');
  return 0;
}

run().then((code) => process.exit(code)).catch((error) => {
  console.error(error && error.stack || error);
  process.exit(2);
});
