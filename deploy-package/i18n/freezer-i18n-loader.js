// Locale loader for the Freezer i18n module.
//
// Fetches ./locales/zh.json and ./locales/en.json and registers them with
// FreezerI18N. Kept separate from the core so the dictionary can be updated without
// touching logic, and so the core stays usable in Node (tests) without fetch.
//
// Usage:
//   <script src="i18n/freezer-i18n.js"></script>
//   <script src="i18n/freezer-i18n-loader.js"></script>
//   FreezerI18NLoader.load().then(() => FreezerI18N.t('sidebarSearch'));

(function (root, factory) {
  if (typeof module === 'object' && module.exports) {
    module.exports = factory(require('./freezer-i18n.js'));
  } else if (typeof define === 'function' && define.amd) {
    define(['./freezer-i18n'], factory);
  } else {
    root.FreezerI18NLoader = factory(root.FreezerI18N);
  }
}(typeof globalThis !== 'undefined' ? globalThis : this, function (i18n) {
  'use strict';

  var LOCALES = ['zh', 'en'];
  var basePath = 'i18n/locales/';

  function setBasePath(p) {
    if (typeof p === 'string' && p) basePath = p.replace(/\/*$/, '/');
  }

  function fetchJson(url) {
    if (typeof fetch === 'function') {
      return fetch(url, { cache: 'no-cache' }).then(function (res) {
        if (!res.ok) throw new Error('HTTP ' + res.status + ' for ' + url);
        return res.json();
      });
    }
    // XMLHttpRequest fallback for old embedded webviews.
    return new Promise(function (resolve, reject) {
      try {
        var xhr = new XMLHttpRequest();
        xhr.open('GET', url, true);
        xhr.onload = function () {
          if (xhr.status >= 200 && xhr.status < 300) {
            try { resolve(JSON.parse(xhr.responseText)); } catch (e) { reject(e); }
          } else {
            reject(new Error('HTTP ' + xhr.status + ' for ' + url));
          }
        };
        xhr.onerror = function () { reject(new Error('network error for ' + url)); };
        xhr.send();
      } catch (e) { reject(e); }
    });
  }

  // Load every locale, register it, then activate the preferred language.
  // Resolves with { loaded: [...], failed: [{lang, error}] } so a missing file is
  // reported to the caller instead of silently degrading the UI.
  function load(preferred) {
    if (!i18n) return Promise.resolve({ loaded: [], failed: [{ lang: '*', error: 'core not loaded' }] });
    return Promise.all(LOCALES.map(function (lang) {
      return fetchJson(basePath + lang + '.json')
        .then(function (dict) {
          i18n.register(lang, dict);
          return { lang: lang, ok: true };
        })
        .catch(function (err) {
          return { lang: lang, ok: false, error: String(err && err.message || err) };
        });
    })).then(function (results) {
      var loaded = results.filter(function (r) { return r.ok; }).map(function (r) { return r.lang; });
      var failed = results.filter(function (r) { return !r.ok; })
        .map(function (r) { return { lang: r.lang, error: r.error }; });
      i18n.init(preferred);
      return { loaded: loaded, failed: failed };
    });
  }

  return { load: load, setBasePath: setBasePath, LOCALES: LOCALES.slice() };
}));
