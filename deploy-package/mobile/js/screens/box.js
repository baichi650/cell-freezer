// Box detail: grid, zoom, position panel, sample view / edit / clear and the
// batch-put flow (serial, max 24 cells, never rolls back).

import {
  boxName, boxOccupancy, displayPosition, folderPathText, fridgeForFolder, fridgePreviewForFolder,
  getBox, isInventoryReadOnly, mapFridge, positionsOf,
  sampleRecord, state,
} from '../model.js';
import { isConnectionFailure } from '../api.js';
import { store } from '../store.js';
import { displayTranslation, translatedLabel } from '../translation.js';
import {
  batchPut, moveCell, openBox, refreshBox, saveCell,
} from '../write.js';
import {
  $, clamp, comparePos, deepClone, esc, icon, pct, textOf,
} from '../util.js';
import {
  FORM_SPEC, TYPE_ORDER, attachmentsCount, fieldValue, fieldsLostOnTypeChange,
  hasContent, isEmptyCell, mergeRecord, recordFacts, typeClass, typeLabel,
} from '../vial.js';
import {
  alertDialog, closeTopSheet, confirmDialog, emptyState, occBarHtml, occupancyColor, openSheet, setBusy,
  spinnerRow, toast,
} from '../ui.js';
import { mountGrid } from '../views/grid.js';
import { boxCardHtml } from '../views/fridge.js';
import { createDraftSaver } from '../write.js';

import { htmlText, t } from "../i18n.js";

const ZOOM_MIN = 100;
const DIAL_GAIN = 1.6;
const DIAL_MARKS = 11;
let disposeZoomDial = null;
let dialDragging = false;

const view = {
  boxId: '',
  zoom: 0, // 0 = auto maximum, resolved against the current viewport.
  maxZoom: ZOOM_MIN,
  selectedPos: '',
  focusPos: '',
  batchMode: false,
  batchSelected: new Set(),
  loading: false,
  loadError: null,
  loadAttempted: false,
  panelOpen: false,
  // Set when the container could not be refreshed but a usable cache exists.
  offlineNotice: '',
  gridHandle: null,
};

function isReadOnly() {
  return isInventoryReadOnly();
}

function resetFor(boxId) {
  view.boxId = boxId;
  // 0 = AUTO: the grid resolves "this box's maximum" on its first measure.
  view.zoom = 0;
  view.maxZoom = ZOOM_MIN;
  view.selectedPos = '';
  view.focusPos = '';
  view.batchMode = false;
  view.batchSelected.clear();
  view.loading = true;
  view.loadError = null;
  view.loadAttempted = false;
  view.offlineNotice = '';
}

function appbarHtml(box) {
  const stats = box && !box.isPlaceholder && !view.loadError ? boxOccupancy(box) : null;
  return `
    <button class="icon-btn" type="button" data-back aria-label="${htmlText("返回")}">${icon('arrowLeft')}</button>
    <div class="appbar-title">
      <h1>${esc(box ? boxName(box) : t("容器"))}</h1>
      <p>${box ? esc(`${folderPathText(box.folderId, ' › ')} · ${box.rows}×${box.cols}`) : t("正在读取…")}</p>
    </div>
    <div class="appbar-actions">
      ${stats?.capacity ? `<span class="box-occupancy" title="${htmlText("孔位占用")}" style="--occupancy-color:${occupancyColor(stats.pct)}">${stats.used}/${stats.capacity}</span>` : ''}
      ${box ? `<button class="icon-btn" type="button" data-panel aria-label="${htmlText("孔位列表")}">${icon('list')}</button>` : ''}
    </div>`;
}

function positionRowsHtml(box) {
  const positions = positionsOf(box);
  return positions.map((pos) => {
    const record = box.vials[pos] || null;
    const empty = isEmptyCell(record);
    const name = empty ? t("空位") : (textOf(record.name) || t("（无名）"));
    const type = empty ? '' : textOf(record.type);
    return `<button class="pos-row" type="button" data-pos-row="${esc(pos)}">
      <span class="pos-badge">${esc(displayPosition(pos, box))}</span>
      <span class="pos-main">
        <span class="pos-name" ${empty ? 'style="color:var(--ink-3);font-weight:500"' : ''}>${empty ? esc(name) : translatedLabel(name, record.nameEn)}</span>
        <span class="pos-sub">${empty ? t("点按放入样本") : htmlText(typeLabel(type))}</span>
      </span>
      ${empty ? '' : `<span class="chip type small ${typeClass(type)}">${htmlText(typeLabel(type))}</span>`}
      ${icon('chevronRight', 'row-chevron')}
    </button>`;
  }).join('');
}

function bodyHtml(box) {
  if (!box && state.connectionWarning) return `<div class="center-note">${htmlText('离线时只能查看缓存中的库存')}</div>`;
  if (view.loadError) {
    return `<div class="card"><div class="empty">
      <strong>${esc(view.loadError.title || t("容器不存在或无权访问"))}</strong>
      <p>${esc(view.loadError.message || t("它可能已被删除，或当前账号没有读取权限。"))}</p>
      <div style="margin-top:14px"><button class="btn btn-quiet" type="button" data-back>${htmlText("返回列表")}</button></div>
    </div></div>`;
  }
  if (!box) return spinnerRow(t("正在读取容器…"));
  if (box.isPlaceholder) {
    return `<div class="card"><div class="empty">
      <strong>${htmlText("无权访问「")}${esc(boxName(box))}」</strong>
      <p>${htmlText("这是服务端返回的占位容器。当前账号没有读取权限，或该容器已被删除。")}</p>
      <div style="margin-top:14px"><button class="btn btn-quiet" type="button" data-back>${htmlText("返回列表")}</button></div>
    </div></div>`;
  }
  if (!box.rows || !box.cols) {
    return `<div class="card"><div class="empty">
      <strong>${htmlText("容器结构缺失")}</strong><p>${htmlText("服务端未返回行列信息，无法进入网格。")}</p>
    </div></div>`;
  }
  const stats = boxOccupancy(box);
  const readOnly = isReadOnly();
  const bars = [];
  if (readOnly && !state.offline) bars.push(('<div class="banner info">' + htmlText("只读模式 · 写入入口已隐藏") + '</div>'));
  if (view.offlineNotice && !state.offline) {
    bars.push(`<div class="banner warn">${icon('alert')}<span>${esc(view.offlineNotice)}</span>
      <button class="btn btn-sm btn-quiet" type="button" data-retry>${htmlText("重试")}</button></div>`);
  }

  return `
    ${bars.join('')}
    <div class="box-toolbar">
      <span class="hint">${htmlText("点孔位查看样本")}</span>
      <span class="spacer"></span>
      ${readOnly ? '' : `<button class="btn btn-sm btn-quiet" type="button" data-locate-box>${htmlText("位置追踪")}</button>`}
      ${readOnly ? '' : `<button class="btn btn-sm ${view.batchMode ? 'btn-accent' : 'btn-quiet'}" type="button" data-batch-toggle>
        ${icon(view.batchMode ? 'x' : 'grid')}${view.batchMode ? t("退出多选") : t("多选放入")}
      </button>`}
    </div>
    <div class="box-layout">
      <div class="box-main">
        <div class="grid-card">
          <div class="grid-scroll" id="box-grid-scroll"></div>
          <div class="zoom-bar zoom-dial-bar">
            <div class="zoom-dial" id="box-zoom-dial" role="slider" tabindex="0"
              aria-label="${htmlText("缩放")}" aria-valuemin="100" aria-valuemax="${view.maxZoom}" aria-valuenow="${zoomLabel()}">
              <div class="zoom-dial-track" data-dial-track aria-hidden="true"></div>
              <span class="zoom-dial-pointer" aria-hidden="true"></span>
            </div>
            <b class="zoom-dial-value" data-zoom-label>${zoomLabel()}%</b>
          </div>
        </div>
        ${view.batchMode && !readOnly ? `<div class="banner info" style="margin-top:10px">
          <span>${htmlText("已选")} <b data-batch-count>${view.batchSelected.size}</b> ${htmlText("个空位（单批最多 24 格）")}</span>
          <span class="spacer"></span>
          <button class="btn btn-sm btn-quiet" type="button" data-batch-clear>${htmlText("清空")}</button>
          <button class="btn btn-sm btn-quiet" type="button" data-batch-locate>${htmlText("位置追踪")}</button>
          <button class="btn btn-sm btn-primary" type="button" data-batch-put ${view.batchSelected.size ? '' : 'disabled'}>${htmlText("放入")}</button>
        </div>` : ''}
      </div>
      <aside class="card pos-panel">
        <div class="card-head">
          <h2>${htmlText("孔位")}</h2>
          <span class="meta">${stats.used}/${stats.capacity} ${htmlText("· 空位")} ${stats.free}</span>
        </div>
        <div class="pos-list">${positionRowsHtml(box)}</div>
      </aside>
    </div>`;
}

