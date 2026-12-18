/**
 * Mobile responsive shell regression test (real Chromium, real server).
 *
 * Why this test exists
 * --------------------
 * The phone UI is one 36k-line HTML file. A previous pass shipped the CSS and
 * the DOM for the native-style shell but left the behaviour block empty, so
 * every bottom-nav item, the back button, the fridge picker and the hole list
 * threw ReferenceError at runtime. Static inspection did not catch it because
 * the markup looked complete. This test drives the real page at phone size and
 * asserts the shell actually works, then flips to desktop width and asserts
 * nothing leaked.
 *
 * It starts its own Freezer server on a loopback port with a throwaway dataRoot
 * and seeds one fridge + one 8x12 box through the real API. It never touches the
 * developer's running instance or data.
 *
 * Usage:
 *   node tests/test_mobile_android_layout.cjs
 *   FREEZER_TEST_BASE_URL=http://127.0.0.1:8399 node tests/test_mobile_android_layout.cjs
 *
 * Skips (exit 0) when Chromium or Python 3.10+ is unavailable.
 */
'use strict';

const { spawn, spawnSync } = require('node:child_process');
const fs = require('node:fs');
const http = require('node:http');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..');
const SITE = process.env.FREEZER_TEST_SITE
  ? path.resolve(ROOT, process.env.FREEZER_TEST_SITE)
  : path.join(ROOT, 'deploy-package');
const SHOTS = path.join(ROOT, '.tmp-mobile-test', 'shots');
const failures = [];
const consoleErrors = [];

function check(condition, message) {
  if (condition) console.log('OK   ' + message);
  else { failures.push(message); console.log('FAIL ' + message); }
}

function skip(reason) {
  console.log('SKIP mobile layout test: ' + reason);
  process.exit(0);
}

function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const port = server.address().port;
      server.close(() => resolve(port));
    });
  });
}

function sleep(ms) { return new Promise(resolve => setTimeout(resolve, ms)); }

function findChromium() {
  const candidates = [];
  if (process.env.CHROME_PATH) candidates.push(process.env.CHROME_PATH);
  const cache = path.join(os.homedir(), 'AppData', 'Local', 'ms-playwright');
  if (fs.existsSync(cache)) {
    fs.readdirSync(cache)
      .filter(name => name.startsWith('chromium-') && !name.includes('headless'))
      .sort()
      .reverse()
      .forEach(name => {
        candidates.push(path.join(cache, name, 'chrome-win64', 'chrome.exe'));
        candidates.push(path.join(cache, name, 'chrome-win', 'chrome.exe'));
        candidates.push(path.join(cache, name, 'chrome-linux', 'chrome'));
      });
  }
  candidates.push('C:/Program Files/Google/Chrome/Application/chrome.exe');
  candidates.push('C:/Program Files (x86)/Google/Chrome/Application/chrome.exe');
  candidates.push('/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser');
  return candidates.find(candidate => candidate && fs.existsSync(candidate)) || null;
}

function findPython() {
  const candidates = [process.env.PYTHON, 'python', 'python3', 'py'].filter(Boolean);
  for (const candidate of candidates) {
    const probe = spawnSync(candidate, ['-c', 'import sys; sys.exit(sys.version_info < (3, 10))'], { encoding: 'utf8' });
    if (probe.status === 0) return candidate;
  }
  return null;
}

async function startServer() {
  if (process.env.FREEZER_TEST_BASE_URL) {
    return { base: process.env.FREEZER_TEST_BASE_URL.replace(/\/$/, ''), stop: () => {} };
  }
  const python = findPython();
  if (!python) skip('no Python 3.10+ available');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'freezer-mobile-'));
  const data = path.join(dir, 'data');
  fs.mkdirSync(data, { recursive: true });
  fs.writeFileSync(path.join(data, 'users.json'), JSON.stringify({
    tokenTtlHours: 24,
    users: [{
      username: 'admin',
      passwordSha256: 'f7a03f48c0e2aa2d5e55ca186c20032ddbf53b7f5f93fce387d65c3f83433e8d',
      displayName: 'Freezer Admin',
      role: 'admin'
    }]
  }, null, 2));
  const port = await freePort();
  const config = path.join(dir, 'server_config.json');
  fs.writeFileSync(config, JSON.stringify({
    dataRoot: data,
    listenHost: '127.0.0.1',
    listenPort: port,
    tokenTtlHours: 24,
    usersFile: path.join(data, 'users.json'),
    logLevel: 'WARNING'
  }, null, 2));
  const child = spawn(python, [
    'freezer_web_server.py', '--server-config', config,
    '--html', 'freezer-mobile.html', '--port', String(port), '--log-level', 'WARNING'
  ], { cwd: SITE, stdio: ['ignore', 'pipe', 'pipe'] });
  child.stdout.on('data', () => {});
  child.stderr.on('data', () => {});
  const base = 'http://127.0.0.1:' + port;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    try {
      const res = await fetch(base + '/freezer-mobile.html');
      if (res.ok) return { base, stop: () => child.kill() };
    } catch (err) { /* not ready yet */ }
    await sleep(150);
  }
  child.kill();
  throw new Error('Freezer test server did not start');
}

