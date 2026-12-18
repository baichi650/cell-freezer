// Mutations: single-cell commit/clear, batch put, audit-log queue and the
// whole-state save used for creating / renaming / moving / sharing nodes.

import { api, ApiError } from './api.js';
import { beginDraftTask, endDraftTask, registerDraftRetry, store } from './store.js';
import {
  applyBootstrap, can, getBox, isAdmin, state, updateBoxMeta, upsertBox,
} from './model.js';
import { hasContent, isEmptyCell } from './vial.js';
import { debounce, deepClone, isoNow, textOf } from './util.js';
import { t } from './i18n.js';
import { toast } from './ui.js';

const MAX_BATCH = 24;
const MAX_LOG_RETRIES = 10;
const FULL_BOX_LIMIT = 320 * 1024;

// Inventory writes currently awaiting the server. A scope-change snapshot must
// not replace the local snapshot while an old save could still land, otherwise
// a revoked write would be paired with the newly verified view.
let activeWrites = 0;
// Snapshot persistence has its own queue/count: clearing a snapshot must wait
// for an older saveSnapshot to settle, not for inventory API writes.
let activeSnapshotSaves = 0;
let snapshotSaveChain = Promise.resolve();
const snapshotBlockedAccounts = new Set();

function trackWrite(promise) {
  activeWrites += 1;
  return Promise.resolve(promise).finally(() => {
    activeWrites = Math.max(0, activeWrites - 1);
  });
}

export function pendingWriteCount() {
  return activeWrites;
}

/** Read-only view of the snapshot persistence queue (never changes behaviour). */
export function pendingSnapshotSaveCount() {
  return activeSnapshotSaves;
}

async function waitForActiveWrites(timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs;
  while (activeWrites > 0 && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 80));
  }
  return activeWrites === 0;
}

async function waitForSnapshotSaves(timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs;
  while (activeSnapshotSaves > 0 && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  return activeSnapshotSaves === 0;
}

function trackSnapshotSave(accountKey, data) {
  activeSnapshotSaves += 1;
  const run = snapshotSaveChain.then(async () => {
    if (!accountKey || store.account !== accountKey) return false;
    if (snapshotBlockedAccounts.has(accountKey)) return false;
    return store.saveSnapshot(data);
  });
  snapshotSaveChain = run.catch(() => false);
  return run.finally(() => {
    activeSnapshotSaves = Math.max(0, activeSnapshotSaves - 1);
  });
}

// Drop this account's old authorized snapshot before a scope re-verification:
// if the following full read fails (or the app is restarted offline) the revoked
// cache must not be restorable. Drafts, audit queue and other accounts stay.
// The account is captured before any await: switching accounts meanwhile must
// refuse the operation and touch nothing.
export async function invalidateScopeSnapshot() {
  const issuedSession = store.session;
  const issuedAccount = store.account;
  if (!issuedAccount) return false;
  snapshotBlockedAccounts.add(issuedAccount);
  const settled = await waitForSnapshotSaves();
  if (store.session !== issuedSession || store.account !== issuedAccount) {
    snapshotBlockedAccounts.delete(issuedAccount);
    return false;
  }
  if (!settled) return false;
  const cleared = await store.clearSnapshot();
  if (store.session !== issuedSession || store.account !== issuedAccount) return false;
  if (cleared === true) return true;
  // A failed purge must not leave the old view restorable: overwrite it with an
  // empty, valid snapshot (still same account), and keep the account blocked
  // until a verified full view replaces it.
  const overwritten = await store.saveSnapshot({
    ok: true,
    folders: [],
    boxesFull: {},
    vialUpdatedAt: {},
    manifestRevision: 0,
    indexRevision: 0,
    indexHash: '',
    datasetId: '',
    syncToken: '',
    scopeToken: '',
    user: {
      username: String((issuedSession && issuedSession.user && issuedSession.user.username) || ''),
      displayName: '',
      role: 'user',
      permissions: {},
    },
    announcements: [],
    preferences: { recentBoxIds: [] },
  });
  return overwritten === true;
}

// Stable id for one logical write: retries reuse it so a timeout followed by a
// retry cannot produce a second revision (server replays the first result).
function newOperationId() {
  const cryptoObj = globalThis.crypto;
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    try { return 'op-' + cryptoObj.randomUUID(); } catch (error) { /* fall through */ }
  }
  return 'op-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
}

export function folderPathOfBox(box) {
  const parts = [];
  const seen = new Set();
  let current = box && box.folderId;
  while (current && !seen.has(current)) {
    seen.add(current);
    const folder = state.folderMap[current];
    if (!folder) break;
    parts.unshift(folder.name || folder.id);
    current = folder.parentId || null;
  }
  return parts.join(' / ');
}