export function renderBox(ctx, route) {
  const boxId = route.boxId;
  const sameBox = view.boxId === boxId;
  if (!sameBox) resetFor(boxId);
  state.currentBoxId = boxId;
  if (state.scopeCheckPending) {
    // The cached view may already be revoked. Show a neutral verification
    // state instead of old box details; writes are blocked by isInventoryReadOnly.
    disposeBoxLayout();
    $('#appbar').innerHTML = appbarHtml(getBox(boxId));
    const viewEl = $('#view');
    viewEl.classList.remove('no-scroll');
    viewEl.innerHTML = `<div class="view-inner"><div class="card"><div class="empty">
      <strong>${htmlText("正在核验访问权限…")}</strong>
      <p>${htmlText("账号的可见范围可能已变化；核验完成前不展示旧容器数据，也不能写入。")}</p>
      <div style="margin-top:14px"><button class="btn btn-quiet" type="button" data-scope-back>${htmlText("返回列表")}</button></div>
    </div></div></div>`;
    viewEl.querySelector('[data-scope-back]')?.addEventListener('click', () => ctx.goHome());
    return;
  }
  if (route.pos && route.pos !== view.focusPos) {
    view.focusPos = route.pos;
    view.selectedPos = route.pos;
  }
  const box = getBox(boxId);

  disposeBoxLayout();

  // A full re-render (a write, a poll hit, a batch toggle) replaces the whole
  // view, so the grid's scroll position is read BEFORE the DOM is thrown away and
  // handed back to the new mount. Without this the map jumped to the top-left
  // after every save.
  const previousScroller = document.getElementById('box-grid-scroll');
  const keepScroll = sameBox && previousScroller
    ? { left: previousScroller.scrollLeft, top: previousScroller.scrollTop }
    : null;

  $('#appbar').innerHTML = appbarHtml(box);
  const viewEl = $('#view');
  viewEl.classList.remove('no-scroll');
  viewEl.innerHTML = `<div class="view-inner">${bodyHtml(box)}</div>`;

  bind(ctx, box);

  if (box && box.rows && box.cols) {
    mountBoxGrid(ctx, box, { scroll: keepScroll });
    mountZoomDial();
    watchBoxLayout(ctx, box);
  }

  if (!state.offline && !view.loadAttempted && !view.loadError) {
    view.loadAttempted = true;
    loadBox(ctx, boxId);
  }
}

// ------------------------------------------------------------------ zoom -----
function zoomPercent() {
  return view.zoom || view.maxZoom;
}

function zoomLabel() {
  return String(Math.round(zoomPercent()));
}

function syncZoomUi() {
  const dial = $('#box-zoom-dial');
  if (!dial) return;
  const value = zoomPercent();
  const label = zoomLabel();
  const range = view.maxZoom - ZOOM_MIN;
  dial.style.setProperty('--dial-pos', String(range ? (value - ZOOM_MIN) / range * (DIAL_MARKS - 1) : 0));
  dial.setAttribute('aria-valuemax', String(Math.round(view.maxZoom)));
  dial.setAttribute('aria-valuenow', label);
  dial.setAttribute('aria-valuetext', `${label}%`);
  dial.setAttribute('aria-disabled', String(range <= 0));
  $('#view [data-zoom-label]').textContent = `${label}%`;
}

function recordZoom(value) {
  view.zoom = value;
  syncZoomUi();
}

/**
 * Height budget for the map.
 *
 * Measured, never hard-coded: the app bar, the toolbar, the zoom bar and the tab
 * bar all change with the safe-area insets, the system font size and the layout
 * mode, so every number here is a real element rect. The result is written as the
 * `--grid-h` CSS variable (per the brief) AND as an inline height, so the map
 * fills the space between the toolbar and the tab bar even before the CSS patch
 * lands - the patch only has to stop `max-height`/`min-height` from capping it.
 */
function applyGridHeight(scroller) {
  if (!scroller) return 0;
  // This screen budgets its own space above the floating navigation bar.
  const inner = scroller.closest('.view-inner');
  if (inner) {
    inner.style.paddingBottom = '0px';
    inner.style.paddingTop = '6px';
  }
  const card = scroller.closest('.grid-card') || scroller.parentElement;
  const bar = card ? card.querySelector('.zoom-bar') : null;
  const viewportH = window.innerHeight || document.documentElement.clientHeight || 640;
  const cardRect = card ? card.getBoundingClientRect() : { top: 0, bottom: 0 };
  const barH = bar ? bar.getBoundingClientRect().height : 0;
  const cardStyle = card ? getComputedStyle(card) : null;
  const cardPad = cardStyle
    ? (parseFloat(cardStyle.paddingTop) || 0) + (parseFloat(cardStyle.paddingBottom) || 0)
    : 0;

  // The tab bar floats over the content at the bottom on phones (and sits at the
  // TOP as a pill on desktop, where it must not take height from the map).
  let bottom = viewportH;
  const tabbar = document.getElementById('tabbar');
  if (tabbar) {
    const rect = tabbar.getBoundingClientRect();
    if (rect.height > 0 && rect.top > viewportH / 2) bottom = Math.min(bottom, rect.top - 8);
  }

  // Both rects are viewport-relative, so the difference is invariant to how far
  // `#view` is scrolled - no feedback loop between this measurement and the
  // layout it produces.
  const gap = 8;
  // Floor shrinks with the window: a 844x390 landscape phone has ~150px of honest
  // space left between the toolbar and the tab bar, and clamping to 200 there put
  // the zoom dial behind the navigation bar (a 320x568 is worse).
  const minH = Math.max(140, Math.round(viewportH * 0.3));
  // A short landscape phone can leave very little; the cap keeps the map from
  // pushing the zoom dial off-screen in a tall desktop window.
  const cap = Math.max(minH, Math.round(viewportH * 0.86));
  const available = bottom - cardRect.top - barH - cardPad - gap;
  const height = Math.max(minH, Math.min(cap, Math.round(available)));
  scroller.style.setProperty('--grid-h', `${height}px`);
  scroller.style.height = `${height}px`;
  scroller.style.minHeight = '0';
  scroller.style.maxHeight = 'none';

  return height;
}

