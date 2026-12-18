// Application shell: boot, routing, drawer, tabs, polling and session lifecycle.

import { api, ApiError, CONNECTION_RETRY_DELAYS, friendlyError, isConnectionFailure } from './api.js';
import {
  applyBootstrap, applyChanges, beginScopeVerification, boxAccessState, fridgeForFolder,
  isBoxAccessible, resetState, state,
} from './model.js';
import {
  ensureRootSentinel, getNavigationEntry, goBack, goBox, goHome, initializeNavigation,
  navigate, parseRoute, replaceViewState, restoreActiveEntry, setRenderer, syncNavigationFromHistory,
} from './router.js';
import { store } from './store.js';
import { configureDisplayTranslation, refreshTranslatedLabels, resumeDisplayTranslation, setDisplayTranslationPaused, translationDisplayState } from './translation.js';
import { $, esc, icon } from './util.js';
import { closeTopSheet, confirmDialog, toast } from './ui.js';
import { invalidateScopeSnapshot, refreshBootstrap, refreshBox, refreshPendingCount, retryPendingLogs } from './write.js';
import { renderSidebar } from './views/tree.js';
import { checkLoginConnection, showLogin, hideLogin } from './screens/login.js';
import { renderHome, openTreeFolder, clearFolderSelection, clearRackSelection, disposeHomeSwitchers, homeView } from './screens/home.js';
import { disposeBoxLayout, pollBox, renderBox } from './screens/box.js';
import { disposeSearch, renderSearch } from './screens/search.js';
import { initPwaUpdates, initUpdateUI, renderAccount, scheduleAutoCheck } from './screens/account.js';
import { applyAppearance, renderSettings } from './screens/settings.js';
import { renderMcp } from './screens/mcp.js';
import {
  renderAdminBackup, renderAdminPermissions, renderAdminUsers,
} from './screens/admin.js';
import { openCreateBox, openCreateFolder, openManageBox, openManageFolder, openNodeActions } from './screens/manage.js';

import { htmlText, t } from './i18n.js';
import { APP_VERSION } from './util.js';

let booted = false;
let refreshing = null;
let lastRouteKey = '';
let translatedRenderPending = false;
const activePointers = new Set();
let pollTimer = 0;
let logTimer = 0;
let polling = false;
let retryingConnection = false;
let connectionRetryTimer = 0;
let connectionWarningTimer = 0;
let hashRenderTimer = 0;
const CONNECTION_WARNING_DELAY = 12000;

const TABS = [
  { key: 'tree', label: '文件树', icon: 'folder' },
  { key: 'fridge', label: '冰箱', icon: 'box' },
  { key: 'search', label: '搜索', icon: 'search' },
  { key: 'account', label: '用户', icon: 'user' },
];

const ctx = {
  render,
  refresh,
  openBox: (boxId, pos = '') => {
    if (state.scopeCheckPending) { toast(t('正在核验访问权限，请稍候')); return; }
    if (!isBoxAccessible(boxId)) { toast(t('该容器已不可访问')); return; }
    goBox(boxId, pos);
  },
  goHome: () => goHome(null),
  openDrawer,
  closeDrawer,
  back,
  logout,
  navigate,
};

function tabbarHtml(active) {
  return TABS.map((tab) => `
    <button class="tab ${tab.key === active ? 'active' : ''}" type="button" data-tab="${tab.key}"
      aria-current="${tab.key === active ? 'page' : 'false'}">
      ${icon(tab.icon)}<span>${htmlText(tab.label)}</span>
    </button>`).join('');
}

function activeTab(route) {
  if (route.name === 'search') return 'search';
  if (route.name === 'account' || route.name.startsWith('admin-') || route.name === 'settings' || route.name === 'mcp') return 'account';
  if (route.name === 'home' && route.folderId) return 'tree';
  return 'fridge';
}

function updateTabbar(route) {
  const bar = $('#tabbar');
  const active = activeTab(route);
  bar.innerHTML = tabbarHtml(active);
  bar.querySelectorAll('[data-tab]').forEach((button) => {
    button.addEventListener('click', () => {
      const key = button.dataset.tab;
      if (key === 'tree') {
        // ≥1024px 是常驻侧栏，没有"开/关"这回事，只负责回文件树
        if (window.innerWidth >= 1024) {
          if (route.name !== 'home') goHome(null);
          return;
        }
        // 抽屉形态：同一个入口要能开也能关（再点一次收起）
        if ($('#app-shell').classList.contains('sidebar-open')) {
          closeDrawer();
          return;
        }
        if (route.name !== 'home') goHome(null);
        openDrawer();
        return;
      }
      closeDrawer();
      if (key === 'fridge') {
        replaceViewState('rack');
        clearFolderSelection();
        clearRackSelection();
        if (fridgeForFolder(route.folderId)) navigate('/home', { replace: true });
        else goHome(null);
        return;
      }
      if (key === 'search') navigate('/search');
      if (key === 'account') navigate('/account');
    });
  });
}