// --------------------------------------------------------------- refresh ----
export async function refreshBootstrap(options = {}) {
  // Bind this snapshot to the account and the view that asked for it. A login
  // switch (or a write/navigation that moved the applied view) makes the answer
  // stale: it must not be applied and must not be persisted.
  const issuedSession = store.session;
  const issuedAccount = store.account;
  const scopeBefore = state.appliedScopeToken;
  const scopeKnownBefore = state.scopeKnown === true;
  if (options.scopeChanged === true && issuedAccount) snapshotBlockedAccounts.add(issuedAccount);
  const isCurrent = typeof options.isCurrent === 'function' ? options.isCurrent : null;
  const stillBound = () => {
    if (store.session !== issuedSession || store.account !== issuedAccount) return false;
    return isCurrent ? isCurrent() === true : true;
  };
  state.refreshing = true;
  try {
    const data = await api.bootstrap();
    if (!stillBound()) throw new ApiError('stale', '同步结果已过期');
    if (data?.ok !== true || !Array.isArray(data.folders) || !data.boxesFull || Array.isArray(data.boxesFull)
      || typeof data.boxesFull !== 'object') throw new ApiError('server', data?.message || '库存同步失败');
    if (!stillBound()) throw new ApiError('stale', '同步结果已过期');
    applyBootstrap(data);
    state.offline = false;
    state.lastError = '';
    if (typeof options.onApplied === 'function') options.onApplied();
    // A trusted bootstrap can discover a scope change by itself (same revision,
    // different permissions): compare the applied token instead of trusting a
    // caller probe that may have been skipped on online/retry.
    const scopeTransition = options.scopeChanged === true
      || (scopeKnownBefore && state.scopeKnown === true && scopeBefore !== state.appliedScopeToken);
    if (scopeTransition && typeof options.onScopeChange === 'function') {
      options.onScopeChange(data);
    }
    // applyBootstrap just advanced the applied view, so re-qualify against the
    // state this call produced instead of the pre-await identity (which would
    // always look stale and silently skip persistence).
    const appliedAfter = state.appliedRevision;
    const generationAfter = state.writeGeneration;
    if (store.session !== issuedSession || store.account !== issuedAccount) return data;
    if (state.appliedRevision !== appliedAfter) return data;
    if (scopeTransition) {
      // Stop any later persistence of the old view as soon as the transition is
      // known, even when the caller did not pre-declare a scope change.
      if (issuedAccount) snapshotBlockedAccounts.add(issuedAccount);
      // Invalidate the old authorized snapshot only after old saves have settled:
      // a late write must not be paired with a view that no longer grants it.
      const drained = await waitForActiveWrites();
      if (store.session !== issuedSession || store.account !== issuedAccount) {
        if (issuedAccount) snapshotBlockedAccounts.delete(issuedAccount);
        return data;
      }
      if (state.appliedRevision !== appliedAfter) return data;
      if (!drained) {
        // Keep the view uncertified so the next tick retries verification and
        // the purge; never persist on top of the old snapshot meanwhile.
        state.scopeCheckPending = true;
        return data;
      }
      await waitForSnapshotSaves();
      if (store.session !== issuedSession || store.account !== issuedAccount) {
        if (issuedAccount) snapshotBlockedAccounts.delete(issuedAccount);
        return data;
      }
      const cleared = await store.clearSnapshot();
      if (store.session !== issuedSession || store.account !== issuedAccount) {
        if (issuedAccount) snapshotBlockedAccounts.delete(issuedAccount);
        return data;
      }
      snapshotBlockedAccounts.delete(issuedAccount);
      if (cleared !== true) {
        // The verified view below overwrites the key, so old content is gone
        // even when the explicit purge failed.
        console.warn('旧授权快照清退失败，改为写入新的已核验快照');
      }
      await trackSnapshotSave(issuedAccount, data);
      return data;
    }
    if (state.writeGeneration !== generationAfter) return data;
    if (snapshotBlockedAccounts.has(issuedAccount)) return data;
    await trackSnapshotSave(issuedAccount, data);
    return data;
  } catch (error) {
    state.lastErrorAt = Date.now();
    state.lastError = error.message || '同步失败';
    throw error;
  } finally {
    state.refreshing = false;
  }
}

export async function refreshBox(boxId, options = {}) {
  const response = await api.box(boxId);
  if (!response || response.ok === false) throw new ApiError('unknown', '容器读取失败');
  if (response.box) upsertBox({ ...response.box, id: response.box.id || boxId }, response.boxMeta);
  if (response.boxVialUpdatedAt && typeof response.boxVialUpdatedAt === 'object') {
    for (const [pos, value] of Object.entries(response.boxVialUpdatedAt)) {
      state.vialUpdatedAt[`${boxId}::${pos}`] = String(value || '');
    }
  }
  if (response.manifest && Number.isFinite(Number(response.manifest.revision))) {
    state.manifestRevision = Number(response.manifest.revision) || 0;
    state.indexRevision = Number(response.manifest.indexRevision) || state.manifestRevision;
    if (typeof response.manifest.indexHash === 'string') state.indexHash = response.manifest.indexHash;
    if (typeof response.manifest.updatedAt === 'string') state.remoteUpdatedAt = response.manifest.updatedAt;
  }
  if (typeof options.onApplied === 'function') options.onApplied();
  return response;
}

export async function ensureBoxLock(boxId) {
  const box = getBox(boxId);
  if (!box) throw new ApiError('notfound', '容器不在本地缓存中，请先刷新');
  const unknown = !Number.isFinite(Number(box.boxRev)) || Number(box.boxRev) === 0 || !box.contentHash;
  if (unknown) await refreshBox(boxId);
  return getBox(boxId);
}

export async function openBox(boxId) {
  const response = await refreshBox(boxId);
  api.recentBox(boxId).then((data) => {
    if (data && data.preferences) {
      state.preferences = {
        ...state.preferences,
        recentBoxIds: Array.isArray(data.preferences.recentBoxIds) ? data.preferences.recentBoxIds : [],
      };
    }
  }).catch(() => { /* recent is cosmetic */ });
  return response;
}

// ------------------------------------------------------------------ logs ----
function buildLog(box, pos, before, after, action) {
  return {
    at: isoNow(),
    action,
    boxId: box.id,
    boxName: box.name || '',
    folderId: box.folderId || '',
    folderPath: folderPathOfBox(box),
    pos,
    before: before && hasContent(before) ? before : null,
    after: after && hasContent(after) ? after : null,
  };
}

async function postLogs(rows) {
  if (!rows.length) return true;
  try {
    const response = await api.appendLogs(rows);
    if (response && response.ok === false) throw new Error(response.message || '日志写入失败');
    return true;
  } catch (error) {
    await store.addPendingLogs(rows);
    state.pendingLogCount += rows.length;
    return false;
  }
}

export async function refreshPendingCount() {
  const rows = await store.pendingLogs();
  state.pendingLogCount = rows.length;
  return rows.length;
}

export async function retryPendingLogs() {
  const queued = await store.pendingLogs();
  if (!queued.length) {
    state.pendingLogCount = 0;
    return { sent: 0, remaining: 0 };
  }
  const batch = queued.filter((item) => (item.retryCount || 0) < MAX_LOG_RETRIES).slice(0, 500);
  if (!batch.length) return { sent: 0, remaining: queued.length };
  try {
    const response = await api.appendLogs(batch.map((item) => item.row));
    if (response && response.ok === false) throw new Error(response.message || '日志补报失败');
    const done = new Set(batch.map((item) => item.row.at + '|' + item.row.boxId + '|' + item.row.pos));
    const remaining = queued.filter((item) => !done.has(item.row.at + '|' + item.row.boxId + '|' + item.row.pos));
    await store.replacePendingLogs(remaining);
    state.pendingLogCount = remaining.length;
    return { sent: batch.length, remaining: remaining.length };
  } catch {
    const failed = new Set(batch.map((item) => item.row.at + '|' + item.row.boxId + '|' + item.row.pos));
    const next = queued.map((item) => (failed.has(item.row.at + '|' + item.row.boxId + '|' + item.row.pos)
      ? { ...item, retryCount: (item.retryCount || 0) + 1 } : item));
    await store.replacePendingLogs(next);
    state.pendingLogCount = next.length;
    return { sent: 0, remaining: next.length };
  }
}

