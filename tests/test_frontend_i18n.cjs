const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../deploy-package');
const context = vm.createContext({ URL });
for (const file of ['messages.js', 'freezer-i18n.js']) {
  vm.runInContext(fs.readFileSync(path.join(root, 'docker/i18n', file), 'utf8'), context);
}
const { FreezerI18n, FreezerMessages } = context;

test('Windows launcher remembers the chosen language across loopback ports', () => {
  let cookie = '';
  context.document = {
    get cookie() { return cookie; },
    set cookie(value) { cookie = value.split(';')[0]; },
  };
  const openPage = (port, saved) => {
    const storage = new Map(Object.entries(saved || {}));
    context.location = new URL(`http://127.0.0.1:${port}`);
    context.localStorage = { getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value) };
  };

  openPage(8362, { cell_freezer_lang: 'en' });
  assert.equal(FreezerI18n.readDesktopLanguage(), 'en');
  FreezerI18n.saveDesktopLanguage('en');
  openPage(49160);
  assert.equal(FreezerI18n.readDesktopLanguage('zh-CN'), 'en');
  FreezerI18n.saveDesktopLanguage('zh');
  openPage(49161);
  assert.equal(FreezerI18n.readDesktopLanguage('en-US'), 'zh');
  openPage(8362, { cell_freezer_lang: 'en' });
  assert.equal(FreezerI18n.readDesktopLanguage(), 'zh');
});

// The shipped entry points are freezer-web.html; freezer-mobile.html is now only
// a redirect stub, so the translation wiring and key catalogs are checked on the
// real pages. The stubs are still covered, for the redirect itself.
const PAGES = ['docker/freezer-web.html', 'freezer-web.html'];
const LEGACY_MOBILE = ['docker/freezer-mobile.html', 'freezer-mobile.html'];

test('all literal message references exist in both locale catalogs', () => {
  for (const entry of PAGES) {
    const source = fs.readFileSync(path.join(root, entry), 'utf8');
    const keys = new Set([...source.matchAll(/(?:\bt\(\s*['"]([\w.]+)['"]|data-l10n(?:-\w+)?="([\w.]+)")/g)].map(m => m[1] || m[2]));
    for (const key of keys) {
      for (const lang of ['en','zh']) assert.ok(Object.hasOwn(FreezerMessages.catalogs[lang], key), `${entry} ${lang} ${key}`);
    }
  }
});

test('interpolation preserves raw values, supports singular quantities and falls back safely', () => {
  assert.equal(FreezerI18n.t('en-GB', 'fridge.shelves', { count: 1 }), '1 shelf');
  assert.equal(FreezerI18n.t('en', 'fridge.shelves', { count: 2 }), '2 shelves');
  assert.equal(FreezerI18n.t('zh-CN', 'fridge.shelves', { count: 2 }), '2 层');
  assert.match(FreezerI18n.t('en', 'locBadge', { folder: '$&' }), /\$&/);
  assert.equal(FreezerI18n.t('en', 'constructor'), 'constructor');
  assert.equal(FreezerI18n.name('en', {name:'原名',nameEn:'English name'}), 'English name');
  assert.equal(FreezerI18n.name('zh', {name:'原名',nameEn:'English name'}), '原名');
});

test('web and desktop entry points use automatic translation from the language switch', () => {
  for (const entry of PAGES) {
    const source = fs.readFileSync(path.join(root, entry), 'utf8');
    assert.match(source, /<script src="[^"]*\/i18n\/freezer-mt\.js"/, entry);
    // The chrome sync re-applies on-device translation whenever the language
    // switch changes currentLang (zh when machine translation is turned off).
    assert.match(source, /const target = isMtEnabled\(\) \? currentLang : 'zh'/, entry);
    assert.match(source, /window\.FreezerMt\.setLanguage\(target\)/, entry);
    assert.match(source, /msApplyMtLanguage\(\);/, entry);
    assert.doesNotMatch(source, /openTextTranslationModal|text-translation-modal/, entry);
    for (const [, script] of source.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/gi)) {
      if (script.trim()) new vm.Script(script, { filename: entry });
    }
  }
});

test('legacy mobile shell still redirects to the shipped page', () => {
  for (const entry of LEGACY_MOBILE) {
    const source = fs.readFileSync(path.join(root, entry), 'utf8');
    // Old bookmarks, installed PWAs and the mobile shell entry keep working: the
    // stub must forward query/hash to freezer-web.html, and degrade without JS.
    assert.match(source, /location\.replace\('\.\/freezer-web\.html'/, entry);
    assert.match(source, /http-equiv="refresh"[^>]*content="0;url=\.\/freezer-web\.html"/, entry);
  }
});

test('automatic translation assets include both packaged model sessions', () => {
  const assets = path.join(root, 'docker/i18n/mt');
  const model = path.join(assets, 'models/Xenova/opus-mt-zh-en');
  for (const name of ['encoder_model_quantized.onnx', 'decoder_model_merged_quantized.onnx']) {
    assert.ok(fs.statSync(path.join(model, 'onnx', name)).size > 1000000, name);
  }
  assert.ok(fs.statSync(path.join(assets, 'vendor/ort-wasm-simd-threaded.jsep.wasm')).size > 1000000);
  assert.match(fs.readFileSync(path.join(assets, 'freezer-mt-worker.js'), 'utf8'), /env\.allowRemoteModels = false/);
});