function openDrawer() {
  const shell = $('#app-shell');
  shell.classList.add('sidebar-open');
  const scrim = $('#scrim');
  if (scrim && window.innerWidth < 1024) {
    scrim.hidden = false;
    requestAnimationFrame(() => scrim.classList.add('show'));
  }
  document.body.classList.add('drawer-open');
}

function closeDrawer() {
  const shell = $('#app-shell');
  shell.classList.remove('sidebar-open');
  const scrim = $('#scrim');
  if (scrim) {
    scrim.classList.remove('show');
    setTimeout(() => { if (!scrim.classList.contains('show')) scrim.hidden = true; }, 220);
  }
  document.body.classList.remove('drawer-open');
}

function closeTopLayer() {
  // 网页自己管理的弹层栈优先（含 dismissible:false 的输入弹层）
  if (closeTopSheet()) return true;
  const overlay = document.querySelector('#overlay-root .overlay');
  if (overlay) {
    const close = overlay.querySelector('[data-close]');
    if (close) close.click(); else overlay.remove();
    return true;
  }
  if (document.body.classList.contains('drawer-open')) {
    closeDrawer();
    return true;
  }
  return false;
}

// 根层双击返回窗口。Android 通过原生钩子触发，PWA 通过 root sentinel + popstate 触发。
const BACK_EXIT_WINDOW_MS = 2000;
let lastBackAt = 0;
let pwaRootBackTimer = 0;
let pwaExitTraversing = false;

function isRootRoute(route) {
  return route.name === 'home' && !route.folderId;
}

function hasOpenRack() {
  return Object.keys(homeView.rackByFridge || {}).some((key) => Boolean(homeView.rackByFridge[key]));
}

function fallbackParent(route) {
  if (route.name === 'home' && route.folderId) {
    if (fridgeForFolder(route.folderId)) return '/home';
    const folder = state.folderMap[route.folderId];
    return folder?.parentId
      ? `/home?folder=${encodeURIComponent(folder.parentId)}`
      : '/home';
  }
  if (route.name === 'settings' || route.name.startsWith('admin-')) return '/account';
  return '/home';
}

function resetRootBackWindow() {
  lastBackAt = 0;
  pwaExitTraversing = false;
  if (pwaRootBackTimer) clearTimeout(pwaRootBackTimer);
  pwaRootBackTimer = 0;
}

function schedulePwaRootSentinelRestore(pressedAt) {
  if (pwaRootBackTimer) clearTimeout(pwaRootBackTimer);
  pwaRootBackTimer = setTimeout(() => {
    pwaRootBackTimer = 0;
    if (lastBackAt !== pressedAt || pwaExitTraversing) return;
    const route = parseRoute();
    if (isRootRoute(route) && !hasOpenRack()) {
      resetRootBackWindow();
      ensureRootSentinel();
    }
  }, BACK_EXIT_WINDOW_MS + 25);
}

/** The common logical unwind used by AppBar buttons and the Android back hook. */
function performBack(source = 'ui') {
  if (closeTopLayer()) {
    resetRootBackWindow();
    return true;
  }

  const route = parseRoute();
  if (route.name === 'home' && hasOpenRack()) {
    resetRootBackWindow();
    const entry = getNavigationEntry();
    if (entry?.layer === 'rack') goBack('/home');
    else {
      clearRackSelection();
      render();
    }
    return true;
  }
  if (route.name === 'home' && route.folderId) {
    resetRootBackWindow();
    const fridge = fridgeForFolder(route.folderId);
    if (fridge && fridge.id !== route.folderId) openTreeFolder(fridge.id, { replace: true });
    else goBack(fallbackParent(route));
    return true;
  }
  if (route.name !== 'home') {
    resetRootBackWindow();
    goBack(fallbackParent(route));
    return true;
  }

  // Only a native Back key has a platform exit action. AppBar buttons never exit
  // the application from its root screen.
  if (source !== 'android') return false;
  const now = Date.now();
  if (now - lastBackAt <= BACK_EXIT_WINDOW_MS) {
    resetRootBackWindow();
    return false;
  }
  lastBackAt = now;
  toast(t("再按一次返回退出应用"), 'info', 1600);
  return true;
}

function handleAndroidBack() {
  return performBack('android');
}
window.__handleAndroidBack = handleAndroidBack;

function back() {
  performBack('ui');
}