// ---------------------------------------------------------- cell commits ----
function wait(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function authoritativeRecord(response, boxId, pos) {
  const auth = response && response.authoritative;
  if (!auth || typeof auth !== 'object') return null;
  if (auth.mode === 'full_box' && auth.boxData && auth.boxData.vials) {
    return auth.boxData.vials[pos] || null;
  }
  if (auth.cellRecord && typeof auth.cellRecord === 'object') return auth.cellRecord;
  return null;
}

function applyAuthoritative(response, boxId, pos) {
  const auth = response && response.authoritative;
  if (!auth || typeof auth !== 'object') return null;
  if (auth.mode === 'full_box' && auth.boxData && typeof auth.boxData === 'object') {
    upsertBox({ ...auth.boxData, id: auth.boxData.id || boxId }, response.boxMeta);
    if (auth.boxVialUpdatedAt && typeof auth.boxVialUpdatedAt === 'object') {
      for (const [key, value] of Object.entries(auth.boxVialUpdatedAt)) {
        state.vialUpdatedAt[`${boxId}::${key}`] = String(value || '');
      }
    }
  }
  updateBoxMeta(boxId, response.boxMeta);
  if (Number.isFinite(Number(response.manifestRevision))) {
    state.manifestRevision = Number(response.manifestRevision) || 0;
    state.indexRevision = Number(response.indexRevision) || state.manifestRevision;
  }
  if (typeof response.indexHash === 'string') state.indexHash = response.indexHash;
  return authoritativeRecord(response, boxId, pos);
}

async function submitOnce(boxId, pos, record, clear, options = {}) {
  state.writeGeneration += 1;
  let box = await ensureBoxLock(boxId);
  let manifestRetried = false;
  let serverRetries = 0;
  const operationId = newOperationId();

  for (;;) {
    const body = {
      boxId,
      pos,
      expectedBoxRev: Number(box.boxRev) || 0,
      expectedContentHash: box.contentHash || '',
      includeFullBox: options.includeFullBox !== false,
      record: clear ? {} : record,
      operationId,
    };
    try {
      const response = clear ? await api.clearCell(body) : await api.commitCell(body);
      if (!response || response.ok === false) {
        throw new ApiError('unknown', (response && response.message) || '写入失败');
      }
      const after = applyAuthoritative(response, boxId, pos);
      return { ok: true, response, after };
    } catch (error) {
      if (!(error instanceof ApiError)) throw error;
      if (error.isRestoreIncomplete) {
        return { ok: false, kind: 'restore', error };
      }
      if (error.kind === 'conflict') {
        const remote = error.remote || {};
        const manifestOnly = remote.boxRev == null && remote.manifestRevision != null;
        if (manifestOnly && !manifestRetried) {
          manifestRetried = true;
          const beforeRev = Number(box.boxRev) || 0;
          const beforeHash = box.contentHash || '';
          try { await refreshBox(boxId); } catch { /* keep current */ }
          const next = getBox(boxId);
          if (!next) throw error;
          // A manifest-only 409 can still hide a write to THIS box: re-check the box
          // lock after refreshing and surface a real conflict instead of re-sending
          // the old record against a version it was never based on
          // (`WriteRepository` does the same in android-app).
          if ((Number(next.boxRev) || 0) !== beforeRev || (next.contentHash || '') !== beforeHash) {
            return {
              ok: false,
              kind: 'conflict',
              error: new ApiError('conflict', '容器已被他人修改，请刷新后重试', { status: 409, remote }),
            };
          }
          box = next;
          continue;
        }
        return { ok: false, kind: 'conflict', error };
      }
      if (error.kind === 'server' && Number(error.status) === 500 && serverRetries < 2) {
        await wait(serverRetries === 0 ? 800 : 2000);
        serverRetries += 1;
        try { await refreshBox(boxId); } catch { /* keep current */ }
        box = getBox(boxId);
        if (!box) throw error;
        continue;
      }
      throw error;
    }
  }
}

/**
 * Save one cell. Returns:
 *  {status:'saved'|'noop'|'conflict'|'busy'|'restore'|'error', ...}
 */
export function saveCell(args) {
  return trackWrite(saveCellInner(args));
}

async function saveCellInner({ boxId, pos, record }) {
  const box = getBox(boxId);
  if (!box) return { status: 'error', message: '容器不在本地缓存中，请先刷新' };
  if (box.isPlaceholder) return { status: 'error', message: '该容器不可编辑' };

  const before = (box.vials && box.vials[pos]) || null;
  const clear = !hasContent(record);
  if (clear && isEmptyCell(before)) return { status: 'noop', message: '该孔位本来就是空的' };

  try {
    const result = await submitOnce(boxId, pos, clear ? null : record, clear, { includeFullBox: true });
    if (!result.ok) {
      if (result.kind === 'restore') {
        return {
          status: 'restore',
          message: result.error.message,
          repairTask: result.error.repairTask,
        };
      }
      if (result.kind === 'conflict') {
        return {
          status: 'conflict',
          message: result.error.message,
          remote: result.error.remote,
        };
      }
      return { status: 'error', message: result.error.message };
    }

    const after = result.after != null ? result.after : (getBox(boxId).vials[pos] || null);
    const action = clear ? 'take' : 'store';
    const row = buildLog(getBox(boxId), pos, before, after, action);
    if (row.before || row.after) await postLogs([row]);
    if (!clear) await store.saveLastRecord(record);
    await store.deleteDraft(boxId, pos);
    return { status: 'saved', action, after };
  } catch (error) {
    if (error instanceof ApiError) {
      if (error.kind === 'server' && Number(error.status) === 500) {
        return { status: 'busy', message: '服务器繁忙，请稍后重试（这不是数据冲突）' };
      }
      if (error.kind === 'unauthorized') return { status: 'error', message: '登录已过期，请重新登录' };
      return { status: 'error', message: error.message };
    }
    return { status: 'error', message: error.message || String(error) };
  }
}

/**
 * Put the same record into up to 24 cells, serially. Never rolls back.
 */
// Cross-box move: the server applies both cells under one revision, or neither.
export function moveCell(args) {
  return trackWrite(moveCellInner(args));
}

async function moveCellInner({ srcBoxId, srcPos, dstBoxId, dstPos }) {
  state.writeGeneration += 1;
  const src = getBox(srcBoxId);
  const dst = getBox(dstBoxId);
  if (!src || !dst) return { ok: false, kind: 'missing', message: '容器不在本地缓存中' };
  if (typeof src.boxRev !== 'number' || typeof dst.boxRev !== 'number' || !src.contentHash || !dst.contentHash) {
    return { ok: false, kind: 'stale', message: '缺少容器版本，请先刷新' };
  }
  const record = src.vials?.[srcPos] ? { ...src.vials[srcPos] } : null;
  if (!record || !hasContent(record)) return { ok: false, kind: 'empty', message: '该孔位没有样本' };
  const body = {
    baseRevision: Number(state.manifestRevision) || 0,
    operationId: newOperationId(),
    expect: {
      [srcBoxId]: { boxRev: Number(src.boxRev) || 0, contentHash: String(src.contentHash || '') },
      [dstBoxId]: { boxRev: Number(dst.boxRev) || 0, contentHash: String(dst.contentHash || '') },
    },
    ops: [
      { boxId: srcBoxId, pos: srcPos, clear: true },
      { boxId: dstBoxId, pos: dstPos, record, requireEmpty: true },
    ],
  };
  const response = await api.batchCommit(body);
  if (!response || response.ok !== true) {
    const reason = String((response && response.reason) || 'move_failed');
    return { ok: false, kind: reason === 'position_occupied' ? 'occupied' : 'failed', reason, message: (response && response.message) || '' };
  }
  const srcBox = getBox(srcBoxId);
  const dstBox = getBox(dstBoxId);
  if (srcBox && srcBox.vials) delete srcBox.vials[srcPos];
  if (dstBox) {
    if (!dstBox.vials || typeof dstBox.vials !== 'object') dstBox.vials = {};
    dstBox.vials[dstPos] = record;
  }
  Object.entries(response.boxes || {}).forEach(([boxId, meta]) => updateBoxMeta(boxId, meta));
  if (Number.isFinite(Number(response.manifestRevision))) {
    state.manifestRevision = Number(response.manifestRevision) || 0;
    state.indexRevision = Number(response.indexRevision) || state.manifestRevision;
  }
  if (typeof response.indexHash === 'string') state.indexHash = response.indexHash;
  if (typeof response.syncToken === 'string') state.syncToken = response.syncToken;
  return { ok: true, response };
}

export function batchPut(args) {
  return trackWrite(batchPutInner(args));
}

async function batchPutInner({ boxId, positions, record, onProgress }) {
  const unique = Array.from(new Set(positions || [])).filter(Boolean);
  if (!unique.length) return { ok: false, results: [], message: '没有选择孔位' };
  if (unique.length > MAX_BATCH) {
    return {
      ok: false, results: [],
      message: `单批最多 ${MAX_BATCH} 格，请分批放入`,
      failed: unique.slice(MAX_BATCH).map((pos) => ({ pos, message: `单批最多 ${MAX_BATCH} 格` })),
    };
  }
  if (!hasContent(record)) return { ok: false, results: [], message: '请先填写样本信息' };

  let box = await ensureBoxLock(boxId);
  const results = [];
  const successes = [];
  let stopReason = '';
  let repairTask = null;

  for (let i = 0; i < unique.length; i += 1) {
    const pos = unique[i];
    if (typeof onProgress === 'function') onProgress({ index: i, total: unique.length, pos });
    if (!box) {
      stopReason = '容器已不在本地缓存中，批量已停止';
      results.push({ pos, ok: false, message: stopReason });
      for (let j = i + 1; j < unique.length; j += 1) {
        results.push({ pos: unique[j], ok: false, message: '未尝试（批量已停止）', skipped: true });
      }
      break;
    }
    let attempt = 0;
    let stop = false;
    const operationId = newOperationId();
    for (;;) {
      try {
        const body = {
          boxId,
          pos,
          expectedBoxRev: Number(box.boxRev) || 0,
          expectedContentHash: box.contentHash || '',
          includeFullBox: false,
          record,
          operationId,
        };
        const response = await api.commitCell(body);
        if (!response || response.ok === false) throw new ApiError('unknown', (response && response.message) || '写入失败');
        const cell = authoritativeRecord(response, boxId, pos);
        updateBoxMeta(boxId, response.boxMeta);
        box = getBox(boxId);
        if (box) {
          if (cell && hasContent(cell)) box.vials[pos] = cell;
          else delete box.vials[pos];
        }
        if (Number.isFinite(Number(response.manifestRevision))) {
          state.manifestRevision = Number(response.manifestRevision) || 0;
          state.indexRevision = Number(response.indexRevision) || state.manifestRevision;
        }
        if (typeof response.indexHash === 'string') state.indexHash = response.indexHash;
        successes.push({ pos, after: cell });
        results.push({ pos, ok: true });
        break;
      } catch (error) {
        if (!(error instanceof ApiError)) {
          results.push({ pos, ok: false, message: error.message || String(error) });
          break;
        }
        if (error.isRestoreIncomplete) {
          repairTask = error.repairTask;
          results.push({ pos, ok: false, message: error.message });
          stopReason = '写入失败且回滚未完成，已停止本次批量写入';
          stop = true;
          break;
        }
        if (error.kind === 'conflict') {
          results.push({ pos, ok: false, message: error.message });
          stopReason = `容器已被他人修改，已写入 ${successes.length} 格后停止`;
          stop = true;
          break;
        }
        if (error.kind === 'unauthorized') {
          results.push({ pos, ok: false, message: '登录已过期，批量已停止' });
          stopReason = '登录已过期，批量已停止';
          stop = true;
          break;
        }
        // 500 is a busy server, not a rejected write: back off and retry the SAME
        // cell (800 ms, then 2 s) exactly like a single-cell commit, instead of
        // dropping the cell and moving on.
        if (error.kind === 'server' && Number(error.status) === 500 && attempt < 2) {
          await wait(attempt === 0 ? 800 : 2000);
          attempt += 1;
          try { await refreshBox(boxId); } catch { /* keep current lock */ }
          box = getBox(boxId) || box;
          continue;
        }
        results.push({ pos, ok: false, message: error.message });
        try {
          await refreshBox(boxId);
          box = getBox(boxId) || box;
        } catch { /* keep going with current lock */ }
        break;
      }
    }
    if (stop) {
      // Everything after the stopping cell was never attempted; report it so the
      // retry list covers the whole remaining batch instead of only this cell.
      for (let j = i + 1; j < unique.length; j += 1) {
        results.push({ pos: unique[j], ok: false, message: '未尝试（批量已停止）', skipped: true });
      }
      break;
    }
  }

  try { await refreshBox(boxId); } catch { /* best effort */ }

  if (successes.length) {
    const refreshed = getBox(boxId);
    const batchId = `b_${Date.now()}`;
    const rows = successes
      .map(({ pos, after }) => {
        const finalRecord = (refreshed && refreshed.vials && refreshed.vials[pos]) || after;
        if (!finalRecord || !hasContent(finalRecord)) return null;
        return {
          at: isoNow(),
          action: 'store',
          boxId,
          boxName: (refreshed && refreshed.name) || '',
          folderId: (refreshed && refreshed.folderId) || '',
          folderPath: folderPathOfBox(refreshed),
          pos,
          before: null,
          after: finalRecord,
          batchId,
          batchSize: successes.length,
          batchKind: 'store',
        };
      })
      .filter(Boolean);
    await postLogs(rows);
    await store.saveLastRecord(record);
  }

  return {
    ok: successes.length > 0 && results.every((row) => row.ok),
    results,
    successes: successes.map((row) => row.pos),
    failed: results.filter((row) => !row.ok),
    stopReason,
    repairTask,
    total: unique.length,
  };
}

// ------------------------------------------------------- whole-state save ---

function snapshotFolderPrivate(snap, folderId) {
  let current = folderId ? snap.folders[folderId] : null;
  const seen = new Set();
  while (current && !seen.has(current.id)) {
    seen.add(current.id);
    if (current.visibility === 'private') return true;
    current = current.parentId ? snap.folders[current.parentId] : null;
  }
  return false;
}

function nextSortOrder(items) {
  let max = 0;
  for (const item of items) {
    const value = Number(item && item.sortOrder);
    if (Number.isFinite(value)) max = Math.max(max, value);
  }
  return max + 1;
}

function stripFolder(folder) {
  const out = deepClone(folder);
  delete out.totalBoxes;
  delete out.totalCapacity;
  delete out.totalSamples;
  delete out._noAccess;
  delete out._placeholder;
  return out;
}

async function snapshot() {
  const data = await api.bootstrap();
  const folders = {};
  for (const folder of data.folders || []) {
    if (folder && folder.id) folders[folder.id] = stripFolder(folder);
  }
  const boxes = deepClone(data.boxesFull || {});
  return {
    data,
    folders,
    boxes,
    vialUpdatedAt: data.vialUpdatedAt || {},
    manifestRevision: Number(data.manifestRevision) || 0,
    indexHash: data.indexHash || '',
  };
}

function submitState(snap, toast) {
  return trackWrite(submitStateInner(snap, toast));
}

async function submitStateInner(snap, toast) {
  const payload = {
    folders: snap.folders,
    boxes: snap.boxes,
    vialUpdatedAt: snap.vialUpdatedAt,
    expectedManifestRevision: snap.manifestRevision,
    expectedIndexHash: snap.indexHash,
  };
  try {
    const response = await api.saveState(payload);
    if (!response || response.ok === false) {
      throw new ApiError('badrequest', (response && (response.message || response.reason)) || '保存失败');
    }
    await refreshBootstrap();
    return { ok: true, response };
  } catch (error) {
    if (error instanceof ApiError && error.kind === 'conflict') {
      try { await refreshBootstrap(); } catch { /* ignore */ }
      return { ok: false, message: '数据已更新，请刷新后重试' };
    }
    return { ok: false, message: error.message || '保存失败' };
  }
}

function newId(prefix, name, existingIds) {
  const base = String(name || '').trim().toLowerCase()
    .replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 32);
  let candidate = `${prefix}_${base || Date.now().toString(36)}`;
  let n = 1;
  while (existingIds.has(candidate)) {
    n += 1;
    candidate = `${prefix}_${base || Date.now().toString(36)}_${n}`;
  }
  return candidate;
}

