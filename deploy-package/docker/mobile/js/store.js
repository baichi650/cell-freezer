// Persistence: settings, session, bootstrap snapshot, drafts and the pending
// audit-log queue. IndexedDB is used for potentially large payloads; settings
// and the session live in localStorage/sessionStorage.

import { safeJsonParse } from './util.js';

const SETTINGS_KEY = 'freezer.mobile.settings.v1';
const SESSION_KEY = 'freezer.mobile.session.v1';
const SESSION_TMP_KEY = 'freezer.mobile.session.tmp.v1';
const PREFIX = 'freezer.mobile.cache.v1';

export const DEFAULT_SETTINGS = {
  origin: '',
  host: '',
  scheme: 'http',
  theme: 'system',
  reduceTransparency: 'system',
  contentPadding: 0,
  readOnly: false,
  language: 'system',
  // Deprecated: display translation now follows the UI language (English on,
  // Chinese off). Kept so existing settings payloads remain readable.
  translateData: true,
  safeTop: 0,
  safeBottom: 0,
  safeLeft: 0,
  safeRight: 0,
  lastUsername: '',
  remember: false,
  // Native shell: compare against /downloads/apk.json once a day.
  autoCheckUpdate: true,
};

class KV {
  constructor() {
    this.db = null;
    this.dbPromise = null;
    this.memory = new Map();
    this.useFallback = false;
  }

  async open() {
    if (this.dbPromise) return this.dbPromise;
    this.dbPromise = new Promise((resolve) => {
      if (typeof indexedDB === 'undefined') { resolve(null); return; }
      const request = indexedDB.open('freezer-mobile', 1);
      request.onupgradeneeded = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => resolve(null);
      request.onblocked = () => resolve(null);
    });
    this.db = await this.dbPromise;
    if (!this.db) this.useFallback = true;
    return this.db;
  }

  fallbackKey(key) { return `${PREFIX}:${key}`; }

  async get(key) {
    if (this.memory.has(key)) return this.memory.get(key);
    if (!this.useFallback) {
      await this.open();
      if (this.db) {
        const value = await new Promise((resolve) => {
          try {
            const req = this.db.transaction('kv', 'readonly').objectStore('kv').get(key);
            req.onsuccess = () => resolve(req.result === undefined ? null : req.result);
            req.onerror = () => resolve(null);
          } catch { resolve(null); }
        });
        if (value !== null) this.memory.set(key, value);
        return value;
      }
    }
    const raw = localStorage.getItem(this.fallbackKey(key));
    const parsed = raw == null ? null : safeJsonParse(raw, null);
    if (parsed !== null) this.memory.set(key, parsed);
    return parsed;
  }

