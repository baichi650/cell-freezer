// Home: fridge workspace, folder view, drawer wiring and sync status.

import {
  boxName, childrenOf, folderName, folderPathOf, folderPathText,
  fridgeForFolder, fridgePreviewForFolder, isEffectivelyPrivate, isInventoryReadOnly, listFridges, mapFridge, state,
} from '../model.js';
import { navigate, parseRoute, pushViewState, replaceViewState } from '../router.js';
import { retryPendingLogs, refreshBox, updateBoxPosition } from '../write.js';
import { $, esc, icon, relativeTime } from '../util.js';
import { boxCapacity, occupiedCount } from '../vial.js';
import {
  alertDialog, emptyState, occBarHtml, occupancyColor, openSheet, setBusy, spinnerRow, toast,
} from '../ui.js';
import {
  renderFridgeBody, boxCardHtml,
} from '../views/fridge.js';
import { bindFridgeDial, renderFridgeDial } from '../views/fridge-dial.js';
import { bindFridgeSwipe } from '../views/fridge-swipe.js';
import { renderSidebar } from '../views/tree.js';
import {
  openCreateBox, openCreateFolder, openCreateRack, openFridgeSwitcher, openManageBox, openManageFolder,
  openNodeActions,
} from './manage.js';

import { htmlText, t } from "../i18n.js";

const view = {
  scope: 'all',
  query: '',
  selectedFolderId: null,
  rackByFridge: {},
  drawerByRack: {},
  locateOnRender: false,
  pendingScroll: null,
};

// 轮盘 / 滑动的手势销毁函数。每次 renderHome 重建 DOM 前先执行，避免重复绑定和
// 监听泄漏（轮盘由 bindFridgeDial 返回 dispose；滑动由 bindFridgeSwipe 返回）。
let switchDisposers = [];

export function disposeHomeSwitchers() {
  for (const dispose of switchDisposers) {
    try { dispose(); } catch { /* 单个手势清理失败不应阻断重渲染 */ }
  }
  switchDisposers = [];
}

// 当前的刻度索引。state.currentFridgeId 是唯一权威来源，这里只做换算。
function fridgeIndex(models, currentId) {
  const index = models.findIndex((item) => item.id === currentId);
  return index < 0 ? 0 : index;
}

// 切换渲染的冰箱：轮盘和滑动共用同一个入口。
function selectFridgeByIndex(ctx, models, index) {
  const target = models[clampInt(index, 0, models.length - 1)];
  if (target) selectFridge(ctx, target.id);
}

function selectFridge(ctx, id) {
  if (id === state.currentFridgeId) return;
  state.currentFridgeId = id;
  if (parseRoute().folderId) {
    clearRackSelection();
    navigate('/home', { replace: true });
  } else {
    ctx.render();
  }
}

function clampInt(value, lo, hi) {
  const n = Math.round(Number(value) || 0);
  return Math.min(hi, Math.max(lo, n));
}

export function selectedFolderId() {
  return view.selectedFolderId;
}

export function selectFolder(folderId) {
  view.selectedFolderId = folderId;
}

export function openTreeFolder(folderId, options = {}) {
  const route = parseRoute();
  const replacePreview = Boolean(fridgeForFolder(route.folderId));
  const leavingRack = replaceViewState('rack');
  clearRackSelection();
  view.locateOnRender = true;
  navigate(folderId ? `/home?folder=${encodeURIComponent(folderId)}` : '/home', {
    replace: replacePreview || leavingRack,
    ...options,
  });
}

export function clearFolderSelection() {
  view.selectedFolderId = null;
}

// 架详情不是独立路由（仍在 #/home 上），所以离开冰箱页时必须显式清掉，
// 否则点底部「冰箱」标签会一直停在上一层架子详情里。
export function clearRackSelection() {
  view.rackByFridge = {};
}

export function setScope(scope) {
  view.scope = scope || 'all';
}

function syncDot() {
  const pending = state.pendingLogCount || 0;
  const failed = state.offline ? state.connectionWarning : Boolean(state.lastErrorAt && (!state.lastSyncAt || state.lastErrorAt > state.lastSyncAt));
  if (!pending && !failed) return '';
  const level = pending ? 'pending' : 'failed';
  const label = pending ? t("有 {0} 个待上报操作", pending) : t("同步失败");
  return `<button class="sync-dot ${level}" type="button" data-sync aria-label="${esc(label)}" title="${esc(label)}"><i></i></button>`;
}