export async function createFolder({ name, parentId = null, isPrivate = false, rackPosition = null }) {
  if (!can('userCanCreateFolder')) return { ok: false, message: '没有新建文件夹的权限' };
  if (isPrivate && !can('userCanMakePrivateFolder')) return { ok: false, message: '将文件夹设为私密需要授权' };
  const trimmed = textOf(name);
  if (!trimmed) return { ok: false, message: '名称不能为空' };
  const snap = await snapshot();
  // Reject a duplicate sibling name up front: the server accepts it, but two
  // identical rows in the tree are unusable (`CreateRepository.createFolder`).
  const duplicate = Object.values(snap.folders).some((folder) => (
    (folder.parentId || null) === (parentId || null)
    && String(folder.name || '').trim().toLowerCase() === trimmed.toLowerCase()
  ));
  if (duplicate) return { ok: false, message: '同一位置下已有同名文件夹' };
  const id = newId('f', trimmed, new Set(Object.keys(snap.folders)));
  const folder = {
    id,
    name: trimmed,
    nameZh: trimmed,
    nameEn: trimmed,
    parentId: parentId || null,
    visibility: isPrivate ? 'private' : 'public',
    ownerUsername: isPrivate ? (state.user && state.user.username) || '' : '',
    sortOrder: nextSortOrder(Object.values(snap.folders).filter((f) => (f.parentId || null) === (parentId || null))),
    createdAt: isoNow(),
    updatedAt: isoNow(),
  };
  if (rackPosition && typeof rackPosition === 'object') folder.rackPosition = rackPosition;
  snap.folders[id] = folder;
  const result = await submitState(snap);
  return { ...result, id };
}

