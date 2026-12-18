/**
 * Real-browser acceptance test for the Freezer PWA assets.
 *
 * tests/test_pwa_assets.py proves the static policy by reading the sources.
 * This test proves the behaviour in a real Chromium with a real service worker,
 * a real Cache Storage and a real IndexedDB:
 *
 *   1. the manifest, service worker and icons are served and the worker takes
 *      control of the page;
 *   2. an /api/ response and a Bearer-authenticated request are NEVER written to
 *      Cache Storage, no matter that the page fetched them;
 *   3. navigation is network-first: with the server up the fresh HTML wins, and
 *      with the server down the cached shell (then offline.html) is served;
 *   4. the offline store isolates accounts: a snapshot saved for user A is
 *      invisible to user B, drafts round-trip per (boxId, pos) and
 *      clearAccount() removes only that account and is idempotent;
 *   5. a page in offline mode still gets a usable offline.html with no data in it.
 *
 * It runs entirely against a throwaway static server on 127.0.0.1, never the
 * project's real 8362 service, and every account/draft it writes lives in a
 * temporary Chromium profile that is deleted afterwards.
 *
 * Usage:
 *   node tests/test_pwa_offline.cjs
 *
 * Chromium is taken from PLAYWRIGHT_CHROMIUM, the local ms-playwright cache, or
 * a system Chrome; the test skips (exit 0) when no browser can be found.
 */
'use strict';

const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..');
const SITE = path.join(ROOT, 'deploy-package');
const PWA = path.join(SITE, 'pwa');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.css': 'text/css; charset=utf-8',
};

const failures = [];
function check(condition, message) {
  if (condition) {
    console.log('OK   ' + message);
  } else {
    failures.push(message);
    console.log('FAIL ' + message);
  }
}

/* ------------------------------------------------------------------ browser */

function chromiumExecutable() {
  if (process.env.PLAYWRIGHT_CHROMIUM) return process.env.PLAYWRIGHT_CHROMIUM;
  const cache = path.join(process.env.LOCALAPPDATA || '', 'ms-playwright');
  if (fs.existsSync(cache)) {
    const candidates = fs.readdirSync(cache)
      .filter((entry) => entry.startsWith('chromium-'))
      .sort()
      .reverse();
    for (const entry of candidates) {
      for (const rel of [['chrome-win64', 'chrome.exe'], ['chrome-linux', 'chrome'], ['chrome-mac', 'Chromium.app', 'Contents', 'MacOS', 'Chromium']]) {
        const candidate = path.join(cache, entry, ...rel);
        if (fs.existsSync(candidate)) return candidate;
      }
    }
  }
  for (const candidate of [
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
  ]) {
    if (fs.existsSync(candidate)) return candidate;
  }
  return null;
}

function loadPlaywright() {
  const explicit = process.env.PLAYWRIGHT_MODULE;
  const candidates = [
    explicit,
    'playwright-core',
    'playwright',
  ].filter(Boolean);
  for (const id of candidates) {
    try { return require(id); } catch (_) { /* try the next candidate */ }
  }
  return null;
}

/* ------------------------------------------------------------------- server */

const SHELL_HTML = `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>Freezer shell</title>
<link rel="manifest" href="./pwa/manifest.webmanifest">
<script src="./pwa/pwa.js"></script>
<script src="./pwa/offline-store.js"></script>
</head><body><h1>shell v1</h1>
<script>
  // Mimics the app: fetches API data and an authorized request on every load.
  window.apiResult = fetch('./api/bootstrap').then(r => r.json()).catch(() => null);
  window.bearerResult = fetch('./api/me', { headers: { Authorization: 'Bearer test-token-value' } })
    .then(r => r.json()).catch(() => null);
</script>
</body></html>`;