  async set(key, value) {
    this.memory.set(key, value);
    if (!this.useFallback) {
      await this.open();
      if (this.db) {
        try {
          await new Promise((resolve, reject) => {
            const tx = this.db.transaction('kv', 'readwrite');
            tx.objectStore('kv').put(value, key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
            tx.onabort = () => reject(tx.error);
          });
          return true;
        } catch {
          this.useFallback = true;
        }
      }
    }
    try {
      localStorage.setItem(this.fallbackKey(key), JSON.stringify(value));
      return true;
    } catch {
      return false;
    }
  }

  // 返回是否确认删除成功：IndexedDB 事务失败或 localStorage 清理失败都算失败，
  // 让“只清当前账号快照”这类调用方可以明确报告结果，而不是静默假装成功。
  async del(key) {
    this.memory.delete(key);
    let removed = true;
    if (!this.useFallback) {
      await this.open();
      if (this.db) {
        try {
          await new Promise((resolve, reject) => {
            const tx = this.db.transaction('kv', 'readwrite');
            tx.objectStore('kv').delete(key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
            tx.onabort = () => reject(tx.error);
          });
        } catch {
          removed = false;
        }
      }
    }
    try {
      localStorage.removeItem(this.fallbackKey(key));
    } catch {
      return false;
    }
    return removed;
  }
}

const kv = new KV();

// Draft persistence tasks that are already scheduled (the 450 ms edit debounce)
// or currently writing to IndexedDB. The PWA update guard reads this so a
// pending draft can never be lost to a worker swap; it is a counter only and
// does not change how drafts are stored.
let activeDraftTasks = 0;

export function pendingDraftTaskCount() {
  return activeDraftTasks;
}

export function beginDraftTask() {
  activeDraftTasks += 1;
}

export function endDraftTask() {
  activeDraftTasks = Math.max(0, activeDraftTasks - 1);
}

// Savers with an unsaved draft register a bounded local retry here. The update
// guard calls it before deciding; nothing in this path talks to the server.
const draftRetryHandlers = new Set();

export function registerDraftRetry(handler) {
  draftRetryHandlers.add(handler);
  return () => draftRetryHandlers.delete(handler);
}

export async function retryPendingDrafts(attempts = 2) {
  if (!draftRetryHandlers.size) return true;
  const tries = Math.max(1, Number(attempts) || 1);
  for (let attempt = 0; attempt < tries; attempt += 1) {
    for (const handler of [...draftRetryHandlers]) {
      try {
        await handler();
      } catch {
        /* a failed handler keeps its registration and therefore keeps blocking */
      }
    }
    if (!draftRetryHandlers.size) return true;
    if (attempt + 1 < tries) await new Promise((resolve) => setTimeout(resolve, 120));
  }
  return draftRetryHandlers.size === 0;
}

function accountKey(origin, username) {
  return `${String(origin || '').replace(/\/+$/, '').toLowerCase()}|${String(username || '').toLowerCase()}`;
}

export const store = {
  settings: { ...DEFAULT_SETTINGS },
  session: null,
  account: '',

  // ------------------------------------------------------------- settings --
  loadSettings() {
    const raw = safeJsonParse(localStorage.getItem(SETTINGS_KEY), null);
    this.settings = { ...DEFAULT_SETTINGS, ...(raw && typeof raw === 'object' ? raw : {}) };
    return this.settings;
  },

  saveSettings(patch = {}) {
    this.settings = { ...this.settings, ...patch };
    try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(this.settings)); } catch { /* ignore */ }
    return this.settings;
  },

  // -------------------------------------------------------------- session --
  loadSession() {
    const rememberRaw = safeJsonParse(localStorage.getItem(SESSION_KEY), null);
    const tempRaw = safeJsonParse(sessionStorage.getItem(SESSION_TMP_KEY), null);
    const session = rememberRaw || tempRaw || null;
    if (session && session.token && session.origin) {
      this.session = session;
      this.account = accountKey(session.origin, session.user && session.user.username);
    }
    return this.session;
  },

  saveSession(session, remember) {
    this.session = session;
    this.account = accountKey(session.origin, session.user && session.user.username);
    const payload = JSON.stringify(session);
    try {
      if (remember) {
        localStorage.setItem(SESSION_KEY, payload);
        sessionStorage.removeItem(SESSION_TMP_KEY);
      } else {
        sessionStorage.setItem(SESSION_TMP_KEY, payload);
        localStorage.removeItem(SESSION_KEY);
      }
    } catch { /* ignore */ }
  },

  clearSession() {
    this.session = null;
    this.account = '';
    try { localStorage.removeItem(SESSION_KEY); } catch { /* ignore */ }
    try { sessionStorage.removeItem(SESSION_TMP_KEY); } catch { /* ignore */ }
  },

  /**
   * End the session.
   *
   * `clearCache` is only true for an explicit sign-out. A silent 401 expiry keeps
   * the account's snapshot, drafts and pending audit logs so that logging in
   * again restores the work in progress — same rule as `AuthRepository` in
   * android-app, which never wipes its Room cache on 401.
   */
  async endSession({ clearCache = false } = {}) {
    if (clearCache) await this.clearAccountCache();
    this.clearSession();
  },

