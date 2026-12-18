import { english } from './messages.js';
import { store } from './store.js';
import { esc } from './util.js';

export function systemLanguage() {
  return String(globalThis.navigator?.language || '').toLowerCase().startsWith('en') ? 'en' : 'zh';
}

export function getLanguage() {
  const value = store.settings.language;
  if (value === 'en' || value === 'zh') return value;
  return systemLanguage();
}

/** Translate app-owned copy. Pass user-entered data separately as interpolation values. */
export function t(source, ...values) {
  const message = getLanguage() === 'en' && Object.prototype.hasOwnProperty.call(english, source) ? english[source] : source;
  return values.length ? message.replace(/\{(\d+)\}/g, (match, index) => (
    Number(index) < values.length ? String(values[index]) : match
  )) : message;
}

export function htmlText(source, ...values) {
  return esc(t(source, ...values));
}

export function applyShellLanguage() {
  document.documentElement.lang = getLanguage() === 'en' ? 'en' : 'zh-CN';
  document.querySelectorAll('[data-ui-text]').forEach((node) => {
    node.textContent = t(node.dataset.uiText);
  });
  document.querySelectorAll('[data-ui-label]').forEach((node) => {
    node.setAttribute('aria-label', t(node.dataset.uiLabel));
  });
}
