// Folder tree sidebar: scope filter, expandable folders, recent boxes and the
// create/manage affordances. Mirrors the Android drawer: selecting a folder
// keeps the drawer open; opening a box is the action that closes it.

import {
  boxName, buildFolderTree, childrenOf, folderColor, folderName,
  isEffectivelyPrivate, isInventoryReadOnly, state,
} from '../model.js';
import { esc, icon, pct } from '../util.js';
import { toast } from '../ui.js';
import { boxCapacity, occupiedCount } from '../vial.js';

import { htmlText, t } from "../i18n.js";

const expanded = new Set();
// 显式收起过的分支：优先于"选中项自动展开"，否则选中的文件夹永远收不起来
//（与安卓 FolderTreeDrawer 的 collapsedFolderIds 同一语义，需求 3-2）。
const collapsed = new Set();

export function ensureExpanded(folderId) {
  const seen = new Set();
  let current = folderId;
  while (current && !seen.has(current)) {
    seen.add(current);
    expanded.add(current);
    const folder = state.folderMap[current];
    current = folder ? folder.parentId : null;
  }
}

function folderRow(node, depth, handlers, scope, openIds) {
  const folder = node.folder;
  const hasChildren = node.children.length > 0 || node.boxes.length > 0;
  const isOpen = openIds.has(folder.id);
  const canRead = !folder._noAccess && !folder._placeholder;
  const selected = folder.id === handlers.selectedFolderId;
  const privateFlag = isEffectivelyPrivate(folder.id, 'folder');
  const count = node.children.length + node.boxes.length;
  const pad = 8 + depth * 15;

  return `
    <div class="tree-row${selected ? ' selected' : ''}" data-folder="${esc(folder.id)}" data-has-children="${hasChildren ? '1' : '0'}" style="padding-left:${pad}px" role="treeitem" aria-expanded="${hasChildren ? isOpen : 'false'}" aria-selected="${selected}">
      <button class="tree-arrow ${hasChildren ? '' : 'empty'}" type="button" data-toggle="${esc(folder.id)}" aria-label="${isOpen ? t("收起") : t("展开")}" ${hasChildren ? '' : 'tabindex="-1"'}>
        ${hasChildren ? icon(isOpen ? 'chevronDown' : 'chevronRight') : ''}
      </button>
      <span class="tree-folder-icon" style="color:${folderColor(folder.id)}">${icon(privateFlag ? 'lock' : 'folder')}</span>
      <span class="tree-row-main">
        <span class="tree-name ${canRead ? '' : 'locked'}">${esc(folderName(folder))}</span>
        <span class="tree-sub">${canRead ? t("{0} 盒", Number(folder.totalBoxes ?? node.boxes.length)) : t("无权访问")}</span>
      </span>
      ${canRead && !isInventoryReadOnly() ? `<button class="tree-more" type="button" data-manage-folder="${esc(folder.id)}" aria-label="${htmlText("管理文件夹")}">${icon('more')}</button>` : ''}
    </div>
    ${isOpen ? `
      <div class="tree-children" role="group">
        ${node.boxes.map((box) => boxRow(box, depth + 1, handlers)).join('')}
        ${node.children.map((child) => folderRow(child, depth + 1, handlers, scope, openIds)).join('')}
      </div>` : ''}`;
}

function boxRow(box, depth) {
  const used = occupiedCount(box);
  const capacity = boxCapacity(box);
  const percent = pct(used, capacity);
  const pad = 8 + depth * 15 + 22;
  return `
    <div class="tree-row tree-box" data-box="${esc(box.id)}" role="treeitem" style="padding-left:${pad}px" tabindex="0">
      <span class="tree-box-icon" style="color:${percent >= 100 ? '#ef4444' : percent > 0 ? '#22c55e' : '#a1a1aa'}">${icon('box')}</span>
      <span class="tree-row-main">
        <span class="tree-name">${esc(boxName(box))}</span>
        <span class="tree-sub">${box.rows}×${box.cols} · ${used}/${capacity}</span>
      </span>
      <span class="tree-box-pct">${percent}%</span>
      ${isInventoryReadOnly() ? '' : `<button class="tree-more" type="button" data-manage-box="${esc(box.id)}" aria-label="${htmlText("管理容器")}">${icon('more')}</button>`}
    </div>`;
}

