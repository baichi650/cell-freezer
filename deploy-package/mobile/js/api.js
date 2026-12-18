// REST client for the deploy-package server. Mirrors the Android FreezerApi:
// Bearer auth, JSON errors kept intact, explicit error kinds.

import { t } from "./i18n.js";
import { isNativeShell } from './native.js';

export class ApiError extends Error {
  constructor(kind, message, extra = {}) {
    super(message || kind);
    this.name = 'ApiError';
    this.kind = kind; // offline | timeout | unauthorized | forbidden | notfound | conflict | server | badrequest | unknown
    this.status = extra.status || 0;
    this.reason = extra.reason || '';
    this.remote = extra.remote || null;
    this.repairTask = extra.repairTask || null;
    this.rollback = extra.rollback || '';
    this.data = extra.data || null;
  }

  get isConflict() { return this.kind === 'conflict'; }
  get isRestoreIncomplete() {
    return this.status === 502 && (this.reason === 'restore_incomplete' || this.rollback === 'restore_incomplete');
  }
}

export const CLIENT_HEADER = 'X-Freezer-Client';
export const CLIENT_VERSION = 'mobile-web/1.2.3';
export const CONNECTION_RETRY_DELAYS = [1200, 2800];

export function originFromLocation() {
  const { origin, pathname } = window.location;
  const idx = pathname.lastIndexOf('/mobile/');
  if (idx > 0) return origin + pathname.slice(0, idx);
  if (pathname.startsWith('/mobile/')) return origin;
  const dir = pathname.replace(/\/[^/]*$/, '');
  return (origin + dir).replace(/\/+$/, '');
}

