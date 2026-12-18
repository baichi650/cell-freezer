// Application state, bootstrap application, folder tree, fridge structure
// mapping and local search. The fridge mapper follows the Android
// FridgeStructureMapper rules: stored positions win, guesses never cross racks.

import { api } from './api.js';
import { store } from './store.js';
import { displayTranslation } from './translation.js';
import { t } from './i18n.js';
import {
  clamp, comparePos, deepClone, displayPos, pct, siblingSort, textOf,
} from './util.js';
import {
  attachmentsCount, boxCapacity, fieldValue, hasContent, isEmptyCell, occupiedCount, typeLabel,
} from './vial.js';

const SPECS = {
  m80: { key: 'm80', short: 'M80', label: '超低温冰箱', temp: -80, layout: 'shelves' },
  h80: { key: 'h80', short: 'H80', label: '卧式超低温冰箱', temp: -80, layout: 'drawers' },
  lowtemp: { key: 'lowtemp', short: '低温', label: '低温冰箱', temp: -20, layout: 'zones' },
  ln2: { key: 'ln2', short: 'LN2', label: '液氮罐', temp: -196, layout: 'racks' },
};

export const state = {
  user: null,
  permissions: {},
  folders: [],
  folderMap: {},
  boxes: {},
  vialUpdatedAt: {},
  manifestRevision: 0,
  datasetId: '',
  syncToken: '',
  // Fully applied sync state: only a complete bootstrap or delta advances it.
  // manifestRevision/syncToken above are the observed server version, used for
  // write preconditions and probes.
  appliedRevision: 0,
  appliedSyncToken: '',
  appliedIndexHash: '',
  appliedReady: false,
  // Account-level visible-scope summary (phase C). Only a server bootstrap or a
  // delta that carries the same token advances it; a cached snapshot without
  // the field is an unknown view and must be verified online before access.
  scopeToken: '',
  appliedScopeToken: '',
  scopeKnown: false,
  scopeCheckPending: false,
  scopeSupported: false,
  writeGeneration: 0,
  capabilities: {},
  indexRevision: 0,
  indexHash: '',
  remoteUpdatedAt: '',
  announcements: [],
  preferences: { recentBoxIds: [] },
  dataLang: 'zh',
  lastSyncAt: 0,
  lastErrorAt: 0,
  lastError: '',
  refreshing: false,
  offline: false,
  connectionWarning: false,
  ready: false,
  currentFridgeId: null,
  currentBoxId: '',
  focusPos: '',
  pendingLogCount: 0,
};

export function resetState() {
  state.user = null;
  state.permissions = {};
  state.folders = [];
  state.folderMap = {};
  state.boxes = {};
  state.vialUpdatedAt = {};
  state.manifestRevision = 0;
  state.datasetId = '';
  state.syncToken = '';
  state.appliedRevision = 0;
  state.appliedSyncToken = '';
  state.appliedIndexHash = '';
  state.appliedReady = false;
  state.scopeToken = '';
  state.appliedScopeToken = '';
  state.scopeKnown = false;
  state.scopeCheckPending = false;
  state.scopeSupported = false;
  state.writeGeneration = 0;
  state.indexRevision = 0;
  state.indexHash = '';
  state.remoteUpdatedAt = '';
  state.announcements = [];
  state.preferences = { recentBoxIds: [] };
  state.lastSyncAt = 0;
  state.lastErrorAt = 0;
  state.lastError = '';
  state.refreshing = false;
  state.offline = false;
  state.connectionWarning = false;
  state.ready = false;
  state.currentFridgeId = null;
  state.currentBoxId = '';
  state.focusPos = '';
  state.pendingLogCount = 0;
}

// ------------------------------------------------------------------ access --
export function isAdmin() {
  return String((state.user && state.user.role) || '').toLowerCase() === 'admin';
}

export function isInventoryReadOnly() {
  return state.offline || state.scopeCheckPending || Boolean(store.settings.readOnly);
}

// Sample pages may only be opened for a box the last full view proved readable.
// A pending scope verification disables the old view: it may already be revoked.
export function boxAccessState(boxId) {
  const id = String(boxId || '');
  if (!id) return 'hidden';
  if (state.scopeCheckPending) return 'pending';
  const box = state.boxes[id];
  if (!box || box.isPlaceholder || box.rows <= 0 || box.cols <= 0) return 'hidden';
  return 'ok';
}

export function isBoxAccessible(boxId) {
  return boxAccessState(boxId) === 'ok';
}

// Invalidate the currently applied view until a complete server snapshot proves
// the account's new scope. Callers must not trust old boxes/drafts meanwhile.
export function beginScopeVerification() {
  state.scopeCheckPending = true;
}

export function can(permission) {
  if (isAdmin()) return true;
  return Boolean(state.permissions && state.permissions[permission] === true);
}

export function canManageBackup() { return isAdmin(); }
export function canManageUsers() { return isAdmin(); }
export function canEditPermissions() { return isAdmin(); }

// --------------------------------------------------------------- bootstrap --
export function applyBootstrap(data, options = {}) {
  if (!data || typeof data !== 'object') return;
  const folders = Array.isArray(data.folders) ? data.folders : state.folders;
  state.folders = folders;
  state.folderMap = {};
  for (const folder of folders) {
    if (folder && folder.id) state.folderMap[folder.id] = folder;
  }

  const incoming = data.boxesFull && typeof data.boxesFull === 'object' ? data.boxesFull : null;
  if (incoming) {
    const boxes = {};
    for (const [id, raw] of Object.entries(incoming)) {
      if (!raw || typeof raw !== 'object') continue;
      boxes[id] = normalizeBox({ ...raw, id: raw.id || id });
    }
    state.boxes = boxes;
  } else if (options.mergeBoxes) {
    // Keep current boxes.
  } else {
    state.boxes = {};
  }

  if (data.user) {
    state.user = {
      username: data.user.username || '',
      displayName: data.user.displayName || data.user.username || '',
      role: data.user.role || 'user',
    };
    state.permissions = data.user.permissions && typeof data.user.permissions === 'object'
      ? data.user.permissions : {};
  }

  if (Number.isFinite(Number(data.manifestRevision))) state.manifestRevision = Number(data.manifestRevision) || 0;
  if (typeof data.datasetId === 'string' && data.datasetId) state.datasetId = data.datasetId;
  if (typeof data.syncToken === 'string') state.syncToken = data.syncToken;
  if (Number.isFinite(Number(data.indexRevision))) state.indexRevision = Number(data.indexRevision) || 0;
  if (typeof data.indexHash === 'string') state.indexHash = data.indexHash;
  if (typeof data.remoteUpdatedAt === 'string') state.remoteUpdatedAt = data.remoteUpdatedAt;
  if (Array.isArray(data.announcements)) state.announcements = data.announcements;
  if (data.preferences && typeof data.preferences === 'object') {
    state.preferences = {
      recentBoxIds: Array.isArray(data.preferences.recentBoxIds) ? data.preferences.recentBoxIds : [],
      theme: data.preferences.theme || '',
    };
  }

  privateMemo.clear();
  state.vialUpdatedAt = guardVialUpdatedAt(data.vialUpdatedAt);
  // A cached snapshot is a hint, not proof: without a scope token the old view
  // is unknown, so access and writes stay disabled until a full online check.
  const scopeToken = typeof data.scopeToken === 'string' ? data.scopeToken : '';
  state.scopeToken = scopeToken;
  state.appliedScopeToken = scopeToken;
  state.scopeKnown = Boolean(scopeToken);
  state.scopeCheckPending = options.cached === true ? !state.scopeKnown : false;
  state.lastSyncAt = Date.now();
  state.lastErrorAt = 0;
  state.lastError = '';
  state.offline = false;
  state.ready = true;
  state.appliedRevision = state.manifestRevision;
  state.appliedSyncToken = state.syncToken;
  state.appliedIndexHash = state.indexHash;
  state.appliedReady = true;
}

