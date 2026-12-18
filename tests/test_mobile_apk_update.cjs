/* APK update UI contract: real page and modules, mocked Android system bridge.
 * Actual WebView bridge registration and package installation are verified on
 * Android separately; this test does not claim to emulate those system APIs.
 */
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const ROOT = path.resolve(__dirname, '..');
const SITE = path.join(ROOT, 'deploy-package/mobile');
let chromium = null;
for (const id of [path.join(ROOT, '.tmp/pw/node_modules/playwright-core'), 'playwright-core', 'playwright']) {
  try { ({ chromium } = require(id)); break; } catch (_) { /* try next */ }
}
if (!chromium) { console.log('SKIP mobile APK update test: playwright-core not installed'); process.exit(0); }
const SHA = 'a'.repeat(64);
const requested = [];
let linkStatus = 200;
const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  requested.push(url.pathname);
  if (/\/downloads\/apk(?:-release)?\.json$/.test(url.pathname)) {
    res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ versionName: '9.9.9', versionCode: 99, sha256: SHA,
      file: url.pathname.includes('-release') ? 'Freezer-release.apk' : 'Freezer.apk' }));
    return;
  }
  if (url.pathname === '/api/downloads/link') {
    res.writeHead(linkStatus, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(linkStatus === 200
      ? { url: `/downloads/${url.searchParams.get('file')}?sig=test&exp=123` }
      : { message: 'Unauthorized' }));
    return;
  }
  const target = path.join(SITE, url.pathname === '/' ? 'index.html' : url.pathname);
  if (!target.startsWith(SITE + path.sep) || !fs.existsSync(target) || !fs.statSync(target).isFile()) {
    res.writeHead(404); res.end(); return;
  }
  res.setHeader('Content-Type', target.endsWith('.js') ? 'text/javascript' : target.endsWith('.css') ? 'text/css' : target.endsWith('.html') ? 'text/html' : 'application/octet-stream');
  res.end(fs.readFileSync(target));
});

async function run() {
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  const browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_CHROMIUM || 'C:/Program Files/Google/Chrome/Application/chrome.exe', headless: true });
  let passed = 0;
  function check(value, name) { assert.ok(value, name); passed++; console.log('OK ' + name); }
  async function pageFor(options = {}) {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    await page.addInitScript((opts) => {
      window.Capacitor = { isNativePlatform: () => true };
      window.__FREEZER_APP_VERSION = { versionName: '1.4.17', versionCode: 39 };
      window.__calls = [];
      window.__status = 'pending';
      window.__installError = '';
      window.__browserResult = true;
      window.__progress = 0;
      if (!opts.missing) window.FreezerNative = {
        appInfo: () => JSON.stringify({ versionName: '1.4.17', versionCode: 39,
          downloadManifest: opts.release ? 'apk-release.json' : 'apk.json' }),
        downloadApk: (url, file) => { window.__calls.push({ type: 'download', url, file }); return JSON.stringify({ ok: true, id: '42' }); },
        downloadStatus: () => {
          window.__calls.push({ type: 'status' });
          window.__progress++;
          return JSON.stringify({ ok: true, status: window.__status === 'pending' && window.__progress > 1 ? 'successful' : window.__status,
            downloaded: 50, total: 100 });
        },
        installApk: (id, sha) => {
          window.__calls.push({ type: 'install', id, sha });
          return JSON.stringify(window.__installError ? { ok: false, error: window.__installError } : { ok: true, status: 'installer' });
        },
        openExternal: (url) => { window.__calls.push({ type: 'browser', url }); return window.__browserResult; },
      };
    }, options);
    await page.goto(base, { waitUntil: 'networkidle' });
    await page.evaluate(async (origin) => {
      const { api } = await import('/js/api.js');
      const { store } = await import('/js/store.js');
      api.configure(origin, 'local-test-token');
      store.session = { token: 'local-test-token' };
      document.getElementById('login-screen').classList.add('hidden');
      await (await import('/js/screens/account.js')).checkForUpdate({ manual: true });
    }, base);
    await page.locator('[data-update-download]').waitFor();
    return page;
  }
  try {
    let page = await pageFor();
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => window.__calls.some((c) => c.type === 'install'));
    let calls = await page.evaluate(() => window.__calls);
    check(calls.filter((c) => c.type === 'download').length === 1, 'one tap enqueues exactly one download');
    check(calls.some((c) => c.type === 'install' && c.id === '42' && c.sha === 'a'.repeat(64)), 'completed task opens installer with the manifest checksum');
    check(!calls.some((c) => c.type === 'browser'), 'successful update stays inside the app');
    await page.waitForFunction(() => !document.querySelector('[data-update-download]').disabled);
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => window.__calls.filter((c) => c.type === 'install').length === 2);
    check(await page.evaluate(() => window.__calls.filter((c) => c.type === 'download').length === 1), 'retry after installer cancellation reuses the completed task');
    await page.close();

    page = await pageFor({ release: true });
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => window.__calls.some((c) => c.type === 'install'));
    check(requested.includes('/downloads/apk-release.json'), 'official signer uses the official release manifest');
    check(await page.evaluate(() => window.__calls.some((c) => c.type === 'download' && c.file === 'Freezer-release.apk')), 'official channel downloads the matching APK');
    await page.close();

    page = await pageFor({ missing: true });
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => document.getElementById('toast-root').textContent.includes('更新组件不可用'));
    check(!await page.locator('#toast-root').textContent().then((s) => s.includes('无法打开浏览器')), 'missing native bridge is not misreported as a browser failure');
    await page.close();

    page = await pageFor();
    await page.locator('[data-update-browser]').click();
    await page.waitForFunction(() => window.__calls.some((c) => c.type === 'browser'));
    check(await page.evaluate((origin) => window.__calls.some((c) => c.type === 'browser' && c.url.startsWith(origin + '/downloads/Freezer.apk?')), base), 'browser button receives the absolute signed URL');
    await page.evaluate(() => { window.__browserResult = false; });
    await page.locator('[data-update-browser]').click();
    await page.waitForFunction(() => document.getElementById('toast-root').textContent.includes('无法打开浏览器'));
    check(true, 'browser launch failure has its own message');
    await page.close();

    page = await pageFor();
    linkStatus = 401;
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => document.getElementById('toast-root').textContent.includes('登录已过期'));
    check(await page.evaluate(() => window.__calls.length === 0), 'expired login creates neither a download nor a browser launch');
    linkStatus = 200;
    await page.close();

    page = await pageFor();
    await page.evaluate(() => { window.__installError = 'checksum_mismatch'; });
    await page.locator('[data-update-download]').click();
    await page.waitForFunction(() => document.getElementById('toast-root').textContent.includes('校验失败'));
    check(await page.evaluate(() => !localStorage.getItem('freezer.update.download')), 'checksum failure discards only the failed download reference');
    check(await page.evaluate(() => !window.__calls.some((c) => c.type === 'browser')), 'APK verification failure does not fall back to an unverified browser installation');
    await page.close();
    console.log(`${passed} APK update checks passed`);
  } finally {
    await browser.close();
    server.close();
  }
}
run().catch((error) => { console.error(error); server.close(); process.exitCode = 1; });