function startServer(root) {
  const state = { up: true, hits: [], apiHits: [], searchQueries: [], finishFirstSearch: null };
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const pathname = decodeURIComponent(url.pathname);
    state.hits.push(pathname);

    if (!state.up) {
      req.socket.destroy();
      return;
    }

    if (pathname.startsWith('/api/')) {
      state.apiHits.push({ path: pathname, authorization: req.headers.authorization || '' });
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
      if (req.headers.authorization === 'Bearer mobile-search-test') {
        if (pathname === '/api/bootstrap') {
          res.end(JSON.stringify({ ok: true, folders: PREVIEW_FOLDERS, boxesFull: PREVIEW_BOXES }));
          return;
        }
        if (pathname.startsWith('/api/boxes/')) {
          const box = PREVIEW_BOXES[pathname.slice('/api/boxes/'.length)];
          res.end(JSON.stringify({ ok: Boolean(box), box }));
          return;
        }
        if (pathname === '/api/search') {
          const query = url.searchParams.get('q');
          state.searchQueries.push(query);
          const reply = () => res.end(JSON.stringify({
            ok: true, items: [{ boxId: 'b1', pos: '1-1', name: `result-${query}` }],
          }));
          if (query === 'a') state.finishFirstSearch = reply;
          else reply();
          return;
        }
      }
      res.end(JSON.stringify({ ok: true, path: pathname, secret: 'must-not-be-cached' }));
      return;
    }

    if (pathname === '/' || pathname === '/freezer-mobile.html') {
      res.writeHead(200, { 'Content-Type': MIME['.html'], 'Cache-Control': 'no-store' });
      res.end(SHELL_HTML);
      return;
    }

    const target = path.join(root, pathname.replace(/^\/+/, ''));
    if (!target.startsWith(root)) {
      res.writeHead(403).end('forbidden');
      return;
    }
    fs.readFile(target, (error, data) => {
      if (error) {
        res.writeHead(404, { 'Content-Type': 'text/plain' }).end('not found');
        return;
      }
      const headers = {
        'Content-Type': MIME[path.extname(target)] || 'application/octet-stream',
        'Cache-Control': 'no-store',
      };
      /* This is the one response header the app's static handler must add for
       * the PWA to reach the app-root scope: a worker at /pwa/sw.js may only
       * claim a scope above /pwa/ when the server explicitly allows it. Without
       * it, pwa.js falls back to the /pwa/ scope: the worker still installs and
       * precaches, but it cannot answer a navigation to freezer-mobile.html. */
      if (pathname === '/pwa/sw.js') headers['Service-Worker-Allowed'] = '/';
      res.writeHead(200, headers).end(data);
    });
  });

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve({ server, state, port: server.address().port }));
  });
}

const PREVIEW_FOLDERS = [
  { id: 'vertical', name: 'Vertical freezer', displayType: 'fridge', fridgeSpec: 'm80', tierCount: 2 },
  { id: 'vertical-tier', name: 'Second shelf', parentId: 'vertical', displayType: 'tier', tierIndex: 2 },
  { id: 'vertical-rack', name: 'Vertical rack', parentId: 'vertical-tier', displayType: 'rack' },
  { id: 'vertical-drawer', name: 'Second drawer', parentId: 'vertical-rack', displayType: 'drawer',
    rackPosition: { fridgeId: 'vertical', rackId: 'vertical-rack', drawerId: 'vertical-tier', drawerIndex: 1 } },
  { id: 'horizontal', name: 'Horizontal freezer', displayType: 'fridge', fridgeSpec: 'h80', h80Drawers: 2 },
  { id: 'horizontal-rack', name: 'Horizontal rack', parentId: 'horizontal',
    h80DrawerPosition: { fridgeId: 'horizontal', drawerIndex: 1 } },
  { id: 'tank', name: 'Nitrogen tank', displayType: 'fridge', fridgeSpec: 'ln2' },
  { id: 'tank-rack', name: 'Tank rack', parentId: 'tank', displayType: 'rack' },
  { id: 'tank-records', name: 'Tank records', parentId: 'tank-rack' },
  { id: 'cold', name: 'Cold cabinet', displayType: 'fridge', fridgeSpec: 'm20' },
  { id: 'cold-tier', name: 'Cold shelf', parentId: 'cold', displayType: 'tier', tierIndex: 1 },
  { id: 'general', name: 'General inventory' },
];
const PREVIEW_BOXES = {
  'preview-box': {
    id: 'preview-box', name: 'Preview box', folderId: 'vertical-drawer', rows: 2, cols: 2, vials: {},
    rackPosition: { fridgeId: 'vertical', rackId: 'vertical-rack', drawerId: 'vertical-tier', drawerIndex: 1 },
  },
};