function handlePopState(event) {
  // popstate has already traversed the URL. A transient layer consumes that
  // gesture by restoring the route entry that was active before the traversal.
  if (closeTopLayer()) {
    restoreActiveEntry();
    return;
  }

  const route = parseRoute();
  const entry = getNavigationEntry(event.state);

  // A rack is an in-memory view layered on the home URL. Its own history entry
  // is popped first; clear the view before rendering the underlying home screen.
  if (route.name === 'home' && hasOpenRack() && entry?.layer !== 'rack') {
    clearRackSelection();
    syncNavigationFromHistory(event.state);
    render();
    return;
  }

  if (!isNativeShell()) {
    const now = Date.now();
    if (pwaExitTraversing) {
      if (entry) {
        window.history.back();
        return;
      }
      pwaExitTraversing = false;
      return; // browser has reached a non-app entry; do not re-render the app
    }

    // A second browser Back after the root prompt walks past any older in-app
    // entries. The PWA cannot close its own browser process; this only leaves the
    // app's history when the host has an earlier entry.
    if (lastBackAt && now - lastBackAt <= BACK_EXIT_WINDOW_MS) {
      pwaExitTraversing = true;
      if (entry) {
        window.history.back();
        return;
      }
      resetRootBackWindow();
      return;
    }

    if (isRootRoute(route) && !hasOpenRack() && entry && !entry.rootSentinel) {
      syncNavigationFromHistory(event.state);
      lastBackAt = now;
      toast(t("再按一次返回退出应用"), 'info', 1600);
      schedulePwaRootSentinelRestore(now);
      return;
    }
  }

  resetRootBackWindow();
  syncNavigationFromHistory(event.state);
  render();
}

function updateConnectionBanner() {
  const banner = $('#connection-status');
  if (!banner) return;
  const button = $('#connection-retry');
  banner.hidden = !store.session || (!state.connectionWarning && !retryingConnection);
  $('#connection-message').textContent = !state.lastErrorAt
    ? t('正在检查服务器连接…')
    : state.ready && state.lastSyncAt
      ? t('离线只读 · 最近同步于 {0}', new Date(state.lastSyncAt).toLocaleString())
      : t('未连接服务器，当前没有可查看的缓存');
  $('#connection-message').title = state.lastError;
  button.textContent = retryingConnection ? t('正在重新连接…') : t('重试');
  button.disabled = retryingConnection;
  if (retryingConnection) button.setAttribute('aria-busy', 'true');
  else button.removeAttribute('aria-busy');
}

function clearConnectionRecovery() {
  clearTimeout(connectionRetryTimer);
  clearTimeout(connectionWarningTimer);
  connectionRetryTimer = 0;
  connectionWarningTimer = 0;
  state.connectionWarning = false;
}

function showConnectionWarning(session) {
  if (store.session !== session || !state.offline || state.connectionWarning) return;
  clearTimeout(connectionWarningTimer);
  connectionWarningTimer = 0;
  state.connectionWarning = true;
  render();
}

function scheduleConnectionRetry(session, attempt = 0) {
  connectionRetryTimer = setTimeout(async () => {
    connectionRetryTimer = 0;
    if (store.session !== session || !state.offline || document.hidden || navigator.onLine === false) return;
    const recovered = await refresh({ bootstrap: true, silent: true });
    if (recovered || store.session !== session || !state.offline) return;
    if (attempt + 1 < CONNECTION_RETRY_DELAYS.length) scheduleConnectionRetry(session, attempt + 1);
    else showConnectionWarning(session);
  }, CONNECTION_RETRY_DELAYS[attempt]);
}

function markConnectionFailed(error) {
  if (!store.session) return;
  state.offline = true;
  state.lastError = friendlyError(error);
  state.lastErrorAt = Date.now();
  setDisplayTranslationPaused(true);
  if (!state.connectionWarning && !connectionWarningTimer) {
    const session = store.session;
    connectionWarningTimer = setTimeout(() => showConnectionWarning(session), CONNECTION_WARNING_DELAY);
    scheduleConnectionRetry(session);
  }
  if (state.connectionWarning) updateConnectionBanner();
}

async function retryConnection() {
  if (!store.session || retryingConnection) return;
  const session = store.session;
  retryingConnection = true;
  updateConnectionBanner();
  try {
    const recovered = await refresh({ bootstrap: true, silent: true });
    if (recovered && store.session === session) toast(t('服务器已恢复连接'), 'success', 1800);
  } finally {
    if (store.session === session) {
      retryingConnection = false;
      updateConnectionBanner();
    }
  }
}