// Apply an incremental answer from /api/changes. Returns false when the caller
// must take a full snapshot instead.
export function applyChanges(data) {
  if (!data || data.ok !== true) return false;
  if (data.datasetId && state.datasetId && data.datasetId !== state.datasetId) return false;
  // A scope change is never a normal delta: the whole authorized view must be
  // replaced by a bootstrap before anything from the old view is trusted.
  if (state.scopeCheckPending) return false;
  const incomingScope = typeof data.scopeToken === 'string' ? data.scopeToken : '';
  if (state.scopeSupported === true) {
    if (!state.scopeKnown || !incomingScope || incomingScope !== state.appliedScopeToken) return false;
  } else if (incomingScope) {
    // Capability not known yet (a delta raced the first probe): only accept the
    // token if it matches an already verified view, otherwise take a full read.
    if (!state.scopeKnown || incomingScope !== state.appliedScopeToken) return false;
  }
  if (Array.isArray(data.folders)) {
    state.folders = data.folders;
    state.folderMap = {};
    for (const folder of state.folders) {
      if (folder && folder.id) state.folderMap[folder.id] = folder;
    }
  }
  if (Array.isArray(data.announcements)) state.announcements = data.announcements;
  const boxes = data.boxes && typeof data.boxes === 'object' ? data.boxes : {};
  for (const [id, raw] of Object.entries(boxes)) {
    if (!raw || typeof raw !== 'object') continue;
    state.boxes[id] = normalizeBox({ ...raw, id: raw.id || id });
  }
  if (Array.isArray(data.deletedIds)) {
    for (const id of data.deletedIds) delete state.boxes[String(id)];
  }
  if (data.vialUpdatedAt && typeof data.vialUpdatedAt === 'object') {
    state.vialUpdatedAt = { ...state.vialUpdatedAt, ...guardVialUpdatedAt(data.vialUpdatedAt) };
  }
  if (Number.isFinite(Number(data.manifestRevision))) state.manifestRevision = Number(data.manifestRevision) || 0;
  if (Number.isFinite(Number(data.indexRevision))) state.indexRevision = Number(data.indexRevision) || 0;
  if (typeof data.indexHash === 'string') state.indexHash = data.indexHash;
  if (typeof data.syncToken === 'string') state.syncToken = data.syncToken;
  privateMemo.clear();
  state.lastSyncAt = Date.now();
  // Every box/folder/deletion in this answer is applied: the applied cursor moves.
  if (incomingScope) {
    state.scopeToken = incomingScope;
    state.appliedScopeToken = incomingScope;
    state.scopeKnown = true;
  }
  if (Number.isFinite(Number(data.manifestRevision))) state.appliedRevision = Number(data.manifestRevision) || 0;
  if (typeof data.syncToken === 'string') state.appliedSyncToken = data.syncToken;
  if (typeof data.indexHash === 'string') state.appliedIndexHash = data.indexHash;
  state.appliedReady = true;
  return true;
}

export function normalizeBox(raw) {
  const box = { ...raw };
  box.id = String(box.id || '');
  box.name = String(box.name || box.nameZh || box.id || '');
  box.rows = Math.max(0, Number(box.rows) || 0);
  box.cols = Math.max(0, Number(box.cols) || 0);
  box.folderId = String(box.folderId || '');
  box.vials = box.vials && typeof box.vials === 'object' && !Array.isArray(box.vials) ? box.vials : {};
  box.visibility = box.visibility === 'private' ? 'private' : 'public';
  box.ownerUsername = box.ownerUsername || '';
  box.isPlaceholder = Boolean(box.placeholder || box._placeholder || box._noAccess || box.rows <= 0 || box.cols <= 0);
  return box;
}

function guardVialUpdatedAt(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return {};
  const known = state.boxes;
  const out = {};
  for (const [key, value] of Object.entries(raw)) {
    const sep = key.indexOf('::');
    if (sep <= 0) continue;
    const boxId = key.slice(0, sep);
    if (!known[boxId]) continue;
    out[key] = String(value || '');
  }
  try {
    if (JSON.stringify(out).length > 262144) {
      // A historical accident wrote the whole global table into one box.
      const filtered = {};
      for (const [key, value] of Object.entries(out)) {
        if (key.startsWith(`${state.currentBoxId}::`)) filtered[key] = value;
      }
      return filtered;
    }
  } catch { /* ignore */ }
  return out;
}

export function upsertBox(box, meta) {
  if (!box || !box.id) return;
  const next = normalizeBox(box);
  if (meta && typeof meta === 'object') {
    next.boxRev = Number(meta.boxRev) || 0;
    next.contentHash = meta.contentHash || '';
    next.updatedAt = meta.updatedAt || next.updatedAt || '';
    next.file = meta.file || next.file || '';
  } else if (state.boxes[box.id]) {
    next.boxRev = state.boxes[box.id].boxRev;
    next.contentHash = state.boxes[box.id].contentHash;
  }
  state.boxes[next.id] = next;
}

export function updateBoxMeta(boxId, meta) {
  const box = state.boxes[boxId];
  if (!box || !meta) return;
  box.boxRev = Number(meta.boxRev) || 0;
  box.contentHash = meta.contentHash || '';
  box.updatedAt = meta.updatedAt || box.updatedAt || '';
  box.file = meta.file || box.file || '';
}

export function getBox(boxId) {
  return state.boxes[boxId] || null;
}

// ---------------------------------------------------------------- folders ---
export function folderName(folder) {
  if (!folder) return '';
  const name = folder.name || folder.nameZh;
  return displayTranslation(name, folder.nameEn) || folder.id || '';
}

export function boxName(box) {
  if (!box) return '';
  const name = box.name || box.nameZh;
  return displayTranslation(name, box.nameEn) || box.id || '';
}

export function folderPathOf(folderId) {
  const path = [];
  const seen = new Set();
  let current = folderId;
  while (current && !seen.has(current)) {
    seen.add(current);
    const folder = state.folderMap[current];
    if (!folder) break;
    path.unshift(folder);
    current = folder.parentId || null;
  }
  return path;
}

export function folderPathText(folderId, separator = ' / ') {
  return folderPathOf(folderId).map(folderName).join(separator);
}

export function boxPathText(boxId) {
  const box = state.boxes[boxId];
  if (!box) return '';
  const parts = folderPathOf(box.folderId).map(folderName);
  parts.push(boxName(box));
  return parts.join(' / ');
}

export function childrenOf(folderId) {
  return state.folders
    .filter((folder) => (folder.parentId || null) === (folderId || null))
    .slice()
    .sort(siblingSort);
}

export function siblingFolders(folderId) {
  return childrenOf(folderId);
}

export function allDescendantFolders(folderId, includeSelf = true) {
  const out = [];
  const queue = includeSelf ? [folderId] : childrenOf(folderId).map((f) => f.id);
  const seen = new Set();
  while (queue.length) {
    const id = queue.shift();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    const folder = state.folderMap[id];
    if (!folder) continue;
    out.push(folder);
    for (const child of childrenOf(id)) queue.push(child.id);
  }
  return out;
}

export function boxesInFolder(folderId, includeDescendants = false) {
  const ids = new Set(includeDescendants
    ? allDescendantFolders(folderId, true).map((f) => f.id)
    : [folderId]);
  return Object.values(state.boxes)
    .filter((box) => ids.has(box.folderId) && !box.isPlaceholder)
    .sort(siblingSort);
}

const privateMemo = new Map();

export function isEffectivelyPrivate(folderId, kind = 'folder') {
  const cacheKey = `${kind}:${folderId}`;
  if (privateMemo.has(cacheKey)) return privateMemo.get(cacheKey);
  let result = false;
  if (kind === 'box') {
    const box = state.boxes[folderId];
    if (!box) return false;
    result = box.visibility === 'private' || isEffectivelyPrivate(box.folderId, 'folder');
  } else {
    let current = state.folderMap[folderId];
    const seen = new Set();
    while (current && !seen.has(current.id)) {
      seen.add(current.id);
      if (current.visibility === 'private') { result = true; break; }
      current = current.parentId ? state.folderMap[current.parentId] : null;
    }
  }
  privateMemo.set(cacheKey, result);
  return result;
}

export function invalidatePrivateMemo() {
  privateMemo.clear();
}

export function folderColor(folderId) {
  const roots = childrenOf(null);
  const path = folderPathOf(folderId);
  if (!path.length) return '#84a98c';
  const rootId = path[0].id;
  const idx = roots.findIndex((f) => f.id === rootId);
  const palette = ['#69C0FF', '#84A98C', '#B37FEB', '#FF9C6E', '#5CDBD3', '#FFD666', '#85A5FF', '#FF85C0'];
  return idx >= 0 ? palette[idx % palette.length] : '#69C0FF';
}