export function normalizeOrigin(raw, fallback = '') {
  let text = String(raw || '').trim();
  if (!text) text = fallback || originFromLocation();
  if (!/^https?:\/\//i.test(text)) text = `http://${text}`;
  try {
    const url = new URL(text);
    if (!url.hostname) return '';
    url.search = '';
    url.hash = '';
    let path = url.pathname.replace(/\/+$/, '');
    return `${url.protocol}//${url.host}${path}`;
  } catch {
    return '';
  }
}

function splitOrigin(origin) {
  try {
    const url = new URL(origin);
    return { scheme: url.protocol.replace(':', ''), host: url.host + url.pathname.replace(/\/+$/, '') };
  } catch {
    return { scheme: 'http', host: '' };
  }
}

export { splitOrigin };

function parseErrorPayload(status, data, text) {
  const reason = data && typeof data.reason === 'string' ? data.reason : '';
  const message = (data && typeof data.message === 'string' && data.message)
    || reason
    || text
    || `HTTP ${status}`;
  const remote = data && data.remote && typeof data.remote === 'object' ? data.remote : null;
  const repairTask = data && data.repairTask && typeof data.repairTask === 'object' ? data.repairTask : null;
  const rollback = data && typeof data.rollback === 'string' ? data.rollback : '';
  const kind = status === 0 ? 'offline'
    : status === 400 ? 'badrequest'
      : status === 401 ? 'unauthorized'
        : status === 403 ? 'forbidden'
          : status === 404 ? 'notfound'
            : status === 409 ? 'conflict'
              : status >= 500 ? 'server' : 'unknown';
  return new ApiError(kind, message, { status, reason, remote, repairTask, rollback, data });
}

export function isConnectionFailure(error) {
  return error?.kind === 'offline' || error?.kind === 'timeout'
    || ([502, 503, 504, 520, 521, 522, 523, 524, 525, 526].includes(error?.status)
      && error?.reason !== 'restore_incomplete');
}

// Inventory readiness, resolved in exactly one place.
//
// `storageReady` is the authoritative field the server sends. Already-deployed
// servers (and old desktop builds) only know the historical `webdavReady`
// alias, so it is still accepted - but only when `storageReady` is absent. An
// explicit `storageReady` always wins, otherwise a stale legacy `true` would
// mask a modern `false`, which is precisely the "server reachable, inventory
// storage not ready" state the UI has to show.
//
// A payload carrying neither field is NOT ready: absence must never be read as
// "storage is fine".
export function resolveStorageReady(payload) {
  if (!payload || typeof payload !== 'object') return false;
  if (typeof payload.storageReady === 'boolean') return payload.storageReady;
  if (typeof payload.webdavReady === 'boolean') return payload.webdavReady;
  return false;
}

/** Copy of a health/login payload with `storageReady` filled in. */
export function withStorageReady(payload) {
  if (!payload || typeof payload !== 'object') return payload;
  return { ...payload, storageReady: resolveStorageReady(payload) };
}

export function friendlyError(err) {
  if (!err) return t("操作失败");
  if (err instanceof ApiError) {
    switch (err.kind) {
      case 'offline': return t("网络不可达 · {0}", err.message);
      case 'timeout': return t("请求超时，请重试");
      case 'unauthorized': return t("登录已过期，请重新登录");
      case 'forbidden': return err.message || t("权限不足");
      case 'notfound': return err.message || t("内容不存在或无权访问");
      case 'conflict': return err.message || t("数据已被他人修改");
      case 'server': return err.message || t("服务器繁忙，请稍后重试");
      case 'badrequest': return err.message || t("请求参数有误");
      default: return err.message || t("操作失败");
    }
  }
  return err.message || String(err);
}

export class ApiClient {
  constructor() {
    this.origin = '';
    this.token = '';
    this.onUnauthorized = null;
    this.onConnectionFailure = null;
    this.canWrite = null;
    this.timeoutMs = 25000;
  }

  configure(origin, token) {
    this.origin = String(origin || '').replace(/\/+$/, '');
    this.token = String(token || '');
  }

  setToken(token) { this.token = String(token || ''); }
  hasOrigin() { return Boolean(this.origin); }

  url(path, origin = this.origin) {
    if (!origin) throw new ApiError('offline', t("未配置服务器地址"));
    return `${origin}${path.startsWith('/') ? path : `/${path}`}`;
  }

  async request(method, path, body, options = {}) {
    const { auth = true, timeout = this.timeoutMs, origin = this.origin,
      write = method !== 'GET' && method !== 'HEAD', monitor = auth, connectionCheck = false } = options;
    if (auth && write && this.canWrite && !this.canWrite()) {
      throw new ApiError('readonly', t('离线只读，连接服务器后可编辑'));
    }
    const token = auth ? this.token : '';
    const current = () => !auth || (this.origin === origin && this.token === token);
    const headers = { Accept: 'application/json', [CLIENT_HEADER]: CLIENT_VERSION };
    if (token) headers.Authorization = `Bearer ${token}`;

    const init = { method, headers, cache: 'no-store' };
    if (method !== 'GET' && method !== 'HEAD') {
      headers['Content-Type'] = 'application/json; charset=utf-8';
      init.body = body === undefined ? '{}' : JSON.stringify(body);
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeout);
    init.signal = controller.signal;

    let response;
    let text;
    try {
      const url = this.url(path, origin);
      const nativeHttp = connectionCheck && isNativeShell() && window.Capacitor.Plugins?.CapacitorHttp;
      if (nativeHttp) {
        // Capacitor's patched fetch does not forward AbortController to Android.
        const result = await nativeHttp.request({ url, method, headers, connectTimeout: timeout,
          readTimeout: timeout, responseType: 'text' });
        response = { status: result.status, ok: result.status >= 200 && result.status < 300 };
        text = typeof result.data === 'string' ? result.data : JSON.stringify(result.data);
      } else {
        response = await fetch(url, init);
        text = await response.text();
      }
    } catch (err) {
      const error = err?.name === 'AbortError'
        ? new ApiError('timeout', t("请求超时")) : new ApiError('offline', t("网络不可达"));
      if (monitor && token && current()) this.onConnectionFailure?.(error);
      throw error;
    } finally {
      clearTimeout(timer);
    }
    if (!current()) throw new ApiError('stale', t("操作失败"));
    let data = null;
    if (text) {
      try { data = JSON.parse(text); } catch { data = null; }
    }

    if (!response.ok) {
      const error = parseErrorPayload(response.status, data, text);
      if (response.status === 401 && token && !/^\/api\/auth\/(login|logout|password)$/.test(path)) {
        if (typeof this.onUnauthorized === 'function') this.onUnauthorized(error);
      }
      if (monitor && token && isConnectionFailure(error)) this.onConnectionFailure?.(error);
      throw error;
    }

    if (!text || data === null) {
      throw new ApiError('unknown', t("空响应或响应解析失败"), { status: response.status });
    }
    return data;
  }

  // ---------------------------------------------------------------- reads --
  // Health and login are normalised before any caller sees them, so screens
  // read `storageReady` and never the legacy alias.
  async health(origin = this.origin) {
    const data = await this.request('GET', '/api/health', undefined, { auth: false, origin, timeout: 8000, connectionCheck: true });
    return withStorageReady(data);
  }

  async login(origin, username, password) {
    const data = await this.request('POST', '/api/auth/login', { username, password }, { auth: false, origin });
    return withStorageReady(data);
  }

  logout() {
    return this.request('POST', '/api/auth/logout', {}, { write: false, monitor: false });
  }

  bootstrap() {
    return this.request('GET', '/api/bootstrap', undefined, { connectionCheck: true });
  }

  // Manifest-only heartbeat: cheap enough to poll while the home screen is idle.
  stateVersion() {
    return this.request('GET', '/api/state/version', undefined, { connectionCheck: true });
  }

  // Incremental sync: only the boxes that changed after `since`.
  // One atomic transaction across boxes (move = clear source + write target).
  batchCommit(body) {
    return this.request('POST', '/api/cells/batch', body);
  }

  changes(since) {
    const value = Number(since) || 0;
    return this.request('GET', `/api/changes?since=${encodeURIComponent(String(value))}`, undefined, { connectionCheck: true });
  }

  box(boxId) {
    return this.request('GET', `/api/boxes/${encodeURIComponent(boxId)}`);
  }

  search(query) {
    return this.request('GET', `/api/search?q=${encodeURIComponent(query)}`);
  }

  folders() {
    return this.request('GET', '/api/folders');
  }

  // --------------------------------------------------------------- writes --
  commitCell(payload) {
    return this.request('POST', '/api/cells/commit', payload, { timeout: 30000 });
  }

  clearCell(payload) {
    return this.request('POST', '/api/cells/clear', payload, { timeout: 30000 });
  }

  appendLogs(rows, limit = 3000) {
    return this.request('POST', '/api/logs', { cellChangeLogs: rows, limit });
  }

  saveState(payload) {
    return this.request('POST', '/api/state/save', payload, { timeout: 60000 });
  }

  changePassword(oldPassword, newPassword) {
    return this.request('POST', '/api/auth/password', { oldPassword, newPassword });
  }

  recentBox(boxId) {
    return this.request('POST', '/api/user/recent-boxes', { boxId });
  }

  setTheme(theme) {
    return this.request('POST', '/api/user/theme', { theme });
  }

  // ---------------------------------------------------------------- admin --
  adminUsers() {
    return this.request('GET', '/api/admin/users');
  }

  createUser(payload) {
    return this.request('POST', '/api/admin/users', payload);
  }

  updateUser(username, payload) {
    return this.request('POST', `/api/admin/users/${encodeURIComponent(username)}/update`, payload);
  }

  resetUserPassword(username, newPassword) {
    return this.request('POST', `/api/admin/users/${encodeURIComponent(username)}/password`, { newPassword });
  }

  adminPermissions() {
    return this.request('GET', '/api/admin/permissions');
  }

  setAdminPermission(key, granted) {
    return this.request('POST', '/api/admin/permissions', { [key]: Boolean(granted) });
  }

  backupConfig() {
    return this.request('GET', '/api/admin/database-backups/config');
  }

  saveBackupConfig(payload) {
    return this.request('POST', '/api/admin/database-backups/config', payload);
  }

  backupList() {
    return this.request('GET', '/api/admin/database-backups/list');
  }

  runBackup() {
    return this.request('POST', '/api/admin/database-backups/run', {}, { timeout: 120000 });
  }

  deleteBackup(name) {
    return this.request('POST', '/api/admin/database-backups/delete', { name });
  }

  quarkConfig() {
    return this.request('GET', '/api/admin/quark/config');
  }

  saveQuarkConfig(payload) {
    return this.request('POST', '/api/admin/quark/config', payload);
  }

  probeQuark() {
    return this.request('POST', '/api/admin/quark/probe', {}, { timeout: 45000, monitor: false });
  }

  uploadBackupToQuark(name) {
    return this.request('POST', '/api/admin/quark/upload', { name }, { timeout: 120000 });
  }

  // ---------------------------------------------------------- translation --
  translateStatus() {
    return this.request('GET', '/api/translate/status');
  }

  translate(texts, target = 'en', options = {}) {
    return this.request('POST', '/api/translate', { texts, target, ...options }, { timeout: 45000, write: false, monitor: false });
  }
}

export const api = new ApiClient();
