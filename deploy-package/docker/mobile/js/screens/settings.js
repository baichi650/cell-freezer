// Personalisation: appearance, transparency, content padding, read-only mode,
// data language, safe-area compensation and build information.

import { api } from '../api.js';
import { state } from '../model.js';
import { configureDisplayTranslation, setDisplayTranslationEnabled } from '../translation.js';
import { store } from '../store.js';
import { applyShellLanguage, getLanguage, systemLanguage } from '../i18n.js';
import { esc, icon } from '../util.js';
import { segmentedHtml, toast } from '../ui.js';

import { htmlText, t } from "../i18n.js";

export function applyAppearance() {
  const settings = store.settings;
  const media = window.matchMedia('(prefers-color-scheme: dark)');
  const dark = settings.theme === 'dark' || (settings.theme === 'system' && media.matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';

  const reduceMedia = window.matchMedia('(prefers-reduced-transparency: reduce)');
  const reduce = settings.reduceTransparency === 'on'
    || (settings.reduceTransparency === 'system' && reduceMedia.matches);
  document.documentElement.dataset.reduceTransparency = reduce ? 'on' : 'off';

  const root = document.documentElement.style;
  root.setProperty('--user-top', `${Number(settings.safeTop) || 0}px`);
  root.setProperty('--user-bottom', `${Number(settings.safeBottom) || 0}px`);
  root.setProperty('--user-left', `${Number(settings.safeLeft) || 0}px`);
  root.setProperty('--user-right', `${Number(settings.safeRight) || 0}px`);
  root.setProperty('--content-pad', `${Number(settings.contentPadding) || 0}px`);

  state.dataLang = getLanguage();
  applyShellLanguage();
  // Translation is no longer an independent preference: the English UI is the
  // translated mode, the Chinese UI shows the source.
  setDisplayTranslationEnabled(state.dataLang === 'en');
  configureDisplayTranslation(state.dataLang);
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.content = dark ? '#0B2340' : '#F2F2F7';
}

function emitChange() {
  window.dispatchEvent(new CustomEvent('freezer:settings-changed'));
}

function appbarHtml() {
  return `
    <button class="icon-btn" type="button" data-back aria-label="${htmlText("返回")}">${icon('arrowLeft')}</button>
    <div class="appbar-title"><h1>${htmlText("个性化")}</h1><p>${htmlText("外观、语言与布局")}</p></div>`;
}

function bodyHtml() {
  const s = store.settings;
  return `
    <section class="group">
      <div class="group-title">${htmlText("显示")}</div>
      <div class="group-card">
        <div class="row" style="flex-wrap:wrap">
          <div class="row-main"><div class="row-title">${htmlText("外观")}</div><div class="row-sub">${htmlText("跟随系统，或固定浅色 / 深色")}</div></div>
          ${segmentedHtml([['system', t("跟随系统")], ['light', t("浅色")], ['dark', t("深色")]], s.theme, 'theme')}
        </div>
        <div class="row" style="flex-wrap:wrap">
          <div class="row-main"><div class="row-title">${htmlText("减弱透明效果")}</div><div class="row-sub">${htmlText("玻璃面板改为实色，强光下更清楚")}</div></div>
          ${segmentedHtml([['system', t("跟随系统")], ['on', t("开")], ['off', t("关")]], s.reduceTransparency, 'transparency')}
        </div>
        <div class="row" style="flex-wrap:wrap">
          <div class="row-main"><div class="row-title">${htmlText("上下页边距")}</div><div class="row-sub">${htmlText("给列表内容增加上下留白，戴手套时更好点")}</div></div>
          <div class="segmented" data-pad>
            ${[0, 8, 16, 24].map((value) => `<button type="button" data-value="${value}" class="${Number(s.contentPadding) === value ? 'active' : ''}">${value === 0 ? t("紧凑") : `${value}dp`}</button>`).join('')}
          </div>
        </div>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("只读模式")}</div><div class="row-sub">${htmlText("隐藏所有写入入口，防止手滑；不是服务端权限")}</div></div>
          <label class="switch"><input type="checkbox" data-readonly ${s.readOnly ? 'checked' : ''} /><span></span></label>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("服务器")}</div>
      <div class="group-card">
        <div class="row" style="flex-wrap:wrap">
          <div class="row-main"><div class="row-title">${htmlText("语言")}</div><div class="row-sub">${htmlText("默认跟随系统（当前 {0}）。选择 English 会自动翻译中文名称和备注，选择中文则显示原文。", systemLanguage() === 'en' ? 'English' : '中文')}</div></div>
          ${segmentedHtml([['system', t("跟随系统")], ['zh', t("中文")], ['en', 'English']], ['zh', 'en'].includes(s.language) ? s.language : 'system', 'language')}
        </div>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("服务器地址")}</div><div class="row-sub">${esc(s.origin || t("未配置"))}</div></div>
          <button class="btn btn-sm btn-quiet" type="button" data-test-server>${htmlText("测试")}</button>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("显示与布局")}</div>
      <div class="group-card">
        <div class="row" style="display:block">
          <div class="row-main"><div class="row-title">${htmlText("屏幕安全区域")}</div><div class="row-sub">${htmlText("系统安全区域之外再加一圈留白，用于刘海 / 挖孔 / 曲面屏")}</div></div>
          ${sliderHtml('safeTop', t("顶部安全边距"), t("标题栏与状态栏之间"), 0, 48, s.safeTop)}
          ${sliderHtml('safeBottom', t("底部安全边距"), t("内容与手势条之间"), 0, 48, s.safeBottom)}
          ${sliderHtml('safeLeft', t("左侧安全边距"), t("曲面屏边缘"), 0, 32, s.safeLeft)}
          ${sliderHtml('safeRight', t("右侧安全边距"), t("曲面屏边缘"), 0, 32, s.safeRight)}
        </div>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("恢复系统默认")}</div><div class="row-sub">${allZero(s) ? t("当前已是系统默认") : compensationText(s)}</div></div>
          <button class="btn btn-sm btn-quiet" type="button" data-reset-safe>${htmlText("重置")}</button>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("其他")}</div>
      <div class="group-card">
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("版本")}</div><div class="row-sub">${htmlText(`版本 ${(globalThis.__FREEZER_APP_VERSION && globalThis.__FREEZER_APP_VERSION.versionName) || "网页版"} · 服务端 Freezer`)}</div></div>
        </div>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("协议")}</div><div class="row-sub">${htmlText("Bearer 令牌 · 会话仅在登录时建立")}</div></div>
        </div>
      </div>
    </section>`;
}

function sliderHtml(key, title, note, min, max, value) {
  return `<div style="padding:10px 0;border-top:1px solid var(--border)">
    <div style="display:flex;align-items:baseline;gap:8px">
      <div style="font-size:12.5px;font-weight:600">${esc(title)}</div>
      <div class="muted tiny">${esc(note)}</div>
      <b class="small" style="margin-left:auto;min-width:48px;text-align:right" data-val="${key}">${Number(value) ? `+${Number(value)} dp` : '0 dp'}</b>
    </div>
    <input type="range" min="${min}" max="${max}" step="1" value="${Number(value) || 0}" data-safe="${key}"
      style="width:100%;accent-color:var(--accent);margin-top:6px" aria-label="${esc(title)}" />
  </div>`;
}


function allZero(s) {
  return !Number(s.safeTop) && !Number(s.safeBottom) && !Number(s.safeLeft) && !Number(s.safeRight);
}

function compensationText(s) {
  const parts = [];
  if (Number(s.safeTop)) parts.push(t("上 {0}dp", s.safeTop));
  if (Number(s.safeBottom)) parts.push(t("下 {0}dp", s.safeBottom));
  if (Number(s.safeLeft)) parts.push(t("左 {0}dp", s.safeLeft));
  if (Number(s.safeRight)) parts.push(t("右 {0}dp", s.safeRight));
  return t("已补偿：{0}", parts.join('、'));
}

export function renderSettings(ctx) {
  document.getElementById('appbar').innerHTML = appbarHtml();
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');
  el.innerHTML = `<div class="view-inner">${bodyHtml()}</div>`;
  document.querySelector('#appbar [data-back]')?.addEventListener('click', () => ctx.back());

  document.querySelectorAll('[data-seg="theme"]').forEach((group) => {
    group.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-value]');
      if (!button) return;
      store.saveSettings({ theme: button.dataset.value });
      applyAppearance();
      group.querySelectorAll('button').forEach((item) => item.classList.toggle('active', item === button));
      emitChange();
    });
  });
  document.querySelectorAll('[data-seg="transparency"]').forEach((group) => {
    group.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-value]');
      if (!button) return;
      store.saveSettings({ reduceTransparency: button.dataset.value });
      applyAppearance();
      group.querySelectorAll('button').forEach((item) => item.classList.toggle('active', item === button));
    });
  });
  document.querySelectorAll('[data-seg="language"]').forEach((group) => {
    group.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-value]');
      if (!button) return;
      store.saveSettings({ language: button.dataset.value });
      applyAppearance();
      group.querySelectorAll('button').forEach((item) => item.classList.toggle('active', item === button));
      emitChange();
    });
  });
  document.querySelectorAll('[data-pad]').forEach((group) => {
    group.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-value]');
      if (!button) return;
      store.saveSettings({ contentPadding: Number(button.dataset.value) || 0 });
      applyAppearance();
      group.querySelectorAll('button').forEach((item) => item.classList.toggle('active', item === button));
      emitChange();
    });
  });
  document.querySelector('[data-readonly]')?.addEventListener('change', (event) => {
    store.saveSettings({ readOnly: event.target.checked });
    toast(event.target.checked ? t("只读模式已开启") : t("只读模式已关闭"), 'info');
    emitChange();
  });
  document.querySelectorAll('[data-safe]').forEach((input) => {
    input.addEventListener('input', () => {
      const key = input.dataset.safe;
      const value = Number(input.value) || 0;
      store.saveSettings({ [key]: value });
      const label = document.querySelector(`[data-val="${key}"]`);
      if (label) label.textContent = value ? `+${value} dp` : '0 dp';
      applyAppearance();
    });
  });
  document.querySelector('[data-reset-safe]')?.addEventListener('click', () => {
    store.saveSettings({ safeTop: 0, safeBottom: 0, safeLeft: 0, safeRight: 0 });
    applyAppearance();
    toast(t("已恢复系统默认安全区域"), 'success');
    renderSettings(ctx);
  });
  document.querySelector('[data-test-server]')?.addEventListener('click', async (event) => {
    const button = event.currentTarget;
    button.disabled = true;
    button.textContent = t("测试中…");
    try {
      const health = await api.health();
      toast(`${health.service || t("服务正常")} · ${health.storageReady ? t("存储已就绪") : t("存储未就绪")}`, 'success', 3200);
    } catch (error) {
      toast(error.message || t("连接失败"), 'error', 3600);
    } finally {
      button.disabled = false;
      button.textContent = t("测试");
    }
  });
}

// Re-apply when the OS theme changes while "system" is selected.
window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
  if (store.settings.theme === 'system') applyAppearance();
});
window.matchMedia('(prefers-reduced-transparency: reduce)').addEventListener('change', () => {
  if (store.settings.reduceTransparency === 'system') applyAppearance();
});