function fridgeAppbarHtml(model) {
  if (!model) {
    return `<div class="appbar-title"><h1>Freezer</h1><p>${state.refreshing ? t("正在同步…") : t("没有可显示的冰箱")}</p></div>`;
  }
  return `
    <button class="fridge-topbar-main" type="button" data-fridge-switch aria-label="${htmlText("切换冰箱")}">
      <span class="fridge-icon">${icon(model.spec === 'ln2' ? 'flask' : 'snow')}</span>
      <span class="fridge-topbar-text">
        <span class="fridge-topbar-name">${esc(model.name)}${icon('chevronDown')}</span>
        <span class="fridge-topbar-sub">${esc(model.specLabel)} · ${model.temperature}°C · ${model.boxCount} ${htmlText("容器")}</span>
      </span>
    </button>
    <div class="fridge-topbar-right">
      ${syncDot()}
      <div class="fridge-usage"><b>${model.usedSamples}</b><span>/${model.sampleCapacity}</span><small>${htmlText("样本")}</small></div>
    </div>
    <div class="fridge-topbar-bar"><i style="width:${model.usage}%;background:${occupancyColor(model.usage)}"></i></div>`;
}

function folderAppbarHtml(folderId) {
  const folder = state.folderMap[folderId];
  return `
    <button class="icon-btn" type="button" data-folder-exit aria-label="${htmlText("返回冰箱")}">${icon('arrowLeft')}</button>
    <div class="appbar-title">
      <h1>${esc(folder ? folderName(folder) : t("位置"))}</h1>
      <p>${esc(folder && folder.parentId ? folderPathText(folder.parentId, ' / ') : t("根目录"))}</p>
    </div>
    <div class="appbar-actions">
      <button class="icon-btn" type="button" data-open-drawer aria-label="${htmlText("打开文件树")}">${icon('list')}</button>
    </div>`;
}

function folderBreadcrumb(folderId) {
  const path = folderPathOf(folderId);
  return `
    <div class="crumb-row">
      <button class="back-crumb" type="button" data-crumb-root>${icon('layers')}${htmlText("根目录")}</button>
      ${path.map((folder, index) => `
        <span class="crumb-sep">${icon('chevronRight')}</span>
        <button class="back-crumb ${index === path.length - 1 ? 'current' : ''}" type="button" data-crumb="${esc(folder.id)}">${esc(folderName(folder))}</button>
      `).join('')}
    </div>`;
}

function folderViewHtml(folderId) {
  const folder = state.folderMap[folderId];
  if (!folder) return emptyState(t("位置不存在"), t("它可能已被删除，或当前账号没有读取权限。"));
  const subfolders = childrenOf(folderId).filter((item) => {
    const priv = isEffectivelyPrivate(item.id, 'folder');
    if (view.scope === 'public' && priv) return false;
    if (view.scope === 'private' && !priv) return false;
    return true;
  });
  const boxes = Object.values(state.boxes)
    .filter((box) => box.folderId === folderId && !box.isPlaceholder)
    .sort((a, b) => (Number(a.sortOrder) || 0) - (Number(b.sortOrder) || 0));
  const used = boxes.reduce((sum, box) => sum + occupiedCount(box), 0);
  const capacity = boxes.reduce((sum, box) => sum + boxCapacity(box), 0);

  return `
    ${folderBreadcrumb(folderId)}
    <section class="card card-pad" style="margin-top:10px">
      <div style="display:flex;align-items:center;gap:10px">
        <span class="tree-folder-icon" style="color:var(--accent);width:38px;height:38px">${icon('folder')}</span>
        <div style="min-width:0;flex:1">
          <h2 style="font-size:19px;font-weight:800;letter-spacing:-.01em">${esc(folderName(folder))}</h2>
          <p class="muted small">${subfolders.length} ${htmlText("个子文件夹 ·")} ${boxes.length} ${htmlText("个容器 ·")} ${used}/${capacity} ${htmlText("样本")}</p>
        </div>
        ${isInventoryReadOnly() ? '' : `<button class="icon-btn bordered" type="button" data-folder-new-box="${esc(folderId)}" aria-label="${htmlText("新建容器")}">${icon('plus')}</button>
        <button class="icon-btn bordered" type="button" data-folder-new-folder="${esc(folderId)}" aria-label="${htmlText("新建文件夹")}">${icon('folder')}</button>`}
      </div>
      <div style="margin-top:12px">${occBarHtml(used, capacity)}</div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("子文件夹")}</div>
      ${subfolders.length ? `<div class="group-card">${subfolders.map((item) => `
        <button class="row tappable" type="button" data-subfolder="${esc(item.id)}">
          <span class="tree-folder-icon" style="color:${isEffectivelyPrivate(item.id) ? 'var(--warning)' : 'var(--accent)'}">${icon(isEffectivelyPrivate(item.id) ? 'lock' : 'folder')}</span>
          <span class="row-main">
            <span class="row-title">${esc(folderName(item))}</span>
            <span class="row-sub">${item.totalBoxes || 0} ${htmlText("个容器 ·")} ${item.totalSamples || 0} ${htmlText("样本")}</span>
          </span>
          ${icon('chevronRight', 'row-chevron')}
        </button>`).join('')}</div>` : `<div class="card"><div class="center-note">${htmlText("这个位置下没有子文件夹")}</div></div>`}
    </section>

    <section class="group">
      <div class="group-title">${htmlText("本层容器")}</div>
      ${boxes.length ? boxes.map((box) => boxCardHtml(box, { path: '' })).join('')
    : `<div class="card"><div class="empty"><strong>${htmlText("这个位置还没有容器")}</strong><p>${htmlText("容器请在网页端创建，手机端只做查看与放入。")}</p></div></div>`}
    </section>`;
}

