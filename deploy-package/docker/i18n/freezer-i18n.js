/* Shared by the Windows app, Docker and the standalone web server. */
(() => {
  'use strict';

  const { catalogs, desktop, bindings, desktopBindings } = globalThis.FreezerMessages;

  const language = value => /^en(?:[-_]|$)/i.test(String(value ?? '')) ? 'en' : 'zh';
  const locale = value => language(value) === 'en' ? 'en-US' : 'zh-CN';
  const own = (obj, key) => obj && Object.hasOwn(obj, key) ? obj[key] : undefined;
  const desktopLanguageKey = 'cell_freezer_lang';

  function readDesktopLanguage(fallback = 'zh') {
    // The Windows connection picker gets a new loopback port on each launch.
    // A host-only cookie lets it share this preference with the local workspace.
    if (location.hostname === '127.0.0.1') {
      const match = document.cookie.match(/(?:^|;\s*)cell_freezer_lang=(en|zh)(?:;|$)/);
      if (match) return match[1];
    }
    return language(localStorage.getItem(desktopLanguageKey) || fallback);
  }

  function saveDesktopLanguage(value) {
    const selected = language(value);
    localStorage.setItem(desktopLanguageKey, selected);
    if (location.hostname === '127.0.0.1') {
      document.cookie = `${desktopLanguageKey}=${selected}; Path=/; Max-Age=31536000; SameSite=Strict`;
    }
    return selected;
  }

  function name(lang, record, fallback = '') {
    const preferred = record?.[language(lang) === 'en' ? 'nameEn' : 'nameZh'];
    return (typeof preferred === 'string' && preferred.trim()) ? preferred : (record?.name || fallback);
  }

  function t(lang, key, values = {}, platform = 'web') {
    const requested = language(lang);
    const overrides = platform === 'desktop' ? desktop : null;
    const count = own(values, 'count');
    const selectedKey = requested === 'en' && Number.isFinite(count)
      ? `${key}_${count === 1 ? 'one' : 'other'}` : key;
    const template = own(overrides?.[requested], selectedKey) ?? own(catalogs[requested], selectedKey)
      ?? own(overrides?.[requested], key) ?? own(catalogs[requested], key)
      ?? own(overrides?.zh, key) ?? own(catalogs.zh, key) ?? String(key);
    return template.replace(/\{([^{}]+)\}/g, (token, name) => {
      const value = own(values, name);
      return value == null ? token : String(value);
    });
  }

  function apply(lang, root = document, platform = 'web') {
    for (const [attribute, output] of [
      ['data-l10n', null], ['data-l10n-text', 'textNode'], ['data-l10n-title', 'title'],
      ['data-l10n-placeholder', 'placeholder'], ['data-l10n-label', 'aria-label'],
      ['data-l10n-alt', 'alt'],
    ]) {
      for (const element of root.querySelectorAll(`[${attribute}]`)) {
        const text = t(lang, element.getAttribute(attribute), {}, platform);
        if (output === 'textNode') {
          const node = Array.from(element.childNodes).find(child => child.nodeType === 3 && child.data.trim());
          if (node) node.data = node.data.replace(/\S(?:[\s\S]*\S)?/, () => text);
        }
        else if (output) element.setAttribute(output, text);
        else element.textContent = text;
      }
    }
    if (root !== document) return;
    const pageBindings = platform === 'desktop' ? { ...bindings, ...desktopBindings } : bindings;
    for (const [id, [kind, key]] of Object.entries(pageBindings)) {
      const element = document.getElementById(id);
      if (!element) continue;
      const text = t(lang, key, {}, platform);
      if (kind === 'placeholder') element.placeholder = text;
      else element.textContent = text;
    }
  }

  globalThis.FreezerI18n = Object.freeze({ language, locale, name, t, apply, readDesktopLanguage, saveDesktopLanguage });
})();