  // -------------------------------------------------------------- snapshot --
  // 快照里可选携带服务端账号级范围摘要（阶段 C 的 scopeToken）：原样保存、
  // 原样回读；旧快照没有该字段时按空串返回，照常可用。
  async saveSnapshot(data) {
    if (!this.account || !data) return false;
    const slim = {
      ...data,
      announcements: data.announcements || [],
      scopeToken: typeof data.scopeToken === 'string' ? data.scopeToken : '',
      savedAt: Date.now(),
    };
    return kv.set(`snap:${this.account}`, slim);
  },

  async loadSnapshot() {
    if (!this.account) return null;
    const snap = await kv.get(`snap:${this.account}`);
    if (!snap || !Array.isArray(snap.folders) || !snap.boxesFull) return null;
    return { ...snap, scopeToken: typeof snap.scopeToken === 'string' ? snap.scopeToken : '' };
  },

  // 只清当前账号的离线快照（阶段 C 撤权清退用）：草稿、待补传审计和其他账号
  // 的缓存都保留。await 前先捕获该账号的键，避免等待期间切号误删别人的快照；
  // 返回 true/false，调用方必须据此决定是否继续展示离线数据。
  async clearSnapshot() {
    if (!this.account) return false;
    const key = `snap:${this.account}`;
    return kv.del(key);
  },

  async clearAccountCache() {
    if (!this.account) return;
    await this.clearSnapshot();
    await kv.del(`drafts:${this.account}`);
    await kv.del(`logs:${this.account}`);
    await kv.del(`last:${this.account}`);
  },

  // ---------------------------------------------------------------- drafts --
  draftKey(boxId, pos) { return `${boxId}::${pos}`; },

  async saveDraft(boxId, pos, record, base) {
    if (!this.account) return { ok: false, message: 'no account' };
    const key = `drafts:${this.account}`;
    const all = (await kv.get(key)) || {};
    all[this.draftKey(boxId, pos)] = {
      boxId, pos, record, baseRev: base && base.boxRev, baseHash: base && base.contentHash, at: Date.now(),
    };
    // Report the real persistence result: IndexedDB first, then the localStorage
    // fallback (kv.set returns false when both fail).
    const ok = await kv.set(key, all);
    return ok === true
      ? { ok: true }
      : { ok: false, message: 'draft persistence unavailable' };
  },

  async loadDraft(boxId, pos) {
    if (!this.account) return null;
    const all = (await kv.get(`drafts:${this.account}`)) || {};
    return all[this.draftKey(boxId, pos)] || null;
  },

  async listDrafts(boxId) {
    if (!this.account) return [];
    const all = (await kv.get(`drafts:${this.account}`)) || {};
    return Object.values(all).filter((d) => !boxId || d.boxId === boxId);
  },

  async deleteDraft(boxId, pos) {
    if (!this.account) return;
    const key = `drafts:${this.account}`;
    const all = (await kv.get(key)) || {};
    delete all[this.draftKey(boxId, pos)];
    await kv.set(key, all);
  },

  // ---------------------------------------------------------- pending logs --
  async pendingLogs() {
    if (!this.account) return [];
    const rows = await kv.get(`logs:${this.account}`);
    return Array.isArray(rows) ? rows : [];
  },

  async addPendingLogs(rows) {
    if (!this.account || !rows || !rows.length) return;
    const existing = await this.pendingLogs();
    const merged = existing.concat(rows.map((row) => ({ row, retryCount: 0, queuedAt: Date.now() })));
    await kv.set(`logs:${this.account}`, merged.slice(-500));
  },

  async replacePendingLogs(rows) {
    if (!this.account) return;
    await kv.set(`logs:${this.account}`, rows || []);
  },

  // ------------------------------------------------------------ last record --
  async saveLastRecord(record) {
    if (!this.account) return;
    await kv.set(`last:${this.account}`, { record, at: Date.now() });
  },

  async loadLastRecord() {
    if (!this.account) return null;
    const value = await kv.get(`last:${this.account}`);
    return value && value.record ? value.record : null;
  },

  async clearLastRecord() {
    if (!this.account) return;
    await kv.del(`last:${this.account}`);
  },

};

store.loadSettings();
store.loadSession();