function emptyHomeHtml() {
  const recent = (state.preferences.recentBoxIds || []).map((id) => state.boxes[id]).filter(Boolean).slice(0, 6);
  return `
    <div class="card card-pad" style="text-align:center;padding:34px 20px">
      <img class="boot-mark" style="margin:0 auto 14px" src="./icons/icon-192.png" alt="" width="56" height="56" />
      <h2 style="font-size:19px;font-weight:800">${htmlText("没有可显示的冰箱")}</h2>
      <p class="muted small" style="margin-top:6px;line-height:1.4">${htmlText("服务端还没有配置冰箱结构。先在桌面端创建文件夹，并设置 fridgeSpec 与层级，再同步到手机。")}</p>
      <div style="display:flex;gap:8px;justify-content:center;margin-top:18px">
        <button class="btn btn-primary" type="button" data-open-drawer>${icon('list')}${htmlText("打开文件树")}</button>
        <button class="btn btn-quiet" type="button" data-refresh>${icon('refresh')}${htmlText("同步")}</button>
      </div>
    </div>
    ${recent.length ? `<section class="group"><div class="group-title">${htmlText("最近打开")}</div>${recent.map((box) => boxCardHtml(box, { path: folderPathText(box.folderId) })).join('')}</section>` : ''}`;
}


function readSourcePosition(handle, kind) {
  const fridgeId = handle.dataset.sourceFridge || '';
  const rackId = handle.dataset.sourceRack || '';
  const drawerIndex = Number(handle.dataset.sourceDrawer);
  const slotIndex = Number(handle.dataset.sourceSlot);
  if (!fridgeId || !Number.isInteger(slotIndex) || slotIndex < 0) return null;
  if (kind === 'h80') {
    if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
    return { fridgeId, drawerIndex, slotIndex };
  }
  if (!rackId) return null;
  if (kind === 'ln2') return { fridgeId, rackId, slotIndex };
  if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
  return {
    fridgeId,
    rackId,
    drawerId: handle.dataset.sourceDrawerId || '',
    drawerIndex,
    slotIndex,
  };
}

function readDropPosition(slot, kind) {
  const fridgeId = slot.dataset.fridgeId || '';
  const rackId = slot.dataset.rackId || '';
  const drawerIndex = Number(slot.dataset.drawerIndex);
  const slotIndex = Number(slot.dataset.drawerSlot ?? slot.dataset.slotIndex);
  if (!fridgeId || !Number.isInteger(slotIndex) || slotIndex < 0) return null;
  if (kind === 'h80') {
    if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
    return { fridgeId, drawerIndex, slotIndex };
  }
  if (!rackId) return null;
  if (kind === 'ln2') return { fridgeId, rackId, slotIndex };
  if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return null;
  return {
    fridgeId,
    rackId,
    drawerId: slot.dataset.shelfId || '',
    drawerIndex,
    slotIndex,
  };
}

function openMoveSaving(detail) {
  const overlay = document.createElement('div');
  overlay.className = 'move-saving';
  overlay.setAttribute('role', 'dialog');
  overlay.setAttribute('aria-modal', 'true');
  overlay.setAttribute('aria-live', 'assertive');
  overlay.innerHTML = `
    <div class="move-saving-backdrop"></div>
    <div class="move-saving-card">
      <span class="move-saving-spinner" aria-hidden="true"></span>
      <div class="move-saving-text">
        <b data-move-saving-title>正在保存位置…</b>
        <span data-move-saving-detail></span>
      </div>
    </div>`;
  overlay.querySelector('[data-move-saving-detail]').textContent = detail;
  document.body.appendChild(overlay);
  return {
    set(title, nextDetail) {
      const titleEl = overlay.querySelector('[data-move-saving-title]');
      const detailEl = overlay.querySelector('[data-move-saving-detail]');
      if (title && titleEl) titleEl.textContent = title;
      if (nextDetail && detailEl) detailEl.textContent = nextDetail;
    },
    close() { overlay.remove(); },
  };
}

/**
 * One pointer layer for the whole fridge page:
 *  - long-press an empty rendered slot to create a container in that exact slot;
 *  - long-press an occupied container to drag it onto another slot. Dropping on
 *    an occupied slot swaps the two positions, so a full drawer can be sorted.
 */