function mountBoxGrid(ctx, box, { scroll } = {}) {
  const scroller = $('#box-grid-scroll');
  if (!scroller) return;
  view.gridHandle?.destroy();
  applyGridHeight(scroller);

  view.gridHandle = mountGrid(scroller, box, {
    zoomPercent: view.zoom,
    focusPos: view.focusPos,
    selectedPos: view.selectedPos,
    batchPositions: view.batchMode ? view.batchSelected : null,
    canZoom: () => !dialDragging,
    onCell: (pos) => handleCell(pos, ctx, box),
    onZoom: recordZoom,
  });
  if (!view.gridHandle) return;
  view.maxZoom = view.gridHandle.maxPercent;
  if (view.zoom > view.maxZoom) view.zoom = view.maxZoom;
  scroller.scrollLeft = scroll?.left ?? (scroller.scrollWidth - scroller.clientWidth) / 2;
  scroller.scrollTop = scroll?.top ?? (scroller.scrollHeight - scroller.clientHeight) / 2;
  syncZoomUi();
}

// The scale slides under a fixed needle. Its marks are visual guides only.
function mountZoomDial() {
  const dial = $('#box-zoom-dial');
  if (!dial) return;
  const track = dial.querySelector('[data-dial-track]');
  const marks = view.maxZoom > ZOOM_MIN ? DIAL_MARKS : 1;
  for (let index = 0; index < marks; index += 1) {
    const tick = document.createElement('span');
    tick.style.setProperty('--i', String(index));
    track.append(tick);
  }

  let drag = null;
  let frame = 0;
  const draw = () => {
    frame = 0;
    const handle = view.gridHandle;
    if (drag && handle && drag.value !== zoomPercent()) recordZoom(handle.setZoom(drag.value));
  };

  const onDown = (event) => {
    if (drag || event.isPrimary === false || event.button !== 0 || view.maxZoom <= ZOOM_MIN || view.gridHandle?.isPinching()) return;
    drag = { id: event.pointerId, x: event.clientX, value: zoomPercent(), width: Math.max(1, dial.clientWidth) };
    dialDragging = true;
    dial.classList.add('dragging');
    dial.setPointerCapture(event.pointerId);
    dial.focus({ preventScroll: true });
    event.preventDefault();
  };
  const updateDrag = (x) => {
    drag.value = clamp(drag.value - (x - drag.x) / drag.width * (view.maxZoom - ZOOM_MIN) * DIAL_GAIN, ZOOM_MIN, view.maxZoom);
    drag.x = x;
  };
  const onMove = (event) => {
    if (event.pointerId !== drag?.id) return;
    updateDrag(event.clientX);
    if (!frame) frame = requestAnimationFrame(draw);
  };
  const endDrag = (event) => {
    if (!drag || (event && event.pointerId !== drag.id)) return;
    cancelAnimationFrame(frame);
    frame = 0;
    if (event?.type === 'pointerup') {
      updateDrag(event.clientX);
      draw();
    }
    const { id } = drag;
    drag = null;
    dialDragging = false;
    dial.classList.remove('dragging');
    if (dial.hasPointerCapture(id)) dial.releasePointerCapture(id);
  };
  const onKeyDown = (event) => {
    const handle = view.gridHandle;
    if (drag || !handle || handle.isPinching() || view.maxZoom <= ZOOM_MIN) return;
    let next = zoomPercent();
    if (event.key === 'ArrowLeft' || event.key === 'ArrowDown') next -= 1;
    else if (event.key === 'ArrowRight' || event.key === 'ArrowUp') next += 1;
    else if (event.key === 'Home') next = ZOOM_MIN;
    else if (event.key === 'End') next = view.maxZoom;
    else return;
    event.preventDefault();
    recordZoom(handle.setZoom(next));
  };

  dial.addEventListener('pointerdown', onDown);
  dial.addEventListener('pointermove', onMove);
  dial.addEventListener('pointerup', endDrag);
  dial.addEventListener('pointercancel', endDrag);
  dial.addEventListener('lostpointercapture', endDrag);
  dial.addEventListener('keydown', onKeyDown);
  disposeZoomDial = () => {
    endDrag();
    dial.removeEventListener('pointerdown', onDown);
    dial.removeEventListener('pointermove', onMove);
    dial.removeEventListener('pointerup', endDrag);
    dial.removeEventListener('pointercancel', endDrag);
    dial.removeEventListener('lostpointercapture', endDrag);
    dial.removeEventListener('keydown', onKeyDown);
    track.replaceChildren();
  };
}

export function disposeBoxLayout() {
  disposeZoomDial?.();
  disposeZoomDial = null;
  view.gridHandle?.destroy();
  view.gridHandle = null;
  unwatchBoxLayout();
}

// --------------------------------------------------------- layout watching ---
// The height budget is re-measured when the viewport changes (rotation, split
// screen, the drawer opening). One ResizeObserver, disconnected on every render.

let layoutWatch = null;

function unwatchBoxLayout() {
  if (!layoutWatch) return;
  try { layoutWatch.off(); } catch { /* ignore */ }
  layoutWatch = null;
}

function watchBoxLayout(ctx, box) {
  unwatchBoxLayout();
  let queued = 0;
  const mounted = $('#box-grid-scroll');
  let width = mounted?.clientWidth;
  const relayout = () => {
    // A ResizeObserver callback can fire from the layout this very function
    // triggers; coalescing on a frame and bailing out when the height is unchanged
    // keeps that from becoming a loop.
    if (queued) return;
    queued = requestAnimationFrame(() => {
      queued = 0;
      if (!mounted?.isConnected) { unwatchBoxLayout(); return; }
      const before = mounted.clientHeight;
      const height = applyGridHeight(mounted);
      if (Math.abs(height - before) <= 6 && width === mounted.clientWidth) return;
      disposeZoomDial?.();
      mountBoxGrid(ctx, box, { scroll: { left: mounted.scrollLeft, top: mounted.scrollTop } });
      width = mounted.clientWidth;
      mountZoomDial();
    });
  };

  if (typeof ResizeObserver === 'function') {
    const ro = new ResizeObserver(relayout);
    [document.getElementById('view'), document.getElementById('tabbar')]
      .filter(Boolean)
      .forEach((el) => ro.observe(el));
    const observer = ro;
    layoutWatch = {
      off: () => {
        if (queued) { cancelAnimationFrame(queued); queued = 0; }
        observer.disconnect();
      },
    };
    return;
  }
  window.addEventListener('resize', relayout);
  window.addEventListener('orientationchange', relayout);
  layoutWatch = {
    off: () => {
      if (queued) { cancelAnimationFrame(queued); queued = 0; }
      window.removeEventListener('resize', relayout);
      window.removeEventListener('orientationchange', relayout);
    },
  };
}


async function loadBox(ctx, boxId) {
  view.loading = true;
  try {
    await openBox(boxId);
    if (view.boxId !== boxId) return;
    view.loadError = null;
    view.offlineNotice = '';
  } catch (error) {
    if (view.boxId !== boxId) return;
    if (isConnectionFailure(error)) {
      view.loadAttempted = false;
      view.loadError = null;
      view.offlineNotice = '';
      return;
    }
    const cached = getBox(boxId);
    const usableCache = Boolean(cached && cached.rows > 0 && cached.cols > 0 && !cached.isPlaceholder);
    if (usableCache && error.kind !== 'notfound' && error.kind !== 'forbidden') {
      // The container exists in the local snapshot: keep the grid usable and show a
      // banner instead of replacing it with an error page.
      view.loadError = null;
      view.offlineNotice = `无法刷新容器（${error.message || t("网络不可达")}）。当前显示本机缓存，写入需要联网。`;
    } else if (error.kind === 'notfound') {
      view.loadError = { title: t("容器不存在或无权访问"), message: t("它可能已被删除，或当前账号没有读取权限。") };
    } else {
      view.loadError = { title: t("无法读取容器"), message: error.message || t("请稍后重试") };
      view.offlineNotice = '';
    }
  } finally {
    if (view.boxId === boxId) {
      view.loading = false;
      ctx.render();
    }
  }
}