async function refresh(options = {}) {
  if (!store.session) return false;
  if (refreshing) return refreshing;
  const session = store.session;
  const recovering = state.offline;
  const bootstrap = recovering || options.bootstrap;
  refreshing = (async () => {
    const route = parseRoute();
    if (options.selectFolder !== undefined) {
      openTreeFolder(options.selectFolder, { render: false });
    }
    try {
      if (!bootstrap && route.name === 'box' && route.boxId) {
        await refreshBox(route.boxId);
      } else {
        await refreshBootstrap({
          onScopeChange: () => {
            dismissEditOverlays();
            reconcileScopeRoute();
          },
        });
      }
      if (store.session !== session) return false;
      state.lastError = '';
      state.offline = false;
      if (bootstrap) clearConnectionRecovery();
      if (recovering) {
        setDisplayTranslationPaused(false);
        resumeDisplayTranslation();
      }
      return true;
    } catch (error) {
      if (store.session !== session) return false;
      if (error.kind === 'unauthorized') return false;
      state.lastErrorAt = Date.now();
      state.lastError = error.message || t("同步失败");
      if (bootstrap || isConnectionFailure(error)) markConnectionFailed(error);
      else if (!options.silent) toast(state.lastError, 'error', 3200);
      return false;
    } finally {
      refreshing = null;
      if (store.session === session) render();
    }
  })();
  return refreshing;
}

async function logout(options = {}) {
  const silent = Boolean(options.silent);
  if (!silent) {
    try { await api.logout(); } catch { /* local logout still proceeds */ }
  }
  // An explicit sign-out also drops this account's cache (snapshot, drafts, pending
  // audit logs, last record). A silent 401 expiry keeps them: the same account can
  // log straight back in and losing typed input is worse than a stale cache
  // (`AuthRepository` in android-app keeps its Room data on 401).
  await store.endSession({ clearCache: !silent });
  api.setToken('');
  clearConnectionRecovery();
  retryingConnection = false;
  setDisplayTranslationPaused(false);
  configureDisplayTranslation(state.dataLang);
  translatedRenderPending = false;
  resetState();
  disposeHomeSwitchers();
  disposeBoxLayout();
  disposeSearch();
  closeDrawer();
  clearInterval(pollTimer);
  clearInterval(logTimer);
  pollTimer = 0;
  logTimer = 0;
  hideLogin();
  showLogin();
  $('#app-shell').classList.add('hidden');
  $('#tabbar').innerHTML = '';
  try { window.history.replaceState(null, '', window.location.pathname + window.location.search); } catch { /* ignore */ }
  if (!silent) toast(t("已退出登录"), 'info');
}

export async function onLoggedIn(options = {}) {
  initializeNavigation();
  resetRootBackWindow();
  applyAppearance();
  hideLogin();
  $('#app-shell').classList.remove('hidden');
  state.ready = false;
  state.offline = true;
  await loadCachedInventory();
  render();
  await refresh({ bootstrap: true });
  if (!store.session) return;
  await refreshPendingCount();
  if (!state.offline && state.pendingLogCount) retryPendingLogs().catch(() => {});
  // A user may tap 用户/搜索 while the post-login refresh is still running.
  // Do not force the route back to 冰箱 and overwrite that navigation.
  const currentRoute = parseRoute();
  if (currentRoute.name === 'home' && !currentRoute.folderId) goHome(null);
  render();
  startPolling();
  initUpdateUI();
  scheduleAutoCheck();
}

function updateTranslationStatus() {
  const element = $('#translation-status');
  if (!element) return;
  const state = translationDisplayState();
  const messages = {
    translating: t("正在翻译动态名称…"),
    offline: t("网络不可达，未加载译文会显示原文"),
    unavailable: t("翻译服务不可用，当前显示原文"),
  };
  const message = messages[state.state] || '';
  element.hidden = !message || store.session && (state.state === 'offline' || $('#connection-status')?.hidden === false);
  element.textContent = message;
  element.className = `translation-status ${state.state}`;
}