function bindSlotGestures(root, ctx) {
  let pressTimer = 0;
  let drag = null;
  let ghost = null;
  let activeSlot = null;
  let suppressClickUntil = 0;
  let lastCreateAt = 0;
  let cancelTimer = 0;
  let ghostState = null;

  const haptic = (pattern) => {
    try { navigator.vibrate?.(pattern); } catch { /* unsupported */ }
  };

  const clearPress = () => {
    if (pressTimer) clearTimeout(pressTimer);
    pressTimer = 0;
  };

  const clearDrop = () => {
    if (activeSlot) {
      activeSlot.classList.remove('drag-over');
      delete activeSlot.dataset.dragHint;
    }
    activeSlot = null;
    if (ghostState) ghostState.textContent = '拖到格位后松手';
  };

  const finishDrag = () => {
    clearPress();
    if (cancelTimer) clearTimeout(cancelTimer);
    cancelTimer = 0;
    clearDrop();
    if (ghost) ghost.remove();
    ghost = null;
    ghostState = null;
    const current = drag;
    drag = null;
    if (current) {
      current.handle.classList.remove('dragging');
      current.sourceSlot?.classList.remove('drag-source');
      root.classList.remove('drawer-dragging');
      try { current.handle.releasePointerCapture(current.pointerId); } catch { /* already released */ }
    }
  };

  const createAt = (slot) => {
    if (Date.now() - lastCreateAt < 700) return;
    lastCreateAt = Date.now();
    const kind = slot.dataset.slotCreate;
    const folderId = slot.dataset.createFolder;
    const fridgeId = slot.dataset.createFridge || '';
    const rackId = slot.dataset.createRack || '';
    const drawerIndex = Number(slot.dataset.createDrawer);
    const slotIndex = Number(slot.dataset.createSlot);
    if (!folderId || !Number.isInteger(slotIndex) || slotIndex < 0) return;
    if (kind === 'h80') {
      if (!Number.isInteger(drawerIndex) || drawerIndex < 0) return;
      openCreateBox(folderId, ctx, { h80Position: { fridgeId, drawerIndex, slotIndex } });
      return;
    }
    if (kind === 'ln2') {
      openCreateBox(folderId, ctx, { ln2Position: { fridgeId, rackId, slotIndex } });
      return;
    }
    openCreateBox(folderId, ctx, {
      rackPosition: {
        fridgeId,
        rackId,
        drawerId: slot.dataset.createDrawerId || folderId,
        drawerIndex,
        slotIndex,
      },
    });
  };

  const moveGhost = (event) => {
    if (!ghost) return;
    ghost.style.left = `${event.clientX}px`;
    ghost.style.top = `${event.clientY}px`;
    const slot = document.elementFromPoint(event.clientX, event.clientY)?.closest('[data-drop-slot]');
    if (slot === activeSlot) return;
    clearDrop();
    if (!slot) return;
    const occupiedBy = slot.querySelector('[data-box-drag]')?.dataset.boxDrag;
    if (drag && occupiedBy === drag.boxId) return;
    activeSlot = slot;
    const occupied = Boolean(slot.dataset.slotOccupied);
    slot.dataset.dragHint = occupied ? '松手交换' : '松手移动';
    slot.classList.add('drag-over');
    if (ghostState) ghostState.textContent = occupied ? '松手交换位置' : '松手移动到这里';
  };

  root.querySelectorAll('[data-slot-create]').forEach((slot) => {
    let ready = false;
    slot.addEventListener('pointerdown', (event) => {
      if (event.pointerType === 'mouse' && event.button !== 0) return;
      if (isInventoryReadOnly()) return;
      const startX = event.clientX;
      const startY = event.clientY;
      ready = false;
      clearPress();
      pressTimer = setTimeout(() => {
        pressTimer = 0;
        ready = true;
        slot.classList.add('press-ready');
      }, 480);
      const cancel = (moveEvent) => {
        if (Math.abs(moveEvent.clientX - startX) > 10 || Math.abs(moveEvent.clientY - startY) > 10) {
          ready = false;
          slot.classList.remove('press-ready');
          clearPress();
        }
      };
      const release = () => {
        clearPress();
        slot.removeEventListener('pointermove', cancel);
        slot.classList.remove('press-ready');
        // Opening the sheet inside the timer would put it under the finger, and
        // the synthetic click from touchend would land on the backdrop and close
        // it again. Commit on release instead.
        if (!ready) return;
        ready = false;
        suppressClickUntil = Date.now() + 700;
        // Wait out the synthetic click that follows touchend; otherwise it lands
        // on the freshly opened backdrop and immediately closes the sheet.
        setTimeout(() => createAt(slot), 90);
      };
      slot.addEventListener('pointermove', cancel, { passive: true });
      slot.addEventListener('pointerup', release, { once: true });
      slot.addEventListener('pointercancel', () => {
        ready = false;
        slot.classList.remove('press-ready');
        release();
      }, { once: true });
    });
    // Android's native long-press menu arrives at roughly the same time as the
    // timer; consume it and let the pointerup above open the creation sheet.
    slot.addEventListener('contextmenu', (event) => {
      event.preventDefault();
      event.stopPropagation();
      ready = true;
      slot.classList.add('press-ready');
    });
    slot.addEventListener('keydown', (event) => {
      if (event.key !== 'Enter' && event.key !== ' ') return;
      event.preventDefault();
      createAt(slot);
    });
  });

  root.querySelectorAll('[data-box-drag]').forEach((handle) => {
    const card = handle.matches('[data-box]') ? handle : handle.querySelector('[data-box]');
    if (!card) return;
    handle.addEventListener('click', (event) => {
      if (Date.now() < suppressClickUntil) {
        event.preventDefault();
        event.stopPropagation();
      }
    }, true);
    handle.addEventListener('contextmenu', (event) => {
      // Long press on a rendered container belongs to dragging. Opening the
      // rename/move sheet here would cancel the drag before it starts.
      event.preventDefault();
      event.stopPropagation();
    }, true);
    handle.addEventListener('pointerdown', (event) => {
      if (event.pointerType === 'mouse' && event.button !== 0) return;
      if (isInventoryReadOnly() || card.dataset.locked) return;
      const kind = handle.dataset.kind || 'm80';
      const boxId = handle.dataset.boxDrag;
      const box = state.boxes[boxId];
      if (!box) return;
      const from = readSourcePosition(handle, kind);
      const startX = event.clientX;
      const startY = event.clientY;
      const pointerId = event.pointerId;
      clearPress();
      pressTimer = setTimeout(() => {
        pressTimer = 0;
        const sourceSlot = handle.closest('[data-drop-slot]');
        drag = { handle, pointerId, boxId, kind, from, sourceSlot, boxName: boxName(box) };
        suppressClickUntil = Date.now() + 900;
        handle.classList.add('dragging');
        sourceSlot?.classList.add('drag-source');
        root.classList.add('drawer-dragging');
        haptic(10);
        try { handle.setPointerCapture(pointerId); } catch { /* ignore */ }
        ghost = document.createElement('div');
        ghost.className = 'drawer-drag-ghost';
        ghost.innerHTML = `<b>${esc(boxName(box))}</b><span class="drag-ghost-state">拖动中…</span>`;
        ghostState = ghost.querySelector('.drag-ghost-state');
        document.body.appendChild(ghost);
        moveGhost({ clientX: startX, clientY: startY });
      }, 420);
      const cancelStart = (moveEvent) => {
        if (drag) return;
        if (Math.abs(moveEvent.clientX - startX) > 8 || Math.abs(moveEvent.clientY - startY) > 8) clearPress();
      };
      handle.addEventListener('pointermove', cancelStart, { passive: true });
      handle.addEventListener('pointerup', () => {
        handle.removeEventListener('pointermove', cancelStart);
        if (!drag) clearPress();
      }, { once: true });
    });

    handle.addEventListener('pointermove', (event) => {
      if (!drag || drag.handle !== handle) return;
      event.preventDefault();
      moveGhost(event);
    }, { passive: false });

    const endDrag = async (event) => {
      if (!drag || drag.handle !== handle) return;
      // Do not re-run hit-testing with pointerup coordinates: some WebViews
      // report (0,0) for touch pointerup, which would drop the highlighted slot.
      const target = activeSlot;
      const { boxId, kind, from } = drag;
      const swapBoxId = target?.dataset.slotOccupied
        ? (target.querySelector('[data-box-drag]')?.dataset.boxDrag || '')
        : '';
      finishDrag();
      suppressClickUntil = Date.now() + 900;
      if (!target) {
        toast(t('未移动：请拖到格位后松手'), 'info', 1800);
        return;
      }
      if (swapBoxId && swapBoxId === boxId) {
        toast(t('位置未改变'), 'info', 1400);
        return;
      }
      const position = readDropPosition(target, kind);
      if (!position) return;
      const rawIndex = Number(target.dataset.drawerSlot ?? target.dataset.slotIndex);
      const slotLabel = Number.isInteger(rawIndex) ? String(rawIndex + 1).padStart(2, '0') : '';
      const otherBox = swapBoxId ? state.boxes[swapBoxId] : null;
      const detail = swapBoxId && otherBox
        ? `与「${boxName(otherBox)}」交换位置`
        : `移到格位 ${slotLabel}`;
      const saving = openMoveSaving(detail);
      const startedAt = Date.now();
      const settle = async () => {
        const wait = Math.max(0, 420 - (Date.now() - startedAt));
        if (wait) await new Promise((resolve) => setTimeout(resolve, wait));
        saving.close();
      };
      try {
        const result = await updateBoxPosition(boxId, kind, position, { from, swapBoxId });
        if (!result.ok) {
          haptic(30);
          await settle();
          toast(result.message || t('移动位置失败'), 'error', 3000);
          return;
        }
        haptic(18);
        target.classList.add('drop-committed');
        saving.set('已保存，正在刷新…', detail);
        toast(swapBoxId ? t('位置已交换') : t('位置已更新'), 'success', 1800);
        await new Promise((resolve) => setTimeout(resolve, 240));
        await ctx.refresh();
        await settle();
      } catch (error) {
        await settle();
        haptic(30);
        toast(error.message || t('移动位置失败'), 'error', 3000);
      }
    };
    handle.addEventListener('pointerup', endDrag);
    // Touch fallback: Android WebView can fire pointercancel as soon as it
    // decides the gesture is a scroll. The non-passive touchmove below keeps
    // the drag alive by preventing that scroll, and touchend commits the drop.
    handle.addEventListener('touchmove', (event) => {
      if (!drag || drag.handle !== handle) return;
      event.preventDefault();
      const touch = event.touches && event.touches[0];
      if (touch) moveGhost({ clientX: touch.clientX, clientY: touch.clientY });
    }, { passive: false });
    handle.addEventListener('touchend', () => {
      if (drag && drag.handle === handle) endDrag();
    }, { passive: false });
    handle.addEventListener('touchcancel', () => {
      if (drag && drag.handle === handle) endDrag();
    }, { passive: false });
    handle.addEventListener('pointercancel', (event) => {
      suppressClickUntil = Date.now() + 900;
      if (event.pointerType === 'touch' && drag && drag.handle === handle) {
        // Give the touch fallback a chance to finish at the drop point; only
        // abandon the drag when no touchend arrives.
        if (cancelTimer) clearTimeout(cancelTimer);
        cancelTimer = setTimeout(() => {
          cancelTimer = 0;
          if (drag && drag.handle === handle) finishDrag();
        }, 1500);
        return;
      }
      finishDrag();
    });
    // Losing pointer capture may simply mean the WebView handed the gesture to
    // the touch path; touchend/touchcancel above is the authoritative end.
  });
}

