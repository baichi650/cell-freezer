/*
 * FreezerPWA - install / update / connectivity helper for the Freezer web app.
 *
 * Plain script, no bundler, no framework, no dependencies. It is intentionally
 * small and passive: it registers the service worker, observes installability,
 * connectivity and update state, and lets the PAGE decide when an update may be
 * activated. It never touches business state, never calls the app's APIs and
 * never reloads the document on its own.
 *
 * Global: window.FreezerPWA
 *
 *   install()                    -> Promise<{ok, reason?}>  native prompt or a
 *                                   browser-menu hint (never a modal loop)
 *   canInstall                   -> bool   (also emits 'freezer:pwa-installable')
 *   isInstalled                  -> bool   (display-mode / navigator.standalone)
 *   isStandalone                 -> alias of isInstalled
 *   updateAvailable              -> bool
 *   requestUpdateActivation(opts)-> Promise<{ok, reason}>
 *   allowUpdate()                -> Promise<{ok}>  posts SKIP_WAITING now
 *   shouldDeferUpdate(cb?)       -> bool  (default checks _formDirty /
 *                                   serverSaveInFlight / serverPendingSaveCount)
 *   subscribe(listener)          -> unsubscribe function
 *
 * Events fired on window (CustomEvent, bubbles:false). The last two are the
 * contract the page should listen for; the freezer:-prefixed aliases exist so a
 * listener can be namespaced:
 *   freezer:pwa-installable     detail {canInstall}
 *   freezer:pwa-install-result  detail {outcome}
 *   freezer:pwa-update-available detail {waiting:true}
 *   freezer:pwa-update-activated detail {reloaded:false}
 *   freezer:pwa-controller-change detail {hadController}
 *   SYNC_REQUESTED              detail {reason, source}        (+ freezer:sync-requested)
 *   ONLINE_STATUS_CHANGED       detail {online, at, changed}   (+ freezer:online-status-changed)
 *   freezer:pwa-offline / freezer:pwa-online  detail {online, at}
 *
 * The 'controllerchange' handler deliberately only *emits an event*. The page
 * owns the refresh decision: it can finish a save, then reload when it is safe.
 */
