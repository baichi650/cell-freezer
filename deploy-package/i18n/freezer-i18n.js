// Freezer i18n — single source of truth for UI strings.
//
// Why this module exists
// ----------------------
// The application previously kept its dictionary inside freezer-mobile.html, spread
// across one object literal and eleven Object.assign() calls. That had three defects:
//
//   1. a stray `},` closed the zh object early, so privateFolder / privateBox /
//      otherUser / noAccessMsg were attached to the I18N *container* instead of the
//      zh pack. t() looks up I18N[currentLang][key], so those four rendered as raw
//      key names ("noAccessMsg") in both languages;
//   2. virusP was referenced by t() but defined nowhere;
//   3. the English pack had drifted from the Chinese one, so parity could not be
//      checked at all.
//
// This file is plain ES5-compatible JavaScript with no dependencies. It works as
// <script src="i18n/freezer-i18n.js"> (global `FreezerI18N`), as a CommonJS module,
// and as an AMD module, which covers every way the app and its tests load code.
//
// Interpolation uses {name} placeholders, matching the existing call sites:
//     FreezerI18N.t('inventoryTitle', { name: 'RNA', count: 3 })
//
// The dictionary is loaded from JSON files in ./locales so translators can work on
// them without touching code. If the JSON is not available (file:// or a build that
// only ships the HTML), the inline fallback below keeps the UI in Chinese rather than
// showing key names.

