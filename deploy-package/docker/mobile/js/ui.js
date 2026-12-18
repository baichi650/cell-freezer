// UI primitives: toast, modal sheets, confirmations, busy states and small
// presentational helpers shared by every screen.

import { esc, icon } from './util.js';

import { htmlText, t } from "./i18n.js";

const overlayRoot = () => document.getElementById('overlay-root');
const toastRoot = () => document.getElementById('toast-root');

export function toast(message, type = 'info', ms = 2800) {
  const root = toastRoot();
  if (!root) return;
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = String(message || '');
  root.appendChild(el);
  setTimeout(() => {
    el.classList.add('out');
    setTimeout(() => el.remove(), 240);
  }, ms);
}

export function setBusy(button, busy, busyText = t("处理中…")) {
  if (!button) return;
  if (busy) {
    if (!Object.prototype.hasOwnProperty.call(button.dataset, 'label')) button.dataset.label = button.textContent || '';
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.textContent = busyText;
  } else {
    button.disabled = false;
    button.removeAttribute('aria-busy');
    if (Object.prototype.hasOwnProperty.call(button.dataset, 'label')) {
      button.textContent = button.dataset.label;
      delete button.dataset.label;
    }
  }
}

export function occupancyColor(percent) {
  const value = Number(percent) || 0;
  if (value <= 0) return '#d4d4d4';
  if (value >= 100) return '#ef4444';
  if (value < 25) return '#22c55e';
  if (value < 50) return '#84cc16';
  if (value < 75) return '#f59e0b';
  return '#f97316';
}

export function occBarHtml(used, total, color) {
  const percent = total > 0 ? Math.min(100, Math.round((used * 100) / total)) : 0;
  const fill = color || occupancyColor(percent);
  return `<span class="occ-bar"><i style="width:${percent}%;background:${fill}"></i></span>`;
}

export function avatarHtml(name, cls = '') {
  const text = String(name || '?').trim();
  const letter = text ? Array.from(text)[0] : '?';
  return `<span class="avatar ${cls}" aria-hidden="true">${esc(letter)}</span>`;
}

export function emptyState(title, text = '') {
  return `<div class="empty"><strong>${esc(title)}</strong>${text ? `<p>${esc(text)}</p>` : ''}</div>`;
}

export function spinnerRow(text = t("正在加载…")) {
  return `<div class="loading-row"><div class="skeleton" style="height:64px"></div><div class="skeleton" style="height:64px;opacity:.7"></div><div class="center-note">${esc(text)}</div></div>`;
}

export function badgeHtml(count, type = '') {
  if (!count) return '';
  return `<span class="badge ${type}">${count > 99 ? '99+' : count}</span>`;
}

// 打开中的弹层栈。系统返回键（Android 手势返回）通过 closeTopSheet() 关闭最上层，
// 不依赖 DOM 里是否恰好有 [data-close]（不可 dismiss 的弹层也要能退）。
const openSheets = [];

/**
 * How many open layers hold real editable work. The update confirmation marks
 * itself with blocksUpdate:false so it never blocks its own activation.
 */
export function blockingSheetCount() {
  return openSheets.filter((entry) => entry.blocksUpdate !== false).length;
}

/** 关闭最上层弹层。返回 false 表示当前没有弹层。 */
export function closeTopSheet() {
  const top = openSheets[openSheets.length - 1];
  if (!top) return false;
  top.close('back');
  return true;
}

/**
 * 底部弹层支持"下拉关闭"：按住把手/标题栏往下拖，超过 88px（或快速下甩）即关闭。
 * 只从把手与标题栏起手，正文里的滚动、输入与按钮不受影响。
 */