function fridgeBodyHtml(model, target = {}) {
  const rackId = view.rackByFridge[model.id] || target.rackId || '';
  return renderFridgeBody(model, {
    tierId: target.tierId,
    rackId,
    drawerIndex: view.drawerByRack[`${model.id}:${rackId}`] ?? target.drawerIndex ?? 0,
  });
}

export function renderHome(ctx, route, locate = false) {
  // 重新渲染前先解绑上一轮的轮盘/滑动监听（DOM 会被整体替换）
  disposeHomeSwitchers();
  const selectedFolderId = route.folderId && state.folderMap[route.folderId] ? route.folderId : null;
  const previewFridge = fridgeForFolder(selectedFolderId);
  view.selectedFolderId = previewFridge ? null : selectedFolderId;
  if (previewFridge) state.currentFridgeId = previewFridge.id;
  const fridgeFolders = listFridges();
  const models = fridgeFolders.map((folder) => mapFridge(folder));
  const model = models.find((item) => item.id === state.currentFridgeId) || models[0] || null;
  if (model) state.currentFridgeId = model.id;
  const fridge = model ? model.folder : null;
  const target = previewFridge && model?.id === previewFridge.id ? fridgePreviewForFolder(model, selectedFolderId) : {};
  if (view.locateOnRender && target.rackId) delete view.drawerByRack[`${model.id}:${target.rackId}`];

  const appbar = $('#appbar');
  appbar.className = `appbar ${view.selectedFolderId ? '' : 'fridge-topbar'}`;
  appbar.innerHTML = view.selectedFolderId
    ? folderAppbarHtml(view.selectedFolderId)
    : fridgeAppbarHtml(model);
  const viewEl = $('#view');
  viewEl.classList.remove('no-scroll');

  if (view.selectedFolderId) {
    viewEl.innerHTML = `<div class="view-inner">${folderViewHtml(view.selectedFolderId)}</div>`;
  } else if (!fridge || !model) {
    viewEl.innerHTML = `<div class="view-inner">${emptyHomeHtml()}</div>`;
  } else {
    // 顶部冰箱标签（.fridge-switch / .fridge-tick）已删除：改用左右滑动 + 底部调频轮盘。
    // 轮盘放在 view-inner 末尾（网格之后），固定定位到导航栏上方由 CSS 负责；
    // has-dial 让 CSS 给内容多留出轮盘占的高度（只有 1 台冰箱时轮盘不渲染，也就不加）。
    const dialHtml = renderFridgeDial(models, model.id);
    viewEl.innerHTML = `<div class="view-inner${dialHtml ? ' has-dial' : ''}">
      <div class="fridge-section" data-swipe="fridge">${fridgeBodyHtml(model, target)}</div>
      ${dialHtml}
    </div>`;
  }

  if (locate || view.locateOnRender) {
    const tier = viewEl.querySelector('[data-preview-tier]');
    viewEl.scrollTop = tier ? viewEl.scrollTop + tier.getBoundingClientRect().top - viewEl.getBoundingClientRect().top : 0;
    view.locateOnRender = false;
  }

  renderSidebar($('#sidebar'), {
    query: view.query,
    scope: view.scope,
    selectedFolderId,
    onSelectFolder: openTreeFolder,
    // 与 app.js 的侧栏同一约定：选文件夹保持抽屉，开容器要收起抽屉
    onOpenBox: (id) => {
      if (window.innerWidth < 1024) ctx.closeDrawer();
      ctx.openBox(id);
    },
    onCreateFolder: () => openCreateFolder(selectedFolderId, ctx),
    onCreateBox: (folderId) => openCreateBox(folderId, ctx),
    onManageFolder: (id) => openNodeActions('folder', id, ctx),
    onManageBox: (id) => openNodeActions('box', id, ctx),
    onLongPressFolder: (id) => openNodeActions('folder', id, ctx),
    onLongPressBox: (id) => openNodeActions('box', id, ctx),
    onScopeChange: (scope) => {
      view.scope = scope;
      ctx.render();
    },
    onClose: () => ctx.closeDrawer(),
  });

  bind(ctx, models, model, target);

  // Returning from a container restores the previous render position instead of
  // jumping to the top of the fridge page.
  if (view.pendingScroll) {
    const pending = view.pendingScroll;
    view.pendingScroll = null;
    if (pending.hash === window.location.hash) {
      requestAnimationFrame(() => {
        const el = $('#view');
        if (el) el.scrollTop = pending.top;
      });
    }
  }
}