export function buildFolderTree(scope = 'all', query = '') {
  const q = textOf(query).toLowerCase();
  const match = (folder) => {
    if (!q) return true;
    return String(folder.name || '').toLowerCase().includes(q)
      || String(folder.nameEn || '').toLowerCase().includes(q);
  };

  const allowed = new Set();
  for (const folder of state.folders) {
    const priv = isEffectivelyPrivate(folder.id, 'folder');
    if (scope === 'private' && !priv) continue;
    if (scope === 'public' && priv) continue;
    if (!match(folder)) continue;
    allowed.add(folder.id);
    for (const ancestor of folderPathOf(folder.id)) {
      if (ancestor.id !== folder.id) allowed.add(ancestor.id);
    }
  }

  const nodes = new Map();
  for (const folder of state.folders) {
    if (!allowed.has(folder.id)) continue;
    nodes.set(folder.id, { folder, children: [], boxes: [] });
  }

  const roots = [];
  for (const node of nodes.values()) {
    const parentId = node.folder.parentId || null;
    if (parentId && nodes.has(parentId)) nodes.get(parentId).children.push(node);
    else roots.push(node);
  }

  for (const node of nodes.values()) {
    for (const box of Object.values(state.boxes)) {
      if (box.folderId !== node.folder.id || box.isPlaceholder) continue;
      const priv = isEffectivelyPrivate(box.id, 'box');
      if (scope === 'private' && !priv) continue;
      if (scope === 'public' && priv) continue;
      node.boxes.push(box);
    }
    node.boxes.sort(siblingSort);
    node.children.sort((a, b) => siblingSort(a.folder, b.folder));
  }

  roots.sort((a, b) => siblingSort(a.folder, b.folder));
  return roots;
}

export function visibleBoxesInFolder(folderId) {
  return boxesInFolder(folderId, false);
}

// ------------------------------------------------------------------ fridge --
export function specOf(folder) {
  if (!folder) return '';
  if (folder.displayType && folder.displayType !== 'fridge') return '';
  const raw = String(folder.fridgeSpec || '').toLowerCase();
  if (SPECS[raw]) return raw;
  if (raw === 'm40' || raw === 'm20' || raw === 'c4') return 'lowtemp';
  return '';
}

export function isFridgeFolder(folder) {
  return Boolean(specOf(folder));
}

export function listFridges() {
  return state.folders
    .filter(isFridgeFolder)
    .slice()
    .sort(siblingSort);
}

export function fridgeForFolder(folderId) {
  let current = state.folderMap[folderId] || null;
  const seen = new Set();
  while (current && !seen.has(current.id)) {
    if (current._noAccess || current._placeholder) return null;
    seen.add(current.id);
    if (isFridgeFolder(current)) return current;
    current = current.parentId ? state.folderMap[current.parentId] : null;
  }
  return null;
}

/**
 * Use the mapped preview structure to find the closest displayable position.
 * @param {ReturnType<typeof mapFridge>} model
 * @param {string} folderId Folder belonging to this fridge.
 * @returns {{tierId?: string, rackId?: string, drawerIndex?: number}}
 */
export function fridgePreviewForFolder(model, folderId) {
  if (folderId === model.id || model.spec === 'lowtemp') return {};
  const lineage = folderPathOf(folderId);
  const root = lineage.findIndex((folder) => folder.id === model.id);
  if (root < 0) return {};
  const ancestors = new Set(lineage.slice(root + 1).map((folder) => folder.id));
  if (model.spec === 'm80') {
    const racks = model.tiers.flatMap((tier) => tier.racks);
    for (const rack of racks) {
      const drawer = rack.drawers.find((item) => ancestors.has(item.folder?.id));
      if (drawer) return { rackId: rack.id, drawerIndex: drawer.index };
    }
    const rack = racks.find((item) => ancestors.has(item.id));
    if (rack) return { rackId: rack.id };
    const tier = model.tiers.find((item) => ancestors.has(item.folder?.id));
    return tier ? { tierId: tier.folder.id } : {};
  }
  const rack = model.racks.find((item) => ancestors.has(item.folder?.id));
  return rack ? { rackId: rack.id } : {};
}

export function fridgeTemperature(fridge) {
  const spec = specOf(fridge);
  const fallback = spec ? SPECS[spec].temp : -20;
  const value = Number(fridge && fridge.fridgeTemperature);
  if (!Number.isFinite(value)) return fallback;
  if (spec === 'lowtemp') {
    return [-40, -20, 0, 4].includes(value) ? value : -20;
  }
  return value;
}

export function fridgeSummary(fridge) {
  const boxes = allDescendantFolders(fridge.id, true)
    .flatMap((folder) => boxesInFolder(folder.id, false));
  let usedSamples = 0;
  let sampleCapacity = 0;
  for (const box of boxes) {
    usedSamples += occupiedCount(box);
    sampleCapacity += boxCapacity(box);
  }
  return {
    boxCount: boxes.length,
    usedSamples,
    sampleCapacity,
    usage: pct(usedSamples, sampleCapacity),
  };
}

function boxesOfSubtree(folderId) {
  return boxesInFolder(folderId, true);
}

// Fields the local index looks at. Mirrors the Android Room catalogue: type,
// date and concentration are searchable there, and so are the antibody aliases
// folded in by fieldValue().
const SEARCH_RECORD_KEYS = [
  'name', 'p', 'type', 'date', 'sequence', 'plasmidName', 'strainName', 'remark',
  'manufacturer', 'catalogNumber', 'host', 'concentration', 'endotoxinFree',
  'clonality', 'application',
];

function boxSearchText(box, record, pos) {
  const folderNames = folderPathOf(box.folderId).flatMap((folder) => [folder.name, folder.nameEn]);
  const parts = [box.name, box.nameEn, ...folderNames, pos];
  if (record) {
    parts.push(typeLabel(record.type));
    for (const key of SEARCH_RECORD_KEYS) parts.push(fieldValue(record, key));
  }
  return parts.filter(Boolean).join(' ').toLowerCase();
}

/**
 * Map one fridge folder into a renderable model.
 * Layouts: shelves (M80) | drawers (H80) | racks (LN2) | zones (lowtemp).
 */
export function mapFridge(fridge) {
  const spec = specOf(fridge) || 'lowtemp';
  const meta = SPECS[spec];
  const base = {
    id: fridge.id,
    folder: fridge,
    name: folderName(fridge),
    spec,
    specLabel: meta.label,
    short: meta.short,
    layout: meta.layout,
    temperature: fridgeTemperature(fridge),
    ...fridgeSummary(fridge),
    tiers: [],
    racks: [],
    zones: [],
    unmapped: [],
  };

  if (spec === 'm80') return { ...base, ...mapM80(fridge) };
  if (spec === 'h80') return { ...base, ...mapH80(fridge) };
  if (spec === 'ln2') return { ...base, ...mapLn2(fridge) };
  return { ...base, ...mapLowtemp(fridge) };
}

function drawerColumns(rack) {
  let counts = Array.isArray(rack.rackDrawerColCounts)
    ? rack.rackDrawerColCounts.map((n) => clamp(Number(n) || 0, 0, 20)).filter((n) => n > 0)
    : [];
  if (!counts.length) {
    const cols = clamp(Number(rack.rackDrawerCols) || 2, 1, 8);
    const rows = clamp(Number(rack.rackDrawerRows) || 2, 1, 20);
    counts = Array(cols).fill(rows);
  }
  return counts;
}

function buildDrawers(rack) {
  const counts = drawerColumns(rack);
  const perBox = clamp(Number(rack.rackDrawerBoxCount) || 4, 1, 40);
  const drawers = [];
  let index = 0;
  counts.forEach((count, col) => {
    for (let row = 0; row < count; row += 1) {
      drawers.push({
        index, col, row, label: `${col + 1}-${row + 1}`,
        boxes: [], capacity: perBox,
      });
      index += 1;
    }
  });
  if (!drawers.length) drawers.push({ index: 0, col: 0, row: 0, label: '1-1', boxes: [], capacity: perBox });
  return drawers;
}

// A bare `{rackIndex, slotIndex}` position carries no rack identity; treat it as
// unpositioned so an old record can still be placed by its folder.
function usableRackPosition(box) {
  const pos = box && box.rackPosition && typeof box.rackPosition === 'object' ? box.rackPosition : null;
  return pos && pos.rackId ? pos : null;
}

