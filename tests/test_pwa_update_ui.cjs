/**
 * Real-browser test for the page's PWA update banner and unsaved-work guard.
 *
 * It loads the actual deploy-package/freezer-web.html in Chromium (the same
 * page the desktop shell and a normal browser tab run), with the real page
 * functions, and stubs only the pieces a static server cannot provide:
 * FreezerPWA, the service-worker registration and /api.
 *
 * Covered:
 *   1. the banner is visible on a plain desktop tab (it used to be hidden by a
 *      body:not(.mobile-mode):not(.pwa-standalone) rule) and stays inside a
 *      phone viewport;
 *   2. a worker that finished installing before the page bound its listeners is
 *      still announced (the old code only listened for future events);
 *   3. re-running init does not create a second banner or a second listener;
 *   4. dirty / saving / pending / unsynced each block activation, keep the page
 *      and the draft, and show the "save first" message;
 *   5. a clean page may activate, and the request never asks to skip the guard
 *      (no force: true);
 *   6. a manual check without a waiting worker says "downloading" instead of
 *      claiming success, and offers no activation action.
 *
 * Usage: node tests/test_pwa_update_ui.cjs
 * Skips (exit 0) when no Chromium is available.
 */
'use strict';

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..');
// PWA_UPDATE_SITE lets the same checks run against a page snapshot, which is how
// the fix is shown to change behaviour rather than only to exist in the source.
const SITE = process.env.PWA_UPDATE_SITE
  ? path.resolve(process.env.PWA_UPDATE_SITE)
  : path.join(ROOT, 'deploy-package');
const PAGE = '/freezer-web.html';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.css': 'text/css; charset=utf-8',
  '.wasm': 'application/wasm',
  '.onnx': 'application/octet-stream',
  '.woff2': 'font/woff2',
};

const failures = [];
function check(condition, message, detail) {
  if (condition) {
    console.log('OK   ' + message);
  } else {
    failures.push(message);
    console.log('FAIL ' + message + (detail === undefined ? '' : ' :: ' + JSON.stringify(detail)));
  }
}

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
  const local = path.join(ROOT, '.tmp', 'pw', 'node_modules', 'playwright-core');
  try {
    return require(local);
  } catch (error) {
    /* fall through to a global install */
  }
  try {
    return require('playwright-core');
  } catch (error) {
    return null;
  }
}