function enableSheetDrag(sheet, onDismiss) {
  let drag = null;
  const canStart = (target) => {
    if (!target || typeof target.closest !== 'function') return false;
    if (target.closest('button, input, textarea, select, a, label')) return false;
    return Boolean(target.closest('.sheet-grabber, .sheet-head'));
  };
  sheet.addEventListener('pointerdown', (event) => {
    if (event.pointerType === 'mouse' && event.button !== 0) return;
    if (!canStart(event.target)) return;
    drag = { id: event.pointerId, y: event.clientY, dy: 0, at: performance.now() };
    sheet.style.transition = 'none';
  }, { passive: true });
  sheet.addEventListener('pointermove', (event) => {
    if (!drag || event.pointerId !== drag.id) return;
    const dy = event.clientY - drag.y;
    if (dy <= 0) {
      drag.dy = 0;
      sheet.style.transform = '';
      return;
    }
    drag.dy = dy;
    if (event.cancelable) event.preventDefault();
    sheet.style.transform = `translateY(${dy}px)`;
  }, { passive: false });
  const finish = () => {
    if (!drag) return;
    const { dy, at } = drag;
    drag = null;
    sheet.style.transition = '';
    sheet.style.transform = '';
    const elapsed = Math.max(1, performance.now() - at);
    if (dy > 88 || (dy > 32 && dy / elapsed > 0.5)) onDismiss();
  };
  sheet.addEventListener('pointerup', finish, { passive: true });
  sheet.addEventListener('pointercancel', finish, { passive: true });
}

/**
 * Open a bottom sheet (mobile) or centered dialog (desktop / confirmations).
 * Returns { close, body, foot, root }.
 */
export function openSheet(options = {}) {
  const {
    title = '', subtitle = '', body = '', foot = '', center = false,
    dismissible = true, onClose = null, wide = false, blocksUpdate = true,
  } = options;

  const overlay = document.createElement('div');
  overlay.className = `overlay${center ? ' center' : ''}`;
  overlay.innerHTML = `
    <div class="overlay-backdrop" data-close></div>
    <section class="sheet${center ? ' dialog' : ''}" role="dialog" aria-modal="true" aria-label="${esc(title || t("对话框"))}" style="${wide ? 'max-width:760px' : ''}">
      ${center ? '' : '<div class="sheet-grabber"></div>'}
      <header class="sheet-head">
        <div><h2>${esc(title)}</h2>${subtitle ? `<p>${esc(subtitle)}</p>` : ''}</div>
        ${dismissible ? `<button class="icon-btn" type="button" data-close aria-label="${htmlText("关闭")}">${icon('x')}</button>` : ''}
      </header>
      <div class="sheet-body"></div>
      <footer class="sheet-foot"${foot ? '' : ' hidden'}></footer>
    </section>`;

  const sheet = overlay.querySelector('.sheet');
  const bodyEl = overlay.querySelector('.sheet-body');
  const footEl = overlay.querySelector('.sheet-foot');
  if (typeof body === 'string') bodyEl.innerHTML = body; else if (body) bodyEl.appendChild(body);
  if (foot) footEl.innerHTML = foot;

  let closed = false;
  const close = (result) => {
    if (closed) return;
    closed = true;
    const at = openSheets.indexOf(entry);
    if (at >= 0) openSheets.splice(at, 1);
    document.removeEventListener('keydown', onKeyDown);
    overlay.remove();
    if (!openSheets.length) document.dispatchEvent(new Event('freezer:sheet-closed'));
    if (typeof onClose === 'function') onClose(result);
  };
  const entry = { close, blocksUpdate: blocksUpdate !== false };
  openSheets.push(entry);

  const onKeyDown = (event) => {
    if (event.key === 'Escape' && dismissible) {
      event.stopPropagation();
      close('escape');
    }
  };

  overlay.addEventListener('click', (event) => {
    if (!dismissible) return;
    // 关闭按钮里是 <svg><path>，点在图形上时 event.target 不是 button 本身，
    // 只判断 hasAttribute('data-close') 会让 ×（以及图标按钮）看起来点了没反应。
    const closer = event.target instanceof Element ? event.target.closest('[data-close]') : null;
    if (!closer || !overlay.contains(closer)) return;
    if (closer.classList.contains('overlay-backdrop') || closer.closest('.sheet-head')) close('backdrop');
  });
  document.addEventListener('keydown', onKeyDown);
  overlayRoot().appendChild(overlay);
  // 底部弹层：下拉手势关闭（需求 2-8，与手机的手势返回一致）
  if (!center) enableSheetDrag(sheet, () => close('gesture'));

  setTimeout(() => {
    const focusable = sheet.querySelector('input:not([type="hidden"]), select, textarea, button.btn-primary');
    if (focusable) focusable.focus({ preventScroll: true });
  }, 40);
  if (center) sheet.style.width = wide ? 'min(760px, 100%)' : 'min(440px, 100%)';
  return { close, body: bodyEl, foot: footEl, root: overlay, sheet };
}