function render() {
  const initialRoute = parseRoute();
  if (!store.session) {
    if (initialRoute.name === 'mcp') {
      hideLogin();
      $('#app-shell').classList.remove('hidden');
      renderMcp(ctx, { standalone: true });
      return;
    }
    showLogin();
    return;
  }
  hideLogin();
  $('#app-shell').classList.remove('hidden');
  updateConnectionBanner();
  setDisplayTranslationPaused(state.offline);
  document.body.classList.add('app-ready');

  const route = parseRoute();
  if (route.name !== 'home') disposeHomeSwitchers();
  if (route.name !== 'box') disposeBoxLayout();
  if (route.name !== 'search') disposeSearch();
  applyAppearance();
  updateTabbar(route);
  const appbar = $('#appbar');
  if (appbar) appbar.className = 'appbar';

  // While the authorized view is being verified, do not paint old inventory
  // (home list, search hits, sidebar names): only the short verification notice
  // and the account/login paths stay available.
  const scopeBlocked = state.scopeCheckPending === true;
  if (scopeBlocked && (route.name === 'home' || route.name === 'search')) {
    if (route.name === 'home') disposeHomeSwitchers();
    else disposeSearch();
    const view = $('#view');
    if (view) {
      view.classList.remove('no-scroll');
      view.innerHTML = `<div class="view-inner"><div class="card"><div class="empty">
        <strong>${htmlText("正在核验访问权限…")}</strong>
        <p>${htmlText("账号的可见范围正在更新，核验完成前不展示旧的库存内容。")}</p>
      </div></div></div>`;
    }
    const sidebar = $('#sidebar');
    if (sidebar) sidebar.innerHTML = '';
    updateTranslationStatus();
    return;
  }

  if (route.name === 'box' && !route.boxId) { goHome(null); return; }

  // A box no longer present in the authorized view (revoked / placeholder /
  // deleted) must not keep rendering cached details: use the existing home
  // navigation instead. Pending verification is handled by the box screen.
  if (route.name === 'box' && state.ready && !state.scopeCheckPending
      && boxAccessState(route.boxId) === 'hidden') {
    state.currentBoxId = '';
    state.focusPos = '';
    disposeBoxLayout();
    dismissEditOverlays();
    goHome(null);
    return;
  }

  const key = window.location.hash || '/home';
  const changed = key !== lastRouteKey;
  if (changed) resetRootBackWindow();
  lastRouteKey = key;

  if (route.name === 'home') {
    renderHome(ctx, route, changed);
  } else if (route.name === 'box') {
    renderBox(ctx, route);
  } else if (route.name === 'search') {
    renderSearch(ctx);
  } else if (route.name === 'account' || state.offline && route.name.startsWith('admin-')) {
    renderAccount(ctx);
  } else if (route.name === 'mcp') {
    renderMcp(ctx);
  } else if (route.name === 'settings') {
    renderSettings(ctx);
  } else if (route.name === 'admin-users') {
    renderAdminUsers(ctx);
  } else if (route.name === 'admin-permissions') {
    renderAdminPermissions(ctx);
  } else if (route.name === 'admin-backup') {
    renderAdminBackup(ctx);
  } else {
    renderHome(ctx, route);
  }

  if (route.name !== 'home' && route.name !== 'mcp' && !scopeBlocked) {
    renderSidebar($('#sidebar'), {
      query: homeView.query,
      scope: homeView.scope,
      selectedFolderId: null,
      onSelectFolder: openTreeFolder,
      // 在抽屉里点容器 = 进入容器页，抽屉要收起（与原生端一致，
      // 也是 views/tree.js 里写明的约定：选文件夹保持打开，开容器才关）
      onOpenBox: (id) => {
        if (state.scopeCheckPending) { toast(t('正在核验访问权限，请稍候')); return; }
        if (!isBoxAccessible(id)) { toast(t('该容器已不可访问')); return; }
        if (window.innerWidth < 1024) closeDrawer();
        goBox(id);
      },
      onCreateFolder: (id) => openCreateFolder(id, ctx),
      onCreateBox: (id) => openCreateBox(id, ctx),
      onManageFolder: (id) => openNodeActions('folder', id, ctx),
      onManageBox: (id) => openNodeActions('box', id, ctx),
      onLongPressFolder: (id) => openNodeActions('folder', id, ctx),
      onLongPressBox: (id) => openNodeActions('box', id, ctx),
      onScopeChange: (scope) => { homeView.scope = scope; render(); },
      onClose: closeDrawer,
    });
  }

  if (changed && route.name !== 'home') {
    const view = $('#view');
    if (view) view.scrollTop = 0;
  }
  document.title = route.name === 'box'
    ? t("容器 · Freezer")
    : route.name === 'search'
      ? t("搜索 · Freezer")
      : route.name === 'account'
        ? t("账号 · Freezer")
        : route.name === 'mcp'
          ? t("MCP 配置 · Freezer")
          : 'Freezer';
  updateTranslationStatus();
  if (!isNativeShell() && isRootRoute(route) && !hasOpenRack()
      && !(lastBackAt && Date.now() - lastBackAt <= BACK_EXIT_WINDOW_MS)) {
    ensureRootSentinel();
  }
}

function renderTranslatedNames() {
  if (!store.session) return;
  updateTranslationStatus();
  refreshTranslatedLabels();
  translatedRenderPending = true;
  if (activePointers.size) return;
  if (document.activeElement?.matches('input, textarea, select, [contenteditable]')) return;
  if ($('#overlay-root')?.childElementCount) return;
  translatedRenderPending = false;
  render();
}