function bind(ctx, box) {
  const viewEl = $('#view');
  // Back returns to the list the user came from (search results, a folder, a
  // fridge rack) instead of always dropping to the home screen.
  viewEl.querySelectorAll('[data-back]').forEach((button) => {
    button.addEventListener('click', () => ctx.back());
  });
  document.querySelector('#appbar [data-back]')?.addEventListener('click', () => ctx.back());
  document.querySelector('#appbar [data-panel]')?.addEventListener('click', () => openPositionsSheet(ctx, box));
  viewEl.querySelector('[data-retry]')?.addEventListener('click', () => {
    view.loadAttempted = false;
    view.offlineNotice = '';
    ctx.render();
  });

  viewEl.querySelector('[data-batch-toggle]')?.addEventListener('click', () => {
    view.batchMode = !view.batchMode;
    view.batchSelected.clear();
    ctx.render();
  });
  viewEl.querySelector('[data-batch-clear]')?.addEventListener('click', () => {
    view.batchSelected.clear();
    ctx.render();
  });
  viewEl.querySelector('[data-locate-box]')?.addEventListener('click', () => {
    openLocationSheet(ctx, box);
  });
  viewEl.querySelector('[data-batch-locate]')?.addEventListener('click', () => {
    openLocationSheet(ctx, box);
  });

  viewEl.querySelector('[data-batch-put]')?.addEventListener('click', () => {
    if (!view.batchSelected.size) return;
    openPutSheet(ctx, Array.from(view.batchSelected), box);
  });

  viewEl.querySelectorAll('[data-pos-row]').forEach((row) => {
    row.addEventListener('click', () => handleCell(row.dataset.posRow, ctx, box));
  });
}

function handleCell(pos, ctx, box) {
  const record = box.vials[pos] || null;
  if (view.batchMode) {
    if (!isEmptyCell(record)) { toast(t("多选只接受空位"), 'error'); return; }
    if (view.batchSelected.has(pos)) view.batchSelected.delete(pos);
    else if (view.batchSelected.size >= 24) { toast(t("单批最多 24 格"), 'error'); return; }
    else view.batchSelected.add(pos);
    ctx.render();
    return;
  }
  view.selectedPos = pos;
  if (isEmptyCell(record)) {
    if (isReadOnly()) { toast(t("只读模式已开启，关闭后可放入样本"), 'error'); return; }
    openPutSheet(ctx, [pos], box);
  } else {
    openSampleDetail(ctx, pos, box);
  }
}

function locPctColor(pct) {
  if (pct >= 90) return '#eb5757';
  if (pct >= 50) return '#f2994a';
  return '#27ae60';
}

function folderAncestorIds(folderId) {
  const ids = new Set();
  let current = state.folderMap ? state.folderMap[folderId] : null;
  let guard = 0;
  while (current && guard < 64 && !ids.has(String(current.id))) {
    ids.add(String(current.id));
    current = current.parentId ? state.folderMap[current.parentId] : null;
    guard += 1;
  }
  return ids;
}

function locBandHtml(name, meta, pct, current, extraHtml = '') {
  const width = Math.max(0, Math.min(100, Math.round(Number(pct) || 0)));
  return `<div class="loc-band${current ? ' current' : ''}">
    <span class="loc-band-name">${esc(name)}</span>
    <span class="loc-band-meta">${esc(meta)}</span>
    <span class="loc-band-bar"><i style="width:${width}%;background:${locPctColor(width)}"></i></span>
    ${extraHtml}
  </div>`;
}

// 当前容器所在抽屉/格位。这里复用容器页已有的抽屉面板与容器卡片（同一个 boxCardHtml），
// 把「层 → 架」两级继续展开到「抽屉/格位 → 容器」，不再自绘一套图形。
function locHolderHtml(label, meta, boxes, boxId) {
  if (!label) return '';
  const list = (Array.isArray(boxes) ? boxes : []).filter(Boolean);
  return `<div class="drawer-panel loc-holder">
    <div class="drawer-panel-head"><b>${esc(label)}</b><span>${esc(meta)}</span></div>
    ${list.map((row) => boxCardHtml(row, { compact: true, current: row.id === boxId })).join('')}
  </div>`;
}

function locM80HolderHtml(rack, target, box) {
  const drawers = rack.drawers || [];
  const holder = drawers.find((drawer) => (drawer.boxes || []).some((row) => row.id === box.id))
    || drawers.find((drawer) => drawer.index === Number(target.drawerIndex));
  if (!holder) return '';
  const boxes = holder.boxes || [];
  const drawerLabel = holder.name || holder.label || '';
  const label = drawerLabel ? t("抽屉 {0}", drawerLabel) : t("抽屉");
  return locHolderHtml(label, `${boxes.length}/${holder.capacity} ${t("容器")}`, boxes, box.id);
}

function locSlotHolderHtml(rack, box) {
  const slots = rack.slots || [];
  const index = slots.findIndex((row) => row && row.id === box.id);
  if (index < 0) return '';
  const slotNo = String(index + 1).padStart(2, '0');
  return locHolderHtml(t("格位 {0}", slotNo), `${rack.usedSlots}/${rack.slotCount} ${t("格位")}`, [slots[index]], box.id);
}

function locLayerHolderHtml(layer, box) {
  const holders = layer.drawers || [];
  const holder = holders.find((drawer) => (drawer.boxes || []).some((row) => row.id === box.id));
  if (!holder) return '';
  const boxes = holder.boxes || [];
  return locHolderHtml(holder.name || t("抽屉"), `${boxes.length} ${t("容器")}`, boxes, box.id);
}

function locationDiagramHtml(model, target, box) {
  const ancestors = folderAncestorIds(box.folderId);
  const sections = [];
  let located = false;
  const emptyHtml = (text) => `<div class="loc-empty">${htmlText(text)}</div>`;
  if (model.spec === 'm80') {
    for (const tier of model.tiers || []) {
      const bands = (tier.racks || []).map((rack) => {
        const pct = Number(rack.usage) || 0;
        const hit = rack.id === target.rackId
          || Boolean(target.tierId && rack.folder && String(rack.folder.id) === String(target.tierId));
        if (hit) located = true;
        return locBandHtml(rack.name, `${(rack.drawers || []).length} ${t("抽屉")} · ${pct}%`, pct, hit,
          hit ? locM80HolderHtml(rack, target, box) : '');
      }).join('');
      sections.push(`<div class="loc-zone"><div class="loc-zone-head">${esc(tier.no)} · ${esc(tier.name)}</div>
        ${bands || emptyHtml(tier.placeholder ? "空层" : "本层暂无冻存架")}</div>`);
    }
  } else if (model.spec === 'h80' || model.spec === 'ln2') {
    const bands = (model.racks || []).map((rack) => {
      const pct = rack.slotCount ? Math.round((Number(rack.usedSlots) || 0) / rack.slotCount * 100) : (Number(rack.usage) || 0);
      const hit = rack.id === target.rackId;
      if (hit) located = true;
      return locBandHtml(rack.name, `${rack.boxCount || 0} ${t("容器")} · ${pct}%`, pct, hit,
        hit ? locSlotHolderHtml(rack, box) : '');
    }).join('');
    sections.push(`<div class="loc-zone">${bands || emptyHtml("这台冰箱还没有冻存架")}</div>`);
  } else {
    for (const zone of model.zones || []) {
      const layers = zone.layers || [];
      const bands = layers.map((layer) => {
        const holders = layer.drawers || [];
        const inLayer = holders.some((drawer) => (drawer.boxes || []).some((row) => row.id === box.id));
        const hit = inLayer || Boolean(layer.folder && ancestors.has(String(layer.folder.id)));
        if (hit) located = true;
        const pct = layer.sampleCapacity ? Math.round((Number(layer.usedSamples) || 0) / layer.sampleCapacity * 100) : 0;
        return locBandHtml(layer.name, `${layer.boxCount || 0} ${t("容器")} · ${pct}%`, pct, hit,
          hit ? locLayerHolderHtml(layer, box) : '');
      }).join('');
      sections.push(`<div class="loc-zone"><div class="loc-zone-head">${esc(zone.name)} · ${layers.length} ${t("层")}</div>
        ${bands || emptyHtml("本温区暂无层结构")}</div>`);
    }
  }
  return { html: `<div class="loc-diagram">${sections.join('')}</div>`, located };
}