/**
 * Place one M80 rack's containers into its drawers.
 *
 * Mirrors `FridgeStructureMapper.mapM80Rack()` in `android-app/`:
 *  - a stored position (`fridgeId` + `rackId`) always wins;
 *  - a rack made of drawer FOLDERS (`direct` = one container per drawer) pins an
 *    out-of-range stored drawer to the LAST one, then falls back to the mapped
 *    drawer, then to the first free drawer;
 *  - a rack that is not direct never captures a container it does not own — the
 *    container stays 未定位 instead of being pushed into a spare drawer.
 *
 * @returns {{ drawers: object[], boxes: object[], assigned: Set<string> }}
 */
function placeRackBoxes(fridge, rackFolder, drawers, shelfId) {
  const count = drawers.length;
  const perBox = drawers[0] ? drawers[0].capacity : 0;

  // Drawer FOLDERS: a folder whose rackPosition names this rack and a drawer.
  const mapped = new Map();
  for (const folder of state.folders) {
    if (folder.id === rackFolder.id) continue;
    const pos = folder.rackPosition;
    if (!pos || typeof pos !== 'object') continue;
    if (pos.fridgeId !== fridge.id || pos.rackId !== rackFolder.id) continue;
    if (pos.drawerId && shelfId && pos.drawerId !== shelfId) continue;
    const index = Number(pos.drawerIndex);
    if (!Number.isInteger(index) || index < 0 || index >= count) continue;
    if (!mapped.has(index)) mapped.set(index, folder);
  }
  const declaredCount = (folder) => clamp(
    Number(folder.rackDrawerBoxCount != null ? folder.rackDrawerBoxCount : rackFolder.rackDrawerBoxCount) || 4, 1, 20,
  );
  const direct = perBox === 1 && Array.from(mapped.values()).every((folder) => declaredCount(folder) <= 1);
  mapped.forEach((folder, index) => {
    drawers[index].folder = folder;
    if (folderName(folder)) drawers[index].name = folderName(folder);
  });

  const ancestorTarget = (folderId) => {
    let current = folderId || null;
    const seen = new Set();
    while (current && !seen.has(current)) {
      seen.add(current);
      for (const [index, folder] of mapped) if (folder.id === current) return index;
      const folder = state.folderMap[current];
      if (!folder) return null;
      current = folder.parentId || null;
    }
    return null;
  };

  const candidateIds = new Set();
  const candidates = [];
  for (const box of boxesInFolder(rackFolder.id, true)) {
    candidateIds.add(box.id);
    candidates.push(box);
  }
  for (const box of Object.values(state.boxes)) {
    if (box.isPlaceholder || candidateIds.has(box.id)) continue;
    const pos = usableRackPosition(box);
    if (!pos || pos.fridgeId !== fridge.id || pos.rackId !== rackFolder.id) continue;
    candidateIds.add(box.id);
    candidates.push(box);
  }

  const content = Array.from({ length: count }, () => []);
  const assigned = new Set();
  for (const box of candidates) {
    const pos = usableRackPosition(box);
    // A container that is stored in a DIFFERENT rack of this fridge is not ours.
    if (pos && pos.fridgeId === fridge.id && pos.rackId !== rackFolder.id
      && state.folderMap[pos.rackId] && state.folderMap[pos.rackId].displayType === 'rack') continue;
    const stored = pos && pos.fridgeId === fridge.id && pos.rackId === rackFolder.id ? pos : null;
    const storedIndex = stored ? Number(stored.drawerIndex) : NaN;
    const inRange = Number.isInteger(storedIndex) && storedIndex >= 0 && storedIndex < count;
    const target = ancestorTarget(box.folderId);
    let slot;
    if (inRange) slot = storedIndex;
    else if (direct && stored) slot = count - 1;
    else if (direct && target != null) slot = target;
    else if (direct) slot = -2; // first free drawer
    else if (target != null) slot = target;
    else continue; // not in this rack
    if (slot === -2) {
      const free = content.findIndex((row) => row.length === 0);
      slot = free >= 0 ? free : count - 1;
    }
    if (!content[slot]) continue;
    content[slot].push(box);
    assigned.add(box.id);
  }

  const placed = [];
  content.forEach((row, index) => {
    row.sort(siblingSort);
    drawers[index].boxes = row;
    row.forEach((box) => placed.push(box));
  });
  return { drawers, boxes: placed, assigned };
}

function mapM80(fridge) {
  const children = childrenOf(fridge.id);
  const tierFolders = children.filter((folder) => folder.displayType !== 'rack' && folder.displayType !== 'zone');
  const directRacks = children.filter((folder) => folder.displayType === 'rack');
  const allRacks = allDescendantFolders(fridge.id, true)
    .filter((folder) => folder.displayType === 'rack' && folder.id !== fridge.id);
  const rackIds = new Set(allRacks.map((folder) => folder.id));

  const sortedTiers = tierFolders.slice().sort((a, b) => {
    const ai = Number(a.tierIndex);
    const bi = Number(b.tierIndex);
    if (Number.isFinite(ai) && ai >= 1 && Number.isFinite(bi) && bi >= 1 && ai !== bi) return ai - bi;
    if (Number.isFinite(ai) && ai >= 1 && !(Number.isFinite(bi) && bi >= 1)) return -1;
    if (!(Number.isFinite(ai) && ai >= 1) && Number.isFinite(bi) && bi >= 1) return 1;
    return siblingSort(a, b);
  });

  const configuredCount = clamp(Number(fridge.tierCount) || 0, 0, 99);
  const layerNumberFromName = (folder) => {
    const name = String(folder.name || folder.nameZh || folderName(folder) || '');
    const match = name.match(/第\s*([0-9]+|[一二三四五六七八九十]+)\s*层/);
    if (!match) return 0;
    const raw = match[1];
    if (/^[0-9]+$/.test(raw)) return Number(raw);
    const digits = { 一: 1, 二: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9 };
    if (raw === '十') return 10;
    let value = 0;
    for (const ch of raw) {
      if (ch === '十') value = (value || 1) * 10;
      else if (digits[ch]) value += digits[ch];
    }
    return value;
  };
  const preferredTierOf = (folder, index) => {
    const explicit = Number(folder.tierIndex);
    if (Number.isInteger(explicit) && explicit >= 1) return explicit;
    const named = layerNumberFromName(folder);
    return named >= 1 ? named : index + 1;
  };
  const explicitTierMax = sortedTiers.reduce((max, folder, index) => (
    Math.max(max, preferredTierOf(folder, index))
  ), 0);
  const tierTotal = Math.min(99, Math.max(sortedTiers.length, configuredCount, explicitTierMax));

  // 层文件夹按 tierIndex 或“第 N 层”名称落到对应层号，缺号保留空层，
  // 不能把后面的层挤上来。
  const folderByTier = new Map();
  sortedTiers.forEach((folder, index) => {
    const preferred = preferredTierOf(folder, index);
    let tier = preferred >= 1 && preferred <= tierTotal ? preferred : index + 1;
    if (folderByTier.has(tier)) {
      const free = Array.from({ length: tierTotal }, (_, i) => i + 1)
        .find((candidate) => !folderByTier.has(candidate));
      if (free) tier = free;
    }
    folderByTier.set(tier, folder);
  });

  const tiers = [];
  for (let tier = 1; tier <= tierTotal; tier += 1) {
    const folder = folderByTier.get(tier) || null;
    tiers.push({
      index: tier - 1,
      no: tier,
      name: folder ? folderName(folder) : t('第 {0} 层', tier),
      folder,
      placeholder: !folder,
      racks: [],
    });
  }

  const rackOwner = (rack) => {
    let current = rack.parentId ? state.folderMap[rack.parentId] : null;
    const seen = new Set();
    while (current && !seen.has(current.id)) {
      seen.add(current.id);
      if (current.id === fridge.id) break;
      const tier = tiers.find((t) => t.folder && t.folder.id === current.id);
      if (tier) return tier;
      current = current.parentId ? state.folderMap[current.parentId] : null;
    }
    const empty = tiers.find((t) => t.folder && t.racks.length === 0);
    return empty || tiers[tiers.length - 1] || null;
  };

  for (const rackFolder of allRacks) {
    const owner = rackOwner(rackFolder);
    if (!owner) continue;
    const shelfId = owner.folder ? owner.folder.id : fridge.id;
    const placedRack = placeRackBoxes(fridge, rackFolder, buildDrawers(rackFolder), shelfId);
    const boxes = placedRack.boxes;
    const usedSamples = boxes.reduce((sum, box) => sum + occupiedCount(box), 0);
    const sampleCapacity = boxes.reduce((sum, box) => sum + boxCapacity(box), 0);
    owner.racks.push({
      id: rackFolder.id,
      name: folderName(rackFolder),
      folder: rackFolder,
      drawers: placedRack.drawers,
      drawerCount: placedRack.drawers.length,
      boxesPerDrawer: placedRack.drawers[0] ? placedRack.drawers[0].capacity : 0,
      capacity: placedRack.drawers.length * (placedRack.drawers[0] ? placedRack.drawers[0].capacity : 0),
      boxCount: boxes.length,
      usedSamples,
      sampleCapacity,
      usage: pct(usedSamples, sampleCapacity),
      color: folderColor(rackFolder.id),
    });
  }

  // Direct racks that are children but not marked displayType=rack still need a home.
  for (const rackFolder of directRacks) {
    if (rackIds.has(rackFolder.id)) continue;
    const owner = rackOwner(rackFolder);
    if (!owner) continue;
    const shelfId = owner.folder ? owner.folder.id : fridge.id;
    const placedRack = placeRackBoxes(fridge, rackFolder, buildDrawers(rackFolder), shelfId);
    const boxes = placedRack.boxes;
    owner.racks.push({
      id: rackFolder.id,
      name: folderName(rackFolder),
      folder: rackFolder,
      drawers: placedRack.drawers,
      drawerCount: placedRack.drawers.length,
      boxesPerDrawer: placedRack.drawers[0] ? placedRack.drawers[0].capacity : 0,
      capacity: placedRack.drawers.length * (placedRack.drawers[0] ? placedRack.drawers[0].capacity : 0),
      boxCount: boxes.length,
      usedSamples: boxes.reduce((s, b) => s + occupiedCount(b), 0),
      sampleCapacity: boxes.reduce((s, b) => s + boxCapacity(b), 0),
      usage: pct(boxes.reduce((s, b) => s + occupiedCount(b), 0), boxes.reduce((s, b) => s + boxCapacity(b), 0)),
      color: folderColor(rackFolder.id),
    });
  }

  // Tiers with direct boxes but no rack get a virtual rack.
  for (const tier of tiers) {
    if (!tier.folder) continue;
    const direct = boxesInFolder(tier.folder.id, false);
    if (direct.length && !tier.racks.length) {
      const drawers = [{ index: 0, col: 0, row: 0, label: '1-1', boxes: [], capacity: Math.max(direct.length, 4) }];
      direct.forEach((box) => drawers[0].boxes.push(box));
      tier.racks.push({
        id: `virtual:${tier.folder.id}`,
        name: t('本层容器'),
        folder: tier.folder,
        drawers,
        drawerCount: 1,
        boxesPerDrawer: drawers[0].capacity,
        capacity: drawers[0].capacity,
        boxCount: direct.length,
        usedSamples: direct.reduce((s, b) => s + occupiedCount(b), 0),
        sampleCapacity: direct.reduce((s, b) => s + boxCapacity(b), 0),
        usage: pct(direct.reduce((s, b) => s + occupiedCount(b), 0), direct.reduce((s, b) => s + boxCapacity(b), 0)),
        color: folderColor(tier.folder.id),
      });
    }
  }

  const placed = new Set();
  tiers.forEach((tier) => tier.racks.forEach((rack) => rack.drawers.forEach((d) => d.boxes.forEach((b) => placed.add(b.id)))));
  const unmapped = boxesOfSubtree(fridge.id).filter((box) => !placed.has(box.id));
  return { tiers, unmapped };
}

