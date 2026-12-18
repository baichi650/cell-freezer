// Create / rename / move / visibility dialogs. Every mutation goes through the
// whole-state save path, so the sheet always reports the server's answer.

import {
  allDescendantFolders, boxName, can, folderColor, folderName, folderPathText,
  isAdmin, isEffectivelyPrivate, state,
} from '../model.js';
import {
  createBox, createFolder, createRack, moveBox, moveFolder, renameBox, renameFolder,
  setBoxVisibility, setFolderVisibility,
} from '../write.js';
import { store } from '../store.js';
import { esc, icon, textOf } from '../util.js';
import { openSheet, setBusy, toast } from '../ui.js';

import { htmlText, t } from "../i18n.js";

function folderOptions(excludeIds = new Set()) {
  const rows = [];
  const walk = (parentId, depth) => {
    for (const folder of state.folders.filter((f) => (f.parentId || null) === (parentId || null))) {
      if (excludeIds.has(folder.id)) continue;
      rows.push({ folder, depth });
      walk(folder.id, depth + 1);
    }
  };
  walk(null, 0);
  return rows;
}

function applyManageMode(sheet, mode) {
  if (!mode || mode === 'all') return;
  const keep = mode === 'rename' ? ['name'] : mode === 'move' ? ['move'] : [];
  sheet.body.querySelectorAll('[data-field]').forEach((field) => {
    field.hidden = !keep.includes(field.dataset.field);
  });
}

function folderPickerTree(rows) {
  const byId = new Map(rows.map(({ folder }) => [String(folder.id), folder]));
  const children = new Map();
  const roots = [];
  rows.forEach(({ folder }) => {
    const parentId = folder.parentId ? String(folder.parentId) : '';
    if (parentId && byId.has(parentId)) {
      if (!children.has(parentId)) children.set(parentId, []);
      children.get(parentId).push(folder);
    } else {
      roots.push(folder);
    }
  });
  return { children, roots };
}

function folderPickerRows(tree, selected, expanded, depth = 0) {
  return tree.roots.map((folder) => {
    const value = String(folder.id);
    const active = value === selected;
    const kids = tree.children.get(value) || [];
    const open = expanded.has(value);
    const privateFlag = isEffectivelyPrivate(value, 'folder');
    const row = `<div class="move-target${active ? ' selected' : ''}" role="radio" tabindex="0" aria-checked="${active}" data-move-target-value="${esc(value)}" style="--move-depth:${depth}">
      <span class="move-target-toggle-slot">${kids.length ? `<button class="move-target-toggle" type="button" data-move-toggle="${esc(value)}" aria-label="${htmlText(open ? "收起" : "展开")}" aria-expanded="${open}">${icon(open ? 'chevronDown' : 'chevronRight')}</button>` : ''}</span>
      <span class="move-target-icon" style="color:${folderColor(value)}">${icon(privateFlag ? 'lock' : 'folder')}</span>
      <span class="move-target-name">${esc(folderName(folder))}</span>
      <span class="move-target-check" aria-hidden="true"></span>
    </div>`;
    return row + (open ? folderPickerRows({ roots: kids, children: tree.children }, selected, expanded, depth + 1) : '');
  }).join('');
}

function rootPickerRow(selected) {
  return `<div class="move-target${selected ? '' : ' selected'}" role="radio" tabindex="0" aria-checked="${!selected}" data-move-target-value="" style="--move-depth:0">
    <span class="move-target-toggle-slot"></span>
    <span class="move-target-icon" style="color:#69c0ff">${icon('layers')}</span>
    <span class="move-target-name">${htmlText("根目录")}</span>
    <span class="move-target-check" aria-hidden="true"></span>
  </div>`;
}