// Location tracking: a visual fridge map with the current rack/layer outlined.
function openLocationSheet(ctx, box) {
  const fridge = fridgeForFolder(box.folderId);
  const model = fridge ? mapFridge(fridge) : null;
  const target = model ? (fridgePreviewForFolder(model, box.folderId) || {}) : {};
  const diagram = model ? locationDiagramHtml(model, target, box) : { html: '', located: false };
  const hero = model
    ? `<div class="loc-hero"><span class="loc-hero-name">${esc(model.name || '')}</span><span class="loc-hero-spec">${esc(String(model.spec || '').toUpperCase())}</span></div>`
    : '';
  const sheet = openSheet({
    title: t("位置追踪"),
    body: `${hero}${diagram.html}
      <div class="hint" style="margin-top:10px">${htmlText(diagram.located ? "当前容器所在位置已高亮" : "该容器未定位，请先在桌面端分配位置。")}</div>`,
    foot: `<button class="btn btn-quiet" type="button" data-loc-close>${htmlText("关闭")}</button>`,
  });
  sheet.foot.querySelector('[data-loc-close]').addEventListener('click', () => sheet.close());
  // 同抽屉里的其他容器仍可点开，沿用容器页的容器卡片组件。
  sheet.body.querySelectorAll('[data-box]').forEach((card) => {
    card.addEventListener('click', () => {
      sheet.close();
      ctx.openBox(card.dataset.box);
    });
  });
  // 位置追踪打开时直接滚到当前层/抽屉，而不是停在弹层顶部。
  requestAnimationFrame(() => {
    const current = sheet.body.querySelector('.loc-band.current');
    if (!current) return;
    const target = current.closest('.loc-holder') || current;
    const bodyRect = sheet.body.getBoundingClientRect();
    const targetRect = target.getBoundingClientRect();
    const delta = targetRect.top - bodyRect.top - 12;
    if (Math.abs(delta) > 4) sheet.body.scrollTop += delta;
  });
}

function openPositionsSheet(ctx, box) {
  const stats = boxOccupancy(box);
  const sheet = openSheet({
    title: t("孔位"),
    subtitle: t("{0}/{1} · 空位 {2}", stats.used, stats.capacity, stats.free),
    body: `<div class="pos-list" style="max-height:62dvh">${positionRowsHtml(box)}</div>`,
  });
  sheet.body.querySelectorAll('[data-pos-row]').forEach((row) => {
    row.addEventListener('click', () => {
      sheet.close();
      handleCell(row.dataset.posRow, ctx, box);
    });
  });
}