function bind(ctx, models, model, target) {
  const viewEl = $('#view');
  const fridge = model ? model.folder : null;
  $('#appbar [data-open-drawer]')?.addEventListener('click', () => ctx.openDrawer());
  $('#appbar [data-refresh]')?.addEventListener('click', () => ctx.refresh());
  $('#appbar [data-sync]')?.addEventListener('click', () => openSyncSheet(ctx));
  $('#appbar [data-open-drawer]')?.addEventListener('click', () => ctx.openDrawer());
  $('#appbar [data-folder-exit]')?.addEventListener('click', () => ctx.back());
  document.querySelectorAll('[data-open-drawer]').forEach((button) => {
    if (!button.closest('#appbar')) button.addEventListener('click', () => ctx.openDrawer());
  });
  document.querySelectorAll('[data-refresh]').forEach((button) => {
    if (!button.closest('#appbar')) button.addEventListener('click', () => ctx.refresh());
  });

  if (fridge) {
    // 顶栏的"切换冰箱"按钮保留（无障碍/桌面端还有入口），标签胶囊已删除
    $('#appbar [data-fridge-switch]')?.addEventListener('click', () => {
      openFridgeSwitcher(models, model.id, (id) => selectFridge(ctx, id));
    });
    // 调频轮盘：拖动跨过半格立刻切换渲染的冰箱（与原生一致，不等松手）
    const dialRoot = viewEl.querySelector('[data-dial]');
    if (dialRoot) {
      switchDisposers.push(bindFridgeDial(dialRoot, {
        onSelect: (index) => selectFridgeByIndex(ctx, models, index),
      }));
    }
    const current = viewEl.querySelector('[data-swipe="fridge"]');
    if (current && models.length > 1) {
      const index = fridgeIndex(models, model.id);
      switchDisposers.push(bindFridgeSwipe(viewEl.parentElement, viewEl, current, {
        pageFor: (direction) => {
          const adjacent = models[index - direction]; // 左滑 = 下一台，端点不循环。
          return adjacent ? { id: adjacent.id, html: fridgeBodyHtml(adjacent) } : null;
        },
        select: (id) => {
          if (parseRoute().name !== 'home' || view.selectedFolderId) return;
          viewEl.scrollTop = 0;
          selectFridge(ctx, id);
        },
      }));
    }
    viewEl.querySelectorAll('[data-rack]').forEach((button) => {
      button.addEventListener('click', () => {
        const alreadyOpen = Boolean(view.rackByFridge[fridge.id]);
        if (!alreadyOpen) pushViewState('rack');
        view.rackByFridge[fridge.id] = button.dataset.rack;
        ctx.render();
      });
    });
    viewEl.querySelectorAll('[data-back-rack]')?.forEach((button) => {
      button.addEventListener('click', () => ctx.back());
    });
    viewEl.querySelectorAll('[data-drawer]').forEach((button) => {
      button.addEventListener('click', () => {
        const rackId = view.rackByFridge[fridge.id] || target.rackId;
        view.drawerByRack[`${fridge.id}:${rackId}`] = Number(button.dataset.drawer) || 0;
        ctx.render();
      });
    });
    viewEl.querySelectorAll('[data-rack-create]').forEach((button) => {
      button.addEventListener('click', () => openCreateRack(model, ctx, button.dataset.rackCreate));
    });
    bindSlotGestures(viewEl, ctx);
  }

  viewEl.querySelectorAll('[data-box]').forEach((button) => {
    button.addEventListener('click', (event) => {
      if (button.dataset.locked) {
        event.preventDefault();
        toast(t("该容器无权访问"), 'error');
        return;
      }
      view.pendingScroll = { top: viewEl.scrollTop, hash: window.location.hash };
      ctx.openBox(button.dataset.box);
    });
    // Long-press on a rendered box is reserved for drawer dragging. Opening
    // the rename/move sheet from this gesture would cancel the drag and is
    // intentionally not bound here; the tree/list still exposes node actions.
  });

  viewEl.querySelector('[data-crumb-root]')?.addEventListener('click', () => {
    openTreeFolder(null);
  });
  viewEl.querySelectorAll('[data-crumb]').forEach((button) => {
    button.addEventListener('click', () => openTreeFolder(button.dataset.crumb));
  });
  viewEl.querySelectorAll('[data-subfolder]').forEach((button) => {
    button.addEventListener('click', () => openTreeFolder(button.dataset.subfolder));
  });
  viewEl.querySelectorAll('[data-folder-new-box]').forEach((button) => {
    button.addEventListener('click', () => openCreateBox(button.dataset.folderNewBox, ctx));
  });
  viewEl.querySelectorAll('[data-folder-new-folder]').forEach((button) => {
    button.addEventListener('click', () => openCreateFolder(button.dataset.folderNewFolder, ctx));
  });
}