// ---------------------------------------------------------- scope (phase C) --
// The account-level scopeToken decides whether the cached view is still the
// account's authorized view. A changed or unknown token is never merged as a
// normal delta: the whole view is replaced by a fresh bootstrap first.
function rememberScopeCapability(probe) {
  if (probe && probe.capabilities && typeof probe.capabilities === 'object') {
    state.capabilities = probe.capabilities;
  }
  state.scopeSupported = Boolean(state.capabilities && state.capabilities.accountScope === true);
  if (!state.scopeSupported && state.scopeCheckPending) {
    // A legacy/unsupported backend cannot project a scope token. Keep the old
    // offline-snapshot behaviour instead of blocking reads forever; this is not
    // treated as a verified phase-C scope.
    state.scopeCheckPending = false;
    state.scopeKnown = Boolean(state.appliedScopeToken);
  }
}

function scopeNeedsVerification(probe) {
  if (!state.scopeSupported) return false;
  if (state.scopeCheckPending || !state.scopeKnown) return true;
  const token = typeof probe?.scopeToken === 'string' ? probe.scopeToken : '';
  return token !== state.appliedScopeToken;
}

function dismissEditOverlays() {
  let guard = 0;
  while (closeTopSheet() && guard < 8) guard += 1;
}

function reconcileScopeRoute() {
  if (!state.scopeKnown) state.scopeSupported = false;
  const route = parseRoute();
  if (route.name !== 'box') return;
  if (boxAccessState(route.boxId) === 'ok') return;
  state.currentBoxId = '';
  state.focusPos = '';
  disposeBoxLayout();
  dismissEditOverlays();
  goHome(null);
}

async function verifyScope(session, stillCurrent) {
  beginScopeVerification();
  // Old view (and any open edit sheet) is no longer trustworthy.
  dismissEditOverlays();
  render();
  // Remove the persisted old view before the network attempt: even if the full
  // read fails or the app restarts offline, a known-revoked snapshot must not
  // become restorable. In-flight saves settle first; drafts are kept.
  try { await invalidateScopeSnapshot(); } catch { /* retried below/later */ }
  if (store.session !== session) return;
  const generation = state.writeGeneration;
  try {
    await refreshBootstrap({
      isCurrent: () => store.session === session
        && state.writeGeneration === generation
        && (typeof stillCurrent === 'function' ? stillCurrent() : true),
      scopeChanged: true,
    });
  } catch (error) {
    if (store.session !== session || error?.kind === 'stale' || error?.kind === 'unauthorized') return;
    state.lastErrorAt = Date.now();
    state.lastError = error.message || t('访问范围核验失败');
    markConnectionFailed(error);
    render();
    return;
  }
  if (store.session !== session) return;
  reconcileScopeRoute();
  render();
}

async function verifyScopeOnResume() {
  if (!store.session || navigator.onLine === false) return false;
  const session = store.session;
  try {
    const probe = await api.stateVersion();
    if (store.session !== session) return false;
    rememberScopeCapability(probe);
    if (!scopeNeedsVerification(probe)) return false;
    await verifyScope(session, () => store.session === session);
    return true;
  } catch (error) {
    if (store.session === session && isConnectionFailure(error)) markConnectionFailed(error);
    return false;
  }
}

