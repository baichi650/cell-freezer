const assert = require('node:assert/strict');
const test = require('node:test');
const { setTimeout: wait } = require('node:timers/promises');

globalThis.localStorage = globalThis.sessionStorage = { getItem: () => null, setItem: () => {} };

test('mobile UI copy switches independently of editable sample text', async () => {
  const { t, htmlText } = await import('../deploy-package/mobile/js/i18n.js');
  const { store } = await import('../deploy-package/mobile/js/store.js');
  store.saveSettings({ language: 'en' });
  assert.equal(t('登录'), 'Sign in');
  assert.equal(t('第 {0} 层', 4), 'Shelf 4');
  assert.equal(htmlText('备注') + htmlText('<data>'), 'Remark&lt;data&gt;');
  store.saveSettings({ language: 'zh' });
  assert.equal(t('登录'), '登录');
});

test('visible labels drain in batches, retry after failure, and never rewrite source text', async () => {
  const { api } = await import('../deploy-package/mobile/js/api.js');
  const {
    configureDisplayTranslation, displayTranslation, resumeDisplayTranslation, translatedLabel,
  } = await import('../deploy-package/mobile/js/translation.js');
  const labels = Array.from({ length: 70 }, (_, i) => `标签 ${i + 1}`);
  const batches = [];
  let fail = true;
  const fetch = globalThis.fetch;
  globalThis.fetch = async (url, options) => {
    assert.equal(url, 'https://translation.test/api/translate');
    assert.equal(options.headers.Authorization, 'Bearer audit');
    const { texts, target } = JSON.parse(options.body);
    assert.equal(target, 'en');
    assert.ok(texts.length <= 64);
    batches.push(texts);
    if (fail) {
      fail = false;
      throw new Error('Simulated connection loss');
    }
    return Response.json({ ok: true, results: texts.map((text) => ({
      ok: true, translated: true,
      text: text === '细胞' ? 'cells' : text.replace('标签', 'Label'),
    })) });
  };

  api.configure('https://translation.test', 'audit');
  configureDisplayTranslation('en');
  try {
    assert.equal(displayTranslation('用户命名', 'User label'), 'User label');
    assert.equal(displayTranslation('Previously saved English'), 'Previously saved English');
    assert.equal(displayTranslation('HEK293 细胞'), 'HEK293 细胞');
    labels.forEach(label => assert.equal(displayTranslation(label), label));
    await wait(220);
    assert.equal(batches.length, 1);
    resumeDisplayTranslation();
    const end = Date.now() + 5000;
    while (displayTranslation(labels[69]) === labels[69] && Date.now() < end) await wait(50);
    assert.equal(displayTranslation(labels[69]), 'Label 70');
    assert.deepEqual(batches[0], batches[1], 'retry retains the first batch');
    assert.equal(new Set(batches.slice(1).flat()).size, 71);
    assert.equal(displayTranslation('HEK293 细胞'), 'HEK293 cells');
    assert.match(translatedLabel('"<source>"'), /&quot;&lt;source&gt;&quot;/);
    configureDisplayTranslation('zh');
    assert.equal(displayTranslation(labels[69]), labels[69]);
    assert.equal(displayTranslation('Previously saved English'), 'Previously saved English');
    api.configure('https://translation.test', 'another-session');
    configureDisplayTranslation('en');
    assert.equal(displayTranslation(labels[69]), labels[69]);
  } finally {
    api.configure('', '');
    configureDisplayTranslation('zh');
    globalThis.fetch = fetch;
  }
});