function slotCountFor(fridge, index) {
  const list = Array.isArray(fridge.h80DrawerSlots) ? fridge.h80DrawerSlots : [];
  const explicit = Number(list[index]);
  if (Number.isFinite(explicit) && explicit > 0) return clamp(explicit, 1, 40);
  return clamp(Number(fridge.h80SlotCount) || 10, 1, 40);
}

const STRUCTURAL_DISPLAY_TYPES = new Set(['fridge', 'zone', 'tier', 'drawer', 'shelf', 'rack']);

// `FridgeStructureMapper.isStructural()`: a structural folder never becomes a rack.
function isStructuralFolder(folder, fridgeId) {
  if (!folder || folder.id === fridgeId) return true;
  if (STRUCTURAL_DISPLAY_TYPES.has(folder.displayType)) return true;
  let parent = folder.parentId || null;
  const seen = new Set();
  while (parent && parent !== fridgeId && !seen.has(parent)) {
    seen.add(parent);
    const ancestor = state.folderMap[parent];
    if (!ancestor) break;
    if (STRUCTURAL_DISPLAY_TYPES.has(ancestor.displayType)) return true;
    parent = ancestor.parentId || null;
  }
  return false;
}

/**
 * H80 (卧式) mapping, mirroring `FridgeStructureMapper.mapH80()`.
 *
 * A rack is named by the folder whose `h80DrawerPosition` explicitly points at this
 * fridge and drawer. A container is placed only when its stored `h80Position`
 * belongs to this fridge and agrees with the mapped drawer; anything else is
 * retried inside the mapped (or stored) drawer and otherwise reported as
 * 未定位容器 — it is never pushed into an unrelated rack just because that rack
 * still has a free slot.
 */
function mapH80(fridge) {
  const children = childrenOf(fridge.id);
  const count = clamp(Number(fridge.h80Drawers) || children.length || 6, 1, 20);
  const descendants = new Set(allDescendantFolders(fridge.id, true).map((folder) => folder.id));

  const mapped = new Map();
  for (const folder of state.folders) {
    const pos = folder.h80DrawerPosition;
    if (!pos || typeof pos !== 'object') continue;
    if (!descendants.has(folder.id)) continue;
    if (pos.fridgeId !== fridge.id) continue;
    const index = Number(pos.drawerIndex);
    if (!Number.isInteger(index) || index < 0 || index >= count) continue;
    // A stored `h80DrawerPosition` is itself the mapping. `displayType: drawer`
    // is the desktop's normal marker for an H80 drawer folder, so it must not be
    // filtered out as a structural folder (fridge/zone/tier/shelf still are).
    if (folder.id === fridge.id || ['fridge', 'zone', 'tier', 'shelf'].includes(folder.displayType)) continue;
    if (!mapped.has(index)) mapped.set(index, folder);
  }

  const racks = [];
  for (let i = 0; i < count; i += 1) {
    const folder = mapped.get(i) || null;
    const slots = Array.from({ length: slotCountFor(fridge, i) }, () => null);
    racks.push({
      index: i,
      id: folder ? folder.id : `slot-drawer-${i}`,
      name: folder ? folderName(folder) : t('架 {0}', i + 1),
      folder,
      slots,
      slotCount: slots.length,
      usedSlots: 0,
      color: folderColor(folder ? folder.id : fridge.id),
      mapped: Boolean(folder),
    });
  }

  const mappedDrawerOf = (folderId) => {
    let current = folderId || null;
    const seen = new Set();
    while (current && current !== fridge.id && !seen.has(current)) {
      seen.add(current);
      for (const [index, folder] of mapped) if (folder.id === current) return index;
      const folder = state.folderMap[current];
      if (!folder) break;
      current = folder.parentId || null;
    }
    return null;
  };

  const boxes = boxesOfSubtree(fridge.id);
  const placed = new Set();
  const pending = [];

  for (const box of boxes) {
    const pos = box.h80Position && typeof box.h80Position === 'object' ? box.h80Position : null;
    const drawerIndex = pos ? Number(pos.drawerIndex) : NaN;
    const slotIndex = pos ? Number(pos.slotIndex) : NaN;
    const valid = Number.isInteger(drawerIndex) && Number.isInteger(slotIndex) && slotIndex >= 0;
    const index = valid && pos.fridgeId === fridge.id && drawerIndex >= 0 && drawerIndex < count
      ? drawerIndex : null;
    const mappedIndex = mappedDrawerOf(box.folderId);
    const rack = index != null ? racks[index] : null;
    if (rack && slotIndex < rack.slots.length && rack.slots[slotIndex] === null
      && (mappedIndex == null || mappedIndex === index)) {
      rack.slots[slotIndex] = box;
      placed.add(box.id);
      continue;
    }
    pending.push({ box, target: mappedIndex != null ? mappedIndex : index });
  }

  const unmapped = [];
  for (const { box, target } of pending) {
    const rack = target != null && target >= 0 && target < count ? racks[target] : null;
    const free = rack ? rack.slots.indexOf(null) : -1;
    if (free < 0) { unmapped.push(box); continue; }
    rack.slots[free] = box;
    placed.add(box.id);
  }

  racks.forEach((rack) => {
    rack.usedSlots = rack.slots.filter(Boolean).length;
    rack.usage = pct(rack.usedSlots, rack.slotCount);
    rack.boxes = rack.slots.filter(Boolean);
    rack.usedSamples = rack.boxes.reduce((sum, box) => sum + occupiedCount(box), 0);
    rack.sampleCapacity = rack.boxes.reduce((sum, box) => sum + boxCapacity(box), 0);
  });

  unmapped.push(...boxes.filter((box) => !placed.has(box.id) && !unmapped.includes(box)));
  return { racks, unmapped };
}