/**
 * Normalize a hardware position so one write path can serve all three
 * layouts. M80 stores `rackPosition`, H80 `h80Position`, LN2 `ln2Position`.
 *
 * @param {'m80'|'h80'|'ln2'} kind
 * @param {object} raw
 * @returns {object|null}
 */
function normalizeBoxPosition(kind, raw) {
  if (!raw || typeof raw !== 'object') return null;
  const fridgeId = String(raw.fridgeId || '').trim();
  const slotIndex = Number(raw.slotIndex);
  if (!fridgeId || !Number.isInteger(slotIndex) || slotIndex < 0) return null;
  if (kind === 'h80') {
    const drawerIndex = Number(raw.drawerIndex);
    if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
    return { fridgeId, drawerIndex, slotIndex };
  }
  const rackId = String(raw.rackId || '').trim();
  if (!rackId) return null;
  if (kind === 'ln2') return { fridgeId, rackId, slotIndex };
  const drawerIndex = Number(raw.drawerIndex);
  if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
  return {
    fridgeId,
    rackId,
    drawerId: String(raw.drawerId || ''),
    drawerIndex,
    slotIndex,
  };
}

function setBoxPosition(box, kind, position) {
  if (!box || !position) return;
  delete box.rackPosition;
  delete box.h80Position;
  delete box.ln2Position;
  if (kind === 'h80') box.h80Position = position;
  else if (kind === 'ln2') box.ln2Position = position;
  else box.rackPosition = position;
}