async function seed(base) {
  const login = await fetch(base + '/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'test-admin-password' })
  }).then(res => res.json());
  if (!login.ok || !login.token) throw new Error('seed login failed: ' + JSON.stringify(login));
  const save = await fetch(base + '/api/state/save', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + login.token },
    body: JSON.stringify({
      folders: {
        f1: { name: '测试冰箱', parentId: null, displayType: 'fridge', fridgeSpec: 'm80', tierCount: 4, sortOrder: 1, visibility: 'public' },
        f2: { name: '备用冰箱', parentId: null, displayType: 'fridge', fridgeSpec: 'lowtemp', tierCount: 3, fridgeTemperature: -20, sortOrder: 2, visibility: 'public' }
      },
      boxes: {
        b1: {
          name: '测试盒 A', rows: 8, cols: 12, folderId: 'f1', sortOrder: 1, visibility: 'public',
          vials: {
            '1-1': { name: 'HEK293T', type: 'cell', p: 'P3' },
            '2-3': { name: 'Hela', type: 'cell', p: 'P5' },
            '3-3': {
              name: 'pUC19', type: 'plasmid', concentration: '120', endotoxinFree: '<0.1',
              customFieldXYZ: 'keep-me',
              attachments: [{
                path: 'attachments/b1/3-3/manual.pdf',
                name: 'manual.pdf', size: 1024,
                mimeType: 'application/pdf', uploadedAt: '2026-11-25T00:00:00Z'
              }]
            }
          }
        }
      },
      vialUpdatedAt: {}, cellChangeLogs: [], backupLogs: [], limit: 300
    })
  }).then(res => res.json());
  if (!save.ok) throw new Error('seed save failed: ' + JSON.stringify(save));
}

/* --------------------------------------------------------------- CDP client */

class CDP {
  constructor(url) {
    this.url = url;
    this.nextId = 1;
    this.pending = new Map();
    this.handlers = new Map();
  }
  connect() {
    return new Promise((resolve, reject) => {
      this.ws = new WebSocket(this.url);
      this.ws.addEventListener('open', () => resolve());
      this.ws.addEventListener('error', event => reject(new Error('CDP socket error: ' + event.message)));
      this.ws.addEventListener('message', event => {
        const message = JSON.parse(String(event.data));
        if (message.id && this.pending.has(message.id)) {
          const { resolve: done, reject: fail } = this.pending.get(message.id);
          this.pending.delete(message.id);
          if (message.error) fail(new Error(message.error.message));
          else done(message.result);
          return;
        }
        if (message.method && this.handlers.has(message.method)) {
          this.handlers.get(message.method).forEach(handler => handler(message.params));
        }
      });
    });
  }
  send(method, params = {}) {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
  on(method, handler) {
    if (!this.handlers.has(method)) this.handlers.set(method, []);
    this.handlers.get(method).push(handler);
  }
  async eval(expression, awaitPromise = false) {
    const result = await this.send('Runtime.evaluate', {
      expression: '(' + expression + ')',
      returnByValue: true,
      awaitPromise,
      userGesture: true
    });
    if (result.exceptionDetails) {
      throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
    }
    return result.result ? result.result.value : undefined;
  }
  async run(code) {
    const result = await this.send('Runtime.evaluate', {
      expression: '(function(){' + code + '})()',
      returnByValue: true,
      awaitPromise: false,
      userGesture: true
    });
    if (result.exceptionDetails) {
      throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
    }
    return result.result ? result.result.value : undefined;
  }
  async waitFor(expression, timeout = 12000, interval = 150) {
    const started = Date.now();
    while (Date.now() - started < timeout) {
      try { if (await this.eval(expression)) return true; } catch (err) { /* page may be navigating */ }
      await sleep(interval);
    }
    return false;
  }
  screenshot(file) {
    return this.send('Page.captureScreenshot', { format: 'png' }).then(result => {
      fs.mkdirSync(path.dirname(file), { recursive: true });
      fs.writeFileSync(file, Buffer.from(result.data, 'base64'));
    });
  }
}

function httpJson(url) {
  return new Promise((resolve, reject) => {
    http.get(url, res => {
      let body = '';
      res.on('data', chunk => { body += chunk; });
      res.on('end', () => { try { resolve(JSON.parse(body)); } catch (err) { reject(err); } });
    }).on('error', reject);
  });
}

async function launchChromium(executablePath) {
  const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'freezer-mobile-chrome-'));
  const port = await freePort();
  const child = spawn(executablePath, [
    '--headless=new',
    '--remote-debugging-port=' + port,
    '--user-data-dir=' + profile,
    '--no-first-run',
    '--no-default-browser-check',
    '--disable-gpu',
    '--hide-scrollbars',
    '--disable-features=Translate,MediaRouter',
    'about:blank'
  ], { stdio: 'ignore' });
  const base = 'http://127.0.0.1:' + port;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    try {
      const list = await httpJson(base + '/json/list');
      const page = list.find(item => item.type === 'page');
      if (page && page.webSocketDebuggerUrl) return { child, wsUrl: page.webSocketDebuggerUrl, base };
    } catch (err) { /* not ready */ }
    await sleep(150);
  }
  child.kill();
  throw new Error('Chromium DevTools endpoint did not start');
}