export function confirmDialog(options = {}) {
  const {
    title = t("确认操作"), message = '', note = '', confirmText = t("确认"),
    cancelText = t("取消"), danger = false,
  } = options;
  return new Promise((resolve) => {
    let settled = false;
    const sheet = openSheet({
      title,
      center: true,
      body: `<p class="dialog-text">${esc(message)}</p>${note ? `<div class="dialog-note">${esc(note)}</div>` : ''}`,
      foot: `<button class="btn btn-quiet" type="button" data-cancel>${esc(cancelText)}</button>
             <button class="btn ${danger ? 'btn-danger' : 'btn-primary'}" type="button" data-confirm>${esc(confirmText)}</button>`,
      onClose: () => { if (!settled) { settled = true; resolve(false); } },
    });
    sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => { settled = true; resolve(false); sheet.close(); });
    sheet.foot.querySelector('[data-confirm]').addEventListener('click', () => { settled = true; resolve(true); sheet.close(); });
  });
}

export function alertDialog(options = {}) {
  const { title = t("提示"), message = '', note = '', confirmText = t("知道了") } = options;
  return new Promise((resolve) => {
    const sheet = openSheet({
      title,
      center: true,
      body: `<p class="dialog-text">${esc(message)}</p>${note ? `<div class="dialog-note">${esc(note)}</div>` : ''}`,
      foot: `<button class="btn btn-primary" type="button" data-ok>${esc(confirmText)}</button>`,
      onClose: () => resolve(),
    });
    sheet.foot.querySelector('[data-ok]').addEventListener('click', () => { sheet.close(); resolve(); });
  });
}

export function fieldHtml({ label, input, note = '' }) {
  return `<div class="form-field"><label>${esc(label)}</label>${input}${note ? `<p class="field-note">${esc(note)}</p>` : ''}</div>`;
}

export function textInput(name, value = '', attrs = '') {
  return `<input class="input" name="${esc(name)}" type="text" value="${esc(value)}" ${attrs} />`;
}

export function segmentedHtml(options, value, name = 'seg') {
  return `<div class="segmented" data-seg="${esc(name)}">${options.map(([key, label]) => (
    `<button type="button" data-value="${esc(key)}" class="${String(key) === String(value) ? 'active' : ''}">${htmlText(label)}</button>`
  )).join('')}</div>`;
}

export function bindSegmented(root, onChange) {
  root.querySelectorAll('[data-seg]').forEach((group) => {
    group.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-value]');
      if (!button) return;
      group.querySelectorAll('button').forEach((item) => item.classList.toggle('active', item === button));
      if (typeof onChange === 'function') onChange(group.dataset.seg, button.dataset.value);
    });
  });
}

export function formValues(form) {
  const values = {};
  new FormData(form).forEach((value, key) => { values[key] = value; });
  return values;
}

export function statusBanner(text, type = 'info', action = '') {
  return `<div class="banner ${type}"><span>${esc(text)}</span>${action}</div>`;
}

export function debounceInput(input, fn, ms = 200) {
  let timer = 0;
  input.addEventListener('input', () => {
    clearTimeout(timer);
    timer = setTimeout(() => fn(input.value), ms);
  });
}