export async function createBox({
  name, folderId, rows = 9, cols = 9, isPrivate = false,
  rackPosition = null, h80Position = null, ln2Position = null,
}) {
  if (!can('userCanCreateBox')) return { ok: false, message: '没有新建容器的权限' };
  if (isPrivate && !can('userCanMakePrivateBox')) return { ok: false, message: '将容器设为私密需要授权' };
  const trimmed = textOf(name);
  if (!trimmed) return { ok: false, message: '名称不能为空' };
  const rowCount = Number(rows);
  const colCount = Number(cols);
  if (!(rowCount >= 1 && rowCount <= 26) || !(colCount >= 1 && colCount <= 99)) {
    return { ok: false, message: '行 1–26，列 1–99' };
  }
  const snap = await snapshot();
  const duplicate = Object.values(snap.boxes).some((box) => (
    box.folderId === folderId && String(box.name || '').trim().toLowerCase() === trimmed.toLowerCase()
  ));
  if (duplicate) return { ok: false, message: '这个位置下已有同名容器' };
  const id = newId('b', trimmed, new Set(Object.keys(snap.boxes)));
  const box = {
    id,
    name: trimmed,
    nameZh: trimmed,
    nameEn: trimmed,
    folderId,
    rows: rowCount,
    cols: colCount,
    rowLabels: Array.from({ length: rowCount }, (_, i) => String.fromCharCode(65 + (i % 26))),
    colLabels: Array.from({ length: colCount }, (_, i) => String(i + 1)),
    vials: {},
    visibility: isPrivate ? 'private' : 'public',
    ownerUsername: isPrivate ? (state.user && state.user.username) || '' : '',
    sortOrder: nextSortOrder(Object.values(snap.boxes).filter((b) => b.folderId === folderId)),
    createdAt: isoNow(),
    updatedAt: isoNow(),
  };
  const m80Position = normalizeBoxPosition('m80', rackPosition);
  const hPosition = normalizeBoxPosition('h80', h80Position);
  const nPosition = normalizeBoxPosition('ln2', ln2Position);
  if (hPosition) setBoxPosition(box, 'h80', hPosition);
  else if (nPosition) setBoxPosition(box, 'ln2', nPosition);
  else if (m80Position) setBoxPosition(box, 'm80', m80Position);
  snap.boxes[id] = box;
  const result = await submitState(snap);
  return { ...result, id };
}

export async function renameFolder(folderId, name) {
  if (!can('userCanRenameFolder')) return { ok: false, message: '没有重命名文件夹的权限' };
  const snap = await snapshot();
  const folder = snap.folders[folderId];
  if (!folder) return { ok: false, message: '文件夹不存在或无权访问' };
  folder.name = textOf(name);
  folder.nameZh = folder.name;
  folder.nameEn = folder.name;
  folder.updatedAt = isoNow();
  return submitState(snap);
}

export async function renameBox(boxId, name) {
  if (!can('userCanRenameBox')) return { ok: false, message: '没有重命名容器的权限' };
  const snap = await snapshot();
  const box = snap.boxes[boxId];
  if (!box) return { ok: false, message: '容器不存在或无权访问' };
  box.name = textOf(name);
  box.nameZh = box.name;
  box.nameEn = box.name;
  box.updatedAt = isoNow();
  return submitState(snap);
}

function cascadePrivate(nodeList, rootId, getParentId, getChildren) {
  const root = nodeList[rootId];
  if (!root) return;
  const stack = [rootId];
  const seen = new Set();
  while (stack.length) {
    const id = stack.pop();
    if (seen.has(id)) continue;
    seen.add(id);
    const node = nodeList[id];
    if (!node) continue;
    node.visibility = 'private';
    node.ownerUsername = (state.user && state.user.username) || node.ownerUsername || '';
    for (const childId of getChildren(id)) stack.push(childId);
  }
}

export async function moveFolder(folderId, targetParentId) {
  if (!can('userCanMoveFolder')) return { ok: false, message: '没有移动文件夹的权限' };
  if (folderId === 'default') return { ok: false, message: '默认位置不能移动' };
  if (folderId === targetParentId) return { ok: false, message: '不能移动到自身' };
  const snap = await snapshot();
  const folder = snap.folders[folderId];
  if (!folder) return { ok: false, message: '文件夹不存在或无权访问' };
  if (targetParentId && !snap.folders[targetParentId]) return { ok: false, message: '目标位置不存在' };

  // Refuse to move a folder into its own subtree.
  let cursor = targetParentId;
  const seen = new Set();
  while (cursor && !seen.has(cursor)) {
    if (cursor === folderId) return { ok: false, message: '不能移动到自己的子文件夹' };
    seen.add(cursor);
    cursor = snap.folders[cursor] ? snap.folders[cursor].parentId : null;
  }

  const target = targetParentId ? snap.folders[targetParentId] : null;
  const targetPrivate = targetParentId ? snapshotFolderPrivate(snap, targetParentId) : false;
  if (target && targetPrivate && !isAdmin()) {
    const owner = target.ownerUsername || '';
    if (owner && owner !== (state.user && state.user.username)) {
      return { ok: false, message: '不能移动到其他用户的私密文件夹' };
    }
    if (!can('userCanMakePrivateFolder')) {
      return { ok: false, message: '移动到私密文件夹需要授权' };
    }
  }

  folder.parentId = targetParentId || null;
  folder.sortOrder = nextSortOrder(Object.values(snap.folders).filter((f) => (f.parentId || null) === (targetParentId || null) && f.id !== folderId));

  if (targetPrivate) {
    const childrenMap = new Map();
    for (const row of Object.values(snap.folders)) {
      const parent = row.parentId || null;
      if (!childrenMap.has(parent)) childrenMap.set(parent, []);
      childrenMap.get(parent).push(row.id);
    }
    cascadePrivate(snap.folders, folderId, (id) => (snap.folders[id] ? snap.folders[id].parentId : null),
      (id) => childrenMap.get(id) || []);
    // Boxes inside the moved subtree inherit privacy.
    const ids = new Set();
    const stack = [folderId];
    while (stack.length) {
      const id = stack.pop();
      if (ids.has(id)) continue;
      ids.add(id);
      for (const childId of childrenMap.get(id) || []) stack.push(childId);
    }
    for (const box of Object.values(snap.boxes)) {
      if (!ids.has(box.folderId)) continue;
      box.visibility = 'private';
      box.ownerUsername = (state.user && state.user.username) || box.ownerUsername || '';
    }
  }
  return submitState(snap);
}