function bindMovePicker(sheet, initial, rows) {
  let target = String(initial || '');
  const expanded = new Set();
  const tree = folderPickerTree(rows);
  const picker = sheet.body.querySelector('[data-move-picker]');
  const render = () => {
    if (picker) picker.innerHTML = rootPickerRow(target) + folderPickerRows(tree, target, expanded);
  };
  picker?.addEventListener('click', (event) => {
    const toggle = event.target.closest('[data-move-toggle]');
    if (toggle) {
      event.stopPropagation();
      const id = toggle.dataset.moveToggle;
      if (expanded.has(id)) expanded.delete(id); else expanded.add(id);
      render();
      return;
    }
    const button = event.target.closest('[data-move-target-value]');
    if (!button || button.disabled) return;
    target = button.dataset.moveTargetValue || '';
    picker.querySelectorAll('[data-move-target-value]').forEach((entry) => {
      const active = entry === button;
      entry.classList.toggle('selected', active);
      entry.setAttribute('aria-checked', String(active));
    });
  });
  picker?.addEventListener('keydown', (event) => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    if (event.target.closest('[data-move-toggle]')) return;
    const row = event.target.closest('[data-move-target-value]');
    if (!row) return;
    event.preventDefault();
    row.click();
  });
  return { value: () => target || null };
}

function folderPickerHtml(rows, selectedId) {
  const tree = folderPickerTree(rows);
  const selected = String(selectedId || '');
  return `<div class="move-picker" data-move-picker role="radiogroup" aria-label="${htmlText("选择位置")}">
    ${rootPickerRow(selected)}
    ${folderPickerRows(tree, selected, new Set())}
  </div>`;
}

