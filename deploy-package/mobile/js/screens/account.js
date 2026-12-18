// Account: profile, password change, admin entry points, logout and updates.
//
// The update implementation (native APK + browser/PWA service worker flow) lives
// here rather than in js/update.js because the production 1.3.35 worker's shell
// whitelist predates that file: a page it still controls must be able to boot
// offline using only paths that worker cached.

import { api } from '../api.js';
import { isAdmin, state } from '../model.js';
import { navigate } from '../router.js';
import { pendingDraftTaskCount, retryPendingDrafts, store } from '../store.js';
import { esc, icon } from '../util.js';
import {
  avatarHtml, blockingSheetCount, confirmDialog, openSheet, setBusy, toast,
} from '../ui.js';
import { htmlText, t } from "../i18n.js";
import { downloadApk, installApk, isNativeShell, nativeAppInfo, openExternalUrl, waitForApkDownload } from '../native.js';
import { pendingSnapshotSaveCount, pendingWriteCount } from '../write.js';

function appbarHtml() {
  return `
    <button class="icon-btn" type="button" data-back aria-label="${htmlText("返回")}">${icon('arrowLeft')}</button>
    <div class="appbar-title"><h1>${htmlText("账号")}</h1><p>${htmlText("身份、安全与管理")}</p></div>`;
}

function roleLabel(role) {
  return String(role || '').toLowerCase() === 'admin' ? t("管理员") : t("普通用户");
}