function mapLn2(fridge) {
  const children = childrenOf(fridge.id);
  let rackFolders = children.filter((folder) => folder.displayType === 'rack');
  if (!rackFolders.length) rackFolders = children.slice();
  const racks = rackFolders.map((folder, index) => {
    const slots = Array.from({
      length: clamp(Number(folder.ln2SlotCount) || Number(fridge.ln2SlotCount) || 6, 1, 40),
    }, () => null);
    return {
      index,
      id: folder.id,
      name: folderName(folder),
      folder,
      slots,
      slotCount: slots.length,
      usedSlots: 0,
      usage: 0,
      color: folderColor(folder.id),
      mapped: true,
    };
  });
  if (!racks.length) {
    racks.push({
      index: 0, id: `ln2-${fridge.id}`, name: t('冻存架'), folder: null,
      slots: Array.from({ length: clamp(Number(fridge.ln2SlotCount) || 6, 1, 40) }, () => null),
      slotCount: clamp(Number(fridge.ln2SlotCount) || 6, 1, 40), usedSlots: 0, usage: 0,
      color: folderColor(fridge.id), mapped: false,
    });
  }

  const rackIds = new Set(racks.filter((rack) => rack.folder).map((rack) => rack.id));
  const subtreeBoxes = boxesOfSubtree(fridge.id);
  const known = new Set(subtreeBoxes.map((box) => box.id));
  // Legacy repair, mirroring `FridgeStructureMapper.mapLn2()`: a container whose
  // folder was moved out of the tank subtree is still found by its stored
  // `ln2Position`, as long as that position names a rack of THIS tank.
  const legacy = Object.values(state.boxes)
    .filter((box) => !box.isPlaceholder && !known.has(box.id))
    .filter((box) => {
      const pos = box.ln2Position;
      return Boolean(pos && pos.fridgeId === fridge.id && rackIds.has(pos.rackId));
    })
    .sort((a, b) => String(a.id).localeCompare(String(b.id)));
  const boxes = subtreeBoxes.concat(legacy);
  const placed = new Set();
  const put = (rack, slot, box) => {
    if (!rack || !Number.isInteger(slot) || slot < 0 || slot >= rack.slots.length || rack.slots[slot]) return false;
    rack.slots[slot] = box;
    placed.add(box.id);
    return true;
  };
  const rackOf = (folderId) => {
    let current = folderId || null;
    const seen = new Set();
    while (current && seen.add(current)) {
      if (current !== fridge.id && rackIds.has(current)) return current;
      if (current === fridge.id) break;
      const folder = state.folderMap[current];
      if (!folder) break;
      current = folder.parentId || null;
    }
    return null;
  };

  const pending = [];
  for (const box of boxes) {
    const pos = box.ln2Position && typeof box.ln2Position === 'object' ? box.ln2Position : null;
    const rack = pos && pos.fridgeId === fridge.id && rackIds.has(pos.rackId)
      ? racks.find((row) => row.id === pos.rackId) : null;
    if (rack && put(rack, Number(pos.slotIndex), box)) continue;
    pending.push({ box, target: rack ? rack.id : null });
  }
  for (const { box, target } of pending) {
    if (placed.has(box.id)) continue;
    // Only two things may own a slot here, and this is exactly what desktop
    // `buildLn2FridgeStructure()` accepts: a stored `ln2Position` that names an
    // existing rack of THIS tank (`preferredRackId = position.rackId`), or a
    // folder that really sits inside one of this tank's rack subtrees
    // (`getLn2RackAncestor()`). Desktop only falls back to "the first rack with a
    // free slot" for its CANDIDATE containers, and `getLn2OrderedBoxIds()` builds
    // that candidate list from rack subtrees only — a container that is neither
    // positioned nor inside a rack never reaches that fallback. The previous
    // `: racks` branch did reach it, which is what pushed containers the desktop
    // shows as unmapped into an arbitrary rack (提).
    const ownerId = target || rackOf(box.folderId);
    if (!ownerId) continue;
    // A container that owns a rack never spills into another rack: when that rack
    // is full it stays 未定位 instead of jumping into a rack that still has room.
    const rack = racks.find((row) => row.id === ownerId) || null;
    const free = rack ? rack.slots.indexOf(null) : -1;
    if (free >= 0) put(rack, free, box);
  }
  racks.forEach((rack) => {
    rack.usedSlots = rack.slots.filter(Boolean).length;
    rack.usage = pct(rack.usedSlots, rack.slotCount);
    rack.boxes = rack.slots.filter(Boolean);
    rack.usedSamples = rack.boxes.reduce((sum, box) => sum + occupiedCount(box), 0);
    rack.sampleCapacity = rack.boxes.reduce((sum, box) => sum + boxCapacity(box), 0);
  });

  const unmapped = boxes.filter((box) => !placed.has(box.id));
  return { racks, unmapped };
}

// 桌面端 getFridgeFolderRole() 的移动端等价物：显示类型优先，缺省时按父链深度推断。
// 低温层识别（tier/drawer/shelf/auto/无 displayType）与"legacy 直挂层"都依赖它。
function fridgeFolderRole(folder) {
  if (!folder) return null;
  const ex = folder.displayType;
  if (ex === 'fridge') return 'fridge';
  if (!ex && specOf(folder)) return 'fridge';
  if (ex === 'zone') return 'zone';
  if (ex === 'tier' || ex === 'drawer' || ex === 'shelf') return 'tier';
  if (ex === 'rack') return 'rack';
  let depth = 1;
  let cur = folder.parentId || null;
  const seen = new Set();
  while (cur && state.folderMap[cur] && !seen.has(cur)) {
    seen.add(cur);
    const ancestor = state.folderMap[cur];
    const type = ancestor.displayType;
    if (type === 'zone') return depth === 1 ? 'tier' : 'deep';
    if (type === 'fridge' || (!type && specOf(ancestor))) return depth === 1 ? 'tier' : 'deep';
    if (type === 'tier' || type === 'drawer' || type === 'shelf' || type === 'rack') return 'deep';
    cur = ancestor.parentId || null;
    depth += 1;
  }
  return null;
}

// 温区配置归一化，口径与桌面 normalizeLowtempZoneConfigs() 一致：
//   * 未写 tierCount 时用冰箱的 tierCount，再退到 4（移动端原来退到 0，
//     配置里多出来的空层整段消失，看起来就是"层级错乱"）；
//   * splitLayers 由 split 布尔值展开，并夹在 1..tierCount；
//   * 所有温区的层数合计不超过 12。
function normalizedZones(fridge) {
  const raw = Array.isArray(fridge.fridgeZones) ? fridge.fridgeZones : [];
  const fallbackTemp = fridgeTemperature(fridge);
  const fallbackCount = clamp(Number(fridge.tierCount) || 4, 1, 12);
  const zones = [];
  let remainingTiers = 12;
  raw.slice(0, 12).forEach((item, index) => {
    if (remainingTiers <= 0) return;
    if (!item || typeof item !== 'object') return;
    const id = String(item.id || `zone-${index + 1}`).trim() || `zone-${index + 1}`;
    const name = String(item.name || `温区 ${index + 1}`).trim() || `温区 ${index + 1}`;
    const temperature = Number.isFinite(Number(item.temperature)) ? Number(item.temperature) : fallbackTemp;
    const tierCount = Math.max(1, Math.min(remainingTiers, Number(item.tierCount) || fallbackCount));
    const splitRaw = Array.isArray(item.splitLayers)
      ? item.splitLayers.map(Number).filter((n) => Number.isInteger(n) && n >= 1 && n <= tierCount)
      : ((item.split === true || item.split === 'true')
        ? Array.from({ length: tierCount }, (_, i) => i + 1)
        : []);
    zones.push({
      id,
      name,
      temperature,
      tierCount,
      splitLayers: [...new Set(splitRaw)].sort((a, b) => a - b),
    });
    remainingTiers -= tierCount;
  });
  const usedIds = new Set();
  const deduped = zones.map((zone, index) => {
    let id = zone.id;
    if (usedIds.has(id)) id = `${id}-${index + 1}`;
    usedIds.add(id);
    return { ...zone, id };
  });
  if (deduped.length) return deduped.slice(0, 12);
  return [{
    id: 'zone-main', name: '冷冻区', temperature: fallbackTemp,
    tierCount: fallbackCount, splitLayers: [],
  }];
}