function startPolling() {
  if (pollTimer) return;
  pollTimer = setInterval(async () => {
    if (document.hidden || !store.session || refreshing || polling) return;
    if (navigator.onLine === false) return;
    if (state.offline) {
      if (connectionRetryTimer) return;
      await refresh({ bootstrap: true, silent: true });
      return;
    }
    polling = true;
    const session = store.session;
    const route = parseRoute();
    const overlay = document.querySelector('#overlay-root .overlay');
    const issuedHash = window.location.hash;
    try {
      // Scope is checked on every tick, including box pages and ordinary
      // overlays: a revoked box must not stay reachable just because a sheet is
      // open, and a permission change may carry no inventory revision at all.
      const probe = await api.stateVersion();
      if (store.session !== session || window.location.hash !== issuedHash) return;
      rememberScopeCapability(probe);
      if (scopeNeedsVerification(probe)) {
        await verifyScope(session, () => store.session === session && window.location.hash === issuedHash);
        return;
      }
      if (!overlay && route.name === 'box' && route.boxId) {
        await pollBox(ctx);
      } else if (!overlay && route.name === 'home') {
        const before = `${state.appliedRevision}|${state.appliedIndexHash}`;
        // Any write or overlay opened while this poll is in flight owns the
        // newer state: the answer is stale and must not be applied.
        const issuedGeneration = state.writeGeneration;
        const issuedApplied = state.appliedRevision;
        const issuedAppliedReady = state.appliedReady === true;
        const stillCurrent = () => store.session === session
          && state.writeGeneration === issuedGeneration
          && state.appliedRevision === issuedApplied
          && (state.appliedReady === true) === issuedAppliedReady
          && window.location.hash === issuedHash
          && !document.querySelector('#overlay-root .overlay');
        const datasetChanged = Boolean(probe?.datasetId) && Boolean(state.datasetId) && probe.datasetId !== state.datasetId;
        // Prefer the account-scoped token: it only moves for changes this user can
        // see, so hidden inventory activity never triggers a refresh here.
        let tokenChanged = false;
        const hasApplied = state.appliedReady === true;
        if (!hasApplied) {
          tokenChanged = true;
        } else if (probe?.syncToken) {
          tokenChanged = probe.syncToken !== state.appliedSyncToken;
        }
        const versionChanged = probe?.syncToken ? false : (
          Number(probe?.revision || 0) !== Number(state.appliedRevision || 0)
          || String(probe?.indexHash || '') !== String(state.appliedIndexHash || '')
        );
        if (datasetChanged || tokenChanged || versionChanged) {
          // Ask for just what changed; take a snapshot only when the server
          // cannot describe the delta (resync required, dataset replaced...).
          let applied = false;
          let stale = false;
          const canDelta = state.capabilities.completeChangesFeed === true;
          if (!datasetChanged && canDelta) {
            try {
              const delta = await api.changes(state.appliedRevision);
              if (!stillCurrent()) stale = true;
              else applied = applyChanges(delta);
            } catch (error) {
              applied = false;
            }
          }
          if (stale) return;
          if (!applied) {
            if (!stillCurrent()) return;
            await refreshBootstrap({ isCurrent: stillCurrent });
          }
          if (store.session === session && `${state.appliedRevision}|${state.appliedIndexHash}` !== before) render();
        }
      } else {
        const health = await api.health(session.origin);
        if (health?.ok !== true) throw new ApiError('offline', t('服务器响应格式不正确，请核对服务器地址'));
        if (health.storageReady === false) throw new ApiError('server', t('服务器可达，库存存储尚未就绪'));
      }
    } catch (error) {
      if (store.session === session && error.kind !== 'unauthorized' && error.kind !== 'stale') {
        markConnectionFailed(error);
      }
    } finally {
      polling = false;
    }
  }, 15000);

  logTimer = setInterval(async () => {
    if (document.hidden || !store.session || state.offline) return;
    const count = await refreshPendingCount();
    if (count) retryPendingLogs().catch(() => {});
  }, 60000);
}

function wireGlobal() {
  // A history traversal fires both popstate and hashchange. Let popstate own the
  // gesture (it may need to consume an overlay and restore the route entry), and
  // only use hashchange as a deferred fallback for direct hash edits. Without
  // this deferral the hashchange handler can sync the destination entry before
  // popstate sees the overlay, making Back close the sheet but also leave it.
  window.addEventListener('popstate', (event) => {
    if (hashRenderTimer) {
      clearTimeout(hashRenderTimer);
      hashRenderTimer = 0;
    }
    handlePopState(event);
  });
  window.addEventListener('hashchange', () => {
    if (hashRenderTimer) clearTimeout(hashRenderTimer);
    hashRenderTimer = setTimeout(() => {
      hashRenderTimer = 0;
      syncNavigationFromHistory();
      render();
    }, 0);
  });
  window.addEventListener('online', () => {
    if (!store.session) { checkLoginConnection(); return; }
    verifyScopeOnResume().then((handled) => {
      if (handled || !store.session) return;
      refresh({ bootstrap: true, silent: true });
    });
  });
  window.addEventListener('offline', () => {
    if (store.session) markConnectionFailed(new ApiError('offline', t("网络不可达")));
    else checkLoginConnection();
  });
  const resumeVisibleConnection = () => {
    if (document.hidden || navigator.onLine === false) return;
    if (!store.session) { checkLoginConnection(); return; }
    verifyScopeOnResume().then((handled) => {
      if (handled || !store.session) return;
      if (state.offline) refresh({ bootstrap: true, silent: true });
      else resumeDisplayTranslation();
    });
  };
  window.addEventListener('pageshow', resumeVisibleConnection);
  document.addEventListener('visibilitychange', resumeVisibleConnection);
  $('#connection-retry')?.addEventListener('click', retryConnection);
  window.addEventListener('freezer:settings-changed', () => {
    applyAppearance();
    render();
  });
  window.addEventListener('languagechange', () => { paintLoginVersion(); render(); });
  window.addEventListener('pointerdown', (event) => {
    activePointers.add(event.pointerId);
    if (lastBackAt || pwaExitTraversing) {
      resetRootBackWindow();
      const route = parseRoute();
      if (!isNativeShell() && isRootRoute(route) && !hasOpenRack()) ensureRootSentinel();
    }
  }, { capture: true, passive: true });
  for (const type of ['pointerup', 'pointercancel']) {
    window.addEventListener(type, (event) => {
      activePointers.delete(event.pointerId);
      if (translatedRenderPending) requestAnimationFrame(renderTranslatedNames);
    }, { capture: true, passive: true });
  }
  document.addEventListener('focusout', () => {
    if (translatedRenderPending) requestAnimationFrame(renderTranslatedNames);
  });
  document.addEventListener('freezer:sheet-closed', () => {
    if (translatedRenderPending) requestAnimationFrame(renderTranslatedNames);
  });
  configureDisplayTranslation(state.dataLang, renderTranslatedNames);
  $('#scrim')?.addEventListener('click', closeDrawer);
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') closeDrawer();
  });
  window.addEventListener('resize', () => {
    if (window.innerWidth >= 1024) {
      $('#scrim')?.classList.remove('show');
      const scrim = $('#scrim');
      if (scrim) scrim.hidden = true;
    }
  });
  api.onUnauthorized = () => {
    toast(t("登录已过期，草稿与待上报记录已保留，请重新登录"), 'error', 3600);
    logout({ silent: true });
  };
  api.onConnectionFailure = markConnectionFailed;
  api.canWrite = () => !state.offline && navigator.onLine !== false;
}

