/*
 * Freezer PWA service worker.
 *
 * Scope of responsibility: the same-origin STATIC shell only. This worker never
 * sees, stores, or synthesizes business data:
 *
 *   - nothing under /api/ is intercepted or cached, so login, bootstrap,
 *     manifests, shard reads, attachment streams, backup binaries and export
 *     downloads always go straight to the network and are never persisted;
 *   - requests carrying an Authorization header (Bearer session, MCP token) are
 *     passed through untouched;
 *   - the on-device translation model (~135 MB of .onnx/.wasm) is never
 *     precached. It is only stored if the page itself asks for it at runtime,
 *     which is what "按需缓存" in docs/MOBILE_RESPONSIVE_PWA_PLAN.md means;
 *   - the worker never composes an offline JSON/business response. When there
 *     is no cache, the page gets offline.html or a network error, so a page can
 *     never mistake stale or invented content for server truth.
 *
 * Update policy: a new worker installs and then WAITS. Nothing here calls
 * skipWaiting() on its own; the page decides when it is safe (no dirty form, no
 * in-flight save) and posts {type:'SKIP_WAITING'}. Old versioned caches are
 * dropped on activate, keeping only the running version.
 *
 * Deploy note: this file intentionally stays dependency-free so it can be
 * served from any of the three backends (deploy-package/, dual Docker copies,
 * Windows _internal/) without a build step.
 */

'use strict';

/* Bump on every shipped change to the static shell. The value becomes part of
 * the cache name, and activate() deletes every freezer-static-* cache that does
 * not match it. */
var SW_VERSION = '2026-12-04.1';
var CACHE_PREFIX = 'freezer-static-';
var CACHE_NAME = CACHE_PREFIX + SW_VERSION;

var SELF_BASE = new URL('./', self.location);
var MOBILE_PATH = new URL('../mobile/', SELF_BASE).pathname;

function assetUrl(relativePath) {
    return new URL(relativePath, SELF_BASE).href;
}

var OFFLINE_URL = assetUrl('offline.html');

/* Only files that exist next to this worker are precached: a 404 in the
 * precache list must never be able to break installation for a deployment that
 * keeps i18n/ or the app shell somewhere else. */
var PRECACHE_URLS = [
    assetUrl('manifest.webmanifest'),
    OFFLINE_URL,
    assetUrl('pwa.js'),
    assetUrl('offline-store.js'),
    assetUrl('icons/icon-192.png'),
    assetUrl('icons/icon-512.png'),
    assetUrl('icons/icon-512-maskable.png'),
    assetUrl('icons/apple-touch-icon.png'),
    assetUrl('icons/icon.svg')
];

/* Static file types that are safe to keep on device: no account data, no
 * exports, no uploads. Anything else is left entirely to the network. */
var CACHEABLE_EXTENSIONS = [
    '.html', '.htm', '.js', '.mjs', '.css', '.json', '.webmanifest',
    '.png', '.svg', '.ico', '.jpg', '.jpeg', '.webp', '.gif',
    '.woff', '.woff2', '.ttf', '.otf', '.wasm', '.onnx', '.txt', '.map'
];

/* Defence in depth: even if a path slipped past the extension check, these
 * prefixes/substrings are never stored. /api/ carries every authenticated read
 * and write, including attachment bytes, backup archives and export streams. */
var DENY_PATH_PATTERNS = [
    /(^|\/)api(\/|$)/i,
    /attachment/i,
    /backup/i,
    /export/i,
    /download/i,
    /restore/i,
    /login/i,
    /logout/i,
    /auth(\/|$)/i
];

function extensionOf(pathname) {
    var lower = String(pathname || '').toLowerCase();
    var dot = lower.lastIndexOf('.');
    if (dot < 0) return '';
    return lower.slice(dot);
}

function isDeniedPath(pathname) {
    for (var i = 0; i < DENY_PATH_PATTERNS.length; i++) {
        if (DENY_PATH_PATTERNS[i].test(pathname)) return true;
    }
    return false;
}

/* A request may be answered from cache only if all of these hold. */
function isCacheableRequest(request) {
    if (!request || request.method !== 'GET') return false;

    var url;
    try {
        url = new URL(request.url);
    } catch (error) {
        return false;
    }
    if (url.origin !== self.location.origin) return false;
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return false;

    /* Bearer / Basic credentials are per-session secrets: pass through. */
    if (request.headers && request.headers.has('authorization')) return false;
    if (request.headers && request.headers.has('range')) return false;
    if (request.cache === 'only-if-cached' && request.mode !== 'same-origin') return false;

    if (isDeniedPath(url.pathname)) return false;
    if (CACHEABLE_EXTENSIONS.indexOf(extensionOf(url.pathname)) < 0) return false;

    return true;
}

function shouldHandleRequest(request) {
    if (!request) return false;
    if (request.method !== 'GET') return false;
    var url;
    try {
        url = new URL(request.url);
    } catch (error) {
        return false;
    }
    if (url.origin !== self.location.origin) return false;
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return false;
    if (url.pathname === MOBILE_PATH.slice(0, -1) || url.pathname.startsWith(MOBILE_PATH)) return false;
    if (isDeniedPath(url.pathname) || (request.headers && request.headers.has('authorization'))) return false;
    /* Never let the worker intercept its own update fetch. */
    if (url.pathname === new URL(self.location.href).pathname) return false;
    return true;
}