function bodyHtml() {
  const user = state.user || { username: '', displayName: t("未登录"), role: 'user' };
  const permissionCount = Object.values(state.permissions || {}).filter(Boolean).length;
  const admin = isAdmin();
  return `
    <section class="card card-pad" style="display:flex;align-items:center;gap:14px">
      ${avatarHtml(user.displayName || user.username, admin ? 'lg admin' : 'lg')}
      <div style="min-width:0;flex:1">
        <div style="display:flex;align-items:center;gap:7px;flex-wrap:wrap">
          <h2 style="font-size:19px;font-weight:800;letter-spacing:-.01em">${esc(user.displayName || user.username || t("未登录"))}</h2>
          <span class="role-pill ${admin ? 'admin' : ''}">${esc(roleLabel(user.role))}</span>
        </div>
        <p class="muted small" style="margin-top:3px">@${esc(user.username || '—')}</p>
        <p class="subtle tiny" style="margin-top:5px">${esc(store.settings.origin || t("未配置服务器"))}</p>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("权限")}</div>
      <div class="group-card">
        <div class="row">
          <div class="row-main">
            <div class="row-title">${htmlText("已授予权限")}</div>
            <div class="row-sub">${admin ? t("管理员跳过所有权限检查") : t("普通用户 · {0} 项已授权", permissionCount)}</div>
          </div>
          <span class="row-value">${admin ? t("全部") : t("{0} 项", permissionCount)}</span>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("安全")}</div>
      <div class="group-card">
        <button class="row tappable" type="button" data-change-password ${state.offline ? 'disabled' : ''}>
          <span class="tree-folder-icon" style="color:var(--accent)">${icon('lock')}</span>
          <span class="row-main"><span class="row-title">${htmlText("修改密码")}</span><span class="row-sub">${htmlText("修改后需要重新登录")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("个性化")}</div>
      <div class="group-card">
        <button class="row tappable" type="button" data-settings>
          <span class="tree-folder-icon" style="color:var(--ink-2)">${icon('settings')}</span>
          <span class="row-main"><span class="row-title">${htmlText("个性化选项")}</span><span class="row-sub">${htmlText("外观与主题 · 减弱透明 · 页边距 · 只读模式 · 数据语言 · 安全区域")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
        <button class="row tappable" type="button" data-mcp-config>
          <span class="tree-folder-icon" style="color:var(--accent)">${icon('cloud')}</span>
          <span class="row-main"><span class="row-title">${htmlText("MCP 配置")}</span><span class="row-sub">${htmlText("端点、令牌与客户端接入")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
      </div>
    </section>

    ${admin ? `
    <section class="group">
      <div class="group-title">${htmlText("管理")}</div>
      <div class="group-card">
        <button class="row tappable" type="button" data-admin-backup ${state.offline ? 'disabled' : ''}>
          <span class="tree-folder-icon" style="color:var(--warning)">${icon('database')}</span>
          <span class="row-main"><span class="row-title">${htmlText("备份选项")}</span><span class="row-sub">${htmlText("服务器数据库备份、自动计划与夸克网盘")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
        <button class="row tappable" type="button" data-admin-users ${state.offline ? 'disabled' : ''}>
          <span class="tree-folder-icon" style="color:var(--accent)">${icon('user')}</span>
          <span class="row-main"><span class="row-title">${htmlText("添加用户 / 密码管理")}</span><span class="row-sub">${htmlText("新建账号、角色、启用停用、重置密码")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
        <button class="row tappable" type="button" data-admin-perms ${state.offline ? 'disabled' : ''}>
          <span class="tree-folder-icon" style="color:var(--success)">${icon('shield')}</span>
          <span class="row-main"><span class="row-title">${htmlText("用户权限修改")}</span><span class="row-sub">${htmlText("全局权限开关，对非管理员生效")}</span></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
      </div>
    </section>` : ''}

    <section class="group">
      <div class="group-title">${htmlText("关于")}</div>
      <div class="group-card">
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("版本")}</div></div>
          <span class="row-value">${esc(`${(globalThis.__FREEZER_APP_VERSION && globalThis.__FREEZER_APP_VERSION.versionName) || "网页版"} (${(globalThis.__FREEZER_APP_VERSION && globalThis.__FREEZER_APP_VERSION.versionCode) || "-"})`)}</span>
        </div>
        <button class="row tappable" type="button" data-check-update>
          <div class="row-main"><div class="row-title">${htmlText("检查更新")}</div></div>
          <span class="update-badge-slot" data-update-badge></span>
          ${icon('chevronRight', 'row-chevron')}
        </button>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("自动检查更新")}</div><div class="row-sub">${htmlText("每天检查一次")}</div></div>
          <label class="switch"><input type="checkbox" data-auto-update ${autoCheckEnabled() ? 'checked' : ''} /><span></span></label>
        </div>
      </div>
    </section>

    <section class="group">
      <button class="btn btn-block btn-ghost-danger" type="button" data-logout style="background:var(--surface);border:1px solid var(--border)">
        ${icon('logout')}退出登录
      </button>
    </section>`;
}

export function renderAccount(ctx) {
  document.getElementById('appbar').innerHTML = appbarHtml();
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');
  el.innerHTML = `<div class="view-inner">${bodyHtml()}</div>`;
  document.querySelector('#appbar [data-back]')?.addEventListener('click', () => ctx.back());
  document.querySelector('[data-settings]')?.addEventListener('click', () => navigate('/settings'));
  document.querySelector('[data-mcp-config]')?.addEventListener('click', () => navigate('/mcp'));
  document.querySelector('[data-check-update]')?.addEventListener('click', async (event) => {
    const button = event.currentTarget;
    button.disabled = true;
    try { await checkForUpdate({ manual: true }); } finally { button.disabled = false; }
  });
  document.querySelector('[data-auto-update]')?.addEventListener('change', (event) => {
    setAutoCheck(event.target.checked);
    if (event.target.checked) checkForUpdate().catch(() => {});
  });
  refreshUpdateBadges();
  document.querySelector('[data-admin-users]')?.addEventListener('click', () => navigate('/account/users'));
  document.querySelector('[data-admin-perms]')?.addEventListener('click', () => navigate('/account/permissions'));
  document.querySelector('[data-admin-backup]')?.addEventListener('click', () => navigate('/account/backup'));
  document.querySelector('[data-change-password]')?.addEventListener('click', () => openChangePassword(ctx));
  document.querySelector('[data-logout]')?.addEventListener('click', async () => {
    const ok = await confirmDialog({
      title: t("退出登录？"),
      message: t("未上报的操作记录将被丢弃。已保存的样本不受影响。"),
      confirmText: t("退出"),
      danger: true,
    });
    if (ok) await ctx.logout();
  });
}

function openChangePassword(ctx) {
  const sheet = openSheet({
    title: t("修改密码"),
    subtitle: t("修改后需要重新登录"),
    body: `
      <div class="form-grid">
        <div class="form-field"><label for="pwd-old">${htmlText("原密码")}</label><input id="pwd-old" class="input" type="password" autocomplete="current-password" /></div>
        <div class="form-field"><label for="pwd-new">${htmlText("新密码")}</label><input id="pwd-new" class="input" type="password" autocomplete="new-password" /></div>
        <div class="form-field"><label for="pwd-confirm">${htmlText("确认新密码")}</label><input id="pwd-confirm" class="input" type="password" autocomplete="new-password" /></div>
        <p class="field-note">${htmlText("新密码至少 4 位。修改成功后，该账号已登录的会话会被立即注销。")}</p>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("修改") + '</button>'),
  });
  const error = sheet.body.querySelector('[data-error]');
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const oldPassword = sheet.body.querySelector('#pwd-old').value;
    const newPassword = sheet.body.querySelector('#pwd-new').value;
    const confirm = sheet.body.querySelector('#pwd-confirm').value;
    error.textContent = '';
    if (!oldPassword) { error.textContent = t("请输入原密码"); return; }
    if (newPassword.length < 4) { error.textContent = t("新密码至少 4 位"); return; }
    if (newPassword !== confirm) { error.textContent = t("两次输入的新密码不一致"); return; }
    setBusy(submit, true, t("提交中…"));
    try {
      const response = await api.changePassword(oldPassword, newPassword);
      if (!response.ok) { error.textContent = response.message || t("修改失败"); return; }
      sheet.close();
      toast(t("密码已修改，请重新登录"), 'success', 3000);
      await ctx.logout({ silent: true });
    } catch (err) {
      error.textContent = err.message || t("修改失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

/* ---------------------------------------------------------------- updates -- */

const LAST_CHECK_KEY = 'freezer.update.lastCheck';
const DISMISSED_KEY = 'freezer.update.dismissed';
const PENDING_KEY = 'freezer.update.pending';
const APK_DOWNLOAD_KEY = 'freezer.update.download';
const ONE_DAY = 24 * 60 * 60 * 1000;

const SW_URL = './sw.js';
const ACTIVATION_TIMEOUT_MS = 12000;
const LEGACY_SHELL_CACHE = 'freezer-mobile-shell-v1.3.35';
const DOWNLOAD_WAIT_MS = 8000;

function readPending() {
  try {
    const raw = localStorage.getItem(PENDING_KEY);
    if (!raw) return null;
    const info = JSON.parse(raw);
    return info && numeric(info.versionCode) ? info : null;
  } catch {
    return null;
  }
}

function savePending(info) {
  try {
    if (info) localStorage.setItem(PENDING_KEY, JSON.stringify(info));
    else localStorage.removeItem(PENDING_KEY);
  } catch { /* quota / private mode: keep the in-memory value */ }
}

let pending = readPending();

function ownVersion() {
  // version.js also runs in the browser page, so the baked value alone does not
  // mean "native". Only the Capacitor shell may consult the APK manifest.
  if (!isNativeShell()) return null;
  return nativeAppInfo() || globalThis.__FREEZER_APP_VERSION || null;
}

function origin() {
  return String(api.origin || store.settings.origin || '').replace(/\/+$/, '');
}

function numeric(code) {
  const value = Number(code);
  return Number.isFinite(value) ? value : 0;
}

export function autoCheckEnabled() {
  return store.settings.autoCheckUpdate !== false;
}

export function setAutoCheck(enabled) {
  store.saveSettings({ autoCheckUpdate: Boolean(enabled) });
}

export function pendingUpdate() {
  return pending;
}

function dismissedCode() {
  try {
    return numeric(localStorage.getItem(DISMISSED_KEY));
  } catch {
    return 0;
  }
}

function rememberCheck() {
  try {
    localStorage.setItem(LAST_CHECK_KEY, String(Date.now()));
  } catch { /* quota / private mode: just check again next launch */ }
}

function lastCheckedAt() {
  try {
    return numeric(localStorage.getItem(LAST_CHECK_KEY));
  } catch {
    return 0;
  }
}

/* ------------------------------------------------------------ APK banner -- */

function badgeHtml(info) {
  if (!info) return '';
  return `<span class="update-badge">${htmlText("新版本")} ${esc(info.versionName || info.versionCode)}</span>`;
}

export function refreshUpdateBadges() {
  paintBadges();
}

function paintBadges() {
  document.querySelectorAll('[data-update-badge]').forEach((el) => {
    el.innerHTML = pending ? badgeHtml(pending) : '';
  });
}

function bannerHtml(info) {
  return `<div class="update-banner" role="status">
    <div class="update-banner-main">
      <b>${htmlText("发现新版本")} ${esc(info.versionName || info.versionCode)}</b>
      <span>${htmlText("当前版本")} ${esc(ownVersion()?.versionName || '')} · ${htmlText("下载完成后将在应用内打开安装确认")}</span>
    </div>
    <div class="update-banner-actions">
      <button class="btn btn-sm btn-primary" type="button" data-update-download>${htmlText("下载")}</button>
      <button class="update-banner-browser" type="button" data-update-browser>${htmlText("浏览器下载")}</button>
      <button class="update-banner-close" type="button" data-update-dismiss aria-label="${htmlText("关闭")}">×</button>
    </div>
  </div>`;
}

function renderBanner(info) {
  const root = document.getElementById('update-root');
  if (!root) return;
  root.innerHTML = '';
  if (!info) return;
  root.innerHTML = bannerHtml(info);
  root.querySelector('[data-update-download]')?.addEventListener('click', () => { void openDownload(info); });
  root.querySelector('[data-update-browser]')?.addEventListener('click', () => { void openBrowserDownload(info); });
  root.querySelector('[data-update-dismiss]')?.addEventListener('click', () => dismiss(info));
  paintBadges();
}

function downloadError(kind, message, status = 0, detail = '') {
  const error = new Error(message || kind);
  error.kind = kind;
  error.status = status;
  error.detail = detail;
  return error;
}

function downloadErrorMessage(error) {
  const kind = error && error.kind;
  if (kind === 'auth') return t("登录已过期，请重新登录");
  if (kind === 'notfound') return t("下载接口不存在，请升级服务器");
  if (kind === 'network') return t("网络异常，无法获取下载地址");
  if (kind === 'invalid') return t("下载地址无效");
  if (kind === 'browser' || kind === 'bridge') return t("无法打开浏览器下载");
  if (kind === 'native_bridge') return t("当前安装包的更新组件不可用，请手动安装修复版");
  if (kind === 'install') {
    if (error.detail === 'signature_mismatch') return t("安装包签名不匹配，请下载与当前应用签名一致的版本");
    if (error.detail === 'checksum_mismatch') return t("安装包校验失败，请重新下载");
    if (error.detail === 'version_not_newer') return t("安装包版本不高于当前版本，请重新检查更新");
    return t("无法打开安装确认，请重试");
  }
  if (kind === 'enqueue') return t("下载任务创建失败");
  if (kind === 'download_failed') {
    return error.detail
      ? t("下载任务失败：{0}", error.detail)
      : t("下载任务失败");
  }
  if (kind === 'timeout') return t("下载超时，请查看通知或重试");
  return t("下载失败，请稍后重试");
}

async function signedDownloadUrl(file) {
  const base = String(api.origin || '').replace(/\/+$/, '');
  if (!/^https?:\/\//i.test(base)) {
    throw downloadError('invalid', 'API origin is not an absolute URL');
  }
  let data;
  try {
    data = await api.request('GET', `/api/downloads/link?file=${encodeURIComponent(file)}`, undefined, { auth: true });
  } catch (error) {
    if (error && error.status === 401) throw downloadError('auth', 'Unauthorized', 401);
    if (error && error.status === 404) throw downloadError('notfound', 'Not Found', 404);
    if (error && (error.kind === 'offline' || error.kind === 'timeout')) {
      throw downloadError('network', error.message || 'Network unavailable');
    }
    throw downloadError('invalid', (error && error.message) || 'Download link failed', error?.status || 0);
  }
  const raw = String(data && data.url || '').trim();
  if (!raw) throw downloadError('invalid', 'Download URL missing');
  let resolved;
  try {
    resolved = new URL(raw, `${base}/`);
  } catch {
    throw downloadError('invalid', 'Download URL is not parseable');
  }
  if (resolved.protocol !== 'http:' && resolved.protocol !== 'https:') {
    throw downloadError('invalid', 'Download URL protocol is not http(s)');
  }
  // Never let a stale/relative response bind to the Capacitor localhost shell:
  // rebase any local or foreign absolute URL onto the configured API origin.
  const baseOrigin = new URL(base).origin;
  if (resolved.origin !== baseOrigin) {
    resolved = new URL(`${resolved.pathname}${resolved.search}`, `${base}/`);
  }
  return resolved.href;
}

async function openBrowserDownload(info) {
  const file = info.file || 'Freezer.apk';
  try {
    const url = await signedDownloadUrl(file);
    if (!openExternalUrl(url)) throw downloadError('browser', 'Cannot open browser');
  } catch (error) {
    toast(downloadErrorMessage(error), 'error', 3500);
  }
}

async function openDownload(info) {
  const file = info.file || 'Freezer.apk';
  const root = document.getElementById('update-root');
  const button = root?.querySelector('[data-update-download]');
  const browser = root?.querySelector('[data-update-browser]');
  if (button?.disabled) return;
  if (button) setBusy(button, true, t('准备更新…'));
  if (browser) browser.disabled = true;
  let url = '';
  try {
    if (isNativeShell()) {
      let previous = null;
      try { previous = JSON.parse(localStorage.getItem(APK_DOWNLOAD_KEY) || 'null'); } catch { /* no saved task */ }
      const options = {
        onEnqueued(id) {
          localStorage.setItem(APK_DOWNLOAD_KEY, JSON.stringify({ id, versionCode: info.versionCode, origin: origin() }));
        },
        onProgress(status) {
          if (!button) return;
          button.textContent = status.total > 0
            ? t('下载中 {0}%', Math.min(100, Math.floor(status.downloaded * 100 / status.total)))
            : t('下载中…');
        },
      };
      let result;
      if (previous?.id && previous.versionCode === info.versionCode && previous.origin === origin()) {
        result = await waitForApkDownload(previous.id, options);
      } else {
        url = await signedDownloadUrl(file);
        result = await downloadApk(url, file, store.session?.token || '', options);
      }
      if (result.status === 'pending') {
        toast(t('下载仍在进行，点击下载按钮可继续查看进度'), 'info', 3500);
        return;
      }
      const installed = installApk(result.id, info.sha256);
      if (installed.status === 'permission') toast(t('允许安装此来源的应用，返回后继续安装'), 'info', 4000);
      return;
    }
    url = await signedDownloadUrl(file);
    if (!openExternalUrl(url)) throw downloadError('browser', 'Cannot open browser');
  } catch (error) {
    // Native DownloadManager failed to enqueue or reported a task failure:
    // fall back to the same signed URL in the system browser. Auth/link errors
    // are not silently retried in a browser.
    if (url && (error.kind === 'enqueue' || error.kind === 'download_failed' || error.kind === 'bridge')) {
      localStorage.removeItem(APK_DOWNLOAD_KEY);
      if (openExternalUrl(url)) {
        toast(t("应用内下载失败，已转到浏览器"), 'info', 3500);
        return;
      }
    }
    if (error.kind === 'download_failed' || (error.kind === 'install' && error.detail === 'checksum_mismatch')) {
      localStorage.removeItem(APK_DOWNLOAD_KEY);
    }
    toast(downloadErrorMessage(error), 'error', 3500);
  } finally {
    if (button) setBusy(button, false);
    if (browser) browser.disabled = false;
  }
}

function dismiss(info) {
  try {
    localStorage.setItem(DISMISSED_KEY, String(numeric(info.versionCode)));
  } catch { /* ignore */ }
  // Dismissing hides the floating banner only. Keep `pending` (and its
  // persisted copy) so the account button keeps showing the new-version badge.
  renderBanner(null);
  paintBadges();
}

export async function checkForUpdate({ manual = false } = {}) {
  // Browser / installed PWA: the update is a waiting service worker, never an
  // APK download. The native shell keeps the package flow below.
  if (!isNativeShell()) return checkForPwaUpdate({ manual });
  const own = ownVersion();
  if (!own) {
    if (manual) toast(t("网页版随服务器更新，无需安装安卓包"), 'info', 3000);
    return { ok: false, reason: 'web' };
  }
  const base = origin();
  if (!base) {
    if (manual) toast(t("未配置服务器"), 'error');
    return { ok: false, reason: 'no-origin' };
  }
  try {
    const token = store.session?.token || '';
    const manifest = own.downloadManifest === 'apk-release.json' ? 'apk-release.json' : 'apk.json';
    const response = await fetch(`${base}/downloads/${manifest}`, {
      cache: 'no-store',
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    });
    if (!response.ok) throw new Error('no manifest');
    const apk = await response.json();
    if (!apk || !numeric(apk.versionCode)) throw new Error('bad manifest');
    rememberCheck();
    const newer = numeric(apk.versionCode) > numeric(own.versionCode);
    pending = newer ? apk : null;
    savePending(pending);
    if (newer && (manual || dismissedCode() !== numeric(apk.versionCode))) {
      renderBanner(apk);
      if (manual) toast(t("发现新版本 {0}", apk.versionName || apk.versionCode), 'success', 3000);
    } else if (manual) {
      toast(t("已是最新版本 {0}", own.versionName || own.versionCode), 'success', 3000);
      renderBanner(null);
    }
    paintBadges();
    return { ok: true, newer, latest: apk, own };
  } catch {
    if (manual) toast(t("检查更新失败，请稍后重试"), 'info', 3000);
    return { ok: false, reason: 'network' };
  }
}

export function scheduleAutoCheck() {
  if (!isNativeShell() || !autoCheckEnabled() || !ownVersion()) return;
  if (Date.now() - lastCheckedAt() < ONE_DAY) return;
  checkForUpdate().catch(() => {});
}

export function initUpdateUI() {
  if (!isNativeShell()) return; // the PWA banner is owned by the flow below
  // Restore the last known update from localStorage so the account badge
  // survives an app restart without waiting for another network check.
  pending = pending || readPending();
  const own = ownVersion();
  if (pending && own && numeric(pending.versionCode) <= numeric(own.versionCode)) {
    pending = null;
    savePending(null);
  }
  paintBadges();
  if (pending && dismissedCode() !== numeric(pending.versionCode)) renderBanner(pending);
}

/* ------------------------------------------------------------ PWA update -- */

let pwaStarted = false;
let pwaRegistration = null;
let pwaWaitingWorker = null;
let pwaActivating = false;
let pwaControllerSettlers = [];
let pwaInFlight = null;

export function pwaUpdateSupported() {
  return !isNativeShell()
    && typeof navigator !== 'undefined'
    && 'serviceWorker' in navigator
    && /^https?:$/.test(String(globalThis.location && globalThis.location.protocol));
}

export function pwaUpdatePending() {
  return Boolean(pwaWaitingWorker);
}

function pwaBannerRoot() {
  return typeof document === 'undefined' ? null : document.getElementById('update-root');
}

function pwaBannerHtml() {
  return `<div class="update-banner" role="status" data-pwa-update-banner>
    <div class="update-banner-main">
      <b>${htmlText('新版本已就绪')}</b>
      <span>${htmlText('更新后页面会刷新一次，本机不会清除任何账号数据。')}</span>
    </div>
    <div class="update-banner-actions">
      <button class="btn btn-sm btn-primary" type="button" data-pwa-update-now>${htmlText('立即更新')}</button>
      <button class="update-banner-close" type="button" data-pwa-update-hide aria-label="${htmlText('关闭')}">×</button>
    </div>
  </div>`;
}

function pwaHideBanner() {
  const root = pwaBannerRoot();
  const banner = root && root.querySelector('[data-pwa-update-banner]');
  if (banner) banner.remove();
}

function pwaShowBanner() {
  const root = pwaBannerRoot();
  if (!root || root.querySelector('[data-pwa-update-banner]')) return;
  root.innerHTML = pwaBannerHtml();
  root.querySelector('[data-pwa-update-now]')?.addEventListener('click', () => {
    pwaOpenConfirm();
  });
  root.querySelector('[data-pwa-update-hide]')?.addEventListener('click', () => {
    // Closing only hides the reminder; the waiting worker stays put and the
    // account "检查更新" entry can bring the same banner back.
    pwaHideBanner();
  });
}

function pwaBlockMessage(reason) {
  if (reason === 'logs') return t('还有未同步的操作记录，请先完成同步再更新。');
  if (reason === 'sheet') return t('请先保存或关闭正在编辑的内容，再更新。');
  if (reason === 'snapshot') return t('本机正在保存数据，请稍候再更新。');
  if (reason === 'draft') return t('草稿还在保存，请稍候再更新。');
  if (reason === 'draft_failed') return t('草稿保存失败，更新已暂停；请检查本机存储后重试。');
  return t('请先保存并完成同步，再更新。');
}

/** Synchronous part: real counters and the real sheet lifecycle, no DOM guesses. */
export function pwaUpdateBlockReason() {
  try {
    if (pendingWriteCount() > 0) return 'write';
    if (pendingSnapshotSaveCount() > 0) return 'snapshot';
    if (pendingDraftTaskCount() > 0) return 'draft';
    if (blockingSheetCount() > 0) return 'sheet';
  } catch {
    return 'unknown';
  }
  return '';
}

async function pwaBlockingReasonAsync() {
  try {
    // A draft that already failed to persist holds a task. Retry it locally a
    // bounded number of times (never to the server): success clears the hold and
    // lets the confirmation continue; a repeated failure keeps the page.
    if (pwaUpdateBlockReason() === 'draft') {
      const persisted = await retryPendingDrafts();
      if (!persisted) return 'draft_failed';
    }
    const logs = await store.pendingLogs();
    if (Array.isArray(logs) && logs.length) return 'logs';
  } catch {
    return 'unknown';
  }
  return pwaUpdateBlockReason();
}

/**
 * Wait for a real controller change. The timer is cancellable so a resolved or
 * failed attempt never leaves a timeout armed.
 */
function pwaWaitForControllerChange(timeoutMs) {
  let timer = 0;
  let settle = null;
  let settled = false;
  const promise = new Promise((resolve) => {
    settle = (won) => {
      if (settled) return;
      settled = true;
      if (timer) {
        clearTimeout(timer);
        timer = 0;
      }
      pwaControllerSettlers = pwaControllerSettlers.filter((item) => item !== settle);
      resolve(Boolean(won));
    };
    pwaControllerSettlers.push(settle);
    timer = setTimeout(() => settle(false), Math.max(200, Number(timeoutMs) || ACTIVATION_TIMEOUT_MS));
  });
  return {
    promise,
    cancel() {
      if (settled) return;
      settled = true;
      if (timer) {
        clearTimeout(timer);
        timer = 0;
      }
      pwaControllerSettlers = pwaControllerSettlers.filter((item) => item !== settle);
    },
  };
}

function pwaSettleControllerWaiters(won) {
  const pendingSettlers = pwaControllerSettlers;
  pwaControllerSettlers = [];
  pendingSettlers.forEach((settle) => settle(won));
}

function pwaOnControllerChange() {
  if (!pwaActivating) {
    // Some other tab (or the browser itself) promoted a worker. This page may
    // hold a form, so it must not reload; it only drops the stale reminder.
    pwaWaitingWorker = null;
    pwaHideBanner();
    return;
  }
  pwaSettleControllerWaiters(true);
}

/**
 * Activate the waiting worker after the user confirms.
 *
 * Returns { ok, reason } and only reloads after a real controller change. A
 * failure or timeout keeps the page, the drafts and the waiting worker.
 */
export function requestPwaUpdate(options = {}) {
  // Single-flight: two confirmations (or a double tap) share one activation and
  // one reload. The guard is taken before any await.
  if (pwaInFlight) return pwaInFlight;
  pwaInFlight = runPwaUpdate(options).finally(() => {
    pwaInFlight = null;
  });
  return pwaInFlight;
}

async function runPwaUpdate(options = {}) {
  // Re-read the current waiting worker: a stale reference could point at a
  // worker the browser already replaced (or at a registration that lost it).
  let worker = pwaWaitingWorker;
  try {
    const current = await navigator.serviceWorker.getRegistration();
    if (current && current.waiting) worker = current.waiting;
  } catch {
    /* keep the stored reference */
  }
  if (!worker) return { ok: false, reason: 'no_waiting' };
  pwaWaitingWorker = worker;
  const reason = await pwaBlockingReasonAsync();
  if (reason) {
    toast(pwaBlockMessage(reason), 'info', 3200);
    return { ok: false, reason };
  }
  // The checks above awaited IndexedDB; the user may have started editing or a
  // write may have begun meanwhile, so the synchronous state is read again.
  const late = pwaUpdateBlockReason();
  if (late) {
    toast(pwaBlockMessage(late), 'info', 3200);
    return { ok: false, reason: late };
  }

  pwaActivating = true;
  const timeoutMs = Number(options.timeoutMs) > 0 ? Number(options.timeoutMs) : ACTIVATION_TIMEOUT_MS;
  const changed = pwaWaitForControllerChange(timeoutMs);
  try {
    worker.postMessage({ type: 'SKIP_WAITING', reason: 'user_confirmed' });
  } catch {
    changed.cancel();
    pwaActivating = false;
    toast(t('更新未完成，请稍后重试。'), 'info', 3000);
    return { ok: false, reason: 'post_failed' };
  }
  const won = await changed.promise;
  if (!won) {
    pwaActivating = false;
    toast(t('更新未完成，请稍后重试。'), 'info', 3000);
    pwaShowBanner();
    return { ok: false, reason: 'timeout' };
  }
  if (typeof location !== 'undefined' && typeof location.reload === 'function') location.reload();
  return { ok: true, reloaded: true };
}

function pwaOpenConfirm() {
  const sheet = openSheet({
    title: t('更新应用'),
    blocksUpdate: false,
    dismissible: true,
    body: `<p>${htmlText('更新会切换到新版本并刷新一次页面。请先保存正在编辑的内容和未同步的操作。')}</p>`,
  });
  const cancel = document.createElement('button');
  cancel.className = 'btn btn-quiet';
  cancel.type = 'button';
  cancel.textContent = t('稍后');
  cancel.addEventListener('click', () => sheet.close('cancel'));
  const confirm = document.createElement('button');
  confirm.className = 'btn btn-primary';
  confirm.type = 'button';
  confirm.textContent = t('立即更新');
  confirm.addEventListener('click', async () => {
    confirm.disabled = true;
    const result = await requestPwaUpdate();
    confirm.disabled = false;
    if (!result.ok) sheet.close('blocked');
  });
  sheet.foot.appendChild(cancel);
  sheet.foot.appendChild(confirm);
  sheet.foot.hidden = false;
}

function pwaAdoptWaiting(reg) {
  if (!reg || !reg.waiting) return false;
  if (!navigator.serviceWorker.controller) return false; // first install, not an update
  pwaRegistration = reg;
  pwaWaitingWorker = reg.waiting;
  pwaShowBanner();
  return true;
}

async function pwaWaitForWaitingWorker(reg, waitMs) {
  if (!reg) return false;
  if (reg.waiting) return pwaAdoptWaiting(reg);
  if (navigator.onLine === false) return false;
  const deadline = Date.now() + Math.max(0, Number(waitMs) || 0);
  while (Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 250));
    if (reg.waiting) return pwaAdoptWaiting(reg);
  }
  return pwaAdoptWaiting(reg);
}

function pwaScopeUrl(reg) {
  const scope = (reg && reg.scope) || (globalThis.location ? new URL('./', globalThis.location.href).href : './');
  return new URL('sw.js', scope).href;
}

/** The version the server currently serves (parsed from the worker it returns). */
async function pwaServedWorkerVersion(reg) {
  try {
    const response = await fetch(pwaScopeUrl(reg), { cache: 'no-store' });
    if (!response.ok) return '';
    const text = await response.text();
    const match = /(?:const|let|var)\s+CACHE\s*=\s*['"]([^'"]+)['"]/.exec(text);
    return match ? match[1] : '';
  } catch {
    return '';
  }
}

/** The version of the worker that actually controls this page. */
function pwaControllerWorkerVersion() {
  return new Promise((resolve) => {
    let controller = null;
    try {
      controller = navigator.serviceWorker && navigator.serviceWorker.controller;
    } catch {
      controller = null;
    }
    if (!controller) {
      resolve('');
      return;
    }
    const channel = new MessageChannel();
    const timer = setTimeout(() => resolve(''), 1500);
    channel.port1.onmessage = (event) => {
      clearTimeout(timer);
      resolve(String((event.data && event.data.version) || ''));
    };
    try {
      controller.postMessage({ type: 'GET_VERSION' }, [channel.port2]);
    } catch {
      clearTimeout(timer);
      resolve('');
    }
  });
}

export async function checkForPwaUpdate(options = {}) {
  const manual = Boolean(options && options.manual);
  if (!pwaUpdateSupported()) return { ok: false, reason: 'native' };
  try {
    const reg = (await navigator.serviceWorker.getRegistration()) || pwaRegistration;
    if (!reg) {
      if (manual) toast(t('尚未注册离线更新，请检查网络后重试。'), 'info', 3000);
      return { ok: false, reason: 'unregistered' };
    }
    if (pwaAdoptWaiting(reg)) {
      if (manual) toast(t('新版本已就绪，点“立即更新”。'), 'success', 2600);
      return { ok: true, status: 'ready', waiting: true };
    }
    if (navigator.onLine === false) {
      if (manual) toast(t('当前是离线浏览，请联网后再检查更新。'), 'info', 3200);
      return { ok: true, status: 'offline', waiting: false };
    }

    // Prove the version instead of guessing: the worker that controls this page
    // and the worker the server returns must be compared before claiming either
    // "downloading" or "up to date".
    const served = await pwaServedWorkerVersion(reg);
    const current = await pwaControllerWorkerVersion();
    if (!served || !current) {
      try {
        await reg.update();
      } catch {
        /* keep the unknown answer below */
      }
      if (pwaAdoptWaiting(reg)) {
        if (manual) toast(t('新版本已就绪，点“立即更新”。'), 'success', 2600);
        return { ok: true, status: 'ready', waiting: true };
      }
      if (manual) toast(t('无法确认服务器版本，请稍后重试。'), 'info', 3000);
      return { ok: true, status: 'unknown', waiting: false };
    }
    if (served === current && !reg.installing) {
      if (manual) toast(t('已是最新（{0}）。', current), 'success', 2600);
      return { ok: true, status: 'current', waiting: false, version: current };
    }

    // A different worker is served (or one is already installing): now it is
    // legitimate to say an update is on its way.
    try {
      await reg.update();
    } catch {
      if (manual) toast(t('无法确认服务器版本，请稍后重试。'), 'info', 3000);
      return { ok: true, status: 'unknown', waiting: false };
    }
    if (pwaAdoptWaiting(reg)) {
      if (manual) toast(t('新版本已就绪，点“立即更新”。'), 'success', 2600);
      return { ok: true, status: 'ready', waiting: true };
    }
    if (manual) toast(t('正在下载，请稍后重试；下载完成后会显示更新提示。'), 'info', 3200);
    const found = await pwaWaitForWaitingWorker(reg, options.waitMs || DOWNLOAD_WAIT_MS);
    return { ok: true, status: found ? 'ready' : 'downloading', waiting: Boolean(found) };
  } catch {
    if (manual) toast(t('检查更新失败，请稍后重试。'), 'error', 3000);
    return { ok: false, reason: 'network' };
  }
}

/**
 * Bind the update flow once. Safe to call at any time after the module loads:
 * registration starts immediately, so a cached navigation that already fired
 * `load` still registers the worker.
 */
/**
 * Replace the cached INDEX of an existing 1.3.35 shell cache with the current
 * static index. The 35 worker never cached ./js/version.js, and its cached HTML
 * still imports it, so an offline cold start under 35 would request a missing
 * module. This only touches that exact existing cache (never the 42 cache, never
 * a new one), fetches the same-origin static index without credentials or user
 * data, verifies it is the new shell, and only then writes it back.
 */
async function refreshLegacyShellIndex(reg) {
  if (typeof caches === 'undefined' || navigator.onLine === false) return false;
  let names = [];
  try {
    names = await caches.keys();
  } catch {
    return false;
  }
  if (!names.includes(LEGACY_SHELL_CACHE)) return false;
  const cache = await caches.open(LEGACY_SHELL_CACHE);
  const scope = (reg && reg.scope) || new URL('./', globalThis.location.href).href;
  const indexUrl = new URL('index.html', scope).href;
  // The 35 worker serves its cached index for whitelisted non-navigation GETs;
  // a query makes this a network fetch while the cache key stays the clean URL.
  const probe = new URL('index.html', scope);
  probe.searchParams.set('pwa-static-index', '1');
  let lastError = null;
  for (let attempt = 0; attempt < 2; attempt += 1) {
    try {
      const response = await fetch(probe.href, { cache: 'no-store', credentials: 'same-origin' });
      if (!response || !response.ok) throw new Error(`static index ${response && response.status}`);
      const text = await response.clone().text();
      if (!/src=["']\.\/js\/app\.js["']/.test(text)) throw new Error('static index has no app module');
      if (/src=["']\.\/js\/version\.js["']/.test(text)) throw new Error('static index still imports version.js');
      await cache.put(indexUrl, response);
      return true;
    } catch (error) {
      lastError = error;
      if (attempt === 0) await new Promise((resolve) => setTimeout(resolve, 300));
    }
  }
  if (typeof console !== 'undefined' && console.warn) {
    console.warn('[pwa] legacy shell index was not refreshed:', lastError && lastError.message);
  }
  return false;
}

export function initPwaUpdates() {
  if (!pwaUpdateSupported() || pwaStarted) return pwaStarted;
  pwaStarted = true;
  navigator.serviceWorker.addEventListener('controllerchange', pwaOnControllerChange);
  navigator.serviceWorker.register(SW_URL, { scope: './', updateViaCache: 'none' })
    .then(async (reg) => {
      pwaRegistration = reg;
      // Bound even during the first install: the page becomes controlled by that
      // worker, and the next update must announce itself without a manual check.
      reg.addEventListener('updatefound', () => {
        const installing = reg.installing;
        if (!installing) return;
        installing.addEventListener('statechange', () => {
          if (installing.state !== 'installed') return;
          if (!navigator.serviceWorker.controller) return;
          pwaAdoptWaiting(reg);
        });
      });
      if (!navigator.serviceWorker.controller) return; // first install: nothing to confirm
      pwaAdoptWaiting(reg);
      // Best-effort upgrade of the old 35 shell cache; a failure is logged, never
      // treated as success, and never blocks registration or user confirmation.
      await refreshLegacyShellIndex(reg);
    })
    .catch((error) => {
      // A missing worker must not block the app; diagnostics stay in the console.
      if (typeof console !== 'undefined' && console.warn) console.warn('[pwa] service worker registration failed:', error);
    });
  return true;
}

// Testability: the release build exposes only pure functions, no auto action.
globalThis.FreezerUpdate = { checkForUpdate, scheduleAutoCheck, pendingUpdate, setAutoCheck, autoCheckEnabled };
