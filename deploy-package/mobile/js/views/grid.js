// Box map renderer: axis labels, semantic text tiers and continuous layout zoom.

import { boxName, displayPosition } from '../model.js';
import { clamp, esc, excelColumn, shortName } from '../util.js';
import { isEmptyCell, occupiedCount } from '../vial.js';
import { displayTranslation } from '../translation.js';

import { htmlText, t } from "../i18n.js";

const MIN_CELL = 16;
/**
 * Largest well edge the design ever draws. Native `MaxWellSize`
 * (android-app .../ui/component/box/SemanticZoom.kt:33) is 60dp, so a box that
 * already fits at 60dp has NO zoom range and a 10x10 box gets the widest one.
 */
const MAX_WELL = 60;
const AXIS = 22;
const GAP = 3;

export function mountGrid(scroller, box, options = {}) {
  const {
    zoomPercent = 100,
    focusPos = '',
    selectedPos = '',
    batchPositions = null,
    onCell = () => {},
    onZoom = null,
    canZoom = null,
  } = options;

  const isBatchSelected = (pos) => Boolean(batchPositions
    && (typeof batchPositions.has === 'function' ? batchPositions.has(pos) : Array.isArray(batchPositions) && batchPositions.includes(pos)));

  const rows = Math.max(0, Number(box.rows) || 0);
  const cols = Math.max(0, Number(box.cols) || 0);
  if (!rows || !cols) {
    scroller.innerHTML = ('<div class="center-note">' + htmlText("容器结构缺失") + '</div>');
    return null;
  }

  const style = getComputedStyle(scroller);
  const width = scroller.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
  const height = scroller.clientHeight - parseFloat(style.paddingTop) - parseFloat(style.paddingBottom);
  const byWidth = (width - AXIS - GAP * cols) / cols;
  const byHeight = (height - GAP * rows) / (rows + 1); // Includes column labels.
  const base = clamp(Math.min(byWidth, byHeight), MIN_CELL, MAX_WELL);
  const maxPercent = MAX_WELL / base * 100;
  let percent = zoomPercent > 0 ? clamp(zoomPercent, 100, maxPercent) : maxPercent;
  let cell = base * percent / 100;
  let labelLimit = labelLength(cell);
  const occupiedNames = [];

  const grid = document.createElement('div');
  grid.className = 'box-grid';
  grid.style.setProperty('--cols', String(cols));
  grid.style.setProperty('--axis-w', `${AXIS}px`);
  grid.style.setProperty('--grid-gap', `${GAP}px`);

  function labelLength(size) {
    return size < 28 ? 3 : size < 40 ? 5 : size < 54 ? 8 : 14;
  }

  function applySize() {
    const font = cell < 26 ? 8 : cell < 34 ? 9 : cell < 44 ? 10 : 11;
    grid.style.setProperty('--cell', `${cell}px`);
    grid.style.setProperty('--cell-font', `${font}px`);
    grid.style.setProperty('--cell-lines', cell < 34 ? '1' : '2');
  }
  applySize();

  const parts = ['<div class="axis corner"></div>'];
  for (let c = 1; c <= cols; c += 1) {
    const label = (Array.isArray(box.colLabels) && box.colLabels[c - 1]) || String(c);
    parts.push(`<div class="axis" aria-hidden="true">${esc(label)}</div>`);
  }

  for (let r = 1; r <= rows; r += 1) {
    const rowLabel = (Array.isArray(box.rowLabels) && box.rowLabels[r - 1]) || excelColumn(r);
    parts.push(`<div class="axis" aria-hidden="true">${esc(rowLabel)}</div>`);
    for (let c = 1; c <= cols; c += 1) {
      const pos = `${r}-${c}`;
      const record = box.vials[pos] || null;
      const empty = isEmptyCell(record);
      const name = empty ? '' : displayTranslation(record.name, record.nameEn);
      const label = name ? shortName(name, labelLimit) : '';
      if (name) occupiedNames.push([pos, name]);
      const classes = ['cell'];
      if (!empty) classes.push('occupied'); else classes.push('empty');
      if (pos === selectedPos) classes.push('selected');
      if (pos === focusPos) classes.push('highlight');
      // Batch selection lives in the box screen's state; without this the counter
      // said "1 selected" while the cell still rendered as an ordinary empty cell.
      if (isBatchSelected(pos)) classes.push('batch');
      const title = empty
        ? t("空位 {0}", displayPosition(pos, box))
        : `${name || t("（无名）")} · ${displayPosition(pos, box)}`;
      parts.push(`<button class="${classes.join(' ')}" type="button" data-pos="${pos}" title="${esc(title)}" aria-label="${esc(title)}" aria-pressed="${isBatchSelected(pos) ? 'true' : 'false'}">
        <span class="cell-label">${esc(label)}</span>
      </button>`);
    }
  }

  grid.innerHTML = parts.join('');
  const stage = document.createElement('div');
  stage.className = 'box-grid-stage';
  stage.append(grid);
  scroller.replaceChildren(stage);

  const labels = occupiedNames.map(([pos, name]) => [grid.querySelector(`[data-pos="${pos}"] .cell-label`), name]);
  let pinch = null;
  let pinchFrame = 0;
  let suppressClick = false;

  const clickHandler = (event) => {
    const cellEl = event.target.closest('[data-pos]');
    if (!cellEl || (event.detail !== 0 && suppressClick)) return;
    onCell(cellEl.dataset.pos);
  };
  grid.addEventListener('click', clickHandler);

  // Keep the same grid point under the centre (dial) or the moving touch midpoint.
  // Use well pitch because the gaps and the row-label column are fixed in CSS px.
  function setZoom(next, from, to = from) {
    const target = clamp(next, 100, maxPercent);
    if (target === percent && (!from || (from.x === to.x && from.y === to.y))) return percent;
    const viewport = scroller.getBoundingClientRect();
    const bounds = grid.getBoundingClientRect();
    const anchor = from || { x: viewport.left + scroller.clientWidth / 2, y: viewport.top + scroller.clientHeight / 2 };
    const destination = to || anchor;
    const isCentered = !from && {
      x: Math.abs(bounds.left + bounds.width / 2 - anchor.x) <= 1,
      y: Math.abs(bounds.top + bounds.height / 2 - anchor.y) <= 1,
    };
    const nextCell = base * target / 100;
    const ratio = (nextCell + GAP) / (cell + GAP);
    const x = anchor.x - bounds.left;
    const y = anchor.y - bounds.top;
    const origin = AXIS + GAP;
    const nextX = x + Math.max(0, x - origin) * (ratio - 1);
    const nextY = y * ratio;

    percent = target;
    cell = nextCell;
    applySize();
    const limit = labelLength(cell);
    if (limit !== labelLimit) {
      labelLimit = limit;
      for (const [label, name] of labels) label.textContent = shortName(name, limit);
    }
    // Fitting the viewport changes the grid's inset. Use its new content
    // position so the same point stays under the anchor across that boundary.
    const nextBounds = grid.getBoundingClientRect();
    scroller.scrollLeft = isCentered.x
      ? (scroller.scrollWidth - scroller.clientWidth) / 2
      : scroller.scrollLeft + nextBounds.left + nextX - destination.x;
    scroller.scrollTop = isCentered.y
      ? (scroller.scrollHeight - scroller.clientHeight) / 2
      : scroller.scrollTop + nextBounds.top + nextY - destination.y;
    return percent;
  }

  // Two-finger zoom uses the same layout update as the dial. Native single-finger
  // scrolling is left to the scroll container.
  const measure = ([a, b]) => ({
    x: (a.clientX + b.clientX) / 2,
    y: (a.clientY + b.clientY) / 2,
    distance: Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY),
  });
  const onTouchStart = (event) => {
    if (event.touches.length === 1) { suppressClick = false; return; }
    if (event.touches.length !== 2 || maxPercent <= 100 || canZoom?.() === false) return;
    const midpoint = measure(event.touches);
    pinch = { start: Math.max(1, midpoint.distance), percent, anchor: midpoint, pending: null };
    suppressClick = true;
    if (event.cancelable) event.preventDefault();
  };
  function drawPinch() {
    pinchFrame = 0;
    if (!pinch?.pending) return;
    const next = pinch.pending;
    pinch.pending = null;
    onZoom?.(setZoom(pinch.percent * next.distance / pinch.start, pinch.anchor, next));
    pinch.anchor = next;
  }
  const onTouchMove = (event) => {
    if (!pinch || event.touches.length !== 2) return;
    if (event.cancelable) event.preventDefault();
    pinch.pending = measure(event.touches);
    if (!pinchFrame) pinchFrame = requestAnimationFrame(drawPinch);
  };
  const onTouchEnd = (event) => {
    if (!pinch || (event.type === 'touchend' && event.touches.length >= 2)) return;
    cancelAnimationFrame(pinchFrame);
    if (event.type === 'touchend') drawPinch();
    pinchFrame = 0;
    pinch = null;
  };
  const onPointerDown = () => { if (!pinch) suppressClick = false; };
  scroller.addEventListener('pointerdown', onPointerDown);
  scroller.addEventListener('touchstart', onTouchStart, { passive: false });
  scroller.addEventListener('touchmove', onTouchMove, { passive: false });
  scroller.addEventListener('touchend', onTouchEnd);
  scroller.addEventListener('touchcancel', onTouchEnd);

  const onDoubleClick = (event) => {
    if (!event.target.closest('[data-pos]') || pinch || canZoom?.() === false) return;
    onZoom?.(setZoom(percent < maxPercent ? maxPercent : 100));
  };
  grid.addEventListener('dblclick', onDoubleClick);

  // The delayed centring must not outlive the mount, or a fast re-render fires
  // `scrollIntoView` on a detached node.
  let focusTimer = 0;
  if (focusPos) {
    focusTimer = setTimeout(() => {
      focusTimer = 0;
      const target = grid.querySelector(`[data-pos="${focusPos}"]`);
      if (target) target.scrollIntoView({ block: 'center', inline: 'center', behavior: 'smooth' });
    }, 80);
  }

  return {
    maxPercent,
    setZoom,
    isPinching: () => Boolean(pinch),
    destroy() {
      cancelAnimationFrame(pinchFrame);
      pinch = null;
      if (focusTimer) clearTimeout(focusTimer);
      focusTimer = 0;
      grid.removeEventListener('click', clickHandler);
      grid.removeEventListener('dblclick', onDoubleClick);
      scroller.removeEventListener('pointerdown', onPointerDown);
      scroller.removeEventListener('touchstart', onTouchStart);
      scroller.removeEventListener('touchmove', onTouchMove);
      scroller.removeEventListener('touchend', onTouchEnd);
      scroller.removeEventListener('touchcancel', onTouchEnd);
    },
  };
}

export function gridStats(box) {
  const capacity = Math.max(0, (Number(box.rows) || 0) * (Number(box.cols) || 0));
  const used = occupiedCount(box);
  return { used, capacity, free: Math.max(0, capacity - used) };
}

export { boxName };