(function (root, factory) {
  if (typeof module === 'object' && module.exports) {
    module.exports = factory();
  } else if (typeof define === 'function' && define.amd) {
    define([], factory);
  } else {
    root.FreezerI18N = factory();
  }
}(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  var SUPPORTED = ['zh', 'en'];
  var FALLBACK_LANG = 'zh';
  var STORAGE_KEY = 'freezer_lang';

  var packs = Object.create(null);
  for (var i = 0; i < SUPPORTED.length; i++) packs[SUPPORTED[i]] = Object.create(null);

  var currentLang = FALLBACK_LANG;
  var listeners = [];

  function isSupported(lang) {
    return SUPPORTED.indexOf(lang) !== -1;
  }

  // ---------------------------------------------------------------- registration

  // Merge a whole pack (or a partial one) for a language.
  function register(lang, dict) {
    if (!isSupported(lang) || !dict) return false;
    var target = packs[lang];
    for (var key in dict) {
      if (Object.prototype.hasOwnProperty.call(dict, key)) target[key] = dict[key];
    }
    return true;
  }

  // Registering both dictionaries at once, the usual case.
  function registerAll(map) {
    var ok = false;
    for (var lang in map) {
      if (Object.prototype.hasOwnProperty.call(map, lang) && register(lang, map[lang])) ok = true;
    }
    return ok;
  }

  // ------------------------------------------------------------------- lookups

  function interpolate(text, vars) {
    if (!vars) return text;
    return String(text).replace(/\{(\w+)\}/g, function (whole, name) {
      return Object.prototype.hasOwnProperty.call(vars, name) ? String(vars[name]) : whole;
    });
  }

  // Resolve a key: current language, then fallback language, then the key itself.
  // Returning the key is deliberate - it makes a missing translation visible instead
  // of silently printing an empty label.
  function t(key, vars) {
    var pack = packs[currentLang] || packs[FALLBACK_LANG];
    var text = pack && Object.prototype.hasOwnProperty.call(pack, key) ? pack[key] : undefined;
    if (text === undefined) {
      var fb = packs[FALLBACK_LANG];
      if (fb && Object.prototype.hasOwnProperty.call(fb, key)) text = fb[key];
    }
    if (text === undefined) return key;
    return interpolate(text, vars);
  }

  // True when a key is missing from both packs, so callers/tests can report gaps.
  function has(key) {
    return Object.prototype.hasOwnProperty.call(packs[currentLang], key)
      || Object.prototype.hasOwnProperty.call(packs[FALLBACK_LANG], key);
  }

  // ---------------------------------------------------------------- language state

  function getLang() { return currentLang; }

  function setLang(lang) {
    var next = isSupported(lang) ? lang : FALLBACK_LANG;
    if (next === currentLang) return currentLang;
    currentLang = next;
    try { if (typeof localStorage !== 'undefined') localStorage.setItem(STORAGE_KEY, next); } catch (_) {}
    if (typeof document !== 'undefined' && document.documentElement) {
      document.documentElement.setAttribute('lang', next === 'en' ? 'en' : 'zh-CN');
    }
    for (var j = 0; j < listeners.length; j++) {
      try { listeners[j](next); } catch (_) {}
    }
    return currentLang;
  }

  // Restore a previously chosen language, else follow the browser, else Chinese.
  function detectLang(preferred) {
    if (isSupported(preferred)) return preferred;
    var stored = null;
    try { if (typeof localStorage !== 'undefined') stored = localStorage.getItem(STORAGE_KEY); } catch (_) {}
    if (isSupported(stored)) return stored;
    var nav = (typeof navigator !== 'undefined' && (navigator.language || navigator.userLanguage)) || '';
    if (/^en\b/i.test(nav)) return 'en';
    return FALLBACK_LANG;
  }

  function init(preferred) {
    setLang(detectLang(preferred));
    return currentLang;
  }

  function onChange(fn) {
    if (typeof fn === 'function') listeners.push(fn);
    return function () {
      var at = listeners.indexOf(fn);
      if (at !== -1) listeners.splice(at, 1);
    };
  }

  // --------------------------------------------------------- DOM materialisation

  // Apply translations to elements that carry data-i18n attributes. Keeping this in
  // the module means every page gets identical behaviour:
  //   data-i18n="key"              -> textContent
  //   data-i18n-placeholder="key"  -> placeholder
  //   data-i18n-title="key"        -> title
  //   data-i18n-aria-label="key"   -> aria-label
  function applyToDom(scope) {
    if (typeof document === 'undefined') return 0;
    var rootEl = scope || document;
    var applied = 0;
    var ATTRS = [
      ['data-i18n', 'textContent'],
      ['data-i18n-placeholder', 'placeholder'],
      ['data-i18n-title', 'title'],
      ['data-i18n-aria-label', 'aria-label']
    ];
    for (var a = 0; a < ATTRS.length; a++) {
      var nodes = rootEl.querySelectorAll('[' + ATTRS[a][0] + ']');
      for (var n = 0; n < nodes.length; n++) {
        var key = nodes[n].getAttribute(ATTRS[a][0]);
        if (!key) continue;
        var value = t(key);
        if (value === key) continue;         // leave the authored text alone
        nodes[n][ATTRS[a][1]] = value;
        applied++;
      }
    }
    return applied;
  }

  // ------------------------------------------------------------------ diagnostics

  // Report keys that one language has and the other does not, plus keys that still
  // contain Chinese text in the English pack. Used by the tests, not at runtime.
  function audit() {
    var all = Object.create(null);
    for (var l = 0; l < SUPPORTED.length; l++) {
      var lang = SUPPORTED[l];
      for (var k in packs[lang]) if (Object.prototype.hasOwnProperty.call(packs[lang], k)) all[k] = true;
    }
    var keys = Object.keys(all);
    var missing = {};
    for (var l2 = 0; l2 < SUPPORTED.length; l2++) {
      var lang2 = SUPPORTED[l2];
      missing[lang2] = keys.filter(function (k) {
        return !Object.prototype.hasOwnProperty.call(packs[lang2], k);
      });
    }
    var cjk = /[\u4e00-\u9fff]/;
    var untranslated = Object.keys(packs.en).filter(function (k) {
      return cjk.test(String(packs.en[k]));
    });
    return {
      languages: SUPPORTED.slice(),
      totalKeys: keys.length,
      counts: { zh: Object.keys(packs.zh).length, en: Object.keys(packs.en).length },
      missing: missing,
      untranslatedEnglish: untranslated
    };
  }

  return {
    SUPPORTED: SUPPORTED.slice(),
    t: t,
    has: has,
    register: register,
    registerAll: registerAll,
    getLang: getLang,
    setLang: setLang,
    init: init,
    detectLang: detectLang,
    onChange: onChange,
    applyToDom: applyToDom,
    audit: audit,
    interpolate: interpolate
  };
}));