function finishBoot() {
  const boot = $('#boot');
  if (!boot) return;
  boot.classList.add('done');
  setTimeout(() => boot.remove(), 320);
}

async function loadCachedInventory() {
  const session = store.session;
  try {
    const snapshot = await store.loadSnapshot();
    if (snapshot && store.session === session) {
      // Cached data is only a hint. A snapshot without a scopeToken is an
      // unknown authorized view: sample pages and writes stay disabled until
      // one complete online verification succeeds.
      applyBootstrap(snapshot, { cached: true });
      state.lastSyncAt = Number(snapshot.savedAt) || 0;
    }
  } catch { /* cache is optional */ }
  if (store.session === session) state.offline = true;
}

async function boot() {
  if (booted) return;
  booted = true;
  wireGlobal();
  applyAppearance();
  setRenderer(render);

  const session = store.session;
  if (!session) {
    if (parseRoute().name === 'mcp') {
      hideLogin();
      $('#app-shell').classList.remove('hidden');
      renderMcp(ctx, { standalone: true });
      finishBoot();
      return;
    }
    showLogin();
    finishBoot();
    return;
  }

  initializeNavigation();
  api.configure(session.origin, session.token);
  if (session.user) {
    state.user = session.user;
    state.permissions = session.user.permissions || {};
  }

  // Paint the cached structure first, then reconcile with the server.
  await loadCachedInventory();

  $('#app-shell').classList.remove('hidden');
  hideLogin();
  render();
  finishBoot();
  startPolling();

  await refresh({ bootstrap: true, silent: true });
  if (store.session === session) {
    await refreshPendingCount();
    if (!state.offline && state.pendingLogCount) retryPendingLogs().catch(() => {});
  }
}

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') scheduleAutoCheck();
});

function paintLoginVersion() {
  const element = document.getElementById('login-version');
  if (!element) return;
  // Same element, same line: only the version comes from the single source of
  // truth instead of a stale literal.
  element.textContent = t('版本 {0} · 服务端 deploy-package', APP_VERSION.versionName);
}

function startBoot() {
  paintLoginVersion();
  boot().catch((error) => {
    console.error(error);
    showLogin();
    finishBoot();
  });
}

// A cached/PWA navigation can finish parsing before this module executes, in
// which case a plain DOMContentLoaded listener would never fire and the boot
// splash would stay forever. Boot immediately when the document is already
// ready; the booted guard keeps the normal path single-shot.
if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', startBoot, { once: true });
} else {
  startBoot();
}

// Register the shell service worker when served over HTTP(S). initPwaUpdates()
// runs immediately rather than on window.load: a cached navigation can finish
// before this module executes, and a load that already happened would never
// fire the listener. Inside the Capacitor APK the WebView has no service-worker
// support and every asset is already local, so the module skips registration.
import { isNativeShell } from './native.js';

// version.js used to set this; boot no longer imports that path (the production
// 1.3.35 worker never cached it), so expose the same global from util.js here.
if (!globalThis.__FREEZER_APP_VERSION) globalThis.__FREEZER_APP_VERSION = APP_VERSION;
initPwaUpdates();

export { ctx };