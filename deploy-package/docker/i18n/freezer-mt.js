/* Automatic translation for dynamic display text shared by the web and desktop app. */
(() => {
  'use strict';

  const scopes = [
    '#folder-list', '#box-list', '#collapsed-nav', '#sidebar-recent-boxes', '#folder-picker-tree',
    '#add-box-folder-label', '#box-action-folder-label', '#fridge-position-hint',
    '#box-folder-strip', '#box-location-badge', '#overview-folder-strip',
    '#overview-dashboard', '#overview-warn-list', '#overview-change-log-list',
    '#overview-cellstats-wrap', '#overview-primerstats-wrap', '#overview-antibodystats-wrap',
    '#stats', '#grid', '#remark-preview', '#empty-tip', '#fridge-detail', '#fridge-stage', '#fridge-context-view',
    '#fridge-location-content', '#fridge-unmapped-area', '#fridge-unmapped-list',
    '#fridge-mapping-progress', '#fridge-hint', '#lowtemp-layer-map-zones',
    '#lowtemp-layer-map-status', '#inventory-locations-list', '#inventory-region-summary',
    '#search-dd', '#global-search-results', '#mobile-search-results', '#action-message-content',
    '#cell-change-log-list', '#app-toast-root', '[data-mt-scope]',
  ].join(',');
  const excluded = [
    'script', 'style', 'noscript', 'template', 'code', 'pre', 'kbd', 'samp', 'input',
    'textarea', 'select', 'option', 'canvas', 'img', 'svg path', '[contenteditable]',
    '[data-mt-skip]', '.mt-skip', '.mono', '.barcode', '.qr', '.secret', 'a[href^="http"]',
    '#mcp-endpoint', '#mcp-token-value', '#mcp-token-list', '#quark-qr-panel',
    '#desktop-access-card', '#webdav-url', '#webdav-path',
  ].join(',');
  const attributes = ['title', 'aria-label'];
  const attributesSelector = '[title],[aria-label]';
  const han = /\p{Unified_Ideograph}/u;
  const chineseRun = /\p{Unified_Ideograph}+(?:[，、；： 　]+\p{Unified_Ideograph}+)*[。！？]?/gu;
  const identifiers = /:\/\/|[A-Za-z]:[\\/]|\\\\|[/\\][^\s/\\]+[/\\][^\s/\\]+|@[a-z0-9.-]+\.[a-z]{2,}|\d{10,}/i;
  const cacheLimit = 3000;
  const batchLimit = 1000;
  const bootTimeout = 90000;
  const inferenceTimeout = 30000;
  const maxRetries = 2;
  const workerUrl = new URL('mt/freezer-mt-worker.js', document.currentScript.src);

  // The cache only lasts for the document. Dataset text is not stored separately on disk.
  const memory = new Map();
  const bindings = new WeakMap();
  const translated = new Set();
  const waiting = new Map();
  const roots = new Set();

  let currentLanguage = 'zh';
  let observer;
  let engine;
  let session = 0;
  let frame = 0;
  let retryTimer = 0;
  let retries = 0;
  let working = false;
  let state = 'idle';
  let fullScan = false;

  function isTranslatable(source) {
    return source.length <= 240 && han.test(source) && !identifiers.test(source);
  }

  function markState(value) {
    state = value;
    document.documentElement.dataset.mtState = value;
  }

  function queueRender(root) {
    if (root) roots.add(root);
    else fullScan = true;
    if (!frame) frame = requestAnimationFrame(scan);
  }

  function read(binding) {
    return binding.attr ? binding.node.getAttribute(binding.attr) : binding.node.data;
  }

  function write(binding, value) {
    if (binding.attr) binding.node.setAttribute(binding.attr, value);
    else binding.node.data = value;
  }

  function isCurrent(binding) {
    return binding.node.isConnected &&
      bindings.get(binding.node)?.get(binding.attr) === binding &&
      read(binding) === binding.before;
  }

  function display(binding) {
    if (!isCurrent(binding) || binding.parts.some(part => !memory.has(part.source))) return;
    let after = '';
    let end = 0;
    for (const { source, start } of binding.parts) {
      after += binding.before.slice(end, start) + (memory.get(source) || source);
      end = start + source.length;
    }
    after += binding.before.slice(end);
    if (after === binding.before) return;
    binding.after = after;
    translated.add(binding);
    write(binding, binding.after);
  }

  function collect(node, parent, attr = '') {
    if (!parent.closest(scopes) || parent.closest(excluded)) return;
    const before = attr ? node.getAttribute(attr) : node.data;
    let slots = bindings.get(node);
    const former = slots?.get(attr);
    if (former && before === former.after) return;
    if (former?.after) {
      translated.delete(former);
      slots.delete(attr);
    }
    const source = before?.trim();
    if (!source || !isTranslatable(source)) return;
    if (former && before === former.before && former.parts.some(part => waiting.get(part.source)?.has(former))) return;

    // Keep slot numbers, temperatures, codes and existing English byte-for-byte.
    const parts = /[A-Za-z0-9℃°]/.test(source)
      ? Array.from(before.matchAll(chineseRun), match => ({ source: match[0], start: match.index }))
      : [{ source, start: before.indexOf(source) }];
    const binding = { node, attr, parts, before };
    if (!slots) bindings.set(node, slots = new Map());
    slots.set(attr, binding);
    for (const part of parts) {
      if (memory.has(part.source)) continue;
      const requests = waiting.get(part.source);
      if (requests) requests.add(binding);
      else if (waiting.size < batchLimit) waiting.set(part.source, new Set([binding]));
    }
    display(binding);
  }

  function collectAttributes(element) {
    for (const attr of attributes) collect(element, element, attr);
  }

  function collectSubtree(root) {
    if (!root.isConnected) return;
    if (root.nodeType === Node.TEXT_NODE) {
      if (root.parentElement) collect(root, root.parentElement);
      return;
    }
    if (root.closest(scopes)) {
      if (root.closest(excluded)) return;
      const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
      for (let node = walker.nextNode(); node; node = walker.nextNode()) {
        if (han.test(node.data)) collect(node, node.parentElement);
      }
      collectAttributes(root);
      for (const element of root.querySelectorAll(attributesSelector)) collectAttributes(element);
      return;
    }
    for (const element of root.querySelectorAll(scopes)) {
      if (!element.parentElement?.closest(scopes)) collectSubtree(element);
    }
  }

  function scan() {
    frame = 0;
    const targets = fullScan ? [document.body] : [...roots];
    roots.clear();
    fullScan = false;
    if (currentLanguage !== 'en') return;
    for (const binding of translated) {
      if (!binding.node.isConnected) translated.delete(binding);
    }
    for (const root of targets) collectSubtree(root);
    processWaiting();
  }

  function createEngine() {
    const worker = new Worker(workerUrl, { type: 'module', name: 'freezer-mt' });
    let finish;
    let closed = false;

    function send(message, expect, timeout) {
      return new Promise((resolve, reject) => {
        if (closed) { reject(new Error('workerClosed')); return; }
        const onMessage = event => {
          const response = event.data;
          if (response?.type === 'boot-error') finish(new Error(response.error || 'translationError'));
          if (response?.type === expect) finish(null, response);
        };
        const onError = event => {
          event.preventDefault();
          finish(new Error(event.message || 'workerError'));
        };
        const timer = setTimeout(() => finish(new Error('workerTimeout')), timeout);
        finish = (error, response) => {
          clearTimeout(timer);
          worker.removeEventListener('message', onMessage);
          worker.removeEventListener('error', onError);
          worker.removeEventListener('messageerror', onError);
          finish = undefined;
          if (error) reject(error); else resolve(response);
        };
        worker.addEventListener('message', onMessage);
        worker.addEventListener('error', onError);
        worker.addEventListener('messageerror', onError);
        try { worker.postMessage(message); } catch (error) { finish(error); }
      });
    }

    return {
      ready: send({ type: 'init' }, 'ready', bootTimeout),
      translate: source => send({ type: 'translate', payload: { source } }, 'translated', inferenceTimeout),
      close() {
        closed = true;
        finish?.(new Error('workerClosed'));
        worker.terminate();
      },
    };
  }

  function stopEngine() {
    engine?.close();
    engine = undefined;
  }

  function cache(source, value) {
    if (memory.size >= cacheLimit) memory.delete(memory.keys().next().value);
    memory.set(source, value);
  }

  async function processWaiting() {
    if (working || !waiting.size || retryTimer || currentLanguage !== 'en') return;
    if (typeof Worker !== 'function') { markState('unsupported'); waiting.clear(); return; }
    const token = session;
    working = true;
    try {
      while (token === session && waiting.size) {
        const [source, records] = waiting.entries().next().value;
        if (![...records].some(isCurrent)) { waiting.delete(source); continue; }
        if (!engine) { markState('loading'); engine = createEngine(); }
        await engine.ready;
        if (token !== session) return;
        markState('ready');
        const result = await engine.translate(source);
        if (token !== session) return;
        waiting.delete(source);
        if (result.error) throw new Error(result.error);
        const value = result.ok && result.source === source && typeof result.text === 'string'
          && /[A-Za-z]/.test(result.text) && !han.test(result.text)
          ? result.text : '';
        cache(source, value);
        for (const binding of records) display(binding);
        retries = 0;
      }
    } catch (_) {
      if (token !== session) return;
      stopEngine();
      waiting.clear();
      markState('failed');
      if (retries < maxRetries) {
        retryTimer = setTimeout(() => { retryTimer = 0; queueRender(); }, 5000 * 2 ** retries++);
      }
    } finally {
      working = false;
      // A new English session could have added nodes while the old worker was closing.
      if (token !== session && waiting.size) processWaiting();
    }
  }

  function observe(mutations) {
    let layoutChanged = false;
    for (const change of mutations) {
      if (change.type === 'attributes') {
        collect(change.target, change.target, change.attributeName);
      } else if (change.type === 'characterData') {
        if (change.target.parentElement) collect(change.target, change.target.parentElement);
      } else {
        for (const node of change.addedNodes) {
          if (node.nodeType === Node.ELEMENT_NODE || node.nodeType === Node.TEXT_NODE) roots.add(node);
        }
        layoutChanged = true;
      }
    }
    if (layoutChanged && !frame) frame = requestAnimationFrame(scan);
    processWaiting();
  }

  function setLanguage(language) {
    const next = /^en(?:[-_]|$)/i.test(language) ? 'en' : 'zh';
    if (next === currentLanguage) {
      if (next === 'en') queueRender();
      return;
    }
    currentLanguage = next;
    session += 1;
    if (next === 'en') {
      observer = new MutationObserver(observe);
      observer.observe(document.body, {
        childList: true, subtree: true, characterData: true,
        attributes: true, attributeFilter: attributes,
      });
      queueRender();
      return;
    }

    observer?.disconnect();
    observer = undefined;
    if (frame) cancelAnimationFrame(frame);
    if (retryTimer) clearTimeout(retryTimer);
    frame = retryTimer = retries = 0;
    fullScan = false;
    roots.clear();
    waiting.clear();
    stopEngine();
    for (const binding of translated) {
      if (read(binding) === binding.after) write(binding, binding.before);
      bindings.get(binding.node)?.delete(binding.attr);
    }
    translated.clear();
    markState('idle');
  }

  globalThis.FreezerMt = Object.freeze({
    setLanguage,
    status: () => ({ state, language: currentLanguage, cache: memory.size }),
  });
})();