async function checkMobileTree(page) {
  const choose = (id) => page.locator(`#sidebar [data-folder="${id}"] .tree-row-main`).click();
  const preview = page.locator('#view [data-swipe="fridge"]');
  const title = () => page.locator('#appbar .fridge-topbar-name').textContent();
  await page.locator('[data-tab="tree"]').click();
  await choose('vertical');
  await preview.waitFor();
  check((await title()).includes('Vertical freezer'), 'M80 folder opens the freezer preview');
  const historyLength = await page.evaluate(() => history.length);
  await choose('vertical-tier');
  check(await preview.locator('[data-preview-tier]').textContent().then(text => text.includes('Second shelf')),
    'M80 shelf folder targets the corresponding shelf in the preview');
  await choose('vertical-rack');
  check(await preview.locator('h2').textContent().then(text => text.includes('Vertical rack')),
    'M80 rack folder opens the rack directly');
  await choose('vertical-drawer');
  check(await preview.locator('[data-drawer="1"]').getAttribute('aria-pressed') === 'true',
    'M80 drawer folder opens the mapped drawer');
  check(await page.evaluate(() => history.length) === historyLength, 'tree preview changes do not stack directory pages');
  check(await page.locator('#app-shell').evaluate(node => node.classList.contains('sidebar-open')),
    'selecting a folder keeps the tree drawer open');
  await page.locator('#sidebar [data-box="preview-box"] .tree-row-main').click();
  await page.locator('#appbar h1').filter({ hasText: 'Preview box' }).waitFor();
  check(new URL(page.url()).hash === '#/box/preview-box', 'tree box opens its container directly');
  check(!await page.locator('#app-shell').evaluate(node => node.classList.contains('sidebar-open')),
    'opening a container closes the tree drawer');
  await page.locator('#appbar [data-back]').click();
  await preview.locator('[data-drawer="1"][aria-pressed="true"]').waitFor();
  check(true, 'returning from the container restores the selected drawer');

  await page.locator('[data-tab="tree"]').click();
  await choose('horizontal');
  await choose('horizontal-rack');
  check((await title()).includes('Horizontal freezer') && await preview.locator('[data-back-rack]').count() === 1,
    'H80 mapped folder jumps to its rack');
  await choose('tank');
  await choose('tank-rack');
  await choose('tank-records');
  check((await title()).includes('Nitrogen tank') && await preview.locator('[data-back-rack]').count() === 1,
    'LN2 nested folder stays in the containing rack preview');
  await choose('cold');
  await choose('cold-tier');
  check((await title()).includes('Cold cabinet') && await preview.locator('.lowtemp-overview').count() === 1,
    'low-temperature shelves still show their cabinet overview');
  await choose('general');
  check(await page.locator('#view [data-crumb-root]').count() === 1,
    'a folder outside any freezer retains its inventory view');
}

