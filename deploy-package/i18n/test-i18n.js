// Tests for the Freezer i18n module. Run with: node test-i18n.js
// No test framework required - the module is dependency free and so is this.
const fs = require('fs');
const path = require('path');
const assert = require('assert');

const HERE = __dirname;
const i18n = require(path.join(HERE, 'freezer-i18n.js'));

let passed = 0;
const failures = [];

function test(name, fn) {
  try {
    fn();
    passed++;
    console.log('  ok   ' + name);
  } catch (err) {
    failures.push({ name, error: String(err && err.message || err) });
    console.log('  FAIL ' + name + '  ->  ' + (err && err.message));
  }
}

// ---------------------------------------------------------------- load dictionaries
const zh = JSON.parse(fs.readFileSync(path.join(HERE, 'locales', 'zh.json'), 'utf8'));
const en = JSON.parse(fs.readFileSync(path.join(HERE, 'locales', 'en.json'), 'utf8'));
i18n.registerAll({ zh, en });

console.log('\n[module]');

test('exposes the public API', () => {
  ['t', 'has', 'register', 'registerAll', 'getLang', 'setLang', 'init',
    'detectLang', 'onChange', 'applyToDom', 'audit', 'interpolate']
    .forEach(k => assert.strictEqual(typeof i18n[k], 'function', 'missing ' + k));
});

test('defaults to Chinese', () => {
  assert.strictEqual(i18n.getLang(), 'zh');
});

test('registers both dictionaries', () => {
  assert.ok(i18n.has('sidebarSearch'));
  assert.strictEqual(Object.keys(zh).length, Object.keys(en).length,
    'packs must have identical key counts');
});

console.log('\n[lookup]');

test('returns the Chinese string by default', () => {
  i18n.setLang('zh');
  const v = i18n.t('viewGrid');
  assert.ok(v && v !== 'viewGrid', 'should not fall back to the key');
});

test('returns the English string after switching', () => {
  i18n.setLang('en');
  assert.strictEqual(i18n.t('viewGrid'), 'Box View');
  i18n.setLang('zh');
});

test('unknown key returns the key itself (visible, not blank)', () => {
  assert.strictEqual(i18n.t('__definitely_not_a_key__'), '__definitely_not_a_key__');
});

test('has() reflects real membership', () => {
  assert.strictEqual(i18n.has('sidebarSearch'), true);
  assert.strictEqual(i18n.has('__nope__'), false);
});

console.log('\n[interpolation]');

test('replaces {name} placeholders', () => {
  assert.strictEqual(
    i18n.interpolate('This is {user} private', { user: 'RNA' }),
    'This is RNA private');
});

test('leaves unknown placeholders intact', () => {
  assert.strictEqual(i18n.interpolate('a {missing} b', { other: 1 }), 'a {missing} b');
});

test('t() passes vars through', () => {
  i18n.setLang('zh');
  const out = i18n.t('inventoryTitle', { name: 'RNA', count: 3 });
  assert.ok(out.indexOf('RNA') !== -1, 'name should be substituted: ' + out);
  assert.ok(out.indexOf('3') !== -1, 'count should be substituted: ' + out);
});

console.log('\n[language state]');

test('setLang persists through the provided storage', () => {
  const store = {};
  global.localStorage = {
    getItem: k => (k in store ? store[k] : null),
    setItem: (k, v) => { store[k] = String(v); },
    removeItem: k => { delete store[k]; }
  };
  i18n.setLang('en');
  assert.strictEqual(store['freezer_lang'], 'en');
  i18n.setLang('zh');
  delete global.localStorage;
});

test('unsupported language falls back to Chinese', () => {
  i18n.setLang('fr');
  assert.strictEqual(i18n.getLang(), 'zh');
});

test('detectLang follows the browser when nothing is stored', () => {
  const saved = global.navigator;
  Object.defineProperty(global, 'navigator', { value: { language: 'en-GB' }, configurable: true });
  assert.strictEqual(i18n.detectLang(), 'en');
  Object.defineProperty(global, 'navigator', { value: { language: 'zh-CN' }, configurable: true });
  assert.strictEqual(i18n.detectLang(), 'zh');
  if (saved === undefined) delete global.navigator;
  else Object.defineProperty(global, 'navigator', { value: saved, configurable: true });
});

test('onChange fires and can be unsubscribed', () => {
  const seen = [];
  const off = i18n.onChange(l => seen.push(l));
  i18n.setLang('en');
  i18n.setLang('zh');
  off();
  i18n.setLang('en');
  i18n.setLang('zh');
  assert.deepStrictEqual(seen, ['en', 'zh']);
});

console.log('\n[parity]');

test('every key exists in both languages', () => {
  const a = i18n.audit();
  assert.deepStrictEqual(a.missing.zh, [], 'keys missing from zh');
  assert.deepStrictEqual(a.missing.en, [], 'keys missing from en');
});

test('no English value still contains Chinese', () => {
  const a = i18n.audit();
  assert.deepStrictEqual(a.untranslatedEnglish, [], 'untranslated English entries');
});

test('keys referenced by t() in the app all resolve', () => {
  const html = fs.readFileSync(path.join(
    HERE, '..', 'windows', 'source', 'freezer-mobile.html'), 'utf8');
  const used = new Set();
  const re = /\bt\(\s*'([A-Za-z_][A-Za-z0-9_]*)'/g;
  let m;
  while ((m = re.exec(html))) used.add(m[1]);
  const missing = [...used].filter(k => !i18n.has(k));
  assert.deepStrictEqual(missing, [], 'keys used by the app but absent from the packs');
  console.log('       checked ' + used.size + ' keys used by t()');
});

test('placeholders in zh and en agree per key', () => {
  const holders = s => (String(s).match(/\{(\w+)\}/g) || []).sort().join(',');
  const mismatched = [];
  for (const k of Object.keys(zh)) {
    const a = holders(zh[k]);
    const b = holders(en[k]);
    if (a !== b) mismatched.push(k + ' zh=[' + a + '] en=[' + b + ']');
  }
  assert.deepStrictEqual(mismatched, [], 'placeholder mismatch between languages');
});

console.log('\n[repair]');

test('the four keys the old layout stranded are present', () => {
  ['privateFolder', 'privateBox', 'otherUser', 'noAccessMsg']
    .forEach(k => assert.ok(i18n.has(k), 'missing ' + k));
});

test('virusP is defined in both languages', () => {
  i18n.setLang('zh');
  assert.ok(i18n.t('virusP') !== 'virusP', 'zh virusP unresolved');
  i18n.setLang('en');
  assert.ok(i18n.t('virusP') !== 'virusP', 'en virusP unresolved');
  i18n.setLang('zh');
});

test('noAccessMsg interpolates the user name', () => {
  i18n.setLang('en');
  const out = i18n.t('noAccessMsg', { user: 'bob' });
  assert.ok(out.indexOf('bob') !== -1, out);
  i18n.setLang('zh');
});

console.log('\n' + '-'.repeat(52));
if (failures.length) {
  console.log('FAILED ' + failures.length + ' of ' + (passed + failures.length));
  for (const f of failures) console.log('  - ' + f.name + ': ' + f.error);
  process.exit(1);
}
console.log('PASS ' + passed + ' tests');