/**
 * Move one container to a hardware slot. When the target slot already holds a
 * container and `options.swapBoxId` is supplied, the two positions are swapped
 * in the same state commit, so a full drawer can still be reordered.
 *
 * @param {string} boxId
 * @param {'m80'|'h80'|'ln2'} kind
 * @param {object} position
 * @param {{from?: object|null, swapBoxId?: string|null}} [options]
 */
export async function updateBoxPosition(boxId, kind, position, options = {}) {
  if (!can('userCanMoveBox')) return { ok: false, message: '没有移动容器的权限' };
  if (!['m80', 'h80', 'ln2'].includes(kind)) return { ok: false, message: '位置类型无效' };
  const target = normalizeBoxPosition(kind, position);
  if (!target) return { ok: false, message: '位置无效' };
  const snap = await snapshot();
  const box = snap.boxes[boxId];
  if (!box) return { ok: false, message: '容器不存在或无权访问' };
  const from = normalizeBoxPosition(kind, options.from || box[`${kind === 'm80' ? 'rack' : kind}Position`]);
  const swapBoxId = options.swapBoxId && options.swapBoxId !== boxId ? String(options.swapBoxId) : '';
  const swapBox = swapBoxId ? snap.boxes[swapBoxId] : null;
  if (swapBox && !from) return { ok: false, message: '原位置无效，无法交换' };
  setBoxPosition(box, kind, target);
  box.updatedAt = isoNow();
  if (swapBox) {
    setBoxPosition(swapBox, kind, from);
    swapBox.updatedAt = isoNow();
    snap.boxes[swapBoxId] = swapBox;
  }
  snap.boxes[boxId] = box;
  return submitState(snap);
}

export async function updateBoxRackPosition(boxId, rackPosition) {
  return updateBoxPosition(boxId, 'm80', rackPosition);
}

/**
 * Create a rack folder directly under a fridge.
 * H80 racks are drawer mappings (`h80DrawerPosition`); LN2 racks are ordinary
 * `displayType: rack` folders with a slot count.
 */
export async function createRack({ fridgeId, name, spec, slotCount = 6, drawerIndex = null }) {
  if (!can('userCanCreateFolder')) return { ok: false, message: '没有新建冻存架的权限' };
  const trimmed = textOf(name);
  if (!trimmed) return { ok: false, message: '名称不能为空' };
  const parent = String(fridgeId || '');
  if (!parent) return { ok: false, message: '冰箱不存在' };
  const snap = await snapshot();
  if (!snap.folders[parent]) return { ok: false, message: '冰箱不存在或无权访问' };
  const duplicate = Object.values(snap.folders).some((folder) => (
    (folder.parentId || null) === parent
    && String(folder.name || '').trim().toLowerCase() === trimmed.toLowerCase()
  ));
  if (duplicate) return { ok: false, message: '同一位置下已有同名文件夹' };
  const id = newId('f', trimmed, new Set(Object.keys(snap.folders)));
  const folder = {
    id,
    name: trimmed,
    nameZh: trimmed,
    nameEn: trimmed,
    parentId: parent,
    visibility: 'public',
    ownerUsername: '',
    sortOrder: nextSortOrder(Object.values(snap.folders).filter((row) => (row.parentId || null) === parent)),
    createdAt: isoNow(),
    updatedAt: isoNow(),
  };
  if (spec === 'h80') {
    const index = Number(drawerIndex);
    if (!Number.isInteger(index) || index < 0 || index >= 20) return { ok: false, message: '抽屉位置无效' };
    const fridge = snap.folders[parent];
    const defaultSlots = Math.max(1, Math.min(40, Number(fridge.h80SlotCount) || 10));
    const configured = Math.max(0, Math.min(20, Number(fridge.h80Drawers) || 0));
    if (index + 1 > configured) fridge.h80Drawers = index + 1;
    const slots = Array.isArray(fridge.h80DrawerSlots) ? fridge.h80DrawerSlots.slice() : [];
    while (slots.length <= index) slots.push(defaultSlots);
    if (!(Number(slots[index]) > 0)) slots[index] = defaultSlots;
    fridge.h80DrawerSlots = slots.map((value) => Math.max(1, Math.min(40, Number(value) || defaultSlots)));
    fridge.updatedAt = isoNow();
    folder.h80DrawerPosition = { fridgeId: parent, drawerIndex: index };
  } else if (spec === 'ln2') {
    const slots = Math.max(1, Math.min(40, Number(slotCount) || 6));
    folder.displayType = 'rack';
    folder.ln2SlotCount = slots;
  } else {
    return { ok: false, message: '不支持的冻存架类型' };
  }
  snap.folders[id] = folder;
  const result = await submitState(snap);
  return { ...result, id };
}

export async function moveBox(boxId, targetFolderId) {
  if (!can('userCanMoveBox')) return { ok: false, message: '没有移动容器的权限' };
  const snap = await snapshot();
  const box = snap.boxes[boxId];
  if (!box) return { ok: false, message: '容器不存在或无权访问' };
  const target = snap.folders[targetFolderId];
  if (!target) return { ok: false, message: '目标位置不存在' };
  const targetPrivate = snapshotFolderPrivate(snap, targetFolderId);
  if (targetPrivate && !isAdmin()) {
    const owner = target.ownerUsername || '';
    if (owner && owner !== (state.user && state.user.username)) {
      return { ok: false, message: '不能移动到其他用户的私密文件夹' };
    }
    if (!can('userCanMakePrivateBox')) return { ok: false, message: '移动到私密文件夹需要授权' };
  }
  box.folderId = targetFolderId;
  box.sortOrder = nextSortOrder(Object.values(snap.boxes).filter((b) => b.folderId === targetFolderId && b.id !== boxId));
  if (targetPrivate) {
    box.visibility = 'private';
    box.ownerUsername = (state.user && state.user.username) || box.ownerUsername || '';
  }
  return submitState(snap);
}