export function openCreateFolder(parentId, ctx, options = {}) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const canPrivate = can('userCanMakePrivateFolder');
  const sheet = openSheet({
    title: t("新建文件夹"),
    subtitle: `位置：${parentId ? folderPathText(parentId, ' / ') : t("根目录")}`,
    body: `
      <div class="form-grid">
        <div class="form-field">
          <label for="new-folder-name">${htmlText("名称")}</label>
          <input id="new-folder-name" class="input" type="text" placeholder="${htmlText("例如 液氮区")}" maxlength="60" />
        </div>
        <div class="form-field">
          <label>${htmlText("可见性")}</label>
          <div class="segmented" data-visibility>
            <button type="button" data-value="public" class="active">${htmlText("公开")}</button>
            <button type="button" data-value="private" ${canPrivate ? '' : 'disabled'}>${htmlText("私密")}</button>
          </div>
          <p class="field-note">${canPrivate ? t("私密文件夹仅自己（和管理员）可见。") : t("当前账号没有创建私密文件夹的权限。")}</p>
        </div>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("创建") + '</button>'),
  });
  let visibility = 'public';
  sheet.body.querySelector('[data-visibility]').addEventListener('click', (event) => {
    const button = event.target.closest('button[data-value]');
    if (!button || button.disabled) return;
    visibility = button.dataset.value;
    sheet.body.querySelectorAll('[data-visibility] button').forEach((item) => item.classList.toggle('active', item === button));
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const name = textOf(sheet.body.querySelector('#new-folder-name').value);
    const error = sheet.body.querySelector('[data-error]');
    if (!name) { error.textContent = t("请输入名称"); return; }
    setBusy(submit, true, t("创建中…"));
    error.textContent = '';
    try {
      const result = await createFolder({ name, parentId, isPrivate: visibility === 'private', rackPosition: options.rackPosition || null });
      if (!result.ok) { error.textContent = result.message || t("创建失败"); return; }
      sheet.close();
      toast(t("文件夹已创建"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh({ selectFolder: result.id });
    } catch (err) {
      error.textContent = err.message || t("创建失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

export function openCreateBox(folderId, ctx, options = {}) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const canPrivate = can('userCanMakePrivateBox');
  const sheet = openSheet({
    title: t("新建容器"),
    subtitle: `位置：${folderPathText(folderId, ' / ') || t("根目录")}`,
    body: `
      <div class="form-grid">
        <div class="form-field">
          <label for="new-box-name">${htmlText("名称")}</label>
          <input id="new-box-name" class="input" type="text" placeholder="${htmlText("例如 张慧梨菌液-2")}" maxlength="60" />
        </div>
        <div class="form-two">
          <div class="form-field"><label for="new-box-rows">${htmlText("行")}</label><input id="new-box-rows" class="input" type="number" min="1" max="26" value="9" inputmode="numeric" /></div>
          <div class="form-field"><label for="new-box-cols">${htmlText("列")}</label><input id="new-box-cols" class="input" type="number" min="1" max="99" value="9" inputmode="numeric" /></div>
        </div>
        <div class="form-field">
          <label>${htmlText("可见性")}</label>
          <div class="segmented" data-visibility>
            <button type="button" data-value="public" class="active">${htmlText("公开")}</button>
            <button type="button" data-value="private" ${canPrivate ? '' : 'disabled'}>${htmlText("私密")}</button>
          </div>
          <p class="field-note">${htmlText("行 1–26，列 1–99。私密容器仅自己（和管理员）可见。")}</p>
        </div>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("创建") + '</button>'),
  });
  let visibility = 'public';
  sheet.body.querySelector('[data-visibility]').addEventListener('click', (event) => {
    const button = event.target.closest('button[data-value]');
    if (!button || button.disabled) return;
    visibility = button.dataset.value;
    sheet.body.querySelectorAll('[data-visibility] button').forEach((item) => item.classList.toggle('active', item === button));
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const name = textOf(sheet.body.querySelector('#new-box-name').value);
    const rows = Number(sheet.body.querySelector('#new-box-rows').value);
    const cols = Number(sheet.body.querySelector('#new-box-cols').value);
    const error = sheet.body.querySelector('[data-error]');
    error.textContent = '';
    if (!name) { error.textContent = t("请输入名称"); return; }
    if (!(rows >= 1 && rows <= 26) || !(cols >= 1 && cols <= 99)) {
      error.textContent = t("行 1–26，列 1–99");
      return;
    }
    setBusy(submit, true, t("创建中…"));
    try {
      const result = await createBox({
        name, folderId, rows, cols, isPrivate: visibility === 'private',
        rackPosition: options.rackPosition || null,
        h80Position: options.h80Position || null,
        ln2Position: options.ln2Position || null,
      });
      if (!result.ok) { error.textContent = result.message || t("创建失败"); return; }
      sheet.close();
      toast(t("容器已创建"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh();
    } catch (err) {
      error.textContent = err.message || t("创建失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

export function openCreateRack(model, ctx, kind) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  if (!model || !model.folder) return;
  const isLn2 = kind === 'ln2';
  const emptyDrawer = isLn2 ? null : (model.racks || []).find((rack) => !rack.mapped);
  const nextDrawerIndex = emptyDrawer ? emptyDrawer.index : (model.racks || []).length;
  if (!isLn2 && nextDrawerIndex >= 20) {
    toast(t("最多支持 20 个抽屉"), 'info', 2400);
    return;
  }
  const defaultSlots = Math.max(1, Math.min(40, Number(model.folder.ln2SlotCount) || 6));
  const drawerNote = emptyDrawer
    ? t("将映射到抽屉 {0}。", emptyDrawer.index + 1)
    : t("将新增抽屉 {0}，并扩大该冰箱的抽屉数。", nextDrawerIndex + 1);
  const sheet = openSheet({
    title: isLn2 ? t("新建提篮") : t("新建抽屉架"),
    subtitle: `位置：${model.name}`,
    body: `
      <div class="form-grid">
        <div class="form-field">
          <label for="new-rack-name">${htmlText("名称")}</label>
          <input id="new-rack-name" class="input" type="text" placeholder="${htmlText(isLn2 ? "例如 3 号提篮" : "例如 抽屉三")}" maxlength="60" />
        </div>
        ${isLn2 ? `<div class="form-field">
          <label for="new-rack-slots">${htmlText("格位数")}</label>
          <input id="new-rack-slots" class="input" type="number" min="1" max="40" value="${defaultSlots}" inputmode="numeric" />
          <p class="field-note">${htmlText("1–40 格。创建后可长按空位放入容器。")}</p>
        </div>` : `<p class="field-note">${htmlText(drawerNote)}</p>`}
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("创建") + '</button>'),
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const name = textOf(sheet.body.querySelector('#new-rack-name').value);
    const error = sheet.body.querySelector('[data-error]');
    if (!name) { error.textContent = t("请输入名称"); return; }
    const slotCount = isLn2 ? Number(sheet.body.querySelector('#new-rack-slots').value) : 0;
    if (isLn2 && !(slotCount >= 1 && slotCount <= 40)) {
      error.textContent = t("格位数需为 1–40");
      return;
    }
    setBusy(submit, true, t("创建中…"));
    error.textContent = '';
    try {
      const result = await createRack({
        fridgeId: model.id,
        name,
        spec: isLn2 ? 'ln2' : 'h80',
        slotCount,
        drawerIndex: isLn2 ? null : nextDrawerIndex,
      });
      if (!result.ok) { error.textContent = result.message || t("创建失败"); return; }
      sheet.close();
      toast(isLn2 ? t("提篮已创建") : t("抽屉架已创建"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh();
    } catch (err) {
      error.textContent = err.message || t("创建失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

export function openNodeActions(kind, id, ctx) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const isBox = kind === 'box';
  const item = isBox ? state.boxes[id] : state.folderMap[id];
  if (!item) { toast(t(isBox ? "容器不存在或无权访问" : "文件夹不存在或无权访问"), 'error'); return; }
  const canRename = can(isBox ? 'userCanRenameBox' : 'userCanRenameFolder');
  const canMove = can(isBox ? 'userCanMoveBox' : 'userCanMoveFolder') && !(kind === 'folder' && id === 'default');
  const privateNow = item.visibility === 'private';
  const ownerName = (state.user && state.user.username) || '';
  const canShare = privateNow
    ? (can(isBox ? 'userCanChangeBoxVisibility' : 'userCanChangeFolderVisibility') || item.ownerUsername === ownerName)
    : can(isBox ? 'userCanMakePrivateBox' : 'userCanMakePrivateFolder');
  const title = isBox ? boxName(item) : folderName(item);
  const sheet = openSheet({
    title: t("选择操作"),
    subtitle: title,
    body: `<div class="group-card">
      ${canRename ? `<button class="row tappable" type="button" data-node-action="rename"><span class="row-main"><span class="row-title">${htmlText("重命名")}</span><span class="row-sub">${htmlText("只修改名称")}</span></span>${icon('chevronRight', 'row-chevron')}</button>` : ''}
      ${canMove ? `<button class="row tappable" type="button" data-node-action="move"><span class="row-main"><span class="row-title">${htmlText("移动")}</span><span class="row-sub">${htmlText("选择新的所属位置")}</span></span>${icon('chevronRight', 'row-chevron')}</button>` : ''}
      ${canShare ? `<button class="row tappable" type="button" data-node-action="visibility"><span class="row-main"><span class="row-title">${htmlText("可见性")}</span><span class="row-sub">${htmlText("只修改公开 / 私密")}</span></span>${icon('chevronRight', 'row-chevron')}</button>` : ''}
    </div>`,
    foot: `<button class="btn btn-quiet" type="button" data-node-cancel>${htmlText("取消")}</button>`,
  });
  sheet.foot.querySelector('[data-node-cancel]')?.addEventListener('click', () => sheet.close());
  sheet.body.querySelectorAll('[data-node-action]').forEach((button) => {
    button.addEventListener('click', () => {
      const action = button.dataset.nodeAction;
      sheet.close();
      if (action === 'visibility') {
        openNodeVisibility(kind, id, ctx);
        return;
      }
      const mode = action === 'rename' ? 'rename' : 'move';
      if (isBox) openManageBox(id, ctx, { mode });
      else openManageFolder(id, ctx, { mode });
    });
  });
}

export function openNodeVisibility(kind, id, ctx) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const isBox = kind === 'box';
  const item = isBox ? state.boxes[id] : state.folderMap[id];
  if (!item) { toast(t(isBox ? "容器不存在或无权访问" : "文件夹不存在或无权访问"), 'error'); return; }
  const privateNow = item.visibility === 'private';
  const ownerName = (state.user && state.user.username) || '';
  const canShare = privateNow
    ? (can(isBox ? 'userCanChangeBoxVisibility' : 'userCanChangeFolderVisibility') || item.ownerUsername === ownerName)
    : can(isBox ? 'userCanMakePrivateBox' : 'userCanMakePrivateFolder');
  if (!canShare) { toast(t("当前账号没有修改可见性的权限"), 'error'); return; }
  const title = isBox ? boxName(item) : folderName(item);
  let visibility = privateNow ? 'private' : 'public';
  const sheet = openSheet({
    title: t("修改可见性"),
    subtitle: title,
    body: `<div class="form-grid">
      <div class="form-field">
        <div class="segmented" data-visibility>
          <button type="button" data-value="public" class="${privateNow ? '' : 'active'}">${htmlText("公开")}</button>
          <button type="button" data-value="private" class="${privateNow ? 'active' : ''}">${htmlText("私密")}</button>
        </div>
        <p class="field-note">${htmlText(isBox ? "只修改容器可见性，不会移动孔位数据。" : "私密会沿子文件夹与容器级联；公开只作用于当前文件夹。")}</p>
      </div>
      <p class="form-error" data-error></p>
    </div>`,
    foot: `<button class="btn btn-quiet" type="button" data-cancel>${htmlText("取消")}</button><button class="btn btn-primary" type="button" data-submit>${htmlText("保存")}</button>`,
  });
  sheet.body.querySelector('[data-visibility]')?.addEventListener('click', (event) => {
    const button = event.target.closest('button[data-value]');
    if (!button) return;
    visibility = button.dataset.value;
    sheet.body.querySelectorAll('[data-visibility] button').forEach((entry) => entry.classList.toggle('active', entry === button));
  });
  sheet.foot.querySelector('[data-cancel]')?.addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit?.addEventListener('click', async () => {
    const error = sheet.body.querySelector('[data-error]');
    error.textContent = '';
    setBusy(submit, true, t("保存中…"));
    try {
      const result = isBox
        ? await setBoxVisibility(id, visibility === 'private')
        : await setFolderVisibility(id, visibility === 'private');
      if (!result.ok) { error.textContent = result.message || t("可见性修改失败"); return; }
      sheet.close();
      toast(t("已保存"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh();
    } catch (err) {
      error.textContent = err.message || t("保存失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

export function openManageFolder(folderId, ctx, options = {}) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const folder = state.folderMap[folderId];
  if (!folder) { toast(t("文件夹不存在或无权访问"), 'error'); return; }
  const isDefault = folderId === 'default';
  const hidden = new Set([folderId]);
  allDescendantFolders(folderId, false).forEach((item) => hidden.add(item.id));
  const rows = folderOptions(hidden);
  const privateNow = folder.visibility === 'private';
  const canRename = can('userCanRenameFolder');
  const canMove = can('userCanMoveFolder') && !isDefault;
  const ownerName = (state.user && state.user.username) || '';
  const canShare = privateNow
    ? (can('userCanChangeFolderVisibility') || folder.ownerUsername === ownerName)
    : can('userCanMakePrivateFolder');

  const sheet = openSheet({
    title: t("管理文件夹"),
    subtitle: folderPathText(folderId, ' / '),
    body: `
      <div class="form-grid">
        <div class="form-field" data-field="name">
          <label for="manage-folder-name">${htmlText("名称")}</label>
          <input id="manage-folder-name" class="input" type="text" value="${esc(folder.name)}" ${canRename ? '' : 'disabled'} />
        </div>
        <div class="form-field" data-field="move">
          <label>${htmlText("移动位置")}</label>
          ${folderPickerHtml(rows, folder.parentId || '')}
          ${!canMove ? ('<p class="field-note">' + htmlText("默认位置不能移动，或当前账号没有移动权限。") + '</p>') : ''}
        </div>
        <div class="form-field" data-field="visibility">
          <label>${htmlText("可见性")}</label>
          <div class="segmented" data-visibility>
            <button type="button" data-value="public" class="${privateNow ? '' : 'active'}" ${canShare ? '' : 'disabled'}>${htmlText("公开")}</button>
            <button type="button" data-value="private" class="${privateNow ? 'active' : ''}" ${canShare ? '' : 'disabled'}>${htmlText("私密")}</button>
          </div>
          <p class="field-note">${htmlText("私密会沿子文件夹与容器级联；公开只会作用于当前文件夹。")}</p>
        </div>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("保存") + '</button>'),
  });
  applyManageMode(sheet, options.mode);
  const moveTarget = bindMovePicker(sheet, folder.parentId || '', rows);
  if (!canMove) sheet.body.querySelectorAll('[data-move-target-value]').forEach((button) => { button.disabled = true; });
  let visibility = privateNow ? 'private' : 'public';
  sheet.body.querySelector('[data-visibility]').addEventListener('click', (event) => {
    const button = event.target.closest('button[data-value]');
    if (!button || button.disabled) return;
    visibility = button.dataset.value;
    sheet.body.querySelectorAll('[data-visibility] button').forEach((item) => item.classList.toggle('active', item === button));
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const error = sheet.body.querySelector('[data-error]');
    const name = textOf(sheet.body.querySelector('#manage-folder-name').value);
    const targetParent = moveTarget.value();
    error.textContent = '';
    if (canRename && !name) { error.textContent = t("名称不能为空"); return; }
    setBusy(submit, true, t("保存中…"));
    try {
      if (canRename && name !== folder.name) {
        const result = await renameFolder(folderId, name);
        if (!result.ok) { error.textContent = result.message || t("重命名失败"); return; }
      }
      if (canMove && targetParent !== (folder.parentId || null)) {
        const result = await moveFolder(folderId, targetParent);
        if (!result.ok) { error.textContent = result.message || t("移动失败"); return; }
      }
      if (canShare && visibility !== (privateNow ? 'private' : 'public')) {
        const result = await setFolderVisibility(folderId, visibility === 'private');
        if (!result.ok) { error.textContent = result.message || t("可见性修改失败"); return; }
      }
      sheet.close();
      toast(t("已保存"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh();
    } catch (err) {
      error.textContent = err.message || t("保存失败");
    } finally {
      setBusy(submit, false);
    }
  });
  if (options.focus === 'name' || options.mode === 'rename') sheet.body.querySelector('#manage-folder-name')?.focus();
  if (options.focus === 'move' || options.mode === 'move') sheet.body.querySelector('[data-move-target-value].selected')?.focus();
}

export function openManageBox(boxId, ctx, options = {}) {
  if (state.offline) { toast(t('离线只读，连接服务器后可编辑'), 'info'); return; }
  if (store.settings.readOnly) { toast(t("只读模式已开启，关闭后可编辑"), 'error'); return; }
  const box = state.boxes[boxId];
  if (!box) { toast(t("容器不存在或无权访问"), 'error'); return; }
  const privateNow = box.visibility === 'private';
  const canRename = can('userCanRenameBox');
  const canMove = can('userCanMoveBox');
  const boxOwner = (state.user && state.user.username) || '';
  const canShare = privateNow
    ? (can('userCanChangeBoxVisibility') || box.ownerUsername === boxOwner)
    : can('userCanMakePrivateBox');
  const rows = folderOptions(new Set());

  const sheet = openSheet({
    title: t("管理容器"),
    subtitle: boxName(box),
    body: `
      <div class="form-grid">
        <div class="form-field" data-field="name">
          <label for="manage-box-name">${htmlText("名称")}</label>
          <input id="manage-box-name" class="input" type="text" value="${esc(box.name)}" ${canRename ? '' : 'disabled'} />
        </div>
        <div class="form-field" data-field="move">
          <label>${htmlText("所属位置")}</label>
          ${folderPickerHtml(rows, box.folderId)}
        </div>
        <div class="form-field" data-field="visibility">
          <label>${htmlText("可见性")}</label>
          <div class="segmented" data-visibility>
            <button type="button" data-value="public" class="${privateNow ? '' : 'active'}" ${canShare ? '' : 'disabled'}>${htmlText("公开")}</button>
            <button type="button" data-value="private" class="${privateNow ? 'active' : ''}" ${canShare ? '' : 'disabled'}>${htmlText("私密")}</button>
          </div>
          <p class="field-note">${htmlText("容器结构")} ${box.rows}×${box.cols}${htmlText("，修改可见性不会移动孔位数据。")}</p>
        </div>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("保存") + '</button>'),
  });
  applyManageMode(sheet, options.mode);
  const moveTarget = bindMovePicker(sheet, box.folderId, rows);
  if (!canMove) sheet.body.querySelectorAll('[data-move-target-value]').forEach((button) => { button.disabled = true; });
  let visibility = privateNow ? 'private' : 'public';
  sheet.body.querySelector('[data-visibility]').addEventListener('click', (event) => {
    const button = event.target.closest('button[data-value]');
    if (!button || button.disabled) return;
    visibility = button.dataset.value;
    sheet.body.querySelectorAll('[data-visibility] button').forEach((item) => item.classList.toggle('active', item === button));
  });
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const error = sheet.body.querySelector('[data-error]');
    const name = textOf(sheet.body.querySelector('#manage-box-name').value);
    const targetFolder = moveTarget.value() || box.folderId;
    error.textContent = '';
    if (canRename && !name) { error.textContent = t("名称不能为空"); return; }
    setBusy(submit, true, t("保存中…"));
    try {
      if (canRename && name !== box.name) {
        const result = await renameBox(boxId, name);
        if (!result.ok) { error.textContent = result.message || t("重命名失败"); return; }
      }
      if (canMove && targetFolder !== box.folderId) {
        const result = await moveBox(boxId, targetFolder);
        if (!result.ok) { error.textContent = result.message || t("移动失败"); return; }
      }
      if (canShare && visibility !== (privateNow ? 'private' : 'public')) {
        const result = await setBoxVisibility(boxId, visibility === 'private');
        if (!result.ok) { error.textContent = result.message || t("可见性修改失败"); return; }
      }
      sheet.close();
      toast(t("已保存"), 'success');
      if (ctx && ctx.refresh) await ctx.refresh();
    } catch (err) {
      error.textContent = err.message || t("保存失败");
    } finally {
      setBusy(submit, false);
    }
  });
  if (options.focus === 'name' || options.mode === 'rename') sheet.body.querySelector('#manage-box-name')?.focus();
  if (options.focus === 'move' || options.mode === 'move') sheet.body.querySelector('[data-move-target-value].selected')?.focus();
}

export function openFridgeSwitcher(fridges, currentId, onPick) {
  const sheet = openSheet({
    title: t("切换冰箱"),
    body: `<div class="group-card">${fridges.map((fridge) => `
      <button class="row tappable" type="button" data-pick="${esc(fridge.id)}">
        <span class="tree-folder-icon" style="color:${fridge.id === currentId ? 'var(--accent)' : 'var(--ink-3)'}">${icon('snow')}</span>
        <span class="row-main">
          <span class="row-title" ${fridge.id === currentId ? 'style="color:var(--accent)"' : ''}>${esc(fridge.name)}</span>
          <span class="row-sub">${esc(fridge.specLabel)} · ${fridge.temperature}°C · ${fridge.boxCount} ${htmlText("容器")}</span>
        </span>
        ${fridge.id === currentId ? icon('check', 'row-chevron') : ''}
      </button>`).join('')}</div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-close-sheet>' + htmlText("关闭") + '</button>'),
  });
  sheet.foot.querySelector('[data-close-sheet]').addEventListener('click', () => sheet.close());
  sheet.body.querySelectorAll('[data-pick]').forEach((button) => {
    button.addEventListener('click', () => {
      const id = button.dataset.pick;
      sheet.close();
      onPick(id);
    });
  });
}