// 层文件夹的排序口径同桌面 sortLowtempLayerFolderIds()：sortOrder 优先，再 tierIndex。
function sortLowtempLayerFolders(list) {
  return list.slice().sort((a, b) => {
    const oa = Number(a.sortOrder);
    const ob = Number(b.sortOrder);
    const sa = Number.isFinite(oa) ? oa : Number.MAX_SAFE_INTEGER;
    const sb = Number.isFinite(ob) ? ob : Number.MAX_SAFE_INTEGER;
    if (sa !== sb) return sa - sb;
    return siblingSort(a, b);
  });
}

// 一个温区文件夹下的直接层文件夹，口径同桌面 getLowtempDirectLayerFolderIds()：
// 接受 auto / 无 displayType / tier / drawer / shelf / 角色为 tier 的文件夹。
function lowtempLayerFolders(folder) {
  if (!folder) return [];
  return sortLowtempLayerFolders(childrenOf(folder.id).filter((item) => {
    if (!item) return false;
    const type = item.displayType;
    if (['fridge', 'zone', 'rack'].includes(type)) return false;
    return type === 'auto' || !type
      || ['tier', 'drawer', 'shelf'].includes(type)
      || fridgeFolderRole(item) === 'tier';
  }));
}

function mapLowtemp(fridge) {
  const configs = normalizedZones(fridge);
  const configById = new Map(configs.map((zone) => [String(zone.id), zone]));
  const configOrder = new Map(configs.map((zone, index) => [String(zone.id), index]));
  const directChildren = childrenOf(fridge.id).filter((folder) => folder && !folder._noAccess && !folder._placeholder);

  // ---- 1) 温区记录：实体温区文件夹优先，再补"只有配置、没有文件夹"的温区。
  // 移动端原来按数组下标去配文件夹（zoneFolders[zoneIndex]），文件夹顺序和
  // 配置顺序一旦不同就会把温区 A 的层挂到温区 B 下 —— 这就是"层级错乱"的主因。
  const folderByZoneId = new Map();
  directChildren.forEach((folder) => {
    const isZone = folder.displayType === 'zone' || fridgeFolderRole(folder) === 'zone';
    if (!isZone) return;
    const zoneId = String(folder.fridgeZoneId || '').trim();
    if (!zoneId || folderByZoneId.has(zoneId)) return;
    folderByZoneId.set(zoneId, folder);
  });

  const zoneRecords = [];
  const mappedZoneIds = new Set();
  directChildren.forEach((folder) => {
    if (folder.displayType !== 'zone') return;
    const zoneId = String(folder.fridgeZoneId || '').trim();
    if (!zoneId || mappedZoneIds.has(zoneId)) return;
    const config = configById.get(zoneId) || {
      id: zoneId,
      name: folderName(folder),
      temperature: fridgeTemperature(fridge),
      tierCount: clamp(Number(fridge.tierCount) || 4, 1, 12),
      splitLayers: [],
    };
    mappedZoneIds.add(zoneId);
    zoneRecords.push({ config, folder });
  });
  configs.forEach((config) => {
    if (mappedZoneIds.has(String(config.id))) return;
    zoneRecords.push({ config, folder: folderByZoneId.get(String(config.id)) || null });
  });
  zoneRecords.sort((a, b) => {
    const oa = configOrder.has(String(a.config.id)) ? configOrder.get(String(a.config.id)) : 9999;
    const ob = configOrder.has(String(b.config.id)) ? configOrder.get(String(b.config.id)) : 9999;
    return oa - ob;
  });

  // ---- 2) legacy 直挂层：没有温区文件夹时，冰箱下直接挂的 tier 层。
  const legacyLayerFolders = directChildren.filter((folder) => (
    folder.displayType !== 'zone' && fridgeFolderRole(folder) === 'tier'
  ));
  const legacyAssigned = new Set();
  const legacyLayersFor = (config) => {
    const explicit = legacyLayerFolders.filter((folder) => String(folder.fridgeZoneId || '').trim() === String(config.id));
    const unassigned = legacyLayerFolders.filter((folder) => (
      !legacyAssigned.has(folder.id) && !String(folder.fridgeZoneId || '').trim()
    ));
    const chosen = explicit.length
      ? explicit
      : unassigned.slice(0, Math.max(0, Number(config.tierCount) || 0));
    chosen.forEach((folder) => legacyAssigned.add(folder.id));
    return sortLowtempLayerFolders(chosen);
  };

  const zones = zoneRecords.map(({ config, folder }) => {
    const layerFolders = folder ? lowtempLayerFolders(folder) : legacyLayersFor(config);
    // 层文件夹按 tierIndex 落到对应层号，缺号留空层 —— 与桌面
    // buildLowtempFridgeStructure() 的 visibleTierCount/layerByTier 完全一致。
    const configuredTierCount = Math.max(1, Math.min(12, Number(config.tierCount) || 4));
    const explicitTierMax = layerFolders.reduce((max, item) => {
      const tierIndex = Number(item.tierIndex);
      return Number.isInteger(tierIndex) && tierIndex > 0 ? Math.max(max, tierIndex) : max;
    }, 0);
    const visibleTiers = Math.min(12, Math.max(configuredTierCount, layerFolders.length, explicitTierMax));

    const folderByTier = new Map();
    layerFolders.forEach((item, index) => {
      const preferred = Number(item.tierIndex);
      let tier = Number.isInteger(preferred) && preferred >= 1 && preferred <= visibleTiers
        ? preferred
        : index + 1;
      if (folderByTier.has(tier)) {
        const free = Array.from({ length: visibleTiers }, (_, i) => i + 1).find((n) => !folderByTier.has(n));
        if (free) tier = free;
      }
      folderByTier.set(tier, item);
    });

    const layerIdByTier = new Map();
    for (let tier = 1; tier <= visibleTiers; tier += 1) {
      const layerFolder = folderByTier.get(tier) || null;
      layerIdByTier.set(tier, layerFolder
        ? String(layerFolder.id)
        : `${fridge.id}::${config.id}::tier-${tier}`);
    }
    const currentLayerIds = new Set(layerIdByTier.values());
    const isCurrentPosition = (position) => Boolean(position)
      && typeof position === 'object'
      && String(position.fridgeId || '') === String(fridge.id)
      && currentLayerIds.has(String(position.layerId || ''));

    // 虚拟层的兜底：没有位置、且直接放在温区/冰箱文件夹里的容器仍要能看见
    // （桌面 fallbackVirtualLayer 的语义）。
    const fallbackVirtualTier = Array.from({ length: visibleTiers }, (_, i) => i + 1)
      .find((tier) => !folderByTier.has(tier)) || 0;
    const fallbackFolderId = folder ? folder.id : fridge.id;

    const layers = [];
    for (let tier = 1; tier <= visibleTiers; tier += 1) {
      const layerFolder = folderByTier.get(tier) || null;
      const layerId = layerIdByTier.get(tier);
      const trays = config.splitLayers.includes(tier) ? 2 : 1;
      const collected = [];
      const collectedIds = new Set();
      const add = (box) => {
        if (!box || box.isPlaceholder || collectedIds.has(box.id)) return;
        collectedIds.add(box.id);
        collected.push(box);
      };

      if (layerFolder) {
        // 文件夹子树里的容器：位置指向本冰箱的另一层时，以位置为准，不重复计入
        boxesInFolder(layerFolder.id, true).forEach((box) => {
          const position = box.lowtempPosition;
          if (!position || typeof position !== 'object') { add(box); return; }
          if (String(position.fridgeId || '') !== String(fridge.id)) { add(box); return; }
          if (!isCurrentPosition(position)) { add(box); return; }
          if (String(position.layerId || '') === layerId) add(box);
        });
        // 位置直接指向本层、但容器文件夹已经搬走的，也要归位（上一轮已验收的行为）
        Object.values(state.boxes).forEach((box) => {
          if (!box || box.isPlaceholder) return;
          const position = box.lowtempPosition;
          if (!position || typeof position !== 'object') return;
          if (String(position.fridgeId || '') !== String(fridge.id)) return;
          if (String(position.zoneId || '') !== String(config.id)) return;
          if (String(position.layerId || '') !== layerId) return;
          add(box);
        });
      } else {
        // 虚拟层：只认持久化位置
        Object.values(state.boxes).forEach((box) => {
          if (!box || box.isPlaceholder) return;
          const position = box.lowtempPosition;
          if (!position || typeof position !== 'object') return;
          if (String(position.fridgeId || '') !== String(fridge.id)) return;
          if (String(position.zoneId || '') !== String(config.id)) return;
          if (String(position.layerId || '') !== layerId) return;
          add(box);
        });
        if (tier === fallbackVirtualTier) {
          Object.values(state.boxes).forEach((box) => {
            if (!box || box.isPlaceholder) return;
            if (String(box.folderId || '') !== String(fallbackFolderId)) return;
            if (isCurrentPosition(box.lowtempPosition)) return;
            add(box);
          });
        }
      }

      const ordered = collected.slice().sort((a, b) => {
        const ao = Number(a.lowtempPosition && a.lowtempPosition.order);
        const bo = Number(b.lowtempPosition && b.lowtempPosition.order);
        if (Number.isFinite(ao) && Number.isFinite(bo) && ao !== bo) return ao - bo;
        return siblingSort(a, b);
      });

      const drawers = Array.from({ length: trays }, (_, drawerIndex) => ({
        index: drawerIndex,
        name: trays === 1 ? t('抽屉') : (drawerIndex === 0 ? t('左侧抽屉') : t('右侧抽屉')),
        boxes: [],
      }));
      const pending = [];
      ordered.forEach((box) => {
        const position = box.lowtempPosition;
        const stored = position && typeof position === 'object'
          && String(position.fridgeId || '') === String(fridge.id)
          && String(position.zoneId || '') === String(config.id)
          && String(position.layerId || '') === layerId
          && Number.isInteger(Number(position.drawerIndex))
          && Number(position.drawerIndex) >= 0
          && Number(position.drawerIndex) < trays
          ? Number(position.drawerIndex)
          : -1;
        if (stored >= 0) drawers[stored].boxes.push(box);
        else pending.push(box);
      });
      // 没有有效 drawerIndex 的容器依次铺到各抽屉（桌面 pending[i % drawerCount]）
      pending.forEach((box, index) => drawers[index % trays].boxes.push(box));
      drawers.forEach((drawer) => {
        drawer.boxes.sort((a, b) => {
          const ao = Number(a.lowtempPosition && a.lowtempPosition.order);
          const bo = Number(b.lowtempPosition && b.lowtempPosition.order);
          if (Number.isFinite(ao) && Number.isFinite(bo) && ao !== bo) return ao - bo;
          return siblingSort(a, b);
        });
      });

      layers.push({
        index: layers.length,
        no: tier,
        name: layerFolder ? folderName(layerFolder) : t('第 {0} 层', tier),
        folder: layerFolder,
        placeholder: !layerFolder,
        trays,
        drawers,
        boxCount: ordered.length,
        usedSamples: ordered.reduce((sum, box) => sum + occupiedCount(box), 0),
        sampleCapacity: ordered.reduce((sum, box) => sum + boxCapacity(box), 0),
      });
    }

    const allBoxes = layers.flatMap((layer) => layer.drawers.flatMap((drawer) => drawer.boxes));
    return {
      id: config.id,
      name: config.name ? displayTranslation(config.name) : (folder ? folderName(folder) : t('温区')),
      folder,
      temperature: config.temperature,
      layers,
      boxCount: allBoxes.length,
      usedSamples: allBoxes.reduce((sum, box) => sum + occupiedCount(box), 0),
      sampleCapacity: allBoxes.reduce((sum, box) => sum + boxCapacity(box), 0),
      color: temperatureColor(config.temperature),
    };
  });

  const placed = new Set();
  zones.forEach((zone) => zone.layers.forEach((layer) => layer.drawers.forEach((drawer) => {
    drawer.boxes.forEach((box) => placed.add(box.id));
  })));
  const unmapped = boxesOfSubtree(fridge.id).filter((box) => !placed.has(box.id));
  return { zones, unmapped };
}

