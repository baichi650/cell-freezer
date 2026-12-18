import { api, ApiError } from './api.js';
import { esc } from './util.js';

const chinese = /[\u3400-\u9fff\uf900-\ufaff]/;
const identifier = /(-?\d+(?:\.\d+)?\s*°[CF]|[A-Za-z][A-Za-z0-9._/-]*\d[A-Za-z0-9._/-]*|[A-Z]{2,}(?:[-/][A-Za-z0-9]+)*)/g;
const pending = new Map();
const cache = new Map();
let session = '';
let language = 'zh';
let timer;
let running = false;
let retryDelay = 1000;
let retryAt = 0;
let prefetchSent = false;
let offline = false;
let connectionPaused = false;
let serviceUnavailable = false;
let retryRequested = false;
let enabled = true;
let onChange;

function changed() { onChange?.(); }

export function configureDisplayTranslation(lang, notify) {
  language = lang;
  if (notify) onChange = notify;
  const key = api.token ? `${api.origin}\n${api.token}` : '';
  if (key !== session) {
    session = key;
    cache.clear();
    pending.clear();
    retryDelay = 1000;
    retryAt = 0;
    prefetchSent = false;
    offline = false;
    serviceUnavailable = false;
    retryRequested = false;
  }
  if (language !== 'en' || !enabled) {
    pending.clear();
    clearTimeout(timer);
    timer = undefined;
  } else {
    schedule();
  }
}

/**
 * Turn the Chinese -> English display translation on or off.
 *
 * Off restores the source text and stops every request; the interface language
 * is unaffected, so "English UI + Chinese record text" becomes possible.
 */
export function setDisplayTranslationEnabled(next) {
  const value = next !== false;
  if (value === enabled) return;
  enabled = value;
  if (!enabled) {
    pending.clear();
    clearTimeout(timer);
    timer = undefined;
  } else {
    schedule();
  }
  changed();
}

function mayTranslate() {
  return !connectionPaused && !globalThis.document?.hidden && globalThis.navigator?.onLine !== false;
}

export function setDisplayTranslationPaused(paused) {
  if (connectionPaused === paused) return;
  connectionPaused = paused;
  if (paused) {
    clearTimeout(timer);
    timer = undefined;
  } else {
    schedule();
  }
}

function schedule(delay = 120) {
  if (timer || running || language !== 'en' || !enabled || !session || serviceUnavailable || !mayTranslate()) return;
  if (!pending.size && prefetchSent) return;
  timer = setTimeout(sendBatch, Math.max(delay, retryAt - Date.now()));
}

export function resumeDisplayTranslation() {
  clearTimeout(timer);
  timer = undefined;
  retryAt = 0;
  retryDelay = 1000;
  offline = false;
  serviceUnavailable = false;
  retryRequested = true;
  schedule(0);
  changed();
}

function isServiceUnavailable(error) {
  return error instanceof ApiError && error.status === 503;
}

function queueRetry(error) {
  if (error && error.kind === 'offline') offline = true;
  else if (isServiceUnavailable(error)) serviceUnavailable = true;
  retryAt = Date.now() + retryDelay;
  retryDelay = Math.min(30000, retryDelay * 2);
}

async function sendBatch() {
  timer = undefined;
  if (language !== 'en' || !enabled || !session || running || serviceUnavailable || !mayTranslate()) return;
  const requestSession = session;
  const batch = Array.from(pending.keys()).slice(0, 16);
  const firstPrefetch = !prefetchSent;
  const previousState = translationDisplayState().state;
  running = true;
  let renderChanged = false;
  let stateChanged = false;
  try {
    const response = await api.translate(batch, 'en', {
      async: true,
      pretranslateVisible: firstPrefetch,
      retry: retryRequested,
    });
    retryRequested = false;
    if (session !== requestSession || language !== 'en' || !enabled) return;
    if (!Array.isArray(response.results) || response.results.length !== batch.length) {
      throw new Error('Incomplete translation response');
    }
    prefetchSent = true;
    stateChanged = firstPrefetch;
    offline = false;
    retryDelay = 1000;
    retryAt = 0;
    batch.forEach((source, index) => {
      const result = response.results[index] || {};
      if (result.pending || result.status === 'queued' || result.status === 'processing') {
        pending.set(source, result.status || 'queued');
        return;
      }
      if (result.errorCode === 'no_translation') {
        cache.set(source, source);
        pending.delete(source);
        return;
      }
      if (result.errorCode === 'queue_full') {
        pending.set(source, 'queued');
        retryAt = Date.now() + retryDelay;
        retryDelay = Math.min(30000, retryDelay * 2);
        return;
      }
      if (result.errorCode === 'translation_unavailable' || result.status === 'error') {
        serviceUnavailable = true;
        pending.set(source, 'error');
        return;
      }
      const output = typeof result.text === 'string' ? result.text.trim() : '';
      const value = result.ok !== false && result.translated && output && !chinese.test(output)
        ? output : source;
      cache.set(source, value);
      pending.delete(source);
      renderChanged ||= value !== source;
    });
    while (cache.size > 4000) cache.delete(cache.keys().next().value);
  } catch (error) {
    if (session === requestSession) {
      queueRetry(error);
      if (!offline && !serviceUnavailable) schedule(retryDelay);
    }
  } finally {
    running = false;
    if (pending.size && !offline && !serviceUnavailable) schedule(retryDelay || 1000);
    if (renderChanged || stateChanged || previousState !== translationDisplayState().state) changed();
  }
}

/** Display-only translation. Inputs, stored fields and search data retain source values. */
export function displayTranslation(value, preferredEnglish = '') {
  const source = typeof value === 'string' ? value : String(value ?? '');
  const preferred = typeof preferredEnglish === 'string' ? preferredEnglish.trim() : '';
  if (language !== 'en' || !enabled) return source;
  if (preferred && preferred !== source) return preferred;
  if (!session || !chinese.test(source)) return source;

  const pieces = source.split(identifier).flatMap((part, index) => (
    index % 2 ? [part] : (part.match(/[^\r\n。！？]{1,120}[。！？]?|[。！？]|\r\n|[\r\n]/gu) || [])
  ));
  return pieces.reduce((display, piece) => {
    const text = piece.trim();
    if (!chinese.test(text)) return display + piece;
    if (cache.has(text)) {
      return display + piece.replace(text, () => cache.get(text));
    }
    if (!serviceUnavailable) pending.set(text, 'queued');
    schedule();
    return display + piece;
  }, '');
}

export function translationDisplayState() {
  if (language !== 'en' || !enabled || !session) return { state: 'idle', pending: 0 };
  if (connectionPaused || offline || (typeof navigator !== 'undefined' && navigator.onLine === false)) {
    return { state: 'offline', pending: pending.size };
  }
  if (serviceUnavailable) return { state: 'unavailable', pending: pending.size };
  if (pending.size || running || !prefetchSent) return { state: 'translating', pending: pending.size };
  return { state: 'idle', pending: 0 };
}

export function refreshTranslatedLabels(root = document) {
  root.querySelectorAll('[data-translation-source]').forEach((node) => {
    node.textContent = displayTranslation(node.dataset.translationSource, node.dataset.translationEn);
  });
}

export function translatedLabel(value, preferredEnglish = '') {
  return `<span data-translation-source="${esc(value)}" data-translation-en="${esc(preferredEnglish)}">${esc(displayTranslation(value, preferredEnglish))}</span>`;
}
