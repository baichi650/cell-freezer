// Hash router. Screens are rendered by app.js; this module owns URL and history metadata.

const HISTORY_KEY = '__freezerNavigationV1';
let renderer = null;
let activeEntry = null;
let nextEntryId = 1;

export function setRenderer(fn) {
  renderer = fn;
}

export function currentPath() {
  return window.location.hash || '#/home';
}

function normalizePath(path) {
  const target = String(path || '/home');
  return target.startsWith('#') ? target : `#${target}`;
}

function historyUrl(path) {
  return `${window.location.pathname}${window.location.search}${normalizePath(path)}`;
}

function readEntry(state = window.history.state) {
  const entry = state && typeof state === 'object' ? state[HISTORY_KEY] : null;
  return entry && entry.version === 1 && typeof entry.route === 'string' ? entry : null;
}

function stateWithEntry(entry) {
  const current = window.history.state;
  const state = current && typeof current === 'object' ? { ...current } : {};
  state[HISTORY_KEY] = entry;
  return state;
}

function newEntry(route, parentRoute = null, extra = {}) {
  return {
    version: 1,
    id: `${Date.now()}-${nextEntryId++}`,
    route: normalizePath(route),
    parentRoute: parentRoute ? normalizePath(parentRoute) : null,
    layer: null,
    baseParentRoute: null,
    rootSentinel: false,
    ...extra,
  };
}

function writeEntry(entry, { replace = false } = {}) {
  const url = historyUrl(entry.route);
  const state = stateWithEntry(entry);
  if (replace) window.history.replaceState(state, '', url);
  else window.history.pushState(state, '', url);
  activeEntry = entry;
}

/** Mark the current document entry as an app route, preserving existing state. */
export function initializeNavigation() {
  const route = currentPath();
  const existing = readEntry();
  if (existing && existing.route === route) {
    activeEntry = existing;
    return existing;
  }
  const entry = newEntry(route);
  writeEntry(entry, { replace: true });
  return entry;
}

/** A duplicate root entry lets a PWA observe the first root Back before leaving. */
export function ensureRootSentinel() {
  if (currentPath() !== '#/home') return false;
  const current = activeEntry || initializeNavigation();
  if (current.route !== '#/home' || current.rootSentinel || current.layer) return false;
  const sentinel = newEntry('#/home', current.parentRoute, {
    rootSentinel: true,
    baseParentRoute: current.baseParentRoute,
  });
  writeEntry(sentinel);
  return true;
}

/** Push a same-URL logical layer (for example, an opened rack) onto history. */
export function pushViewState(layer) {
  const route = currentPath();
  const current = activeEntry || initializeNavigation();
  if (current.layer === layer && current.route === route) return current;
  const entry = newEntry(route, route, {
    layer: String(layer || 'view'),
    baseParentRoute: current.layer ? current.baseParentRoute : current.parentRoute,
  });
  writeEntry(entry);
  return entry;
}

/** Remove a logical layer when the user leaves it via a non-Back navigation. */
export function replaceViewState(layer = '') {
  const current = activeEntry || readEntry();
  if (!current || (layer && current.layer !== layer)) return false;
  const entry = newEntry(current.route, current.layer ? current.baseParentRoute : current.parentRoute, {
    baseParentRoute: null,
  });
  writeEntry(entry, { replace: true });
  return true;
}

/** Keep the router's active entry in sync after an accepted browser traversal. */
export function syncNavigationFromHistory(state = window.history.state) {
  const entry = readEntry(state);
  if (!entry || entry.route !== currentPath()) {
    activeEntry = null;
    return initializeNavigation();
  }
  activeEntry = entry;
  return entry;
}

/** Re-arm the route that was visible before popstate consumed an overlay dismissal. */
export function restoreActiveEntry() {
  const entry = activeEntry || initializeNavigation();
  writeEntry(entry);
  return entry;
}

export function getNavigationEntry(state = window.history.state) {
  return readEntry(state);
}

/**
 * Return the deterministic target represented by this entry, or the supplied fallback.
 * A same-route target is valid only for a pushed logical layer.
 */
export function backTarget(fallback = '/home') {
  const entry = activeEntry || readEntry();
  if (!entry || entry.route !== currentPath()) return fallback;
  if (entry.layer && entry.parentRoute === entry.route) return entry.route;
  if (entry.parentRoute && entry.parentRoute !== entry.route) return entry.parentRoute;
  return fallback;
}

/**
 * Traverse one known in-app history entry. Deep links without app metadata use fallback.
 * @returns {boolean} true when history traversal was requested, otherwise false.
 */
export function goBack(fallback = '/home') {
  const entry = activeEntry || readEntry();
  const canTraverse = Boolean(entry && entry.route === currentPath() && (
    entry.layer && entry.parentRoute === entry.route
    || entry.parentRoute && entry.parentRoute !== entry.route
  ));
  if (canTraverse && window.history.length > 1) {
    window.history.back();
    return true;
  }
  navigate(fallback, { replace: true, parentRoute: null });
  return false;
}

export function navigate(path, options = {}) {
  const target = normalizePath(path);
  const from = currentPath();
  const current = activeEntry || readEntry();
  const targetIsBox = target.startsWith('#/box/');
  const fromIsBox = from.startsWith('#/box/');
  // A container is a leaf screen: switching from one container to another
  // replaces the current entry instead of stacking containers. Otherwise Back
  // would walk box -> box -> box instead of returning to the list that opened
  // the first container.
  const replace = Boolean(options.replace) || (targetIsBox && fromIsBox);

  if (!replace && target === from) {
    if (options.render !== false && renderer) renderer();
    return;
  }

  const parentRoute = Object.prototype.hasOwnProperty.call(options, 'parentRoute')
    ? options.parentRoute
    : (replace ? current?.parentRoute || null : from);
  const entry = newEntry(target, parentRoute, {
    rootSentinel: false,
  });
  writeEntry(entry, { replace });
  if (options.render !== false && renderer) renderer();
}

export function parseRoute() {
  const raw = window.location.hash.replace(/^#/, '') || '/home';
  const [pathPart, queryPart] = raw.split('?');
  const segments = pathPart.split('/').filter(Boolean);
  const params = new URLSearchParams(queryPart || '');
  if (!segments.length || segments[0] === 'home') {
    return { name: 'home', folderId: params.get('folder') || null, params };
  }
  if (segments[0] === 'box') {
    return { name: 'box', boxId: segments[1] || '', pos: params.get('pos') || '', params };
  }
  if (segments[0] === 'search') return { name: 'search', params };
  if (segments[0] === 'account') {
    if (segments[1] === 'users') return { name: 'admin-users', params };
    if (segments[1] === 'permissions') return { name: 'admin-permissions', params };
    if (segments[1] === 'backup') return { name: 'admin-backup', params };
    return { name: 'account', params };
  }
  if (segments[0] === 'mcp') return { name: 'mcp', params };
  if (segments[0] === 'settings') return { name: 'settings', params };
  return { name: 'home', folderId: null, params };
}

export function goHome(folderId = null) {
  navigate(folderId ? `/home?folder=${encodeURIComponent(folderId)}` : '/home');
}

export function goBox(boxId, pos = '') {
  navigate(`/box/${encodeURIComponent(boxId)}${pos ? `?pos=${encodeURIComponent(pos)}` : ''}`);
}