function startServer() {
  return new Promise((resolve, reject) => {
    const server = http.createServer((request, response) => {
      const url = new URL(request.url, 'http://127.0.0.1');
      const pathname = decodeURIComponent(url.pathname);
      if (pathname.startsWith('/api/')) {
        response.writeHead(503, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ ok: false, message: 'offline test server' }));
        return;
      }
      // The real pwa.js would replace the stub that controls these tests.
      if (pathname === '/pwa/pwa.js' || pathname === '/pwa/offline-store.js') {
        response.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8' });
        response.end('/* stubbed by test_pwa_update_ui */');
        return;
      }
      const relative = pathname === '/' ? PAGE : pathname;
      const target = path.join(SITE, relative);
      if (!target.startsWith(SITE) || !fs.existsSync(target) || !fs.statSync(target).isFile()) {
        response.writeHead(404, { 'Content-Type': 'text/plain' });
        response.end('not found');
        return;
      }
      response.writeHead(200, { 'Content-Type': MIME[path.extname(target)] || 'application/octet-stream' });
      fs.createReadStream(target).pipe(response);
    });
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

const INIT_SCRIPT = `
window.__updateCalls = [];
window.__updateAvailable = false;
window.__updateResult = { ok: false, reason: 'no_update' };
window.__registration = {
  waiting: null,
  installing: null,
  active: null,
  scope: '/',
  addEventListener: function () {},
  update: function () { return Promise.resolve(); },
};
window.__sw = {
  controller: null,
  addEventListener: function () {},
  getRegistration: function () { return Promise.resolve(window.__registration); },
  register: function () { return Promise.resolve(window.__registration); },
  ready: Promise.resolve(window.__registration),
};
Object.defineProperty(navigator, 'serviceWorker', {
  configurable: true,
  get: function () { return window.__sw; },
});
window.FreezerPWA = {
  isStandalone: function () { return false; },
  get updateAvailable() { return window.__updateAvailable === true; },
  requestUpdateActivation: function (options) {
    window.__updateCalls.push(options || {});
    return Promise.resolve(window.__updateResult);
  },
  shouldDeferUpdate: function () { return false; },
};
`;

async function openPage(browser, base) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', (error) => errors.push(String(error && error.message || error)));
  await page.addInitScript(INIT_SCRIPT);
  await page.goto(base + PAGE, { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForFunction('typeof window.msInitPwaUi === "function"', null, { timeout: 60000 });
  await page.waitForTimeout(150);
  return { page, context, errors };
}

async function bannerState(page) {
  return page.evaluate(() => {
    const banners = document.querySelectorAll('.mobile-update-banner');
    const banner = banners[0] || null;
    if (!banner) return { count: 0, shown: false };
    const style = getComputedStyle(banner);
    const rect = banner.getBoundingClientRect();
    return {
      count: banners.length,
      shown: banner.classList.contains('show'),
      display: style.display,
      left: rect.left,
      width: rect.width,
      right: rect.right,
      bottom: style.bottom,
      center: rect.left + rect.width / 2,
      viewport: window.innerWidth,
    };
  });
}

async function run() {
  const executablePath = chromiumExecutable();
  const playwright = loadPlaywright();
  if (!executablePath || !playwright) {
    console.log('SKIP no Chromium or playwright-core available');
    return 0;
  }
  const { server, port } = await startServer();
  const base = 'http://127.0.0.1:' + port;
  const browser = await playwright.chromium.launch({
    executablePath,
    headless: true,
    args: ['--no-sandbox', '--disable-dev-shm-usage'],
  });
  try {
    // 1. Desktop tab shows the banner, centered and narrow.
    {
      const { page, context } = await openPage(browser, base);
      await page.evaluate(() => window.msShowUpdateBanner());
      const state = await bannerState(page);
      check(state.shown && state.display === 'flex', 'desktop tab shows the update banner (display flex)', state);
      check(state.count === 1, 'exactly one banner element', state.count);
      check(state.width > 200 && state.width <= 600, 'desktop banner is a narrow strip (<= 600px)', state.width);
      check(Math.abs(state.center - state.viewport / 2) <= 2, 'desktop banner is horizontally centered', state);
      check(state.bottom === '18px', 'desktop banner sits above the bottom edge, not over the nav', state.bottom);
      // The banner button opens the version dialog; the dialog's confirm is what
      // may activate the worker (the banner never activates directly).
      const opened = await page.evaluate(() => {
        window.msFetchServedSwVersion = async () => '2026-11-29.1';
        window.msActiveSwVersion = async () => '2026-11-29.0';
        window.msFetchApkManifest = async () => null;
        // A waiting worker here, so the dialog offers the confirm action and the
        // bounded "downloading" wait is skipped.
        window.__registration.waiting = { postMessage() {} };
        window.msUpdateWaitBudget = () => 0;
        const button = document.querySelector('.mobile-update-banner [data-ms-update]');
        if (!button) return { clicked: false };
        button.click();
        return { clicked: true };
      });
      await page.waitForTimeout(600);
      const dialog = await page.evaluate(() => ({
        maskShown: !document.getElementById('update-check-mask').classList.contains('hidden'),
        // msUpdateCheckAction is a top-level let: read it as a lexical binding.
        hasAction: typeof msUpdateCheckAction === 'function',
      }));
      check(opened.clicked && dialog.maskShown, 'clicking the banner opens the version dialog', opened);
      check(dialog.hasAction, 'the dialog (not the banner) owns the activation action', dialog);
      await context.close();
    }

    // 2. A waiting worker that predates the listener is still announced, and
    //    re-running init does not duplicate anything.
    {
      const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      const page = await context.newPage();
      await page.addInitScript(INIT_SCRIPT);
      await page.addInitScript('window.__updateAvailable = true;');
      await page.goto(base + PAGE, { waitUntil: 'domcontentloaded', timeout: 60000 });
      await page.waitForFunction('typeof window.msInitPwaUi === "function"', null, { timeout: 60000 });
      await page.waitForTimeout(200);
      let state = await bannerState(page);
      check(state.shown, 'a worker waiting at load time shows the banner without an event', state);
      await page.evaluate(() => { window.msInitPwaUi(); window.msInitPwaUi(); });
      state = await bannerState(page);
      check(state.count === 1, 're-running init keeps a single banner', state.count);
      await context.close();
    }

    // 3. No pending update -> no banner on a fresh page.
    {
      const { page, context } = await openPage(browser, base);
      const state = await bannerState(page);
      check(!state.shown, 'a fresh page with no update shows no banner', state);
      await context.close();
    }

    // 4. Dirty / saving / pending / unsynced each block the activation.
    for (const [label, script] of [
      ['dirty', '_formDirty = true;'],
      ['saving', 'serverSaveInFlight = true;'],
      ['pending', 'serverPendingSaveCount = 2;'],
      ['unsynced', 'serverUnsynced = true;'],
    ]) {
      const { page, context } = await openPage(browser, base);
      await page.evaluate(() => {
        window.__registration.waiting = { postMessage() {} };
        window.__updateResult = { ok: true };
        window.msFetchServedSwVersion = async () => '2026-11-29.1';
        window.msActiveSwVersion = async () => '2026-11-29.0';
        window.msFetchApkManifest = async () => null;
        window.__updateCalls.length = 0;
      });
      await page.evaluate(script);
      const state = await page.evaluate(() => ({
        reason: window.msUpdateDeferReason(),
        defer: window.msShouldDeferUpdate(),
      }));
      check(state.defer === true && state.reason !== '', label + ' is reported as a defer reason', state);
      await page.evaluate(async () => { await window.msCheckForUpdate(); window.msRunUpdateAction(); });
      await page.waitForTimeout(120);
      const after = await page.evaluate(() => ({
        calls: window.__updateCalls.length,
        toast: (document.getElementById('app-toast-root') || {}).textContent || '',
        banner: (document.querySelector('.mobile-update-banner') || {}).className || '',
        modalHidden: (document.getElementById('update-check-mask') || {}).className || '',
      }));
      check(after.calls === 0, label + ' blocks the worker activation', after);
      check(after.toast.indexOf('请先保存') >= 0, label + ' tells the user to save first', after.toast);
      check(after.banner.indexOf('show') >= 0, label + ' keeps the waiting banner visible', after.banner);
      check(after.modalHidden.indexOf('hidden') >= 0, label + ' closes the dialog without activating', after.modalHidden);
      await context.close();
    }

    // 5. A clean page activates, and never asks to bypass the guard.
    {
      const { page, context } = await openPage(browser, base);
      await page.evaluate(() => {
        _formDirty = false;
        serverSaveInFlight = false;
        serverPendingSaveCount = 0;
        serverUnsynced = false;
        window.__registration.waiting = { postMessage() {} };
        window.__updateResult = { ok: true };
        window.msFetchServedSwVersion = async () => '2026-11-29.1';
        window.msActiveSwVersion = async () => '2026-11-29.0';
        window.msFetchApkManifest = async () => null;
        window.__updateCalls.length = 0;
      });
      const clean = await page.evaluate(() => window.msShouldDeferUpdate());
      check(clean === false, 'a clean page may defer nothing', clean);
      await page.evaluate(async () => { await window.msCheckForUpdate(); window.msRunUpdateAction(); });
      await page.waitForTimeout(120);
      // Reading inside the page keeps the function-valued shouldDefer visible:
      // page.evaluate serialises its result to JSON, which drops functions.
      const call = await page.evaluate(() => {
        const options = window.__updateCalls[0] || null;
        return {
          count: window.__updateCalls.length,
          force: options ? options.force : null,
          hasForceKey: options ? Object.prototype.hasOwnProperty.call(options, 'force') : false,
          hasShouldDefer: !!(options && typeof options.shouldDefer === 'function'),
          deferValue: options && typeof options.shouldDefer === 'function' ? options.shouldDefer() : null,
          keys: options ? Object.keys(options) : [],
        };
      });
      check(call.count === 1, 'clean page asks the worker to activate once', call);
      check(call.hasForceKey === false && call.force !== true,
        'activation request never carries force: true', call);
      check(call.hasShouldDefer && call.deferValue === false,
        'activation request passes a live shouldDefer predicate', call);
      await context.close();
    }

    // 6. Manual check without a waiting worker: "downloading", no fake success.
    {
      const { page, context } = await openPage(browser, base);
      await page.evaluate(() => {
        window.__registration.waiting = null;
        window.msUpdateWaitBudget = () => 300;
        window.msFetchServedSwVersion = async () => '2026-11-29.1';
        window.msActiveSwVersion = async () => '2026-11-29.0';
        window.msFetchApkManifest = async () => null;
        window.__updateCalls.length = 0;
      });
      await page.evaluate(async () => { await window.msCheckForUpdate(); });
      const dialog = await page.evaluate(() => ({
        body: (document.getElementById('update-check-body') || {}).textContent || '',
        actionDisplay: (document.getElementById('update-check-action') || {}).style.display || '',
        action: typeof msUpdateCheckAction,
        calls: window.__updateCalls.length,
      }));
      check(dialog.body.indexOf('正在下载') >= 0, 'manual check says it is downloading, not done', dialog.body.slice(0, 200));
      check(dialog.body.indexOf('已是最新') < 0, 'manual check does not claim "up to date"', dialog.body.slice(0, 200));
      check(dialog.actionDisplay === 'none', 'no activation button before a worker waits', dialog.actionDisplay);
      check(dialog.calls === 0, 'no activation request without a waiting worker', dialog.calls);
      await context.close();
    }

    // 7. Phone viewport: the banner fits and does not overflow.
    {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const page = await context.newPage();
      await page.addInitScript(INIT_SCRIPT);
      await page.goto(base + PAGE, { waitUntil: 'domcontentloaded', timeout: 60000 });
      await page.waitForFunction('typeof window.msInitPwaUi === "function"', null, { timeout: 60000 });
      await page.evaluate(() => window.msShowUpdateBanner());
      const state = await bannerState(page);
      check(state.shown && state.display === 'flex', 'phone shows the banner', state);
      check(state.left >= 0 && state.right <= state.viewport + 0.5,
        'phone banner stays inside the viewport', state);
      const closed = await page.evaluate(() => {
        const button = document.querySelector('.mobile-update-banner [data-ms-update-close]');
        if (!button) return { found: false };
        button.click();
        const banner = document.querySelector('.mobile-update-banner');
        return { found: true, shown: banner.classList.contains('show') };
      });
      check(closed.found && !closed.shown, 'closing the banner hides it', closed);
      const manual = await page.evaluate(() => typeof window.msCheckForUpdate === 'function');
      check(manual, 'manual update check stays available after closing', manual);

      // The dialog itself must be reachable on a phone. `.header` is hidden by the
      // mobile layout, so a dialog parented there renders with a 0x0 rect.
      const headerState = await page.evaluate(() => ({
        mobile: document.body.classList.contains('mobile-mode'),
        header: getComputedStyle(document.querySelector('.header')).display,
        parent: (document.getElementById('update-check-mask') || {}).parentElement
          ? document.getElementById('update-check-mask').parentElement.tagName
          : '',
      }));
      check(headerState.mobile === true && headerState.header === 'none',
        'phone keeps the desktop header hidden (the dialog must not rely on it)', headerState);
      check(headerState.parent === 'BODY', 'the update dialog is a body-level node, not inside .header', headerState.parent);

      await page.evaluate(() => {
        window.__registration.waiting = { postMessage() {} };
        window.msFetchServedSwVersion = async () => '2026-11-29.2';
        window.msActiveSwVersion = async () => '2026-11-29.1';
        window.msFetchApkManifest = async () => null;
        window.msUpdateWaitBudget = () => 0;
        window.__updateResult = { ok: false, reason: 'deferred' };
        window.__updateCalls.length = 0;
      });
      await page.evaluate(() => {
        const banner = document.querySelector('.mobile-update-banner');
        banner.classList.add('show');
        banner.querySelector('[data-ms-update]').click();
      });
      await page.waitForFunction(
        () => !document.getElementById('update-check-mask').classList.contains('hidden'),
        null, { timeout: 5000 });
      const dialog = await page.evaluate(() => {
        const mask = document.getElementById('update-check-mask');
        const rect = mask.getBoundingClientRect();
        const action = document.getElementById('update-check-action');
        const actionRect = action.getBoundingClientRect();
        return {
          display: getComputedStyle(mask).display,
          width: rect.width,
          height: rect.height,
          actionDisplay: getComputedStyle(action).display,
          actionWidth: actionRect.width,
          actionHeight: actionRect.height,
          actionLabel: action.textContent,
          viewport: { width: window.innerWidth, height: window.innerHeight },
        };
      });
      check(dialog.display === 'flex' && dialog.width > 0 && dialog.height > 0,
        'phone dialog opened from the banner has a non-zero box', dialog);
      check(dialog.width <= dialog.viewport.width + 0.5 && dialog.height <= dialog.viewport.height + 0.5,
        'phone dialog fits inside the viewport', dialog);
      check(dialog.actionDisplay !== 'none' && dialog.actionWidth > 0 && dialog.actionHeight > 0,
        'the "立即更新" action is visible and clickable on a phone', dialog);

      // Same unsaved-work guard on the phone: click the real action button.
      await page.evaluate(() => { _formDirty = true; });
      await page.evaluate(() => document.getElementById('update-check-action').click());
      await page.waitForTimeout(150);
      const phoneBlocked = await page.evaluate(() => ({
        calls: window.__updateCalls.length,
        toast: (document.getElementById('app-toast-root') || {}).textContent || '',
        banner: (document.querySelector('.mobile-update-banner') || {}).className || '',
        mask: (document.getElementById('update-check-mask') || {}).className || '',
      }));
      check(phoneBlocked.calls === 0, 'phone dirty form blocks activation', phoneBlocked);
      check(phoneBlocked.toast.indexOf('请先保存') >= 0, 'phone tells the user to save first', phoneBlocked.toast);
      check(phoneBlocked.banner.indexOf('show') >= 0, 'phone keeps the waiting banner after blocking', phoneBlocked.banner);

      // Clean again, and the same dialog activates without bypassing the guard.
      await page.evaluate(() => {
        _formDirty = false;
        serverSaveInFlight = false;
        serverPendingSaveCount = 0;
        serverUnsynced = false;
        window.__updateResult = { ok: true };
        window.__updateCalls.length = 0;
        document.querySelector('.mobile-update-banner [data-ms-update]').click();
      });
      await page.waitForFunction(
        () => !document.getElementById('update-check-mask').classList.contains('hidden'),
        null, { timeout: 5000 });
      await page.evaluate(() => document.getElementById('update-check-action').click());
      await page.waitForTimeout(150);
      const phoneAllowed = await page.evaluate(() => {
        const options = window.__updateCalls[0] || null;
        return {
          count: window.__updateCalls.length,
          hasForceKey: options ? Object.prototype.hasOwnProperty.call(options, 'force') : false,
          hasShouldDefer: !!(options && typeof options.shouldDefer === 'function'),
          deferValue: options && typeof options.shouldDefer === 'function' ? options.shouldDefer() : null,
        };
      });
      check(phoneAllowed.count === 1, 'phone clean state activates once', phoneAllowed);
      check(phoneAllowed.hasForceKey === false, 'phone activation request has no force flag', phoneAllowed);
      check(phoneAllowed.hasShouldDefer && phoneAllowed.deferValue === false,
        'phone activation request keeps the live defer predicate', phoneAllowed);
      await context.close();
    }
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
