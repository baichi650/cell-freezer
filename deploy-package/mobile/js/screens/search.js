// Search: server search with a local fallback over the cached snapshot.

import { api } from '../api.js';
import { localSearch, state } from '../model.js';
import { goBox } from '../router.js';
import { store } from '../store.js';
import { displayPos, esc, icon } from '../util.js';
import { translatedLabel } from '../translation.js';
import { emptyState } from '../ui.js';
import { typeClass, typeLabel } from '../vial.js';

import { htmlText, t } from "../i18n.js";

const view = {
  query: '',
  results: [],
  loading: false,
  error: '',
  localFallback: false,
  session: null,
  // 样本类型筛选（空 = 全部）。类型清单与桌面端一致：细胞/病毒/引物/质粒/菌液/抗体
  type: '',
};

let searchScreen = null;
let searchTimer = 0;
let searchRevision = 0;

const TYPE_FILTERS = [
  { key: '', label: '全部' },
  { key: 'cell', label: '细胞' },
  { key: 'virus', label: '病毒' },
  { key: 'primer', label: '引物' },
  { key: 'plasmid', label: '质粒' },
  { key: 'bacteria', label: '菌液' },
  { key: 'antibody', label: '抗体' },
  { key: 'unknown', label: '未分类' },
];

function typeFilterHtml() {
  return `<div class="type-filters" role="tablist" aria-label="${htmlText("按样本类型筛选")}">
    ${TYPE_FILTERS.map((item) => `
      <button class="type-filter ${view.type === item.key ? 'active' : ''}" type="button"
        role="tab" aria-selected="${view.type === item.key}" data-type-filter="${esc(item.key)}">${htmlText(item.label)}</button>`).join('')}
  </div>`;
}

function applyTypeFilter(items) {
  if (!view.type) return items;
  return items.filter((item) => String(item.type || '').toLowerCase() === view.type);
}

function appbarHtml() {
  return `
    <button class="icon-btn" type="button" data-back aria-label="${htmlText("返回")}">${icon('arrowLeft')}</button>
    <div class="appbar-title"><h1>${htmlText("搜索")}</h1><p>${htmlText("样本名、编号、备注、位置")}</p></div>`;
}

function resultHtml(item) {
  const box = state.boxes[item.boxId];
  const posLabel = item.displayPos
    || displayPos(item.pos, box && box.rowLabels, box && box.colLabels)
    || item.pos;
  return `<button class="search-result" type="button" data-result="${esc(item.boxId)}" data-pos="${esc(item.pos)}">
    <span class="pos-badge">${esc(posLabel)}</span>
    <span style="min-width:0;flex:1">
      <span class="search-result-name">${item.name ? translatedLabel(item.name, item.nameEn) : t("（无名）")}</span>
      <span class="search-result-sub">${translatedLabel(item.folderName || '')} / ${translatedLabel(item.boxName || '', box?.nameEn)}${item.hasAttachments ? t(" · 有附件") : ''}</span>
    </span>
    ${item.type ? `<span class="chip type small ${typeClass(item.type)}">${htmlText(typeLabel(item.type))}</span>` : ''}
    ${icon('chevronRight', 'row-chevron')}
  </button>`;
}

function resultsHtml() {
  const shown = applyTypeFilter(view.results);
  const selectedLabel = t(TYPE_FILTERS.find((item) => item.key === view.type)?.label || '');
  let content = '';
  if (view.loading) {
    content = `<div class="loading-row">
      <div class="skeleton" style="height:72px"></div>
      <div class="skeleton" style="height:72px;opacity:.8"></div>
      <div class="skeleton" style="height:72px;opacity:.6"></div>
    </div>`;
  } else if (!view.query.trim()) {
    content = emptyState(
      view.type ? t("已筛选「{0}」，输入关键词开始搜索", selectedLabel) : t("输入关键词开始搜索"),
      t("有网时搜索全库，无网时搜索已同步的容器。"),
    );
  } else if (shown.length) {
    content = `<div class="tiny muted" style="padding:2px 4px 8px">${htmlText("找到")} ${shown.length} ${htmlText("条")}${view.type ? ` · ${esc(selectedLabel)}` : ''}${view.localFallback ? t(" · 本机缓存") : ''}</div>
      ${shown.map(resultHtml).join('')}`;
  } else {
    content = emptyState(
      view.type ? t("没有找到「{0}」中的{1}", view.query, selectedLabel) : t("没有找到「{0}」", view.query),
      view.type ? t("换个类型或清掉筛选再试。") : t("试试只输入名称的一部分，或换一个关键词。"),
    );
  }
  return `
    ${state.connectionWarning ? ('<div class="banner warn">' + htmlText("离线 · 只搜索本地已同步的容器") + '</div>') : ''}
    ${view.error ? `<div class="banner danger">${esc(view.error)}</div>` : ''}
    ${content}`;
}