function descendantFolderIds(snap, folderId) {
  const childrenMap = new Map();
  for (const row of Object.values(snap.folders)) {
    const parent = row.parentId || null;
    if (!childrenMap.has(parent)) childrenMap.set(parent, []);
    childrenMap.get(parent).push(row.id);
  }
  const out = new Set();
  const stack = [folderId];
  while (stack.length) {
    const id = stack.pop();
    if (out.has(id)) continue;
    out.add(id);
    for (const childId of childrenMap.get(id) || []) stack.push(childId);
  }
  return out;
}

export async function setFolderVisibility(folderId, isPrivate) {
  const snap = await snapshot();
  const folder = snap.folders[folderId];
  if (!folder) return { ok: false, message: '文件夹不存在或无权访问' };
  const owner = (state.user && state.user.username) || '';
  if (isPrivate) {
    if (!can('userCanMakePrivateFolder')) return { ok: false, message: '将文件夹设为私密需要授权' };
  } else if (!can('userCanChangeFolderVisibility') && !(folder.visibility === 'private' && folder.ownerUsername === owner)) {
    return { ok: false, message: '只能公开自己的私密文件夹' };
  }
  folder.visibility = isPrivate ? 'private' : 'public';
  if (isPrivate) {
    folder.ownerUsername = (state.user && state.user.username) || '';
    const ids = descendantFolderIds(snap, folderId);
    for (const id of ids) {
      if (id !== folderId) {
        snap.folders[id].visibility = 'private';
        snap.folders[id].ownerUsername = folder.ownerUsername;
      }
    }
    for (const box of Object.values(snap.boxes)) {
      if (!ids.has(box.folderId)) continue;
      box.visibility = 'private';
      box.ownerUsername = folder.ownerUsername;
    }
  }
  return submitState(snap);
}

export async function setBoxVisibility(boxId, isPrivate) {
  const snap = await snapshot();
  const box = snap.boxes[boxId];
  if (!box) return { ok: false, message: '容器不存在或无权访问' };
  const owner = (state.user && state.user.username) || '';
  if (isPrivate) {
    if (!can('userCanMakePrivateBox')) return { ok: false, message: '将容器设为私密需要授权' };
  } else if (!can('userCanChangeBoxVisibility') && !(box.visibility === 'private' && box.ownerUsername === owner)) {
    return { ok: false, message: '只能公开自己的私密容器' };
  }
  box.visibility = isPrivate ? 'private' : 'public';
  box.ownerUsername = isPrivate ? (state.user && state.user.username) || '' : '';
  return submitState(snap);
}


/* --------------------------------------------------------------- drafts -- */

// Debounced draft persistence for the sample form. The edit form writes a draft
// 450 ms after the last keystroke; closing the form does not cancel that timer,
// so a PWA update confirmed right after closing could drop it. This lives here
// (not in a new module) because a page served by the previous mobile shell may
// import this file offline, and an older worker never precached a new filename.
export function createDraftSaver({ boxId, pos, box = {}, collect, wait = 450 }) {
  let generation = 0;        // newest scheduled generation
  let persistedGen = 0;      // newest generation confirmed on disk
  let latestSnapshot = null; // newest immutable snapshot, or null once persisted
  let queued = false;        // debounce armed (holds one task)
  let running = 0;           // writes in flight (each holds one task)
  let holdFailed = false;    // failed, still-unsaved draft (holds one task)
  let chain = Promise.resolve();
  let unregisterRetry = null;

  const openFailure = () => {
    if (holdFailed) return;
    holdFailed = true;
    beginDraftTask();
    unregisterRetry = registerDraftRetry(retry);
  };

  const closeFailure = () => {
    if (!holdFailed) return;
    holdFailed = false;
    endDraftTask();
    if (unregisterRetry) {
      unregisterRetry();
      unregisterRetry = null;
    }
  };

  const enqueue = (task) => {
    chain = chain.then(task, task);
    return chain;
  };

  /**
   * Persist exactly one snapshot. ``releaseQueued`` is true only for the debounce
   * callback that owns the queued slot; a manual retry never clears it.
   */
  function startDraftWrite(snapshot, releaseQueued, notify) {
    running += 1;
    beginDraftTask();
    if (releaseQueued && queued) {
      queued = false;
      endDraftTask();
    }
    return enqueue(async () => {
      try {
        if (store.account !== snapshot.account) {
          // The session changed: an old snapshot must never land in the new
          // account, and it must not keep that account's updates blocked.
          if (latestSnapshot === snapshot) latestSnapshot = null;
          closeFailure();
          return true;
        }
        const result = await store.saveDraft(boxId, pos, snapshot.record, snapshot.base);
        if (result && result.ok === false) throw new Error(result.message || 'draft write failed');
        persistedGen = Math.max(persistedGen, snapshot.gen);
        if (persistedGen >= generation && latestSnapshot === snapshot) {
          latestSnapshot = null;
          closeFailure();
        }
        return true;
      } catch {
        if (store.account === snapshot.account) {
          // An older generation failing must not replace the newest snapshot;
          // latestSnapshot is only ever written by schedule().
          openFailure();
          if (notify) {
            toast(t('草稿保存失败：本机存储不可用。更新前会再试；请先不要关闭页面。'), 'error', 4200);
          }
        }
        return false;
      } finally {
        running -= 1;
        endDraftTask();
      }
    });
  }

  async function retry() {
    // Always retry the newest snapshot, never an older generation's record.
    if (!latestSnapshot) return true;
    return startDraftWrite(latestSnapshot, false, false);
  }

  const armed = debounce((snapshot) => {
    startDraftWrite(snapshot, true, true);
  }, wait);

  return {
    /** Capture the current input immediately and arm the debounce with it. */
    schedule() {
      const record = collect();
      if (!record || !Object.keys(record).length) return;
      generation += 1;
      const snapshot = {
        gen: generation,
        account: store.account,
        record: deepClone(record),
        base: { boxRev: box.boxRev, contentHash: box.contentHash },
      };
      latestSnapshot = snapshot;
      if (!queued) {
        queued = true;
        beginDraftTask();
      }
      armed(snapshot);
    },
    retry,
    get pending() {
      return queued || running > 0 || holdFailed;
    },
    get failed() {
      return holdFailed;
    },
  };
}