async function checkMobileSearch(page, origin, state) {
  const searchErrors = [];
  const searchApi = [];
  page.on('pageerror', (error) => searchErrors.push(String(error)));
  page.on('response', (response) => {
    const url = new URL(response.url());
    if (url.pathname.startsWith('/api/')) searchApi.push({ path: url.pathname, status: response.status() });
  });
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(() => {
    localStorage.setItem('freezer.mobile.session.v1', JSON.stringify({
      origin: location.origin, token: 'mobile-search-test', user: { username: 'test-search' },
    }));
  });
  const bootstrapPromise = page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname.endsWith('/api/bootstrap') && response.status() === 200;
  });
  await page.goto(origin + '/mobile/index.html?search-test#/search');
  const bootstrapResponse = await bootstrapPromise;
  check(bootstrapResponse.status() === 200 && new URL(bootstrapResponse.url()).pathname.endsWith('/api/bootstrap'),
    'mobile search bootstrap returns 200 before the screen is used');
  try {
    // The mobile app deliberately keeps its state module private (no
    // window.Freezer global). Readiness is observable from the shell the
    // bootstrap actually rendered: the phone entry is visible, login is gone,
    // and the mocked "vertical" folder exists only after /api/bootstrap applied.
    await page.waitForFunction(() => {
      const shell = document.querySelector('#app-shell');
      const login = document.querySelector('#login-screen');
      const folder = document.querySelector('#sidebar [data-folder="vertical"]');
      return !!shell && !shell.classList.contains('hidden')
        && !!folder
        && (!login || login.classList.contains('hidden'));
    });
  } catch (error) {
    const diagnostic = await page.evaluate(() => ({
      url: location.href,
      shellVisible: !!document.querySelector('#app-shell') && !document.querySelector('#app-shell').classList.contains('hidden'),
      loginHidden: !!document.querySelector('#login-screen')?.classList.contains('hidden'),
      hasVerticalFolder: !!document.querySelector('#sidebar [data-folder="vertical"]'),
      bodyClass: document.body.className,
      sessionKeys: Object.keys(localStorage).filter((key) => key.includes('session')),
    }));
    throw new Error(`${error.message} mobile-search boot diagnostic=${JSON.stringify(diagnostic)} api=${JSON.stringify(searchApi.slice(-8))} pageErrors=${JSON.stringify(searchErrors)}`);
  }
  const input = page.locator('#search-input');
  await input.focus();
  await input.evaluate(node => { window.testSearchInput = node; });
  const keepsFocus = () => input.evaluate(node => node === window.testSearchInput && document.activeElement === node);

  const firstResponse = page.waitForResponse(response => new URL(response.url()).searchParams.get('q') === 'a');
  await page.keyboard.type('a');
  await page.locator('#search-results .loading-row').waitFor();
  check(await keepsFocus(), 'search loading preserves the original input and focus');
  await page.keyboard.type('b');
  await page.locator('#search-results [data-result]').filter({ hasText: 'result-ab' }).waitFor();
  state.finishFirstSearch();
  await (await firstResponse).finished();
  await page.evaluate(() => new Promise(resolve => setTimeout(resolve, 0)));
  check(await keepsFocus() && await input.inputValue() === 'ab',
    'typing continues in the same input when results arrive');
  check(await page.locator('#search-results [data-result]').allTextContents()
    .then(rows => rows.length === 1 && rows[0].includes('result-ab')),
    'slow results from an earlier query cannot replace the current results');

  const queryCount = state.searchQueries.length;
  await input.evaluate(node => {
    node.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    node.value = 'dong';
    node.dispatchEvent(new InputEvent('input', { bubbles: true, data: 'dong', isComposing: true }));
    const enter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, isComposing: true });
    node.dispatchEvent(enter);
    if (enter.defaultPrevented) throw new Error('The search handler intercepted IME confirmation');
  });
  await new Promise(resolve => setTimeout(resolve, 350));
  check(state.searchQueries.length === queryCount && await keepsFocus(),
    'uncommitted IME text keeps focus and does not search');
  await input.evaluate(node => {
    node.value = '冻';
    node.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true, data: '冻' }));
    node.dispatchEvent(new InputEvent('input', { bubbles: true, data: '冻' }));
  });
  await page.locator('#search-results [data-result]').filter({ hasText: 'result-冻' }).waitFor();
  check(state.searchQueries.length === queryCount + 1 && await keepsFocus(),
    'committing the IME candidate searches once and keeps input focused');

  await input.fill('');
  check(await keepsFocus() && await page.locator('#search-results [data-result]').count() === 0,
    'deleting the final character clears results without losing focus');
  await checkMobileTree(page);
  check(searchErrors.length === 0,
    'mobile search page has no uncaught errors: ' + (searchErrors.join(' | ') || 'none'));
  await page.evaluate(() => localStorage.removeItem('freezer.mobile.session.v1'));
}

/* --------------------------------------------------------------------- main */