function searchControlsHtml() {
  return `
    <div class="search-box">
      <div class="search-input-wrap">
        ${icon('search')}
        <input id="search-input" class="search-input" type="search" placeholder="${htmlText("样本名、编号、备注、位置…")}"
          value="${esc(view.query)}" autocomplete="off" enterkeyhint="search" />
        <button class="search-clear" type="button" data-clear aria-label="${htmlText("清空搜索")}" ${view.query ? '' : 'hidden'}>${icon('x')}</button>
      </div>
      ${typeFilterHtml()}
    </div>`;
}

// Server results come back in index order; rank them like the local index and the
// Android client do (complete match → prefix → substring → container/folder name).
function rankResults(items, query) {
  const q = String(query || '').toLowerCase();
  const score = (item) => {
    const name = String(item.name || '').toLowerCase();
    if (name === q) return 0;
    if (name.startsWith(q)) return 1;
    if (name.includes(q)) return 2;
    if (String(item.boxName || '').toLowerCase().includes(q)) return 3;
    if (String(item.folderName || '').toLowerCase().includes(q)) return 4;
    return 5;
  };
  return items.slice().sort((a, b) => score(a) - score(b));
}

function cancelSearch() {
  clearTimeout(searchTimer);
  searchTimer = 0;
  searchRevision += 1;
}

function renderResults(screen) {
  const scrollTop = screen.el.scrollTop;
  screen.results.innerHTML = resultsHtml();
  screen.el.scrollTop = scrollTop;
}

async function runSearch(screen) {
  if (screen !== searchScreen) return;
  const query = view.query.trim();
  const revision = ++searchRevision;
  const current = () => screen === searchScreen && revision === searchRevision && view.session === store.session;
  view.error = '';
  if (!query) {
    view.results = [];
    view.loading = false;
    view.localFallback = false;
    renderResults(screen);
    return;
  }
  if (state.offline) {
    view.results = localSearch(query);
    view.loading = false;
    view.localFallback = true;
    renderResults(screen);
    return;
  }
  view.loading = true;
  renderResults(screen);
  try {
    const response = await api.search(query);
    if (!current()) return;
    const items = Array.isArray(response.items) ? response.items : [];
    view.results = state.offline ? localSearch(query) : rankResults(items, query).slice(0, 200);
    view.localFallback = state.offline;
  } catch (error) {
    if (!current()) return;
    view.results = localSearch(query);
    view.localFallback = true;
    if (!state.offline) {
      view.error = t("在线搜索失败，已改用本机缓存：{0}", error.message);
    }
  } finally {
    if (current()) {
      view.loading = false;
      renderResults(screen);
    }
  }
}

export function disposeSearch() {
  if (!searchScreen) return;
  cancelSearch();
  searchScreen = null;
  view.loading = false;
}

export function renderSearch(ctx) {
  const appbar = document.getElementById('appbar');
  appbar.innerHTML = appbarHtml();
  appbar.querySelector('[data-back]').addEventListener('click', () => ctx.back());
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');

  if (!searchScreen) {
    if (view.session !== store.session) {
      view.session = store.session;
      view.query = '';
      view.type = '';
    }
    el.innerHTML = `<div class="view-inner">${searchControlsHtml()}<div id="search-results"></div></div>`;
    const input = el.querySelector('#search-input');
    searchScreen = { el, input, results: el.querySelector('#search-results'), offline: state.offline };
    bind(searchScreen);
    runSearch(searchScreen);
    if (!view.query) input.focus({ preventScroll: true });
    return;
  }

  const screen = searchScreen;
  if (screen.offline !== state.offline) {
    screen.offline = state.offline;
    cancelSearch();
    runSearch(screen);
  } else {
    renderResults(screen);
  }
}

function bind(screen) {
  const { el, input, results } = screen;
  const clear = el.querySelector('[data-clear]');
  let composing = false;
  function acceptInput(immediate = false) {
    clear.hidden = input.value === '';
    if (!immediate && view.query === input.value) return;
    view.query = input.value;
    cancelSearch();
    if (immediate || !view.query.trim()) {
      runSearch(screen);
    } else {
      searchTimer = setTimeout(() => runSearch(screen), 250);
    }
  }
  input.addEventListener('compositionstart', () => {
    composing = true;
  });
  input.addEventListener('compositionend', () => {
    composing = false;
    acceptInput();
  });
  input.addEventListener('input', (event) => {
    if (!composing && !event.isComposing) acceptInput();
  });
  input.addEventListener('keydown', (event) => {
    // Some mobile IMEs report Enter with keyCode 229 while confirming a candidate.
    if (event.key !== 'Enter' || composing || event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    acceptInput(true);
  });
  clear.addEventListener('click', () => {
    input.value = '';
    acceptInput(true);
    input.focus({ preventScroll: true });
  });
  const filters = el.querySelectorAll('[data-type-filter]');
  filters.forEach((button) => {
    button.addEventListener('click', () => {
      view.type = button.dataset.typeFilter || '';
      filters.forEach((filter) => {
        const active = filter.dataset.typeFilter === view.type;
        filter.classList.toggle('active', active);
        filter.setAttribute('aria-selected', String(active));
      });
      renderResults(screen);
    });
  });
  results.addEventListener('click', (event) => {
    const button = event.target.closest('[data-result]');
    if (button) goBox(button.dataset.result, button.dataset.pos);
  });
}