export function temperatureColor(temp) {
  const value = Number(temp);
  if (!Number.isFinite(value)) return '#6b8cae';
  if (value <= -40) return '#4c6a9c';
  if (value < 0) return '#6b8cae';
  if (value === 0) return '#0f7b6b';
  return '#59a14f';
}

// ---------------------------------------------------------------- search ----
export function localSearch(query) {
  const q = textOf(query).toLowerCase();
  if (!q) return [];
  const results = [];
  for (const box of Object.values(state.boxes)) {
    if (box.isPlaceholder) continue;
    for (const [pos, record] of Object.entries(box.vials || {})) {
      if (isEmptyCell(record)) continue;
      if (!boxSearchText(box, record, pos).includes(q)) continue;
      results.push({
        boxId: box.id,
        boxName: textOf(box.name || box.nameZh || box.id),
        folderId: box.folderId,
        folderName: folderPathOf(box.folderId).map((folder) => folder.name || folder.id).join(' / '),
        pos,
        displayPos: displayPos(pos, box.rowLabels, box.colLabels),
        name: textOf(record.name),
        nameEn: textOf(record.nameEn),
        type: textOf(record.type),
        hasAttachments: attachmentsCount(record) > 0,
      });
    }
  }
  // Complete match first, then prefix, then substring — the same ordering the
  // Android SearchViewModel applies to its Room results.
  const rank = (item) => {
    const name = item.name.toLowerCase();
    if (name === q) return 0;
    if (name.startsWith(q)) return 1;
    if (name.includes(q)) return 2;
    if (String(item.boxName || '').toLowerCase().includes(q)) return 3;
    if (String(item.folderName || '').toLowerCase().includes(q)) return 4;
    return 5;
  };
  results.sort((a, b) => {
    const diff = rank(a) - rank(b);
    if (diff) return diff;
    const boxDiff = a.boxName.localeCompare(b.boxName, 'zh-CN');
    if (boxDiff) return boxDiff;
    return comparePos(a.pos, b.pos);
  });
  return results.slice(0, 200);
}

// ------------------------------------------------------------------ misc ----
export function displayPosition(pos, box) {
  return displayPos(pos, box && box.rowLabels, box && box.colLabels);
}

export function positionsOf(box) {
  const rows = Number(box && box.rows) || 0;
  const cols = Number(box && box.cols) || 0;
  const out = [];
  for (let r = 1; r <= rows; r += 1) {
    for (let c = 1; c <= cols; c += 1) out.push(`${r}-${c}`);
  }
  return out;
}

export function boxOccupancy(box) {
  const used = occupiedCount(box);
  const capacity = boxCapacity(box);
  return { used, capacity, free: Math.max(0, capacity - used), pct: pct(used, capacity) };
}

export function sampleRecord(box, pos) {
  return (box && box.vials && box.vials[pos]) || null;
}

export function recordSummary(record) {
  if (!record || isEmptyCell(record)) return '';
  const name = textOf(record.name);
  const type = typeLabel(record.type);
  const p = textOf(record.p);
  return [name || '（无名）', p].filter(Boolean).join(' · ') || type;
}

export function cloneForEdit(record) {
  return record ? deepClone(record) : {};
}

export function displayFolderMeta(folder) {
  const spec = specOf(folder);
  if (!spec) return '';
  return `${SPECS[spec].short} · ${fridgeTemperature(folder)}°C`;
}

export { SPECS, folderColor as fridgeColor };