(async () => {
  const executablePath = chromiumExecutable();
  if (!executablePath) {
    console.log('SKIP PWA browser test: no Chromium found');
    return;
  }
  const playwright = loadPlaywright();
  if (!playwright) {
    console.log('SKIP PWA browser test: playwright module not available');
    return;
  }
  if (!fs.existsSync(path.join(PWA, 'sw.js'))) {
    console.log('SKIP PWA browser test: deploy-package/pwa/sw.js missing');
    return;
  }

  const { server, state, port } = await startServer(SITE);
  const origin = 'http://127.0.0.1:' + port;
  const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'freezer-pwa-'));

  /* Service workers need a secure context; loopback counts as one, which is
   * exactly the deployment story for dev and why production needs HTTPS. */
  const context = await playwright.chromium.launchPersistentContext(profile, {
    executablePath,
    headless: true,
    args: ['--allow-insecure-localhost'],
  });

  try {
    const page = await context.newPage();
    const consoleErrors = [];
    page.on('console', (message) => {
      if (message.type() === 'error') consoleErrors.push(message.text());
    });
    page.on('pageerror', (error) => consoleErrors.push(String(error)));

    await page.goto(origin + '/freezer-mobile.html', { waitUntil: 'load' });
    await page.waitForFunction(() => !!window.FreezerPWA, null, { timeout: 20000 });

    /* ---- 1. registration + control ---------------------------------- */
    const controlled = await page.evaluate(async () => {
      const registration = await Promise.race([
        navigator.serviceWorker.ready,
        new Promise((resolve) => setTimeout(() => resolve({ active: null, scope: '' }), 15000)),
      ]);
      if (!registration.active) return { ok: false, reason: 'no_active' };
      await new Promise((resolve) => setTimeout(resolve, 800));
      return { ok: true, scope: registration.scope, active: !!registration.active, state: window.FreezerPWA.state() };
    });
    check(controlled.ok, 'service worker registered and active');
    check(String(controlled.scope || '').endsWith('/'), 'service worker scope is the app root: ' + controlled.scope);
    check(controlled.scope === origin + '/', 'scope reaches the app root, so navigations are controlled');
    check(controlled.state && controlled.state.registered === true, 'FreezerPWA reports registered');

    /* ---- 2. the shell is cached, /api/ never is --------------------- */
    const cacheAudit = await page.evaluate(async () => {
      const names = await caches.keys();
      const entries = [];
      for (const name of names) {
        const cache = await caches.open(name);
        for (const request of await cache.keys()) entries.push(request.url);
      }
      return { names, entries };
    });
    check(cacheAudit.names.length > 0, 'a versioned cache exists: ' + cacheAudit.names.join(','));
    check(cacheAudit.entries.every((url) => !/\/api\//.test(url)),
      'no /api/ URL is in Cache Storage (' + cacheAudit.entries.length + ' entries)');
    check(cacheAudit.entries.every((url) => !/secret|bearer|token/i.test(url)),
      'no credential-bearing URL is in Cache Storage');
    check(cacheAudit.entries.some((url) => /offline\.html$/.test(url)),
      'offline.html is precached');
    check(cacheAudit.entries.every((url) => !/(\/i18n\/|\.onnx|\.wasm)/.test(url)),
      'the translation payload is not precached');
    check(state.apiHits.length > 0, 'the page did hit /api/ (' + state.apiHits.length + ' requests)');
    check(state.apiHits.some((hit) => /^Bearer /.test(hit.authorization)),
      'a Bearer-authenticated request reached the network untouched');

    const phonePage = await context.newPage();
    const phoneEntry = await phonePage.goto(origin + '/mobile/index.html', { waitUntil: 'load' });
    check(phoneEntry && !phoneEntry.fromServiceWorker(), 'initial phone entry bypasses the desktop worker');
    await phonePage.waitForFunction(() => navigator.serviceWorker.controller?.scriptURL.endsWith('/mobile/sw.js'));
    const separateCaches = await phonePage.evaluate(async () => {
      const names = await caches.keys();
      const desktopName = names.find(name => name.startsWith('freezer-static-'));
      const phoneName = names.find(name => name.startsWith('freezer-mobile-shell-'));
      if (!desktopName || !phoneName) return false;
      const desktop = await caches.open(desktopName);
      const phone = await caches.open(phoneName);
      return !(await desktop.match(location.href)) && !!(await phone.match(location.href));
    });
    check(separateCaches, 'desktop and phone workers own separate caches');
    await checkMobileSearch(phonePage, origin, state);
    await phonePage.close();

    /* ---- 3. offline store account isolation ------------------------- */
    const storeResults = await page.evaluate(async () => {
      const store = window.FreezerOfflineStore;
      if (!store) return { ok: false, reason: 'no_store' };
      const alice = { username: 'alice', origin: location.origin };
      const bob = { username: 'bob', origin: location.origin };

      const snapshot = {
        folders: { f1: { id: 'f1', name: '公共库', visibility: 'public' } },
        boxes: { b1: { id: 'b1', name: 'A1', rows: 9, cols: 9, folderId: 'f1', vials: { '1-1': { name: 'S-1' } } } },
        vialUpdatedAt: { 'b1::1-1': '2026-01-01T00:00:00.000Z' },
        manifestRevision: 7,
        indexHash: 'hash-alice',
        user: { username: 'alice', displayName: 'Alice', role: 'admin' },
      };

      const savedA = await store.saveSnapshot(alice, snapshot);
      const loadedA = await store.loadSnapshot(alice);
      const loadedB = await store.loadSnapshot(bob);
      const draftSave = await store.saveDraft(alice, {
        boxId: 'b1', pos: '1-1', payload: { name: 'Draft sample' }, baseVersion: 7,
      });
      const draftSave2 = await store.saveDraft(alice, {
        boxId: 'b1', pos: '1-2', payload: { name: 'Second' }, baseVersion: 7,
      });
      const draftsA = await store.listDrafts(alice);
      const draftsB = await store.listDrafts(bob);
      const deleted = await store.deleteDraft(alice, { boxId: 'b1', pos: '1-1' });
      const draftsAfter = await store.listDrafts(alice);

      const metaSave = await store.saveSessionMeta(alice, { displayName: 'Alice', token: 'leak-me' });
      const hint = await store.loadSessionMeta();
      const filled = await store.loadSnapshot(alice);
      const bKey = store.accountKey(bob);

      const cleared = await store.clearAccount(alice);
      const clearedAgain = await store.clearAccount(alice);
      const afterClear = await store.loadSnapshot(alice);
      const draftsAfterClear = await store.listDrafts(alice);
      const bobStillThere = await store.loadSnapshot(bob);

      return {
        ok: true,
        schemaVersion: store.getSchemaVersion(),
        savedA, loadedA, loadedB, draftSave, draftSave2, draftsA, draftsB,
        deleted, draftsAfter, metaSave, hint, filled, bKey, cleared, clearedAgain,
        afterClear, draftsAfterClear, bobStillThere,
        // whatever landed in localStorage, for the relay-secret audit below
        localStorage: Object.assign({}, localStorage),
      };
    });

    check(storeResults.ok, 'FreezerOfflineStore is exposed on window');
    check(storeResults.schemaVersion === 1, 'schemaVersion is 1');
    check(storeResults.savedA && storeResults.savedA.ok, 'saveSnapshot(alice) succeeded');
    check(storeResults.loadedA && storeResults.loadedA.ok && storeResults.loadedA.snapshot,
      'loadSnapshot(alice) returns the saved snapshot');
    check(storeResults.loadedA && storeResults.loadedA.snapshot
      && storeResults.loadedA.snapshot.manifestRevision === 7,
      'snapshot keeps manifestRevision');
    check(storeResults.loadedA && storeResults.loadedA.snapshot
      && storeResults.loadedA.snapshot.indexHash === 'hash-alice',
      'snapshot keeps indexHash');
    check(storeResults.loadedA && storeResults.loadedA.snapshot
      && !!storeResults.loadedA.snapshot.boxes.b1.vials['1-1'],
      'snapshot keeps raw vial data');
    check(storeResults.loadedB && storeResults.loadedB.ok && storeResults.loadedB.snapshot === null,
      'bob cannot read alice\'s snapshot (account isolation)');
    check(storeResults.draftsA && storeResults.draftsA.ok && storeResults.draftsA.drafts.length === 2,
      'listDrafts(alice) returns both drafts');
    check(storeResults.draftsB && storeResults.draftsB.ok && storeResults.draftsB.drafts.length === 0,
      'bob cannot read alice\'s drafts');
    check(storeResults.draftSave && storeResults.draftSave.created === true,
      'first saveDraft reports created:true');
    check(storeResults.draftSave2 && storeResults.draftSave2.created === true,
      'a different position creates a separate draft');
    check(storeResults.deleted && storeResults.deleted.deleted === true,
      'deleteDraft removes the draft');
    check(storeResults.draftsAfter && storeResults.draftsAfter.drafts.length === 1,
      'one draft remains after deleteDraft');
    check(storeResults.draftsAfter && storeResults.draftsAfter.drafts[0].baseVersion === 7,
      'draft keeps its baseVersion');
    check(storeResults.metaSave && storeResults.metaSave.ok, 'saveSessionMeta succeeded');
    check(storeResults.metaSave && Array.isArray(storeResults.metaSave.dropped)
      && storeResults.metaSave.dropped.length > 0,
      'saveSessionMeta reports the credential field it stripped');
    check(storeResults.hint && storeResults.hint.ok && storeResults.hint.meta
      && storeResults.hint.meta.username === 'alice',
      'loadSessionMeta() returns the local restore hint');
    check(storeResults.hint && storeResults.hint.meta && storeResults.hint.meta.needsReauth === true,
      'the restore hint is marked as needing re-authentication');
    check(storeResults.bKey && storeResults.bKey !== '',
      'accountKey() derives a per-account key');
    const localBlob = JSON.stringify(storeResults.localStorage || {});
    check(!/leak-me/.test(localBlob), 'a passed credential never reached localStorage');
    check(!/"token"|"password"|"bearer"/i.test(localBlob),
      'localStorage holds no credential-shaped field: ' + localBlob);
    check(storeResults.cleared && storeResults.cleared.ok
      && storeResults.cleared.cleared.snapshot === true
      && storeResults.cleared.cleared.drafts === 1,
      'clearAccount removes the snapshot and the remaining draft');
    check(storeResults.clearedAgain && storeResults.clearedAgain.ok
      && storeResults.clearedAgain.cleared.snapshot === false,
      'clearAccount is idempotent (second call clears nothing)');
    check(storeResults.afterClear && storeResults.afterClear.snapshot === null,
      'alice\'s snapshot is gone after clearAccount');
    check(storeResults.draftsAfterClear && storeResults.draftsAfterClear.drafts.length === 0,
      'alice\'s drafts are gone after clearAccount');
    check(storeResults.bobStillThere && storeResults.bobStillThere.ok
      && storeResults.bobStillThere.snapshot === null,
      'clearAccount(alice) does not create or leak data for bob');

    /* ---- 4. update activation needs the page's permission ----------- */
    const swBehaviour = await page.evaluate(async () => {
      const registration = await navigator.serviceWorker.ready;
      const result = {
        hasWaitingInitially: !!registration.waiting,
        skipWaitingOnInstall: false,
      };
      // A worker that called skipWaiting() during install would already control
      // the page without a reload; we assert the activation path instead.
      const hasController = !!navigator.serviceWorker.controller;
      result.hasController = hasController;
      result.allowUpdateWithoutWaiting = await window.FreezerPWA.allowUpdate();
      return result;
    });
    check(swBehaviour.hasController === true, 'the page is controlled by the service worker');
    check(swBehaviour.allowUpdateWithoutWaiting
      && swBehaviour.allowUpdateWithoutWaiting.ok === false
      && swBehaviour.allowUpdateWithoutWaiting.reason === 'no_waiting_worker',
      'allowUpdate() refuses when there is no waiting worker (no accidental activation)');

    const defer = await page.evaluate(() => {
      window._formDirty = false;
      window.serverSaveInFlight = false;
      window.serverPendingSaveCount = 0;
      const idle = window.FreezerPWA.shouldDeferUpdate();
      window._formDirty = true;
      const dirty = window.FreezerPWA.shouldDeferUpdate();
      window._formDirty = false;
      window.serverSaveInFlight = true;
      const saving = window.FreezerPWA.shouldDeferUpdate();
      window.serverSaveInFlight = false;
      window.serverPendingSaveCount = 2;
      const pending = window.FreezerPWA.shouldDeferUpdate();
      const custom = window.FreezerPWA.shouldDeferUpdate(() => true);
      window.serverPendingSaveCount = 0;
      return { idle, dirty, saving, pending, custom };
    });
    check(defer.idle === false, 'shouldDeferUpdate() is false when idle');
    check(defer.dirty === true, 'shouldDeferUpdate() defers on _formDirty');
    check(defer.saving === true, 'shouldDeferUpdate() defers on serverSaveInFlight');
    check(defer.pending === true, 'shouldDeferUpdate() defers on serverPendingSaveCount');
    check(defer.custom === true, 'shouldDeferUpdate(callback) honours the callback');

    /* ---- 5. events the page listens for ----------------------------- */
    /* Use real network transitions: the helper reads navigator.onLine, so a
     * synthetic Event('offline') must NOT be able to fake connectivity state. */
    const eventPromise = page.evaluate(() => new Promise((resolve) => {
      const seen = [];
      const names = ['SYNC_REQUESTED', 'ONLINE_STATUS_CHANGED'];
      const handlers = names.map((name) => {
        const handler = (event) => {
          seen.push({ name, detail: event.detail });
          if (seen.length >= 3) {
            handlers.forEach(({ name: n, handler: h }) => window.removeEventListener(n, h));
            resolve(seen);
          }
        };
        window.addEventListener(name, handler);
        return { name, handler };
      });
      window.__pwaSeen = seen;
      setTimeout(() => {
        handlers.forEach(({ name, handler }) => window.removeEventListener(name, handler));
        resolve(seen);
      }, 12000);
    }));

    await context.setOffline(true);
    await page.waitForTimeout(700);
    await context.setOffline(false);
    await page.waitForTimeout(1200);
    const events = await eventPromise;

    check(events.some((entry) => entry.name === 'ONLINE_STATUS_CHANGED' && entry.detail.online === false),
      'ONLINE_STATUS_CHANGED fires with online:false when the network drops');
    check(events.some((entry) => entry.name === 'ONLINE_STATUS_CHANGED' && entry.detail.online === true),
      'ONLINE_STATUS_CHANGED fires with online:true when back online');
    check(events.some((entry) => entry.name === 'SYNC_REQUESTED' && entry.detail.reason === 'back-online'),
      'SYNC_REQUESTED fires when connectivity returns');

    /* ---- 6. offline navigation falls back to the cached shell ------- */
    /* A controlled reload is what puts the app HTML into Cache Storage; the very
     * first (uncontrolled) load only precaches the /pwa/ assets. */
    await page.reload({ waitUntil: 'load' });
    const shellCached = await page.evaluate(async () => {
      const names = await caches.keys();
      for (const name of names) {
        const cache = await caches.open(name);
        for (const request of await cache.keys()) {
          if (/freezer-mobile\.html/.test(request.url)) return true;
        }
      }
      return false;
    });
    check(shellCached, 'the controlled page caches its own app shell');

    state.up = false;
    await context.setOffline(true);
    const offlineNav = await context.newPage();
    let offlineBody = '';
    let offlineStatus = 0;
    try {
      const response = await offlineNav.goto(origin + '/freezer-mobile.html', { waitUntil: 'domcontentloaded', timeout: 20000 });
      offlineStatus = response ? response.status() : 0;
      offlineBody = await offlineNav.content();
    } catch (error) {
      offlineBody = 'NAV_ERROR: ' + String(error && error.message);
    }
    check(offlineStatus === 200 && /shell v1/.test(offlineBody),
      'offline navigation is answered from the cached shell (status ' + offlineStatus + ')');

    /* An uncached page must reach the explicit offline document, never a fake
     * business payload. */
    let fallbackBody = '';
    let fallbackStatus = 0;
    try {
      const response = await offlineNav.goto(origin + '/never-cached-page.html', { waitUntil: 'domcontentloaded', timeout: 20000 });
      fallbackStatus = response ? response.status() : 0;
      fallbackBody = await offlineNav.content();
    } catch (error) {
      fallbackBody = 'NAV_ERROR: ' + String(error && error.message);
    }
    check(/当前处于离线状态|当前离线/.test(fallbackBody),
      'an uncached navigation falls back to offline.html (status ' + fallbackStatus + ')');
    check(!/"vials"|"folders"|"boxes"|must-not-be-cached/.test(fallbackBody),
      'the offline fallback page contains no fabricated business data');

    await offlineNav.close();
    await context.setOffline(false);
    state.up = true;

    /* ---- 7. no unexpected console errors ---------------------------- */
    const realErrors = consoleErrors.filter((text) => !/Failed to load resource|net::ERR|favicon|404/i.test(text));
    check(realErrors.length === 0, 'no unexpected console errors: ' + (realErrors.join(' | ') || 'none'));
  } catch (error) {
    failures.push('browser test threw: ' + (error && error.stack || error));
    console.log('FAIL browser test threw: ' + (error && error.stack || error));
  } finally {
    await context.close().catch(() => {});
    server.close();
    try { fs.rmSync(profile, { recursive: true, force: true }); } catch (_) { /* ignore */ }
  }

  if (failures.length) {
    console.log('\nFAILURES (' + failures.length + '):');
    failures.forEach((failure) => console.log(' - ' + failure));
    process.exitCode = 1;
    return;
  }
  console.log('\nPWA browser acceptance: OK');
})();