function isNavigationRequest(request) {
    if (request.mode === 'navigate') return true;
    var accept = (request.headers && request.headers.get('accept')) || '';
    return request.destination === 'document' || accept.indexOf('text/html') >= 0;
}

function offlineFallbackResponse() {
    return new Response(
        '<!doctype html><html lang="zh-CN"><meta charset="utf-8">' +
        '<meta name="viewport" content="width=device-width,initial-scale=1">' +
        '<title>离线</title><body style="font-family:system-ui,sans-serif;background:#0B2340;' +
        'color:#e6f0fa;display:grid;place-items:center;min-height:100vh;margin:0">' +
        '<p>当前离线，且本机没有可用的离线页面。请联网后重试。</p></body></html>',
        {
            status: 503,
            statusText: 'Offline',
            headers: {
                'Content-Type': 'text/html; charset=utf-8',
                'Cache-Control': 'no-store'
            }
        }
    );
}

self.addEventListener('install', function (event) {
    event.waitUntil((async function () {
        var cache = await caches.open(CACHE_NAME);
        /* One missing icon must not fail the installation; the group is small
         * and each entry is independent. */
        await Promise.allSettled(PRECACHE_URLS.map(function (url) {
            return cache.add(new Request(url, { cache: 'reload', credentials: 'same-origin' }));
        }));
        /* Deliberately no self.skipWaiting(): the page decides when the new
         * worker may take over, so an in-flight save is never interrupted. */
    })());
});

self.addEventListener('activate', function (event) {
    event.waitUntil((async function () {
        var names = await caches.keys();
        await Promise.all(names.map(function (name) {
            if (name.indexOf(CACHE_PREFIX) === 0 && name !== CACHE_NAME) {
                return caches.delete(name);
            }
            return undefined;
        }));
        /* Legacy caches from earlier experiments on the same origin. */
        await Promise.all(names.map(function (name) {
            if (name === 'freezer-offline-v1' || name === 'freezer-pwa-v1') {
                return caches.delete(name);
            }
            return undefined;
        }));
        if (self.registration && self.registration.navigationPreload) {
            try { await self.registration.navigationPreload.disable(); } catch (error) { /* optional */ }
        }
        await self.clients.claim();
    })());
});

self.addEventListener('message', function (event) {
    var data = event.data || {};

    if (typeof data === 'string') {
        if (data === 'SKIP_WAITING') {
            self.skipWaiting();
        }
        return;
    }

    if (data.type === 'SKIP_WAITING') {
        /* Only a same-origin client may promote a waiting worker. */
        var sourceUrl = event.source && event.source.url;
        if (sourceUrl && new URL(sourceUrl).origin !== self.location.origin) return;
        self.skipWaiting();
        return;
    }

    if (data.type === 'GET_VERSION' && event.ports && event.ports[0]) {
        event.ports[0].postMessage({ type: 'VERSION', version: SW_VERSION, cache: CACHE_NAME });
        return;
    }

    if (data.type === 'CLEAR_STATIC_CACHE') {
        event.waitUntil(caches.delete(CACHE_NAME).then(function () {
            if (event.ports && event.ports[0]) {
                event.ports[0].postMessage({ type: 'CACHE_CLEARED', cache: CACHE_NAME });
            }
        }));
    }
});

self.addEventListener('fetch', function (event) {
    var request = event.request;

    if (!shouldHandleRequest(request)) return;

    if (isNavigationRequest(request)) {
        event.respondWith(handleNavigation(request));
        return;
    }

    if (isCacheableRequest(request)) {
        event.respondWith(handleStatic(request));
    }
    /* Everything else (API, attachments, exports, credentialed requests) is
     * not intercepted at all: the network answer reaches the page unmodified. */
});

/* HTML is always revalidated against the server first: a stale app shell would
 * pair new markup with old business logic. Only a failed network request may
 * fall back to the cached shell, and then to the explicit offline page. */
async function handleNavigation(request) {
    try {
        var response = await fetch(request);
        if (response && response.ok && response.type === 'basic') {
            var cache = await caches.open(CACHE_NAME);
            cache.put(request, response.clone()).catch(function () { /* quota */ });
        }
        return response;
    } catch (error) {
        var cache = await caches.open(CACHE_NAME);
        var cached = await cache.match(request, { ignoreSearch: true });
        if (cached) return cached;
        var offline = await cache.match(OFFLINE_URL);
        if (offline) return offline;
        return offlineFallbackResponse();
    }
}

/* Versioned static assets: cache-first, refresh in the background only on a
 * miss. Never returns invented content for a failed cacheless request. */
async function handleStatic(request) {
    var cache = await caches.open(CACHE_NAME);
    var cached = await cache.match(request, { ignoreSearch: false });
    if (cached) return cached;

    var response;
    try {
        response = await fetch(request);
    } catch (error) {
        return Response.error();
    }

    if (response && response.ok && response.type === 'basic' && isCacheableRequest(request)) {
        try {
            await cache.put(request, response.clone());
        } catch (error) {
            /* QuotaExceededError and friends: keep serving the network answer. */
        }
    }
    return response;
}