export function renderSidebar(container, options = {}) {
  const {
    query = '', scope = 'all', selectedFolderId = null,
    onSelectFolder = () => {}, onOpenBox = () => {},
    onCreateFolder = () => {}, onCreateBox = () => {},
    onManageFolder = () => {}, onManageBox = () => {},
    onLongPressFolder = onManageFolder, onLongPressBox = onManageBox,
    onScopeChange = () => {}, onClose = () => {},
  } = options;

  // 默认所有文件夹收起。仅保留用户显式展开项与当前选择所需的祖先链。
  // 不能在首次 render 时自动展开冰箱根节点。
  // 展开状态 = 显式展开 ∪ 选中项的祖先链 ∪ 选中项本身；显式收起优先。
  // （原来每次渲染都 ensureExpanded(selectedFolderId)，选中的文件夹永远收不起来）
  const openIds = new Set();
  const markOpen = (id) => { if (id && !collapsed.has(id)) openIds.add(id); };
  for (const id of expanded) markOpen(id);
  if (selectedFolderId) {
    let current = selectedFolderId;
    const seen = new Set();
    while (current && !seen.has(current)) {
      seen.add(current);
      markOpen(current);
      const folder = state.folderMap[current];
      current = folder ? folder.parentId : null;
    }
  }

  const roots = buildFolderTree(scope, query);
  const recentIds = Array.isArray(state.preferences.recentBoxIds) ? state.preferences.recentBoxIds : [];
  const recent = recentIds.map((id) => state.boxes[id]).filter(Boolean).slice(0, 8);
  const totalFolders = state.folders.length;
  const totalBoxes = Object.keys(state.boxes).length;
  const scrollTop = container.querySelector('.sidebar-scroll')?.scrollTop || 0;

  container.innerHTML = `
    <div class="sidebar-inner">
      <div class="sidebar-head">
        <span class="sidebar-title">${htmlText("文件树")}</span>
        <span class="spacer"></span>
        <button class="icon-btn" type="button" data-tree-search aria-label="${htmlText("搜索文件夹")}">${icon('search')}</button>
        <button class="icon-btn sidebar-close" type="button" data-tree-close aria-label="${htmlText("关闭目录")}">${icon('x')}</button>
      </div>
      <div class="sidebar-filter" ${query ? '' : 'hidden'}>
        <input id="tree-filter" type="search" placeholder="${htmlText("搜索文件夹")}" value="${esc(query)}" autocomplete="off" />
      </div>
      <div class="sidebar-scroll" role="tree" aria-label="${htmlText("文件夹树")}">
        <div class="tree-row tree-root ${selectedFolderId ? '' : 'selected'}" data-folder-root tabindex="0">
          <span class="tree-arrow"></span>
          <span class="tree-folder-icon" style="color:#69c0ff">${icon('layers')}</span>
          <span class="tree-row-main"><span class="tree-name">${htmlText("根目录")}</span><span class="tree-sub">${totalFolders} ${htmlText("个位置 ·")} ${totalBoxes} ${htmlText("个容器")}</span></span>
        </div>

        ${recent.length ? `
          <button class="tree-section-toggle" type="button" data-recent-toggle aria-expanded="false">
            <span>${htmlText("最近打开")}</span><span class="tree-count">${recent.length}</span>${icon('chevronDown')}
          </button>
          <div class="tree-recent" hidden>
            ${recent.map((box) => boxRow(box, 0)).join('')}
          </div>` : ''}

        ${roots.length ? roots.map((node) => folderRow(node, 0, options, scope, openIds)).join('') : `
          <div class="center-note">${query
            ? t("没有匹配的文件夹")
            : scope === 'private'
              ? t("没有私密文件夹")
              : t("还没有位置，先在网页端创建文件夹并同步")}</div>`}
      </div>
      <div class="sidebar-foot">
        <select class="scope-select" data-scope aria-label="${htmlText("可见范围")}">
          <option value="all" ${scope === 'all' ? 'selected' : ''}>${htmlText("全部")}</option>
          <option value="public" ${scope === 'public' ? 'selected' : ''}>${htmlText("公开")}</option>
          <option value="private" ${scope === 'private' ? 'selected' : ''}>${htmlText("私密")}</option>
        </select>
        <span class="spacer"></span>
        <button class="btn btn-sm btn-quiet" type="button" data-new-folder title="${htmlText("新建文件夹")}" ${isInventoryReadOnly() ? 'disabled' : ''}>${icon('folder')}${htmlText("文件夹")}</button>
        <button class="btn btn-sm btn-primary" type="button" data-new-box title="${htmlText("新建容器")}" ${selectedFolderId && !isInventoryReadOnly() ? '' : 'disabled'}>${icon('box')}${htmlText("容器")}</button>
      </div>
    </div>`;

  // ------------------------------------------------------------- listeners --
  container.querySelector('.sidebar-scroll').scrollTop = scrollTop;
  container.querySelector('[data-tree-close]')?.addEventListener('click', onClose);
  container.querySelector('[data-tree-search]')?.addEventListener('click', () => {
    const filter = container.querySelector('.sidebar-filter');
    if (!filter) return;
    filter.hidden = !filter.hidden;
    if (!filter.hidden) filter.querySelector('input')?.focus();
  });
  const filter = container.querySelector('#tree-filter');
  if (filter) {
    filter.addEventListener('input', () => {
      const value = filter.value;
      const cursor = value.length;
      renderSidebar(container, { ...options, query: value });
      const next = container.querySelector('#tree-filter');
      if (next) { next.focus(); next.setSelectionRange(cursor, cursor); }
    });
  }
  container.querySelector('[data-recent-toggle]')?.addEventListener('click', (event) => {
    const button = event.currentTarget;
    const list = container.querySelector('.tree-recent');
    if (!list) return;
    list.hidden = !list.hidden;
    button.setAttribute('aria-expanded', String(!list.hidden));
  });
  container.querySelector('[data-scope]')?.addEventListener('change', (event) => {
    onScopeChange(event.target.value);
  });
  container.querySelector('[data-new-folder]')?.addEventListener('click', () => onCreateFolder());
  container.querySelector('[data-new-box]')?.addEventListener('click', () => {
    if (!selectedFolderId) { toast(t("先选择一个文件夹")); return; }
    onCreateBox(selectedFolderId);
  });

  container.querySelectorAll('[data-toggle]').forEach((button) => {
    button.addEventListener('click', (event) => {
      event.stopPropagation();
      const id = button.dataset.toggle;
      const row = button.closest('[data-folder]');
      const isOpen = row ? row.getAttribute('aria-expanded') === 'true' : expanded.has(id);
      if (isOpen) { expanded.delete(id); collapsed.add(id); }
      else { expanded.add(id); collapsed.delete(id); }
      renderSidebar(container, options);
    });
  });

  container.querySelectorAll('[data-folder]').forEach((row) => {
    const id = row.dataset.folder;
    // 点整行（名字）既选中该文件夹，也切换展开状态：与桌面 handleFolderTreeItemClick /
    // 安卓 FolderTreeDrawer 一致，所以"收不起来"的分支再点一下就收起（需求 3-2）。
    row.addEventListener('click', (event) => {
      if (event.target.closest('[data-toggle]') || event.target.closest('[data-manage-folder]')) return;
      if (row.dataset.hasChildren === '1') {
        const isOpen = row.getAttribute('aria-expanded') === 'true';
        if (isOpen) { expanded.delete(id); collapsed.add(id); }
        else { expanded.add(id); collapsed.delete(id); }
      }
      container.querySelectorAll('[data-folder]').forEach((item) => item.classList.toggle('selected', item === row));
      onSelectFolder(id);
    });
    row.addEventListener('dblclick', () => { expanded.add(id); collapsed.delete(id); renderSidebar(container, options); });
    row.addEventListener('contextmenu', (event) => {
      if (!row.querySelector('[data-manage-folder]')) return;
      event.preventDefault();
      onLongPressFolder(id);
    });
  });

  container.querySelector('[data-folder-root]')?.addEventListener('click', () => {
    container.querySelectorAll('[data-folder], [data-folder-root]').forEach((item) => item.classList.remove('selected'));
    container.querySelector('[data-folder-root]')?.classList.add('selected');
    onSelectFolder(null);
  });

  container.querySelectorAll('[data-box]').forEach((row) => {
    const id = row.dataset.box;
    row.addEventListener('click', (event) => {
      if (event.target.closest('[data-manage-box]')) return;
      onOpenBox(id);
    });
    row.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); onOpenBox(id); }
    });
    row.addEventListener('contextmenu', (event) => {
      event.preventDefault();
      onLongPressBox(id);
    });
  });

  container.querySelectorAll('[data-manage-folder]').forEach((button) => {
    button.addEventListener('click', (event) => {
      event.stopPropagation();
      onManageFolder(button.dataset.manageFolder);
    });
  });
  container.querySelectorAll('[data-manage-box]').forEach((button) => {
    button.addEventListener('click', (event) => {
      event.stopPropagation();
      onManageBox(button.dataset.manageBox);
    });
  });
}