function openSyncSheet(ctx) {
  const pending = state.pendingLogCount || 0;
  const sheet = openSheet({
    title: t("同步状态"),
    body: `
      <div class="kv-list">
        <div class="k">${htmlText("状态")}</div><div class="v ${state.offline ? 'danger-text' : pending ? 'warn-text' : 'success-text'}">${state.offline ? t("离线") : pending ? t("有 {0} 个待上报操作", pending) : t("已同步")}</div>
        <div class="k">${htmlText("最近成功同步")}</div><div class="v">${state.lastSyncAt ? esc(relativeTime(new Date(state.lastSyncAt).toISOString())) : t("无")}</div>
        <div class="k">${htmlText("待上报操作")}</div><div class="v">${pending} ${htmlText("条")}</div>
        <div class="k">${htmlText("最近失败")}</div><div class="v">${state.lastErrorAt ? esc(`${relativeTime(new Date(state.lastErrorAt).toISOString())}${state.lastError ? ` · ${state.lastError}` : ''}`) : t("无")}</div>
        <div class="k">${htmlText("容器版本")}</div><div class="v mono">rev ${state.manifestRevision}</div>
      </div>
      ${state.connectionWarning ? ('<div class="banner warn" style="margin-top:12px">' + htmlText("网络不可达，正在使用本机缓存。恢复网络后可继续写入。") + '</div>') : ''}`,
    foot: ('<button class="btn btn-quiet" type="button" data-close-sync>' + htmlText("关闭") + '</button><button class="btn btn-primary" type="button" data-retry-sync>' + htmlText("重试") + '</button>'),
  });
  sheet.foot.querySelector('[data-close-sync]').addEventListener('click', () => sheet.close());
  const retry = sheet.foot.querySelector('[data-retry-sync]');
  retry.addEventListener('click', async () => {
    setBusy(retry, true, t("重试中…"));
    try {
      if (!await ctx.refresh({ bootstrap: true, silent: true })) {
        toast(state.lastError || t("重试失败"), 'error');
        return;
      }
      const result = await retryPendingLogs();
      if (result.remaining) toast(t("仍有 {0} 条待上报", result.remaining), 'error');
      else toast(result.sent ? t("已补报 {0} 条日志", result.sent) : t("没有待上报日志"), 'success');
      sheet.close();
    } catch (error) {
      toast(error.message || t("重试失败"), 'error');
    } finally {
      setBusy(retry, false);
    }
  });
}

// Refresh the currently open box when the global poll fires.
export async function pollHome() {
  const fridge = listFridges()[0];
  if (!fridge) return;
  try {
    await refreshBoxSafe();
  } catch { /* global bootstrap poll will report */ }
}

async function refreshBoxSafe() {
  if (state.currentBoxId) await refreshBox(state.currentBoxId);
}

export { view as homeView };