function openMoveSheet(ctx, box, pos, record) {
  const capabilities = state.capabilities || {};
  if (capabilities.cellBatch === false) {
    alertDialog({ title: t("无法移动"), message: t("当前服务器版本不支持跨盒移动，请先升级服务器。") });
    return;
  }
  const targets = Object.values(state.boxes || {})
    .filter((row) => row && row.id && row.id !== box.id && !row._placeholder && !row._noAccess)
    .sort((a, b) => String(a.name || a.id).localeCompare(String(b.name || b.id)));
  if (!targets.length) {
    alertDialog({ title: t("无法移动"), message: t("没有可移动到的其他容器。") });
    return;
  }
  const options = targets.map((row) => `<option value="${esc(row.id)}">${esc(String(row.name || row.id))}</option>`).join('');
  const sheet = openSheet({
    title: t("移动到其他容器"),
    subtitle: `${boxName(box)} · ${displayPosition(pos, box)} · ${textOf(record.name) || t("（无名）")}`,
    body: `
      <div class="form-field"><label for="move-target-box">${htmlText("目标容器")}</label>
        <select id="move-target-box" class="input" data-move-box>${options}</select></div>
      <div class="form-field"><label for="move-target-pos">${htmlText("目标孔位")}</label>
        <input id="move-target-pos" class="input" data-move-pos value="${esc(pos)}" inputmode="text" autocomplete="off" /></div>
      <p class="muted small">${htmlText("服务器会在同一个提交里清空来源并写入目标；目标已被占用或版本变化时，两边都不会改动。")}</p>`,
    foot: `<button class="btn btn-quiet" type="button" data-cancel>${htmlText("取消")}</button>
           <button class="btn btn-primary" type="button" data-confirm>${htmlText("移动")}</button>`,
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  sheet.foot.querySelector('[data-confirm]').addEventListener('click', async () => {
    const select = sheet.body.querySelector('[data-move-box]');
    const input = sheet.body.querySelector('[data-move-pos]');
    const dstBoxId = String(select?.value || '');
    const dstPos = String(input?.value || '').trim() || pos;
    if (!dstBoxId || dstBoxId === box.id) return toast(t("请选择其他容器"), 'error');
    if (!/^\d+-\d+$/.test(dstPos)) return toast(t("目标孔位格式应为 行-列"), 'error');
    const confirmButton = sheet.foot.querySelector('[data-confirm]');
    setBusy(confirmButton, true);
    try {
      const result = await moveCell({ srcBoxId: box.id, srcPos: pos, dstBoxId, dstPos });
      if (!result.ok) {
        if (result.kind === 'occupied') toast(t("目标孔位已被占用，未做修改"), 'error');
        else if (result.reason === 'revision_mismatch') toast(t("数据已被他人修改，未做修改"), 'error');
        else if (result.reason === 'position_occupied') toast(t("目标孔位已被占用，未做修改"), 'error');
        else if (result.reason === 'inventory_not_ready' || result.reason === 'journal_unavailable') toast(t("服务器正在恢复数据，请稍后重试"), 'error');
        else toast(result.message || t("移动失败"), 'error');
        return;
      }
      sheet.close();
      toast(t("已移动"));
      await refreshBox(ctx, box.id).catch(() => {});
    } finally {
      setBusy(confirmButton, false);
    }
  });
}

function sampleFactsHtml(record) {
  const facts = recordFacts(record);
  if (!facts.length) return ('<p class="muted small">' + htmlText("没有更多字段。") + '</p>');
  return `<dl class="sample-facts">${facts.map(([label, value, key]) => `
    <div><dt>${htmlText(label)}</dt><dd>${key === 'name' || key === 'remark' ? translatedLabel(value, key === 'name' ? record.nameEn : '') : esc(value)}</dd></div>`).join('')}</dl>`;
}

function openSampleDetail(ctx, pos, box) {
  const record = box.vials[pos] || {};
  const readOnly = isReadOnly();
  const sheet = openSheet({
    title: displayTranslation(textOf(record.name), record.nameEn) || t("（无名）"),
    subtitle: t("位置 {0} ({1})", displayPosition(pos, box), pos),
    body: `
      <div style="display:flex;align-items:center;gap:8px;margin-bottom:12px">
        <span class="chip type ${typeClass(record.type)}">${htmlText(typeLabel(record.type))}</span>
        ${attachmentsCount(record) ? `<span class="chip small">${htmlText("附件")} ${attachmentsCount(record)} ${htmlText("个")}</span>` : ''}
      </div>
      ${sampleFactsHtml(record)}
      ${readOnly ? ('<div class="banner info" style="margin-top:12px">' + htmlText("只读模式已开启，关闭后可编辑") + '</div>') : ''}`,
    foot: `<button class="btn btn-quiet" type="button" data-edit ${readOnly ? 'disabled' : ''}>${icon('edit')}${htmlText("编辑")}</button>
           <button class="btn btn-quiet" type="button" data-move ${readOnly ? 'disabled' : ''}>${icon('arrowRight')}${htmlText("移动")}</button>
           <button class="btn btn-danger" type="button" data-clear ${readOnly ? 'disabled' : ''}>${icon('trash')}${htmlText("清空")}</button>`,
  });
  const title = sheet.root.querySelector('.sheet-head h2');
  if (title && (record.name || record.nameEn)) {
    title.dataset.translationSource = textOf(record.name);
    title.dataset.translationEn = record.nameEn || '';
  }
  sheet.foot.querySelector('[data-edit]').addEventListener('click', async () => {
    sheet.close();
    let draft = null;
    try { draft = await store.loadDraft(box.id, pos); } catch { /* ignore */ }
    openSampleForm(ctx, box, pos, record, 'edit', draft);
  });
  sheet.foot.querySelector('[data-move]')?.addEventListener('click', async () => {
    sheet.close();
    openMoveSheet(ctx, box, pos, record);
  });
  sheet.foot.querySelector('[data-clear]').addEventListener('click', async () => {
    sheet.close();
    const ok = await confirmDialog({
      title: t("清空该孔位？"),
      message: t("位置 {0} 的内容会被删除，网页端会记录一条 take 日志。此操作不可撤销。", displayPosition(pos, box)),
      confirmText: t("清空"),
      danger: true,
    });
    if (!ok) return;
    const result = await saveCell({ boxId: box.id, pos, record: null });
    await handleWriteResult(result, ctx, box.id, pos, null);
  });
}

// ------------------------------------------------------------------ forms ---
// 桌面端存的是 YYYY-MM-DD（显示时把 - 换成 /）。原生 date 输入只认 YYYY-MM-DD，
// 所以渲染前统一归一化，保证手机端写回去的格式和桌面端一致。
function dateValueForInput(value) {
  const raw = String(value || '').trim();
  const match = /^(\d{4})[/-](\d{1,2})[/-](\d{1,2})$/.exec(raw);
  if (!match) return '';
  return `${match[1]}-${String(Number(match[2])).padStart(2, '0')}-${String(Number(match[3])).padStart(2, '0')}`;
}

function fieldHtml(key, value, type, disabled) {
  const spec = FORM_SPEC[type] || FORM_SPEC[''];
  const placeholder = t(spec.placeholders?.[key] || '');
  const multiline = key === 'remark' || key === 'sequence';
  if (key === 'date') {
    const normalized = dateValueForInput(value);
    const raw = String(value || '').trim();
    // 调系统日期选择器，值恒为 YYYY-MM-DD；存量写法解析不出来的退回文本框，避免丢数据
    if (normalized || !raw) {
      return `<div class="form-field"><label for="f-${key}">${esc(labelFor(key))}</label>
        <input id="f-${key}" class="input" name="${key}" type="date" value="${esc(normalized)}" ${disabled ? 'disabled' : ''} /></div>`;
    }
    return `<div class="form-field"><label for="f-${key}">${esc(labelFor(key))}</label>
      <input id="f-${key}" class="input" name="${key}" type="text" value="${esc(raw)}" placeholder="YYYY-MM-DD" ${disabled ? 'disabled' : ''} /></div>`;
  }
  if (multiline) {
    return `<div class="form-field"><label for="f-${key}">${esc(labelFor(key))}</label>
      <textarea id="f-${key}" name="${key}" placeholder="${esc(placeholder)}" ${disabled ? 'disabled' : ''}>${esc(value)}</textarea></div>`;
  }
  return `<div class="form-field"><label for="f-${key}">${esc(labelFor(key))}</label>
    <input id="f-${key}" class="input" name="${key}" type="text" value="${esc(value)}" placeholder="${esc(placeholder)}" ${disabled ? 'disabled' : ''} /></div>`;
}

function labelFor(key) {
  const map = {
    name: t("名称"), p: t("代次"), date: t("冻存日期"), sequence: t("序列"), remark: t("备注"),
    plasmidName: t("质粒名"), strainName: t("菌株"), endotoxinFree: t("无内毒素"),
    concentration: t("浓度"), host: t("宿主"), clonality: t("克隆性"), application: t("应用"),
    manufacturer: t("厂商"), catalogNumber: t("货号"),
  };
  return map[key] || key;
}

function formFieldsHtml(type, values, moreOpen, disabled) {
  const spec = FORM_SPEC[type] || FORM_SPEC[''];
  const primary = spec.primary;
  const more = spec.more || [];
  return `
    <div class="form-grid">
      ${primary.map((key) => fieldHtml(key, values[key] || '', type, disabled)).join('')}
    </div>
    ${more.length ? `
      <div class="more-fields">
        <button class="more-toggle ${moreOpen ? 'open' : ''}" type="button" data-more-toggle>
          <span>${htmlText("更多字段（")}${more.length}）</span>${icon('chevronDown')}
        </button>
        <div class="form-grid" data-more-body ${moreOpen ? '' : 'hidden'}>
          ${more.map((key) => fieldHtml(key, values[key] || '', type, disabled)).join('')}
        </div>
      </div>` : ''}`;
}

function collectValues(scope) {
  const values = {};
  scope.querySelectorAll('input[name], textarea[name], select[name]').forEach((input) => {
    values[input.name] = input.value;
  });
  return values;
}

function openSampleForm(ctx, box, pos, sourceRecord, mode = 'edit', draft = null) {
  const original = deepClone(sourceRecord || {});
  let type = textOf(original.type) || 'cell';
  let values = {};
  if (draft && draft.record) {
    type = textOf(draft.record.type) || type;
    values = editableValues(draft.record, type);
  } else {
    values = editableValues(original, type);
  }
  let moreOpen = false;
  const readOnly = isReadOnly();

  const sheet = openSheet({
    title: mode === 'edit' ? t("编辑 {0}", displayPosition(pos, box)) : t("放入 {0}", displayPosition(pos, box)),
    subtitle: t("位置 {0}", pos),
    body: `
      ${draft ? ('<div class="banner info">' + htmlText("已恢复未提交的草稿 · 保存时按当前服务端版本校验") + '</div>') : ''}
      <div class="form-field" style="margin-bottom:10px">
        <label>${htmlText("样本类型")}</label>
        <div class="type-chips" data-type-chips>
          ${TYPE_ORDER.map((key) => `<button class="type-chip ${key === type ? `active ${key}` : ''}" type="button" data-type="${key}">${htmlText(typeLabel(key))}</button>`).join('')}
        </div>
      </div>
      <div data-form-fields>${formFieldsHtml(type, values, moreOpen, readOnly)}</div>
      ${attachmentsCount(original) ? `<p class="field-note">${htmlText("附件")} ${attachmentsCount(original)} ${htmlText("个 · 手机端暂不支持预览与上传")}</p>` : ''}
      <p class="form-error" data-error></p>`,
    foot: readOnly
      ? ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("关闭") + '</button>')
      : ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-save>' + htmlText("保存") + '</button>'),
  });

  const fieldsHost = sheet.body.querySelector('[data-form-fields]');
  const errorEl = sheet.body.querySelector('[data-error]');

  const draftSaver = createDraftSaver({
    boxId: box.id,
    pos,
    box,
    // Read the fields at write time; the sheet may already be closed, but the
    // detached inputs still hold what the user typed.
    collect: () => (mode === 'edit' ? mergeRecord(original, type, collectValues(fieldsHost)) : null),
  });

  const rerenderFields = (nextType) => {
    values = collectValues(fieldsHost);
    type = nextType;
    fieldsHost.innerHTML = formFieldsHtml(type, values, moreOpen, readOnly);
    bindFields();
  };

  const bindFields = () => {
    const moreToggle = fieldsHost.querySelector('[data-more-toggle]');
    if (moreToggle) {
      moreToggle.addEventListener('click', () => {
        moreOpen = !moreOpen;
        rerenderFields(type);
      });
    }
    fieldsHost.querySelectorAll('input, textarea').forEach((input) => {
      input.addEventListener('input', draftSaver.schedule);
    });
  };

  sheet.body.querySelectorAll('[data-type-chips] [data-type]').forEach((button) => {
    button.addEventListener('click', async () => {
      const nextType = button.dataset.type;
      if (nextType === type) return;
      const lost = fieldsLostOnTypeChange(mergeRecord(original, type, collectValues(fieldsHost)), type, nextType);
      if (lost.length) {
        const ok = await confirmDialog({
          title: t("切换类型会丢弃字段"),
          message: t("切换为「{0}」后，{1} 将被清除。", t(typeLabel(nextType)), lost.map((label) => t(label)).join(', ')),
          confirmText: t("确认切换"),
        });
        if (!ok) return;
      }
      sheet.body.querySelectorAll('[data-type-chips] [data-type]').forEach((item) => {
        item.className = `type-chip ${item.dataset.type === nextType ? `active ${nextType}` : ''}`;
      });
      rerenderFields(nextType);
    });
  });

  sheet.foot.querySelector('[data-cancel]')?.addEventListener('click', () => sheet.close());
  const save = sheet.foot.querySelector('[data-save]');
  if (!save) { bindFields(); return; }

  save.addEventListener('click', async () => {
    values = collectValues(fieldsHost);
    const record = mergeRecord(original, type, values);
    errorEl.textContent = '';
    if (!hasContent(record)) {
      const ok = await confirmDialog({
        title: t("清空该孔位？"),
        message: t("所有字段都为空。保存会删除该孔位的内容，并记录一条 take 日志。"),
        confirmText: t("清空"),
        danger: true,
      });
      if (!ok) return;
      save.disabled = true;
      const result = await saveCell({ boxId: box.id, pos, record: null });
      save.disabled = false;
      sheet.close();
      await handleWriteResult(result, ctx, box.id, pos, null);
      return;
    }
    save.disabled = true;
    save.textContent = t("保存中…");
    const result = await saveCell({ boxId: box.id, pos, record });
    save.disabled = false;
    save.textContent = t("保存");
    if (result.status === 'conflict') {
      sheet.close();
      handleConflict(ctx, box.id, pos, record, result.message);
      return;
    }
    if (result.status === 'restore' || result.status === 'busy' || result.status === 'error') {
      errorEl.textContent = result.message || t("保存失败");
      await handleWriteResult(result, ctx, box.id, pos, record, { inline: true });
      return;
    }
    sheet.close();
    await handleWriteResult(result, ctx, box.id, pos, record);
  });

  bindFields();
}

function editableValues(record, type) {
  const spec = FORM_SPEC[type] || FORM_SPEC[''];
  const keys = [...spec.primary, ...spec.more];
  const values = {};
  for (const key of keys) {
    values[key] = key === 'name' ? textOf(record.name) : fieldValue(record, key);
  }
  return values;
}

// --------------------------------------------------------------- put flow ---
function openPutSheet(ctx, positions, box) {
  if (isReadOnly()) { toast(t("只读模式已开启，关闭后可放入样本"), 'error'); return; }
  if (!positions.length) return;
  const stats = boxOccupancy(box);
  const defaultType = 'cell';
  let values = {};
  let type = defaultType;
  let moreOpen = false;
  let busy = false;
  let lastResult = null;
  let activePositions = positions.slice(0, 24);

  const sheet = openSheet({
    title: t("放入样本"),
    subtitle: t("位置 {0}", activePositions.map((pos) => displayPosition(pos, box)).join('  ')),
    dismissible: false,
    body: `
      ${stats.free === 0 ? ('<div class="banner warn">' + htmlText("这个容器已经放满，只能先清空孔位或换一个容器。") + '</div>') : ''}
      <div style="display:flex;align-items:center;gap:8px;margin-bottom:10px">
        <button class="btn btn-sm btn-quiet" type="button" data-copy-last>${icon('copy')}${htmlText("复制上一次")}</button>
        <span class="muted tiny">${activePositions.length > 1 ? t("将写入 {0} 个空位", activePositions.length) : ''}</span>
      </div>
      <div class="form-field" style="margin-bottom:10px">
        <label>${htmlText("样本类型")}</label>
        <div class="type-chips" data-type-chips>
          ${TYPE_ORDER.map((key) => `<button class="type-chip ${key === type ? `active ${key}` : ''}" type="button" data-type="${key}">${htmlText(typeLabel(key))}</button>`).join('')}
        </div>
      </div>
      <div data-form-fields>${formFieldsHtml(type, values, moreOpen, false)}</div>
      <p class="form-error" data-error></p>
      <div data-progress></div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-close-put>' + htmlText("关闭") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("确认放入") + '</button>'),
  });

  const fieldsHost = sheet.body.querySelector('[data-form-fields]');
  const errorEl = sheet.body.querySelector('[data-error]');
  const progress = sheet.body.querySelector('[data-progress]');
  const submit = sheet.foot.querySelector('[data-submit]');
  const close = sheet.foot.querySelector('[data-close-put]');

  const rerenderFields = (nextType) => {
    values = collectValues(fieldsHost);
    type = nextType;
    fieldsHost.innerHTML = formFieldsHtml(type, values, moreOpen, false);
    bindFields();
  };
  const bindFields = () => {
    const toggle = fieldsHost.querySelector('[data-more-toggle]');
    if (toggle) toggle.addEventListener('click', () => { moreOpen = !moreOpen; rerenderFields(type); });
  };

  sheet.body.querySelectorAll('[data-type-chips] [data-type]').forEach((button) => {
    button.addEventListener('click', async () => {
      if (button.dataset.type === type) return;
      sheet.body.querySelectorAll('[data-type-chips] [data-type]').forEach((item) => {
        item.className = `type-chip ${item.dataset.type === button.dataset.type ? `active ${button.dataset.type}` : ''}`;
      });
      rerenderFields(button.dataset.type);
    });
  });

  sheet.body.querySelector('[data-copy-last]')?.addEventListener('click', async () => {
    const last = await store.loadLastRecord();
    if (!last) { toast(t("还没有可复制记录"), 'info'); return; }
    type = textOf(last.type) || 'cell';
    values = editableValues(last, type);
    sheet.body.querySelectorAll('[data-type-chips] [data-type]').forEach((item) => {
      item.className = `type-chip ${item.dataset.type === type ? `active ${type}` : ''}`;
    });
    fieldsHost.innerHTML = formFieldsHtml(type, values, moreOpen, false);
    bindFields();
    toast(t("已复制上一次记录"), 'success');
  });

  close.addEventListener('click', () => sheet.close());

  submit.addEventListener('click', async () => {
    if (busy) return;
    if (!activePositions.length) { sheet.close(); return; }
    values = collectValues(fieldsHost);
    const record = mergeRecord({}, type, values);
    errorEl.textContent = '';
    if (!hasContent(record)) { errorEl.textContent = t("请至少填写名称或附件"); return; }
    busy = true;
    submit.disabled = true;
    close.disabled = true;
    submit.textContent = activePositions.length > 1 ? t("写入中…") : t("保存中…");
    progress.innerHTML = '';

    if (activePositions.length === 1) {
      const result = await saveCell({ boxId: box.id, pos: activePositions[0], record });
      busy = false;
      submit.disabled = false;
      close.disabled = false;
      submit.textContent = t("确认放入");
      if (result.status === 'conflict') {
        sheet.close();
        handleConflict(ctx, box.id, activePositions[0], record, result.message);
        return;
      }
      if (result.status === 'saved') {
        sheet.close();
        await handleWriteResult(result, ctx, box.id, activePositions[0], record);
        view.batchSelected.clear();
        view.batchMode = false;
        return;
      }
      if (result.status === 'noop') {
        errorEl.textContent = t("该孔位本来就是空的");
        return;
      }
      errorEl.textContent = result.message || t("写入失败");
      if (result.status === 'restore') {
        await alertDialog({
          title: t("写入未完成，需要管理员处理"),
          message: t("服务端返回 502 restore_incomplete：写入失败且回滚未完成。已停止本次写入，请勿重复提交，联系管理员处理修复任务。"),
          note: result.repairTask ? JSON.stringify(result.repairTask).slice(0, 600) : '',
        });
      }
      return;
    }

    const result = await batchPut({
      boxId: box.id,
      positions: activePositions,
      record,
      onProgress: ({ index, total, pos }) => {
        progress.innerHTML = `<div class="progress-summary">${htmlText("写入中")} ${index + 1}/${total} · ${esc(displayPosition(pos, box))}</div>`;
      },
    });
    lastResult = result;
    if (result.successes && result.successes.length) {
      view.batchSelected.clear();
      view.batchMode = false;
    }
    busy = false;
    close.disabled = false;
    submit.disabled = false;
    submit.textContent = t("确认放入");

    const failed = result.failed || [];
    progress.innerHTML = `
      <div class="progress-summary">
        <b>${htmlText("已写入")} ${result.successes ? result.successes.length : 0} ${htmlText("格，失败")} ${failed.length} ${htmlText("格")}</b>
        ${result.stopReason ? `<div class="warn-text" style="margin-top:4px">${esc(result.stopReason)}</div>` : ''}
      </div>
      <div class="progress-list">
        ${(result.successes || []).map((pos) => `<div class="progress-line"><span class="ok">✓</span>${esc(displayPosition(pos, box))}</div>`).join('') || ('<div class="progress-line">' + htmlText("成功：无") + '</div>')}
        ${failed.map((row) => `<div class="progress-line"><span class="fail">✕</span>${esc(displayPosition(row.pos, box))} — ${esc(row.message || t("失败"))}</div>`).join('')}
      </div>`;
    if (failed.length) {
      submit.textContent = t("重试失败 {0} 格", failed.length);
      activePositions = failed.map((row) => row.pos);
    } else {
      submit.textContent = t("完成");
      activePositions = [];
    }
    if (result.repairTask) {
      await alertDialog({
        title: t("批量写入未完成，需要管理员处理"),
        message: t("服务端返回 502 restore_incomplete：某次写入失败且回滚未完成。已停止本次批量写入，请勿重复提交，联系管理员处理修复任务。"),
        note: JSON.stringify(result.repairTask).slice(0, 600),
      });
    }
    await ctx.refresh({ keepSheet: true });
  });

  bindFields();
}

// ------------------------------------------------------------- write result --
async function handleWriteResult(result, ctx, boxId, pos, record, options = {}) {
  if (result.status === 'saved') {
    toast(t("已保存"), 'success');
    if (!options.inline) {
      await ctx.refresh();
    }
    return;
  }
  if (result.status === 'noop') {
    toast(t("该孔位本来就是空的"), 'info');
    await ctx.refresh();
    return;
  }
  if (result.status === 'conflict') {
    handleConflict(ctx, boxId, pos, record, result.message);
    return;
  }
  if (result.status === 'busy') {
    await alertDialog({ title: t("提示"), message: t("服务器繁忙，请稍后重试（这不是数据冲突）。") });
    return;
  }
  if (result.status === 'restore') {
    await alertDialog({
      title: t("写入未完成，需要管理员处理"),
      message: t("服务端返回 502 restore_incomplete：写入失败且回滚未完成。已停止本次写入，请勿重复提交，联系管理员处理修复任务。"),
      note: result.repairTask ? JSON.stringify(result.repairTask).slice(0, 600) : '',
    });
    return;
  }
  await alertDialog({ title: t("提示"), message: result.message || t("操作失败") });
}

function handleConflict(ctx, boxId, pos, record, message) {
  const sheet = openSheet({
    title: t("容器已被他人修改"),
    center: true,
    body: `<p class="dialog-text">${htmlText("服务端版本已经变化，你的提交被拒绝。")}</p>
      <p class="dialog-text" style="margin-top:8px">${htmlText("你的输入已保留。刷新后可以重新提交。")}</p>
      ${message ? `<div class="dialog-note">${htmlText("服务端消息：")}${esc(message)}</div>` : ''}`,
    foot: `<button class="btn btn-quiet" type="button" data-discard>${htmlText("放弃我的修改")}</button>
           <button class="btn btn-primary" type="button" data-keep>${htmlText("刷新并保留输入")}</button>`,
  });
  sheet.foot.querySelector('[data-discard]').addEventListener('click', async () => {
    sheet.close();
    await ctx.refresh();
  });
  sheet.foot.querySelector('[data-keep]').addEventListener('click', async () => {
    sheet.close();
    try {
      await openBox(boxId);
      await ctx.refresh();
      const box = getBox(boxId);
      if (box) openSampleForm(ctx, box, pos, record, 'edit');
    } catch (error) {
      toast(error.message || t("刷新失败"), 'error');
    }
  });
}

// The server answered 404 for the open box (revoked/deleted): keep no stale
// detail, selection or edit sheet, and return to the existing home navigation.
function dropRevokedBox(boxId, ctx) {
  const id = String(boxId || '');
  resetFor('');
  state.currentBoxId = '';
  state.focusPos = '';
  if (id) {
    delete state.boxes[id];
    const prefix = `${id}::`;
    for (const key of Object.keys(state.vialUpdatedAt)) {
      if (key.startsWith(prefix)) delete state.vialUpdatedAt[key];
    }
  }
  disposeBoxLayout();
  let guard = 0;
  while (closeTopSheet() && guard < 8) guard += 1;
  ctx.goHome();
}

// Poll helper used by app.js while the box route is visible.
export async function pollBox(ctx) {
  if (!view.boxId) return;
  if (document.querySelector('#overlay-root .overlay')) return;
  try {
    const before = getBox(view.boxId);
    const revBefore = before ? `${before.boxRev}|${before.contentHash}|${Object.keys(before.vials).length}` : '';
    await refreshBox(view.boxId);
    const after = getBox(view.boxId);
    const revAfter = after ? `${after.boxRev}|${after.contentHash}|${Object.keys(after.vials).length}` : '';
    if (revBefore !== revAfter) ctx.render();
  } catch (error) {
    if (error.kind === 'notfound' || error.kind === 'forbidden') {
      dropRevokedBox(view.boxId, ctx);
      return;
    }
    throw error;
  }
}

export { view as boxView };