/* --------------------------------------------------------------------- main */

(async () => {
  const executablePath = findChromium();
  if (!executablePath) skip('no Chromium found');
  let serverHandle = null;
  let chrome = null;
  try {
    serverHandle = await startServer();
    await seed(serverHandle.base);
    try {
      chrome = await launchChromium(executablePath);
    } catch (err) {
      if (serverHandle && serverHandle.stop) serverHandle.stop();
      skip('Chromium did not start: ' + (err && err.message ? err.message : String(err)));
    }
    const cdp = new CDP(chrome.wsUrl);
    await cdp.connect();
    await cdp.send('Page.enable');
    await cdp.send('Runtime.enable');
    await cdp.send('Log.enable');
    cdp.on('Runtime.consoleAPICalled', params => {
      if (params.type === 'error') consoleErrors.push(params.args.map(arg => arg.value || arg.description || '').join(' '));
    });
    cdp.on('Runtime.exceptionThrown', params => {
      consoleErrors.push(params.exceptionDetails?.exception?.description || params.exceptionDetails?.text || 'exception');
    });

    const mobile = { width: 390, height: 844, deviceScaleFactor: 2, mobile: true };
    await cdp.send('Emulation.setDeviceMetricsOverride', mobile);
    await cdp.send('Emulation.setTouchEmulationEnabled', { enabled: true, maxTouchPoints: 5 });
    await cdp.send('Page.navigate', { url: serverHandle.base + '/freezer-mobile.html' });
    await cdp.waitFor('document.readyState === "complete"');
    await cdp.waitFor('!!document.getElementById("server-login-username")');
    await cdp.waitFor('document.body.classList.contains("mobile-mode")', 8000);

    /* ---- login page is in mobile mode before any session exists ------ */
    check(await cdp.eval('document.body.classList.contains("mobile-mode")'), 'phone width applies body.mobile-mode on the login page');
    check(await cdp.eval('getComputedStyle(document.getElementById("mobile-appbar")).display === "none"'), 'app bar is hidden while the login card is shown');
    await cdp.screenshot(path.join(SHOTS, '01-login-390.png'));

    await cdp.run(`
      document.getElementById('server-login-username').value = 'admin';
      document.getElementById('server-login-password').value = 'admin123';
      submitServerLogin();
          `);
    const loggedIn = await cdp.waitFor('!document.body.classList.contains("mobile-login") && !!window.currentBoxId || !!document.querySelector("#fridge-context-view:not(.hidden)")', 20000);
    check(loggedIn, 'login succeeds and leaves the login state');
    await cdp.waitFor('document.body.classList.contains("mobile-mode")');
    await cdp.waitFor('!!document.querySelector(".mobile-bottom-nav .nav-item.active")');
    await sleep(600);

    /* ---- A2 fridge workbench ---------------------------------------- */
    check(await cdp.eval('getComputedStyle(document.querySelector(".mobile-appbar")).display !== "none"'), 'app bar is visible after login');
    check(await cdp.eval('getComputedStyle(document.querySelector(".header")).display === "none"'), 'desktop header is hidden at phone width');
    check(await cdp.eval('document.getElementById("mobile-appbar-title").textContent.trim() === "测试冰箱"'), 'app bar shows the active fridge name');
    check(await cdp.eval('document.getElementById("mobile-appbar-subtitle").textContent.indexOf("超低温冰箱") >= 0'), 'app bar subtitle shows fridge type');
    check(await cdp.eval('!document.getElementById("fridge-context-view").classList.contains("hidden")'), 'login lands on the fridge workbench, not an empty grid');
    check(await cdp.eval(`(() => { const el = document.getElementById('mobile-fridge-summary'); return !!el && getComputedStyle(el).display !== 'none' && el.textContent.indexOf('1') >= 0; })()`), 'fridge summary card renders container/sample counts');
    check(await cdp.eval('document.documentElement.scrollWidth <= window.innerWidth + 1'), 'no horizontal overflow at 390x844');
    check(await cdp.eval('document.body.classList.contains("mobile-fridge-root")'), 'fridge root marks the overlay title as redundant');
    check(await cdp.eval('getComputedStyle(document.getElementById("fridge-overlay-title")).display === "none"'), 'fridge root hides the duplicated path title');
    await cdp.screenshot(path.join(SHOTS, '02-fridge-390.png'));

    /* ---- fridge picker (two fridges in the seed) --------------------- */
    check(await cdp.eval('getComputedStyle(document.getElementById("mobile-appbar-switch")).display !== "none"'), 'switch-fridge button appears when more than one fridge is visible');
    await cdp.run('openMobileFridgePicker();');
    await cdp.waitFor('document.querySelectorAll("#mobile-fridge-picker-list [data-ms-fridge]").length >= 2');
    check(await cdp.eval('document.querySelectorAll("#mobile-fridge-picker-list [data-ms-fridge]").length >= 2'), 'fridge picker lists the available fridges');
    check(await cdp.eval('document.getElementById("mobile-fridge-picker-list").textContent.indexOf("备用冰箱") >= 0'), 'fridge picker includes the second seeded fridge');
    await cdp.run('selectMobileFridge("f2");');
    await sleep(400);
    check(await cdp.eval('document.getElementById("mobile-appbar-title").textContent.trim() === "备用冰箱"'), 'selecting a fridge switches the workbench');
    await cdp.run('selectMobileFridge("f1");');
    await sleep(300);

    /* ---- fridge swipe + display preferences -------------------------- */
    await cdp.run('selectMobileFridge("f1"); ');
    await sleep(400);
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: 320, y: 430 }] });
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x: 150, y: 430 }] });
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await sleep(500);
    check(await cdp.eval('document.getElementById("mobile-appbar-title").textContent.trim() === "备用冰箱"'), 'horizontal swipe switches to the next fridge');
    await cdp.run('selectMobileFridge("f1"); ');
    await sleep(300);

    await cdp.run('msSetTheme("notion", "system"); ');
    check(await cdp.eval('document.documentElement.getAttribute("data-theme") === "notion-" + (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light")'), 'theme can follow the system scheme');
    await cdp.run('msSavePrefs({ reducedTransparency: true, wideMargins: true }); msApplyDisplayPrefs(); ');
    check(await cdp.eval('document.body.classList.contains("mobile-reduced-transparency") && document.body.classList.contains("mobile-wide-margins")'), 'display preferences toggle their body classes');
    await cdp.run('msSavePrefs({ reducedTransparency: false, wideMargins: false, themeMode: "light" }); msApplyDisplayPrefs(); msSetTheme("notion", "light"); ');

    /* ---- account page ------------------------------------------------ */
    await cdp.run('openMobileWorkspace("account"); ');
    await cdp.waitFor('!document.getElementById("mobile-account-view").classList.contains("hidden")');
    check(await cdp.eval('document.getElementById("mobile-account-content").textContent.indexOf("同步状态") >= 0'), 'account page renders the sync status card');
    check(await cdp.eval('document.getElementById("mobile-account-content").textContent.indexOf("退出登录") >= 0'), 'account page renders logout');
    await cdp.screenshot(path.join(SHOTS, '03-account-390.png'));
    await cdp.run('mobileNavigateBack(); ');
    check(await cdp.eval('document.getElementById("mobile-account-view").classList.contains("hidden")'), 'back closes the account page');

    /* ---- search ------------------------------------------------------ */
    await cdp.run('openMobileWorkspace("search"); ');
    await cdp.waitFor('!document.getElementById("mobile-search-mask").classList.contains("hidden")');
    check(await cdp.waitFor('document.activeElement === document.getElementById("mobile-search-input")', 3000), 'search input receives focus');
    await cdp.run(`
      const input = document.getElementById('mobile-search-input');
      input.value = 'HEK';
      input.dispatchEvent(new Event('input', { bubbles: true }));
          `);
    await cdp.waitFor('document.getElementById("mobile-search-results").textContent.indexOf("HEK293T") >= 0', 5000);
    check(await cdp.eval('document.getElementById("mobile-search-results").textContent.indexOf("HEK293T") >= 0'), 'search returns the cached sample after debounce');
    await cdp.screenshot(path.join(SHOTS, '04-search-390.png'));
    await cdp.run('jumpFromMobileSearch("b1", "1-1"); ');
    await cdp.waitFor('document.getElementById("mobile-appbar-title").textContent.trim() === "测试盒 A"', 8000);
    check(await cdp.eval('document.getElementById("mobile-appbar-title").textContent.trim() === "测试盒 A"'), 'search result opens the container view');
    check(await cdp.eval('document.getElementById("mobile-appbar-subtitle").textContent.indexOf("8 × 12") >= 0'), 'container subtitle shows rows x cols');
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: 386, y: 420 }] });
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x: 320, y: 420 }] });
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await sleep(400);
    check(await cdp.eval('document.getElementById("mobile-positions-panel").classList.contains("open")'), 'right-edge swipe opens the hole list like the native screen');
    await cdp.run('closeMobilePositions(); ');
    check(await cdp.eval('parseFloat(document.querySelector("#mobile-appbar-progress span").style.width) > 0'), 'container occupancy drives the app bar progress');
    await sleep(600);
    const navState = JSON.parse(await cdp.eval('JSON.stringify(Array.from(document.querySelectorAll("#mobile-bottom-nav .nav-item")).map(el => { const r = el.getBoundingClientRect(); return { label: el.textContent.trim(), w: Math.round(r.width), h: Math.round(r.height), opacity: getComputedStyle(el).opacity, display: getComputedStyle(el).display }; }))'));
    check(await cdp.eval('getComputedStyle(document.getElementById("mobile-bottom-nav")).display === "none"'), 'container hides the bottom nav like the native box screen');
    await cdp.screenshot(path.join(SHOTS, '05-container-390.png'));

    /* ---- hole list --------------------------------------------------- */
    await cdp.run('openMobilePositions(); ');
    await cdp.waitFor('document.querySelectorAll("#mobile-positions-list .mobile-position-row").length > 0');
    check(await cdp.eval('document.querySelectorAll("#mobile-positions-list .mobile-position-row").length === 96'), 'hole list renders all 96 positions');
    await cdp.run('setMobilePositionFilter("occupied"); ');
    check(await cdp.eval('document.querySelectorAll("#mobile-positions-list .mobile-position-row").length === 3'), 'occupied filter shows the 3 used holes');
    await cdp.screenshot(path.join(SHOTS, '06-positions-390.png'));
    await cdp.run('setMobilePositionFilter("all"); closeMobilePositions(); ');

    /* ---- data integrity: attachments and unknown fields -------------- */
    // Bring the applied server view up to date before the direct edit; the
    // watcher can mark it stale during this long probe, and saveBatch() would
    // then refresh the old base underneath the edited record. The real UI also
    // requires a current applied view before a write.
    await cdp.eval('ensureAppliedBeforeSave()');
    await sleep(400);
    await cdp.run('openBoxInGrid("b1", { selectPos: "3-3" }); ');
    await sleep(400);
    check(await cdp.eval('!!db.boxes.b1.vials["3-3"] && Array.isArray(db.boxes.b1.vials["3-3"].attachments) && db.boxes.b1.vials["3-3"].attachments.length === 1'), 'seed keeps the attachment list in the client model');
    await cdp.run('openBoxInGrid("b1", { selectPos: "3-3" }); showCellActionSheet("3-3"); ');
    check(await cdp.eval('document.getElementById("cell-sheet-title").textContent.indexOf("附件 1") >= 0'), 'cell sheet reports the attachment count');
    // Use the real sheet -> edit-panel entry; it also re-selects 3-3 and loads
    // the existing record into the form. The old direct closeCellActionSheet()
    // left the previous selection/form in place.
    await cdp.run('cellSheetEdit(); ');
    await sleep(250);

    await cdp.run(`
      document.getElementById('cell-name').value = 'pUC19-edited';
      document.getElementById('cell-name').dispatchEvent(new Event('input', { bubbles: true }));
      saveBatch();
    `);
    await sleep(900);
    check(await cdp.eval('db.boxes.b1.vials["3-3"].name === "pUC19-edited"'), 'editing the name updates the record');
    check(await cdp.eval('Array.isArray(db.boxes.b1.vials["3-3"].attachments) && db.boxes.b1.vials["3-3"].attachments.length === 1'), 'editing a sample preserves its attachments');
    check(await cdp.eval('db.boxes.b1.vials["3-3"].customFieldXYZ === "keep-me"'), 'editing a sample preserves unknown fields');
    check(await cdp.eval('db.boxes.b1.vials["3-3"].endotoxinFree === "<0.1"'), 'editing a name does not blank a field the form cannot represent');

    await cdp.run(`
      window.__origConfirm = window.confirm;
      window.confirm = () => false;
      openBoxInGrid('b1', { selectPos: '3-3' });
      showCellActionSheet('3-3');
      cellSheetClear();
    `);
    await sleep(300);
    check(await cdp.eval('db.boxes.b1.vials["3-3"] && db.boxes.b1.vials["3-3"].attachments.length === 1'), 'declining the clear confirmation keeps the attachment');
    await cdp.run('window.confirm = window.__origConfirm; closeCellActionSheet(); ');

    /* ---- draft autosave while typing --------------------------------- */
    await cdp.run('openBoxInGrid("b1", { selectPos: "2-3" }); openMobileEditPanel("草稿测试"); ');
    await cdp.run(`
      const input = document.getElementById('cell-name');
      input.value = 'Hela-draft';
      input.dispatchEvent(new Event('input', { bubbles: true }));
    `);
    await sleep(1300);
    const draftState = await cdp.eval('(async () => { const r = await FreezerOfflineStore.listDrafts({ username: "admin" }, { boxId: "b1" }); return JSON.stringify({ ok: r.ok, positions: (r.drafts || []).map(d => d.pos) }); })()', true);
    check(draftState.indexOf('"2-3"') >= 0, 'typing autosaves a local draft');
    await cdp.run('(async () => { await FreezerOfflineStore.deleteDraft({ username: "admin" }, { boxId: "b1", pos: "2-3" }); })()', true);
    await cdp.run('closeMobileEditPanel(); ');

    /* ---- local read-only mode ---------------------------------------- */
    await cdp.run('msSetLocalReadOnly(true); ');
    check(await cdp.eval('isLocalReadOnly() === true'), 'read-only preference persists locally');
    check(await cdp.eval('requireServerOnlineForMutation() === false'), 'read-only mode blocks mutations');
    await cdp.run('closeActionMessageModal(); msSetLocalReadOnly(false); ');

    /* ---- layout: bottom zoom bar + full-screen editor ---------------- */
    const zoomPlacement = JSON.parse(await cdp.eval('JSON.stringify((() => { const bar = document.getElementById("grid-zoom-controls").getBoundingClientRect(); const view = document.querySelector("#grid-view > .view"); return { barBottom: Math.round(bar.bottom), barTop: Math.round(bar.top), width: Math.round(bar.width), vh: window.innerHeight, marginBottom: parseInt(getComputedStyle(view).marginBottom, 10) }; })())'));
    check(zoomPlacement.width > 300, 'ruler dial spans the phone width');
    check(zoomPlacement.barBottom <= zoomPlacement.vh - 2, 'ruler dial sits on the bottom safe area');
    check(zoomPlacement.barTop > zoomPlacement.vh - 140, 'ruler dial keeps the native bottom-strip height');
    check(zoomPlacement.marginBottom >= 100, 'map card reserves space for the ruler dial');
    check(await cdp.eval('document.getElementById("mobile-appbar-count").textContent.indexOf("/96") >= 0'), 'container header shows used / capacity');

    await cdp.run('focusMobilePosition("1-1"); closeCellActionSheet(); openMobileEditPanel("测试编辑"); ');
    await sleep(400);
    const editor = JSON.parse(await cdp.eval('JSON.stringify((() => { const el = document.querySelector("#grid-view .panel.mobile-panel-open"); const r = el.getBoundingClientRect(); const save = document.getElementById("btn-save").getBoundingClientRect(); return { top: Math.round(r.top), height: Math.round(r.height), vh: window.innerHeight, saveBottom: Math.round(save.bottom), saveVisible: save.width > 0 && save.height > 0 }; })())'));
    check(editor.top <= 1, 'sample editor starts at the top of the screen');
    check(editor.height >= editor.vh - 2, 'sample editor fills the viewport height');
    check(editor.saveVisible && editor.saveBottom <= editor.vh, 'save button stays inside the viewport');
    await cdp.screenshot(path.join(SHOTS, '07-editor-390.png'));
    await cdp.run('closeMobileEditPanel(); ');

    /* ---- back stack: container -> fridge ----------------------------- */
    await cdp.run('mobileNavigateBack(); ');
    await sleep(400);
    check(await cdp.eval('!document.getElementById("fridge-context-view").classList.contains("hidden")'), 'back from a container returns to the fridge, not out of the app');

    /* ---- tree drawer ------------------------------------------------- */
    await cdp.run('openMobileWorkspace("tree"); ');
    check(await cdp.eval('document.body.classList.contains("mobile-nav-open")'), 'file-tree drawer opens from the bottom nav');
    await sleep(450);
    await cdp.screenshot(path.join(SHOTS, '11-tree-390.png'));
    await cdp.run('closeMobileSidebar(); ');

    /* ---- landscape phone --------------------------------------------- */
    await cdp.send('Emulation.setDeviceMetricsOverride', { width: 844, height: 390, deviceScaleFactor: 2, mobile: true });
    await sleep(500);
    check(await cdp.eval('document.body.classList.contains("mobile-mode")'), 'landscape 844x390 keeps mobile mode');
    check(await cdp.eval('document.documentElement.scrollWidth <= window.innerWidth + 1'), 'no horizontal overflow at 844x390');
    check(await cdp.eval('getComputedStyle(document.getElementById("mobile-fridge-summary")).display === "none"'), 'landscape hides the fridge summary to free height');
    await cdp.screenshot(path.join(SHOTS, '08-landscape-844.png'));

    /* ---- tablet portrait keeps the desktop workspace ---------------- */
    for (const [width, height] of [[768, 1024], [834, 1194]]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 2, mobile: true });
      await cdp.waitFor('!document.body.classList.contains("mobile-mode")');
      check(await cdp.eval('getComputedStyle(document.querySelector(".header")).display !== "none"'), `tablet ${width} keeps the desktop toolbar`);
      check(await cdp.eval('getComputedStyle(document.querySelector(".mobile-bottom-nav")).display === "none"'), `tablet ${width} hides the compact bottom bar`);
      await cdp.run('document.getElementById("mobile-nav-btn").click(); ');
      check(await cdp.eval('document.body.classList.contains("mobile-nav-open")'), `tablet ${width} can open the directory drawer`);
      await cdp.run('closeMobileSidebar(); ');
    }
    for (const [width, height] of [[1024, 768], [1194, 834]]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 2, mobile: true });
      check(await cdp.eval('!document.body.classList.contains("mobile-mode") && location.pathname === "/freezer-web.html"'),
        `tablet landscape ${width} stays on the desktop entry`);
      check(await cdp.eval('document.documentElement.scrollWidth <= window.innerWidth + 1'),
        `no horizontal overflow at ${width}x${height}`);
    }
    check(await cdp.eval(`(() => {
      Object.defineProperty(navigator, 'standalone', { value: true, configurable: true });
      msInitPwaUi();
      msShowUpdateBanner();
      const banner = document.getElementById('mobile-update-banner');
      const visible = getComputedStyle(banner).display !== 'none';
      banner.classList.remove('show');
      document.body.classList.remove('pwa-standalone');
      delete navigator.standalone;
      return visible;
    })()`), 'an installed tablet workspace can show the PWA update control');

    /* ---- desktop must be untouched ----------------------------------- */
    await cdp.send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false });
    await cdp.send('Emulation.setTouchEmulationEnabled', { enabled: false });
    await sleep(600);
    check(await cdp.eval('!document.body.classList.contains("mobile-mode")'), 'desktop width removes mobile-mode');
    check(await cdp.eval('getComputedStyle(document.querySelector(".header")).display !== "none"'), 'desktop header is visible again');
    check(await cdp.eval('getComputedStyle(document.querySelector(".mobile-appbar")).display === "none"'), 'app bar is hidden on desktop');
    check(await cdp.eval('document.getElementById("mobile-account-view").classList.contains("hidden")'), 'desktop width closes the mobile account page');
    check(await cdp.eval('document.documentElement.scrollWidth <= window.innerWidth + 1'), 'no horizontal overflow at 1440x900');
    await cdp.screenshot(path.join(SHOTS, '09-desktop-1440.png'));
    // The workspace intentionally warms the local Excel runtime in the
    // background (freezer-web.html: "Warm the XLSX runtime in the background"),
    // so "XLSX is undefined" is no longer the contract. Keep the real intent:
    // one lazy entry point and never more than one runtime script.
    check(await cdp.eval('typeof getWorkspaceExcel === "function"'), 'workspace exposes the lazy Excel entry');
    check(await cdp.eval('document.querySelectorAll(\'script[src$="/xlsx.full.min.js"]\').length <= 1'),
      'opening the workspace keeps a single Excel runtime script');
    check(await cdp.eval('Promise.all([getWorkspaceExcel(), getWorkspaceExcel()]).then(([a,b]) => !!a && a === b && document.querySelectorAll(\'script[src$="/xlsx.full.min.js"]\').length === 1)'),
      'concurrent Excel operations share the locally loaded runtime');

    /* ---- offline read-only ------------------------------------------- */
    await cdp.send('Emulation.setDeviceMetricsOverride', mobile);
    await cdp.send('Emulation.setTouchEmulationEnabled', { enabled: true, maxTouchPoints: 5 });
    await sleep(500);
    await cdp.waitFor('!!(window.FreezerOfflineStore && FreezerOfflineStore.isSupported && FreezerOfflineStore.isSupported())', 5000);
    await cdp.run('enterMobileOfflineReadOnly();');
    const offlineReady = await cdp.waitFor('document.body.classList.contains("mobile-offline-readonly")', 8000);
    check(offlineReady, 'offline read-only mode enters from the cached snapshot');
    check(await cdp.eval('typeof isPwaOfflineReadOnly === "function" && isPwaOfflineReadOnly() === true'), 'isPwaOfflineReadOnly() reports the read-only state');
    check(await cdp.eval('document.getElementById("mobile-readonly-text").textContent.indexOf("离线只读") >= 0'), 'read-only banner states the snapshot time');
    check(await cdp.eval('requireServerOnlineForMutation() === false'), 'writes are blocked while offline read-only');
    check(await cdp.eval('!!document.getElementById("fridge-context-view") && !document.getElementById("fridge-context-view").classList.contains("hidden")'), 'cached fridge remains browsable offline');
    await cdp.run('openMobileWorkspace("search"); ');
    await cdp.run(`
      const input = document.getElementById('mobile-search-input');
      input.value = 'HEK';
      input.dispatchEvent(new Event('input', { bubbles: true }));
    `);
    await cdp.waitFor('document.getElementById("mobile-search-results").textContent.indexOf("HEK293T") >= 0', 5000);
    check(await cdp.eval('document.getElementById("mobile-search-results").textContent.indexOf("HEK293T") >= 0'), 'offline search uses the cached index');
    await cdp.run('closeMobileSearch(); ');
    await cdp.screenshot(path.join(SHOTS, '10-offline-390.png'));

    const realErrors = consoleErrors.filter(text => text && !/favicon|ERR_INTERNET_DISCONNECTED|net::ERR_/i.test(text));
    check(realErrors.length === 0, 'no console errors' + (realErrors.length ? ': ' + realErrors.slice(0, 4).join(' | ') : ''));

    await cdp.send('Browser.close').catch(() => {});
  } catch (err) {
    failures.push('harness error: ' + (err && err.message ? err.message : String(err)));
    console.log('FAIL harness error: ' + err);
    console.log('     console: ' + consoleErrors.slice(0, 6).join(' | '));
  } finally {
    if (chrome && chrome.child) chrome.child.kill();
    if (serverHandle && serverHandle.stop) serverHandle.stop();
  }

  console.log('\n' + (failures.length ? failures.length + ' failure(s)' : 'All mobile layout checks passed') + ' · screenshots: ' + SHOTS);
  process.exit(failures.length ? 1 : 0);
})();
