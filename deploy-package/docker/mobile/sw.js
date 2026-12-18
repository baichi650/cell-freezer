// Shell-only service worker. Never caches /api, attachments, backups or any
// response carrying an Authorization header; business data stays on the server.
//
// A new version waits: install never calls skipWaiting, so a page that holds an
// unsaved form keeps its current worker until the page explicitly activates the
// update (and only after its own business-state checks pass).

const CACHE = 'freezer-mobile-shell-v1.3.74';
const SHELL = [
  './index.html',
  './css/app.css',
  './manifest.webmanifest',
  './js/app.js',
  './js/version.js',
  './js/update.js',
  './js/i18n.js',
  './js/messages.js',
  './js/translation.js',
  './js/api.js',
  './js/store.js',
  './js/model.js',
  './js/native.js',
  './js/vial.js',
  './js/write.js',
  './js/ui.js',
  './js/util.js',
  './js/router.js',
  './js/views/tree.js',
  './js/views/fridge.js',
  './js/views/fridge-dial.js',
  './js/views/fridge-swipe.js',
  './js/views/grid.js',
  './js/screens/login.js',
  './js/screens/home.js',
  './js/screens/box.js',
  './js/screens/search.js',
  './js/screens/settings.js',
  './js/screens/account.js',
  './js/screens/admin.js',
  './js/screens/manage.js',
  './icons/icon-192.png',
  './icons/icon-512.png',
  './icons/icon-512-maskable.png',
  './icons/apple-touch-icon.png',
  './assets/login-bg.jpg',
];

const INDEX = new URL('./index.html', self.registration.scope).href;
const STATIC_ASSETS = new Set(SHELL.map((path) => new URL(path, self.registration.scope).href));

self.addEventListener('install', (event) => {
  // No skipWaiting(): the page decides when the new worker may take over.
  event.waitUntil((async () => {
    const cache = await caches.open(CACHE);
    await cache.addAll(SHELL.map((path) => new Request(new URL(path, self.registration.scope), { cache: 'reload' })));
  })());
});

self.addEventListener('activate', (event) => {
  event.waitUntil((async () => {
    const names = await caches.keys();
    // Only this app's own versioned prefix: desktop caches use freezer-static-*.
    await Promise.all(names.filter((name) => name.startsWith('freezer-mobile-shell-') && name !== CACHE)
      .map((name) => caches.delete(name)));
    await self.clients.claim();
  })());
});

self.addEventListener('message', (event) => {
  const data = event.data && typeof event.data === 'object' ? event.data : {};
  if (data.type === 'SKIP_WAITING') {
    event.waitUntil(self.skipWaiting());
    return;
  }
  if (data.type === 'GET_VERSION') {
    const reply = { type: 'VERSION', version: CACHE, scope: self.registration.scope };
    const port = event.ports && event.ports[0];
    if (port) port.postMessage(reply);
    else if (event.source && typeof event.source.postMessage === 'function') event.source.postMessage(reply);
  }
});

self.addEventListener('fetch', (event) => {
  const request = event.request;
  if (request.method !== 'GET' || request.headers.has('Authorization')) return;
  const url = new URL(request.url);

  if (request.mode === 'navigate') {
    if (url.origin + url.pathname !== INDEX && url.origin + url.pathname !== self.registration.scope) return;
    event.respondWith((async () => {
      try {
        return await fetch(request);
      } catch {
        const cache = await caches.open(CACHE);
        return (await cache.match(INDEX)) || Response.error();
      }
    })());
    return;
  }

  if (!STATIC_ASSETS.has(url.href)) return;
  const code = /\.(?:js|css|webmanifest)$/i.test(url.pathname);
  event.respondWith((async () => {
    const cache = await caches.open(CACHE);
    const cached = await cache.match(request);
    if (code && cached) {
      // The controlled page keeps using the modules that belong to the worker
      // version it is actually running; a mixed old/new module graph cannot be
      // confirmed against the waiting worker.
      return cached;
    }
    if (!code && cached) return cached;
    try {
      const response = await fetch(request);
      if (response.ok) cache.put(request, response.clone());
      return response;
    } catch {
      return cached || Response.error();
    }
  })());
});