(function (window, document) {
    'use strict';

    if (!window || !document) return;
    if (window.FreezerPWA && window.FreezerPWA.__freezerPwa) return;

    var SW_PATH = './pwa/sw.js';
    var INSTALL_DISMISS_KEY = 'freezer.pwa.installHintDismissedAt';
    var INSTALL_HINT_COOLDOWN_MS = 7 * 24 * 60 * 60 * 1000;
    var UPDATE_POLL_MS = 60 * 60 * 1000;

    var state = {
        registered: false,
        registration: null,
        swContainer: null,
        waitingWorker: null,
        installing: false,
        updateAvailable: false,
        canInstall: false,
        deferredPrompt: null,
        online: typeof navigator === 'object' && navigator ? navigator.onLine !== false : true,
        listeners: [],
        lastError: ''
    };

    function emit(name, detail) {
        var payload = detail || {};
        try {
            window.dispatchEvent(new CustomEvent(name, { detail: payload }));
        } catch (error) {
            /* Older engines without CustomEvent constructor. */
            try {
                var legacy = document.createEvent('CustomEvent');
                legacy.initCustomEvent(name, false, false, payload);
                window.dispatchEvent(legacy);
            } catch (nested) { /* give up quietly */ }
        }
        for (var index = 0; index < state.listeners.length; index++) {
            try {
                state.listeners[index](name, payload);
            } catch (error) { /* a broken listener must not break the rest */ }
        }
    }

    function subscribe(listener) {
        if (typeof listener !== 'function') return function () {};
        state.listeners.push(listener);
        return function () {
            var at = state.listeners.indexOf(listener);
            if (at >= 0) state.listeners.splice(at, 1);
        };
    }

    function isStandalone() {
        try {
            if (window.matchMedia) {
                if (window.matchMedia('(display-mode: standalone)').matches) return true;
                if (window.matchMedia('(display-mode: fullscreen)').matches) return true;
                if (window.matchMedia('(display-mode: minimal-ui)').matches) return true;
            }
        } catch (error) { /* ignore */ }
        if (window.navigator && window.navigator.standalone === true) return true;
        return false;
    }

    function secureContextOk() {
        if (window.isSecureContext) return true;
        try {
            var host = window.location.hostname;
            return host === 'localhost' || host === '127.0.0.1' || host === '[::1]';
        } catch (error) {
            return false;
        }
    }

    function serviceWorkerSupported() {
        return !!(window.navigator && 'serviceWorker' in window.navigator);
    }

    /* --------------------------------------------------------------- register */

    /* Where sw.js is served from decides how far its scope may reach: without a
     * Service-Worker-Allowed response header, the maximum scope of
     * /pwa/sw.js is /pwa/, and asking for '/' rejects with a SecurityError and
     * installs NOTHING. So the app-root scope is attempted first and the
     * worker-directory scope is the fallback. Deployment note for the static
     * handler: send `Service-Worker-Allowed: /` on /pwa/sw.js to get the full
     * scope (then navigation fallback covers the app HTML); without it the PWA
     * still installs, precaches the shell and serves /pwa/* offline, and the
     * page keeps working online. */
    var SCOPE_CANDIDATES = ['./', './pwa/'];

    function registerWithFallback(index, attempts) {
        if (index >= SCOPE_CANDIDATES.length) {
            state.lastError = 'scope_rejected';
            return Promise.resolve({ ok: false, reason: 'register_failed', attempts: attempts });
        }
        var scope = SCOPE_CANDIDATES[index];
        return window.navigator.serviceWorker.register(SW_PATH, { scope: scope })
            .then(function (registration) {
                return { registration: registration, scope: scope, attempts: attempts };
            })
            .catch(function (error) {
                var name = error && error.name;
                attempts.push({ scope: scope, error: name || String(error) });
                /* Only a scope rejection is worth retrying narrower; anything
                 * else (unsupported MIME, 404) fails the same way again. */
                if (name === 'SecurityError') return registerWithFallback(index + 1, attempts);
                return { error: error };
            });
    }

    function register() {
        if (!secureContextOk() || !serviceWorkerSupported()) {
            state.lastError = secureContextOk() ? 'service_worker_unsupported' : 'insecure_context';
            return Promise.resolve({ ok: false, reason: state.lastError });
        }
        if (state.registered && state.registration) {
            return Promise.resolve({ ok: true, registration: state.registration, reused: true });
        }

        state.attempts = [];
        return registerWithFallback(0, [])
            .then(function (outcome) {
                if (!outcome || !outcome.registration) {
                    state.lastError = 'register_failed';
                    return {
                        ok: false,
                        reason: 'register_failed',
                        message: String((outcome && outcome.error && outcome.error.message) || ''),
                        attempts: (outcome && outcome.attempts) || state.attempts
                    };
                }
                var registration = outcome.registration;
                state.registered = true;
                state.registration = registration;
                state.scope = outcome.scope;
                state.swContainer = window.navigator.serviceWorker;

                /* A worker already waiting at load time is an update that was
                 * installed while this page was open. */
                if (registration.waiting) {
                    markUpdateAvailable(registration.waiting);
                }

                registration.addEventListener('updatefound', function () {
                    var installing = registration.installing;
                    if (!installing) return;
                    state.installing = true;
                    installing.addEventListener('statechange', function () {
                        if (installing.state === 'installed') {
                            state.installing = false;
                            if (window.navigator.serviceWorker.controller) {
                                markUpdateAvailable(installing);
                            }
                        } else if (installing.state === 'redundant') {
                            state.installing = false;
                        }
                    });
                });

                /* Poll for a new deployment while the app stays open. Cheap: the
                 * browser revalidates sw.js itself. */
                if (UPDATE_POLL_MS > 0) {
                    window.setInterval(function () {
                        if (!registration || !registration.update) return;
                        registration.update().catch(function () { /* offline is fine */ });
                    }, UPDATE_POLL_MS);
                }

                return { ok: true, registration: registration, scope: state.scope };
            });
    }

    function markUpdateAvailable(worker) {
        if (!worker) return;
        state.waitingWorker = worker;
        if (state.updateAvailable) return;
        state.updateAvailable = true;
        emit('freezer:pwa-update-available', { waiting: true });
    }

    function allowUpdate(options) {
        var opts = options || {};
        var worker = state.waitingWorker
            || (state.registration && state.registration.waiting)
            || null;

        if (!worker) {
            state.updateAvailable = false;
            return Promise.resolve({ ok: false, reason: 'no_waiting_worker' });
        }

        try {
            worker.postMessage({ type: 'SKIP_WAITING', reason: String(opts.reason || 'page_allowed') });
        } catch (error) {
            return Promise.resolve({ ok: false, reason: 'post_failed', message: String(error && error.message || error) });
        }
        return Promise.resolve({ ok: true });
    }

    /* Default defer predicate. The application's globals are read at call time,
     * so a page that defines them later still works; when they are missing the
     * answer is "not busy" rather than "never update". */
    function defaultDeferPredicate() {
        try {
            if (window._formDirty === true) return true;
            if (window.serverSaveInFlight === true) return true;
            if (Number(window.serverPendingSaveCount || 0) > 0) return true;
        } catch (error) { /* ignore */ }
        return false;
    }

    function shouldDeferUpdate(predicate) {
        if (typeof predicate === 'function') {
            try {
                return predicate() === true;
            } catch (error) {
                return true; /* an unknown error means "do not interrupt" */
            }
        }
        return defaultDeferPredicate();
    }

    /* The page calls this when the user taps "更新". It refuses to promote a
     * waiting worker while work is unsaved, so no draft is ever lost to a
     * surprise reload. */
    function requestUpdateActivation(options) {
        var opts = options || {};
        if (!state.updateAvailable && !(state.registration && state.registration.waiting)) {
            return Promise.resolve({ ok: false, reason: 'no_update' });
        }
        var predicate = typeof opts.shouldDefer === 'function'
            ? opts.shouldDefer
            : opts.deferCheck;
        if (opts.force !== true && shouldDeferUpdate(predicate)) {
            return Promise.resolve({ ok: false, reason: 'deferred' });
        }
        return allowUpdate({ reason: opts.reason || 'user_requested' });
    }

    /* --------------------------------------------------------------- install */

    function installHintRecentlyDismissed() {
        try {
            var raw = window.localStorage && window.localStorage.getItem(INSTALL_DISMISS_KEY);
            if (!raw) return false;
            var at = Number(raw);
            if (!isFinite(at) || at <= 0) return false;
            return (Date.now() - at) < INSTALL_HINT_COOLDOWN_MS;
        } catch (error) {
            return false;
        }
    }

    function dismissInstallHint() {
        try {
            if (window.localStorage) {
                window.localStorage.setItem(INSTALL_DISMISS_KEY, String(Date.now()));
            }
        } catch (error) { /* ignore */ }
    }

    function install() {
        if (isStandalone()) {
            return Promise.resolve({ ok: false, reason: 'already_standalone' });
        }
        if (state.deferredPrompt) {
            var prompt = state.deferredPrompt;
            state.deferredPrompt = null;
            state.canInstall = false;
            try {
                prompt.prompt();
            } catch (error) {
                return Promise.resolve({ ok: false, reason: 'prompt_failed' });
            }
            return Promise.resolve(prompt.userChoice).then(function (choice) {
                var outcome = choice && choice.outcome ? choice.outcome : 'unknown';
                if (outcome !== 'accepted') dismissInstallHint();
                emit('freezer:pwa-install-result', { outcome: outcome });
                return { ok: outcome === 'accepted', reason: outcome };
            });
        }
        /* No native prompt (iOS Safari, Firefox, already dismissed): tell the
         * caller to show the browser-menu instructions instead of pretending. */
        return Promise.resolve({ ok: false, reason: 'no_prompt', hint: 'browser_menu' });
    }

    /* ----------------------------------------------------------- connectivity */

    function publishOnlineStatus(source) {
        var online = !!(window.navigator && window.navigator.onLine !== false);
        var changed = online !== state.online;
        state.online = online;
        var detail = { online: online, at: new Date().toISOString(), changed: changed, source: source || 'event' };
        emit('ONLINE_STATUS_CHANGED', detail);
        emit('freezer:online-status-changed', detail);
        emit(online ? 'freezer:pwa-online' : 'freezer:pwa-offline', detail);
        if (changed && online) {
            requestSync('back-online', source || 'event');
        }
        return detail;
    }

    /* The canonical "please revalidate now" signal for the application. Fired
     * once per meaningful transition (back online, tab visible again, explicit
     * request); the page decides what - if anything - to refetch. */
    function requestSync(reason, source) {
        emit('SYNC_REQUESTED', { reason: String(reason || 'manual'), source: String(source || 'pwa') });
        emit('freezer:sync-requested', { reason: String(reason || 'manual'), source: String(source || 'pwa') });
    }

    function bindEvents() {
        window.addEventListener('online', function () { publishOnlineStatus('window.online'); });
        window.addEventListener('offline', function () { publishOnlineStatus('window.offline'); });

        window.addEventListener('beforeinstallprompt', function (event) {
            event.preventDefault();
            state.deferredPrompt = event;
            state.canInstall = true;
            emit('freezer:pwa-installable', { canInstall: true, dismissed: installHintRecentlyDismissed() });
        });

        window.addEventListener('appinstalled', function () {
            state.deferredPrompt = null;
            state.canInstall = false;
            dismissInstallHint();
            emit('freezer:pwa-install-result', { outcome: 'installed' });
            emit('freezer:pwa-installable', { canInstall: false });
        });

        /* Ask the browser which install surface exists for a cold load. */
        try {
            if (window.matchMedia) {
                var standaloneQuery = window.matchMedia('(display-mode: standalone)');
                var onChange = function () {
                    state.canInstall = !isStandalone() && !!state.deferredPrompt;
                    emit('freezer:pwa-installable', { canInstall: state.canInstall });
                };
                if (standaloneQuery.addEventListener) standaloneQuery.addEventListener('change', onChange);
                else if (standaloneQuery.addListener) standaloneQuery.addListener(onChange);
            }
        } catch (error) { /* ignore */ }

        if (serviceWorkerSupported() && window.navigator.serviceWorker) {
            window.navigator.serviceWorker.addEventListener('controllerchange', function () {
                /* The new worker took over. Do NOT reload here: the page decides.
                 * It may still be saving, or have an unsaved form. */
                state.waitingWorker = null;
                state.updateAvailable = false;
                emit('freezer:pwa-update-activated', { reloaded: false });
                emit('freezer:pwa-controller-change', { hadController: true });
            });
        }

        /* Coming back to the foreground is a natural moment to revalidate state,
         * not a reason to reload. The "came back online" case already fired a
         * SYNC_REQUESTED inside publishOnlineStatus(). */
        document.addEventListener('visibilitychange', function () {
            if (document.visibilityState !== 'visible') return;
            var detail = publishOnlineStatus('visibilitychange');
            if (detail.changed) return;
            if (detail.online) requestSync('visible', 'visibilitychange');
        });
    }

    /* The offline store is a separate file so a page that only needs install /
     * update behaviour does not pay for IndexedDB code. This injects it on
     * demand; it resolves with the global or null, never rejects. */
    var offlineStorePromise = null;
    function ensureOfflineStore() {
        if (window.FreezerOfflineStore) return Promise.resolve(window.FreezerOfflineStore);
        if (offlineStorePromise) return offlineStorePromise;
        offlineStorePromise = new Promise(function (resolve) {
            try {
                var script = document.createElement('script');
                script.src = './pwa/offline-store.js';
                script.async = true;
                script.onload = function () { resolve(window.FreezerOfflineStore || null); };
                script.onerror = function () { resolve(null); };
                (document.head || document.documentElement).appendChild(script);
            } catch (error) {
                resolve(null);
            }
        });
        return offlineStorePromise;
    }

    function bootstrap() {
        bindEvents();
        /* Registration must never block first paint or the app's own bootstrap. */
        if (document.readyState === 'complete' || document.readyState === 'interactive') {
            window.setTimeout(function () { register(); }, 0);
        } else {
            document.addEventListener('DOMContentLoaded', function () {
                window.setTimeout(function () { register(); }, 0);
            }, { once: true });
        }
        return register;
    }

    var api = {
        __freezerPwa: true,
        version: '1.0.0',
        swPath: SW_PATH,
        /* The scope actually granted at registration; null until registered. */
        scope: function () { return state.scope || null; },
        scopeCandidates: SCOPE_CANDIDATES.slice(),
        attempts: function () { return (state.attempts || []).slice(); },
        register: register,
        install: install,
        isInstalled: isStandalone,
        isStandalone: isStandalone,
        isSecureContext: secureContextOk,
        supported: function () { return secureContextOk() && serviceWorkerSupported(); },
        isOnline: function () { return !!state.online; },
        offlineStore: function () { return ensureOfflineStore(); },
        requestSync: requestSync,
        allowUpdate: allowUpdate,
        requestUpdateActivation: requestUpdateActivation,
        shouldDeferUpdate: shouldDeferUpdate,
        dismissInstallHint: dismissInstallHint,
        shouldShowInstallHint: function () {
            if (isStandalone()) return false;
            if (installHintRecentlyDismissed()) return false;
            return state.canInstall;
        },
        subscribe: subscribe,
        state: function () {
            return {
                online: state.online,
                registered: state.registered,
                scope: state.scope || null,
                canInstall: state.canInstall,
                updateAvailable: state.updateAvailable,
                isInstalled: isStandalone(),
                lastError: state.lastError
            };
        }
    };

    /* Live view of the mutable flags: reading FreezerPWA.canInstall must reflect
     * what just happened, not the value captured at load time. */
    Object.defineProperty(api, 'canInstall', {
        enumerable: true,
        get: function () { return state.canInstall; }
    });
    Object.defineProperty(api, 'updateAvailable', {
        enumerable: true,
        get: function () { return state.updateAvailable; }
    });
    Object.defineProperty(api, 'online', {
        enumerable: true,
        get: function () { return state.online; }
    });
    Object.defineProperty(api, 'registration', {
        enumerable: false,
        get: function () { return state.registration; }
    });

    window.FreezerPWA = api;

    if (document.readyState === 'complete') {
        bootstrap();
    } else {
        document.addEventListener('DOMContentLoaded', bootstrap, { once: true });
    }
}(typeof window !== 'undefined' ? window : null, typeof document !== 'undefined' ? document : null));
