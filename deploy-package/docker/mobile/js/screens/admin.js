// Admin screens: users, global permissions, database backups and Quark drive.

import { api } from '../api.js';
import { state } from '../model.js';
import { navigate } from '../router.js';
import {
  confirmDialog, openSheet, setBusy, toast,
} from '../ui.js';
import { esc, fmtBytes, fmtDateTime, icon, relativeTime } from '../util.js';

import { htmlText, t } from "../i18n.js";

function appbarHtml(title, subtitle, action = '') {
  return `
    <button class="icon-btn" type="button" data-back aria-label="${htmlText("返回")}">${icon('arrowLeft')}</button>
    <div class="appbar-title"><h1>${esc(title)}</h1><p>${esc(subtitle)}</p></div>
    <div class="appbar-actions">${action}</div>`;
}

function forbiddenCard(message) {
  return `<div class="card"><div class="empty">
    <strong>${htmlText("无法访问")}</strong><p>${esc(message || t("需要管理员权限。服务器对管理端点的检查是角色级的。"))}</p>
    <div style="margin-top:14px"><button class="btn btn-quiet" type="button" data-back>${htmlText("返回")}</button></div>
  </div></div>`;
}

function bindBack(ctx) {
  document.querySelector('#appbar [data-back]')?.addEventListener('click', () => ctx.back());
  document.querySelectorAll('#view [data-back]').forEach((button) => {
    button.addEventListener('click', () => ctx.back());
  });
}

// ------------------------------------------------------------------ users ---
const usersState = { loading: true, error: '', forbidden: false, users: [], message: '' };

async function loadUsers() {
  usersState.loading = true;
  usersState.error = '';
  usersState.forbidden = false;
  try {
    const response = await api.adminUsers();
    usersState.users = Array.isArray(response.users) ? response.users : [];
    usersState.message = response.message || '';
  } catch (error) {
    if (error.kind === 'forbidden') usersState.forbidden = true;
    else usersState.error = error.message || t("读取失败");
  } finally {
    usersState.loading = false;
  }
}

function userRowHtml(user) {
  const admin = String(user.role || '').toLowerCase() === 'admin';
  return `<div class="row" data-user-row="${esc(user.username)}" style="display:block;padding:12px 14px">
    <div style="display:flex;align-items:center;gap:10px">
      <span class="avatar ${admin ? 'admin' : ''}">${esc(Array.from(user.displayName || user.username || '?')[0])}</span>
      <div style="flex:1;min-width:0">
        <div class="row-title" style="${user.disabled ? 'color:var(--ink-3)' : ''}">${esc(user.displayName || user.username)}</div>
        <div class="row-sub">${esc(user.username)} · ${admin ? t("管理员") : t("普通用户")}${user.disabled ? t(" · 已停用") : ''}</div>
        ${user.hasPassword ? ('<div class="subtle tiny" style="margin-top:2px">' + htmlText("可用密码登录") + '</div>') : ''}
      </div>
      <button class="btn btn-sm btn-quiet" type="button" data-reset-pwd="${esc(user.username)}">${htmlText("重置密码")}</button>
    </div>
    <div style="display:flex;align-items:center;gap:18px;margin-top:10px;padding-top:10px;border-top:1px solid var(--border)">
      <label style="display:flex;align-items:center;gap:8px;font-size:12px;color:var(--ink-2)">
        <span>${htmlText("管理员角色")}</span>
        <span class="switch"><input type="checkbox" data-role="${esc(user.username)}" ${admin ? 'checked' : ''} /><span></span></span>
      </label>
      <label style="display:flex;align-items:center;gap:8px;font-size:12px;color:var(--ink-2);margin-left:auto">
        <span>${htmlText("启用账号")}</span>
        <span class="switch"><input type="checkbox" data-enabled="${esc(user.username)}" ${user.disabled ? '' : 'checked'} /><span></span></span>
      </label>
    </div>
  </div>`;
}

function usersBodyHtml() {
  if (usersState.forbidden) return forbiddenCard(t("需要管理员权限。服务器对 /api/admin/users 的检查是角色级的。"));
  if (usersState.loading) {
    return `<div class="loading-row"><div class="skeleton" style="height:88px"></div><div class="skeleton" style="height:88px;opacity:.7"></div></div>`;
  }
  return `
    ${usersState.error ? `<div class="banner danger">${esc(usersState.error)}</div>` : ''}
    ${usersState.message ? `<div class="banner success">${esc(usersState.message)}</div>` : ''}
    <div class="group-title">${htmlText("账号（")}${usersState.users.length}）</div>
    ${usersState.users.length
    ? `<div class="group-card">${usersState.users.map(userRowHtml).join('')}</div>`
    : ('<div class="card"><div class="empty"><strong>' + htmlText("还没有账号") + '</strong><p>' + htmlText("使用右上角「新建用户」创建第一个账号。") + '</p></div></div>')}`;
}

export async function renderAdminUsers(ctx) {
  document.getElementById('appbar').innerHTML = appbarHtml(t("用户管理"), t("账号、角色与密码"), ('<button class="btn btn-sm btn-primary" type="button" data-new-user>' + htmlText("新建用户") + '</button>'));
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');
  const paint = () => {
    el.innerHTML = `<div class="view-inner">${usersBodyHtml()}</div>`;
    bindUserActions(ctx);
  };
  paint();
  bindBack(ctx);
  document.querySelector('[data-new-user]')?.addEventListener('click', () => openCreateUser(ctx, paint));
  await loadUsers();
  paint();
  bindBack(ctx);
  document.querySelector('[data-new-user]')?.addEventListener('click', () => openCreateUser(ctx, paint));
}

function bindUserActions(ctx) {
  document.querySelectorAll('[data-reset-pwd]').forEach((button) => {
    button.addEventListener('click', () => openResetPassword(button.dataset.resetPwd, ctx));
  });
  document.querySelectorAll('[data-role]').forEach((input) => {
    input.addEventListener('change', async () => {
      const username = input.dataset.role;
      input.disabled = true;
      try {
        const response = await api.updateUser(username, { role: input.checked ? 'admin' : 'user' });
        if (!response.ok) throw new Error(response.message || t("修改失败"));
        toast(t("角色已更新"), 'success');
        await loadUsers();
        renderAdminUsers(ctx);
      } catch (error) {
        input.checked = !input.checked;
        toast(error.message || t("修改失败"), 'error');
      } finally {
        input.disabled = false;
      }
    });
  });
  document.querySelectorAll('[data-enabled]').forEach((input) => {
    input.addEventListener('change', async () => {
      const username = input.dataset.enabled;
      input.disabled = true;
      try {
        const response = await api.updateUser(username, { disabled: !input.checked });
        if (!response.ok) throw new Error(response.message || t("修改失败"));
        toast(t("账号状态已更新"), 'success');
        await loadUsers();
        renderAdminUsers(ctx);
      } catch (error) {
        input.checked = !input.checked;
        toast(error.message || t("修改失败"), 'error');
      } finally {
        input.disabled = false;
      }
    });
  });
}

function openCreateUser(ctx, paint) {
  const sheet = openSheet({
    title: t("新建用户"),
    body: `
      <div class="form-grid">
        <div class="form-field"><label for="new-user-name">${htmlText("用户名")}</label><input id="new-user-name" class="input" type="text" autocomplete="off" /></div>
        <div class="form-field"><label for="new-user-display">${htmlText("显示名（可空）")}</label><input id="new-user-display" class="input" type="text" autocomplete="off" /></div>
        <div class="form-field"><label for="new-user-password">${htmlText("密码（至少 4 位）")}</label><input id="new-user-password" class="input" type="password" autocomplete="new-password" /></div>
        <label class="check-row"><input id="new-user-admin" type="checkbox" /><span>${htmlText("设为管理员")}</span></label>
        <p class="form-error" data-error></p>
      </div>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("创建") + '</button>'),
  });
  const error = sheet.body.querySelector('[data-error]');
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const username = sheet.body.querySelector('#new-user-name').value.trim();
    const displayName = sheet.body.querySelector('#new-user-display').value.trim();
    const password = sheet.body.querySelector('#new-user-password').value;
    const role = sheet.body.querySelector('#new-user-admin').checked ? 'admin' : 'user';
    error.textContent = '';
    if (!username) { error.textContent = t("请输入用户名"); return; }
    if (password.length < 4) { error.textContent = t("密码至少 4 位"); return; }
    setBusy(submit, true, t("创建中…"));
    try {
      const response = await api.createUser({ username, password, displayName, role });
      if (!response.ok) { error.textContent = response.message || t("创建失败"); return; }
      sheet.close();
      toast(t("用户已创建"), 'success');
      await loadUsers();
      if (typeof paint === 'function') paint();
      renderAdminUsers(ctx);
    } catch (err) {
      error.textContent = err.message || t("创建失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

function openResetPassword(username, ctx) {
  const sheet = openSheet({
    title: t("重置密码"),
    subtitle: t("为 {0} 设置新密码。该账号已登录的会话会被立即注销。", username),
    body: `<div class="form-field"><label for="reset-pwd">${htmlText("新密码（至少 4 位）")}</label><input id="reset-pwd" class="input" type="password" autocomplete="new-password" /></div>
      <p class="form-error" data-error></p>`,
    foot: ('<button class="btn btn-quiet" type="button" data-cancel>' + htmlText("取消") + '</button><button class="btn btn-primary" type="button" data-submit>' + htmlText("重置") + '</button>'),
  });
  const error = sheet.body.querySelector('[data-error]');
  sheet.foot.querySelector('[data-cancel]').addEventListener('click', () => sheet.close());
  const submit = sheet.foot.querySelector('[data-submit]');
  submit.addEventListener('click', async () => {
    const password = sheet.body.querySelector('#reset-pwd').value;
    error.textContent = '';
    if (password.length < 4) { error.textContent = t("密码至少 4 位"); return; }
    setBusy(submit, true, t("重置中…"));
    try {
      const response = await api.resetUserPassword(username, password);
      if (!response.ok) { error.textContent = response.message || t("重置失败"); return; }
      sheet.close();
      toast(t("密码已重置"), 'success');
    } catch (err) {
      error.textContent = err.message || t("重置失败");
    } finally {
      setBusy(submit, false);
    }
  });
}

// ------------------------------------------------------------ permissions ---
const PERMISSION_GROUPS = [
  { title: '容器权限', keys: [['userCanCreateBox', '新建容器'], ['userCanRenameBox', '重命名容器'], ['userCanMoveBox', '移动容器'], ['userCanDeleteBox', '删除容器']] },
  { title: '容器改私密', keys: [['userCanMakePrivateBox', '将容器改为私密']] },
  { title: '文件夹权限', keys: [['userCanCreateFolder', '新建文件夹'], ['userCanRenameFolder', '重命名文件夹'], ['userCanMoveFolder', '移动文件夹'], ['userCanDeleteFolder', '删除文件夹']] },
  { title: '文件夹改私密', keys: [['userCanMakePrivateFolder', '将文件夹改为私密']] },
  { title: '数据与日志', keys: [['userCanImportData', '导入数据'], ['userCanExportData', '导出数据'], ['userCanManageLogs', '日志管理'], ['userCanViewAllLogs', '查看全部日志']] },
  { title: '系统', keys: [['userCanManageBackup', '备份配置']] },
];

const permState = { loading: true, forbidden: false, error: '', values: {}, busy: '' };

async function loadPermissions() {
  permState.loading = true;
  permState.error = '';
  permState.forbidden = false;
  try {
    const response = await api.adminPermissions();
    permState.values = response.permissions && typeof response.permissions === 'object' ? response.permissions : {};
  } catch (error) {
    if (error.kind === 'forbidden') permState.forbidden = true;
    else permState.error = error.message || t("读取失败");
  } finally {
    permState.loading = false;
  }
}

function permissionsBodyHtml() {
  if (permState.forbidden) return forbiddenCard(t("需要管理员权限。服务器对 /api/admin/permissions 的检查是角色级的。"));
  if (permState.loading) return '<div class="loading-row"><div class="skeleton" style="height:260px"></div></div>';
  return `
    <div class="banner info">${icon('shield')}${htmlText("这些开关是全局的，对全部普通用户生效；管理员（admin）绕过所有权限检查。")}</div>
    ${permState.error ? `<div class="banner danger">${esc(permState.error)}</div>` : ''}
    ${PERMISSION_GROUPS.map((group) => `
      <section class="group">
        <div class="group-title">${htmlText(group.title)}</div>
        <div class="group-card">
          ${group.keys.map(([key, label]) => `
            <div class="row">
              <div class="row-main">
                <div class="row-title">${htmlText(label)}</div>
                <div class="row-sub mono">${esc(key)}${permState.busy === key ? t(" · 保存中…") : ''}</div>
              </div>
              <label class="switch">
                <input type="checkbox" data-perm="${esc(key)}" ${permState.values[key] ? 'checked' : ''} ${permState.busy === key ? 'disabled' : ''} />
                <span></span>
              </label>
            </div>`).join('')}
        </div>
      </section>`).join('')}`;
}

export async function renderAdminPermissions(ctx) {
  document.getElementById('appbar').innerHTML = appbarHtml(t("权限设置"), t("全局权限开关"));
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');
  const paint = () => {
    el.innerHTML = `<div class="view-inner">${permissionsBodyHtml()}</div>`;
    bindPermissionActions(ctx);
  };
  paint();
  bindBack(ctx);
  await loadPermissions();
  paint();
  bindBack(ctx);
}

function bindPermissionActions(ctx) {
  document.querySelectorAll('[data-perm]').forEach((input) => {
    input.addEventListener('change', async () => {
      const key = input.dataset.perm;
      const next = input.checked;
      const previous = !next;
      permState.busy = key;
      permState.values = { ...permState.values, [key]: next };
      // Repaint keeps the label in sync without touching scroll position.
      input.disabled = true;
      try {
        const response = await api.setAdminPermission(key, next);
        if (!response.ok) throw new Error(response.message || t("保存失败"));
        permState.values = response.permissions && typeof response.permissions === 'object'
          ? response.permissions : { ...permState.values, [key]: next };
        toast(t("已保存"), 'success');
      } catch (error) {
        permState.values = { ...permState.values, [key]: previous };
        toast(error.message || t("保存失败"), 'error');
      } finally {
        permState.busy = '';
        const scroll = document.getElementById('view').scrollTop;
        document.getElementById('view').innerHTML = `<div class="view-inner">${permissionsBodyHtml()}</div>`;
        document.getElementById('view').scrollTop = scroll;
        bindPermissionActions(ctx);
        bindBack(ctx);
      }
    });
  });
}

// ---------------------------------------------------------------- backups ---
const backupState = {
  loading: true,
  running: false,
  forbidden: false,
  error: '',
  message: '',
  config: null,
  backups: [],
  quark: null,
  quarkAvailable: false,
  uploadState: null,
  busyFile: '',
};

async function loadBackups() {
  backupState.loading = true;
  backupState.error = '';
  backupState.forbidden = false;
  try {
    const [config, list, quark] = await Promise.all([
      api.backupConfig(),
      api.backupList(),
      api.quarkConfig().catch((error) => {
        if (error.kind === 'forbidden') throw error;
        return { ok: false, available: false, message: error.message };
      }),
    ]);
    backupState.config = config.config || null;
    backupState.message = config.message || '';
    backupState.backups = Array.isArray(list.backups) ? list.backups : [];
    backupState.quark = quark.config || null;
    backupState.quarkAvailable = Boolean(quark.available);
    backupState.uploadState = quark.uploadState || null;
  } catch (error) {
    if (error.kind === 'forbidden') backupState.forbidden = true;
    else backupState.error = error.message || t("读取失败");
  } finally {
    backupState.loading = false;
  }
}

const INTERVALS = [[1, '1 小时'], [6, '6 小时'], [12, '12 小时'], [24, '每天'], [72, '每 3 天'], [168, '每周']];
const RETENTIONS = [7, 14, 30, 60];

function quarkStatus(quark) {
  if (!quark) return [t("未配置"), 'var(--ink-2)'];
  if (quark.needsRelogin) return [t("登录已失效：需要在服务器端重新扫码登录"), 'var(--danger)'];
  if (!quark.hasCookie) return [t("未配置登录：需要在服务器端扫码登录（手机端无法获取 Cookie）"), 'var(--warning)'];
  if (quark.connectionVerified) return [t("已连接 · 验证于 {0}", fmtDateTime(quark.connectionVerifiedAt)), 'var(--success)'];
  return [t("已配置登录（{0}/{1} 个字段）· 尚未验证", quark.cookieFields, quark.cookieFieldsTotal), 'var(--ink-2)'];
}

function backupsBodyHtml() {
  if (backupState.forbidden) return forbiddenCard(t("需要管理员权限才能管理备份。"));
  if (backupState.loading) return '<div class="loading-row"><div class="skeleton" style="height:220px"></div><div class="skeleton" style="height:180px;opacity:.7"></div></div>';
  const config = backupState.config || {};
  const quark = backupState.quark || {};
  const [qStatus, qColor] = quarkStatus(backupState.quark);
  const recent = backupState.backups.slice(0, 6);
  return `
    ${backupState.error ? `<div class="banner danger">${esc(backupState.error)}</div>` : ''}
    ${backupState.message ? `<div class="banner info">${esc(backupState.message)}</div>` : ''}

    <section class="group">
      <div class="group-title">${htmlText("数据库备份")}</div>
      <div class="group-card">
        <div class="row" style="display:block">
          <div class="row-title">${htmlText("上次备份：")}${config.lastRunAt ? `${esc(fmtDateTime(config.lastRunAt))} · ${config.lastStatus === 'ok' ? t("成功") : t("失败")}` : t("尚无记录")}</div>
          ${config.lastMessage ? `<div class="row-sub ${config.lastStatus === 'ok' ? '' : 'warn-text'}">${esc(config.lastMessage)}</div>` : ''}
          ${config.backupDirAvailable === false ? `<div class="row-sub danger-text">${htmlText("备份目录不可用：")}${esc(config.backupDirError || t("未知错误"))}</div>` : ''}
          <div style="display:flex;gap:8px;margin-top:10px">
            <button class="btn btn-sm btn-primary" type="button" data-run-backup ${backupState.running ? 'disabled' : ''}>${backupState.running ? t("备份中…") : t("立即备份")}</button>
            <button class="btn btn-sm btn-quiet" type="button" data-refresh-backup>${htmlText("刷新")}</button>
          </div>
        </div>
        <div class="row">
          <div class="row-main"><div class="row-title">${htmlText("自动备份")}</div><div class="row-sub">${config.enabled ? t("每 {0} 备份 · 保留 {1} 份", labelInterval(config.intervalHours), config.retentionCount || 14) : t("已关闭")}</div></div>
          <label class="switch"><input type="checkbox" data-auto-backup ${config.enabled ? 'checked' : ''} /><span></span></label>
        </div>
        <div class="row" style="display:block">
          <div class="row-title" style="font-size:12.5px;margin-bottom:6px">${htmlText("备份周期")}</div>
          <div class="segmented" data-interval>
            ${INTERVALS.map(([value, label]) => `<button type="button" data-value="${value}" class="${Number(config.intervalHours) === value ? 'active' : ''}">${htmlText(label)}</button>`).join('')}
          </div>
        </div>
        <div class="row" style="display:block">
          <div class="row-title" style="font-size:12.5px;margin-bottom:6px">${htmlText("保留份数")}</div>
          <div class="segmented" data-retention>
            ${RETENTIONS.map((value) => `<button type="button" data-value="${value}" class="${Number(config.retentionCount) === value ? 'active' : ''}">${value}</button>`).join('')}
          </div>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText("已有备份 ·")} ${backupState.backups.length}</div>
      ${recent.length ? `<div class="group-card">${recent.map((file) => `
        <div class="row">
          <span class="tree-folder-icon" style="color:var(--ink-2)">${icon('database')}</span>
          <div class="row-main">
            <div class="row-title ellipsis">${esc(file.name)}</div>
            <div class="row-sub">${esc(fmtDateTime(file.createdAt))} · ${fmtBytes(file.size)}</div>
          </div>
          ${quark.hasCookie ? `<button class="icon-btn" type="button" data-upload="${esc(file.name)}" aria-label="${htmlText("上传到网盘")}" ${backupState.busyFile === file.name ? 'disabled' : ''}>${icon('upload')}</button>` : ''}
          <button class="icon-btn" type="button" data-delete-backup="${esc(file.name)}" aria-label="${htmlText("删除备份")}">${icon('trash')}</button>
        </div>`).join('')}</div>`
    : ('<div class="card"><div class="center-note">' + htmlText("还没有备份文件。") + '</div></div>')}
      ${backupState.backups.length > 6 ? `<div class="center-note">${htmlText("还有")} ${backupState.backups.length - 6} ${htmlText("个较早的备份")}</div>` : ''}
    </section>

    <section class="group">
      <div class="group-title">${htmlText("夸克网盘")}</div>
      <div class="group-card">
        ${!backupState.quarkAvailable
    ? ('<div class="row"><div class="row-sub">' + htmlText("服务器未加载 quark 模块，网盘功能不可用。") + '</div></div>')
    : `
          <div class="row" style="display:block">
            <div class="row-title" style="color:${qColor}">${esc(qStatus)}</div>
            ${quark.lastUploadAt ? `<div class="row-sub">${htmlText("上次上传：")}${esc(relativeTime(quark.lastUploadAt))} · ${esc(quark.lastUploadName || '')}</div>` : ''}
            ${quark.lastUploadMessage ? `<div class="row-sub">${esc(quark.lastUploadMessage)}</div>` : ''}
            <div style="display:flex;gap:8px;margin-top:10px">
              <button class="btn btn-sm btn-quiet" type="button" data-probe ${quark.hasCookie ? '' : 'disabled'}>${htmlText("验证连接")}</button>
            </div>
          </div>
          <div class="row">
            <div class="row-main"><div class="row-title">${htmlText("启用网盘")}</div><div class="row-sub">${htmlText("关闭后不会自动上传，手动上传仍可用")}</div></div>
            <label class="switch"><input type="checkbox" data-quark-enabled ${quark.enabled ? 'checked' : ''} /><span></span></label>
          </div>
          <div class="row">
            <div class="row-main"><div class="row-title">${htmlText("备份后自动上传")}</div><div class="row-sub">${htmlText("每次定时 / 手动备份完成后自动传到网盘")}</div></div>
            <label class="switch"><input type="checkbox" data-quark-auto ${quark.autoUpload ? 'checked' : ''} /><span></span></label>
          </div>
          <div class="row" style="display:block">
            <div class="row-title" style="font-size:12.5px;margin-bottom:6px">${htmlText("网盘目录")}</div>
            <div class="segmented" data-quark-dir>
              ${['FreezerBackup', 'FreezerBackup/自动', 'FreezerBackup/手动'].map((dir) => `<button type="button" data-value="${esc(dir)}" class="${quark.rootDir === dir ? 'active' : ''}">${esc(dir.split('/').pop())}</button>`).join('')}
            </div>
            <div class="row-sub" style="margin-top:6px">${htmlText("当前：")}${esc(quark.rootDir || 'FreezerBackup')}</div>
          </div>`}
      </div>
    </section>`;
}

function labelInterval(value) {
  const found = INTERVALS.find(([hours]) => Number(hours) === Number(value));
  return found ? t(found[1]) : t("{0} 小时", value);
}

export async function renderAdminBackup(ctx) {
  document.getElementById('appbar').innerHTML = appbarHtml(t("备份选项"), t("数据库备份与夸克网盘"));
  const el = document.getElementById('view');
  el.classList.remove('no-scroll');
  const paint = () => {
    el.innerHTML = `<div class="view-inner">${backupsBodyHtml()}</div>`;
    bindBackupActions(ctx);
  };
  paint();
  bindBack(ctx);
  await loadBackups();
  paint();
  bindBack(ctx);
}

async function saveBackupConfig(patch, ctx) {
  const config = backupState.config || {};
  const payload = {
    enabled: patch.enabled !== undefined ? patch.enabled : Boolean(config.enabled),
    intervalHours: patch.intervalHours !== undefined ? patch.intervalHours : Number(config.intervalHours) || 24,
    retentionCount: patch.retentionCount !== undefined ? patch.retentionCount : Number(config.retentionCount) || 14,
  };
  try {
    const response = await api.saveBackupConfig(payload);
    if (!response.ok) throw new Error(response.message || t("保存失败"));
    backupState.config = response.config || { ...config, ...payload };
    toast(t("备份设置已保存"), 'success');
  } catch (error) {
    toast(error.message || t("保存失败"), 'error');
  }
  await loadBackups();
  renderAdminBackup(ctx);
}

function bindBackupActions(ctx) {
  document.querySelector('[data-run-backup]')?.addEventListener('click', async (event) => {
    const button = event.currentTarget;
    setBusy(button, true, t("备份中…"));
    backupState.running = true;
    try {
      const response = await api.runBackup();
      if (!response.ok) throw new Error(response.message || t("备份失败"));
      toast(t("备份完成 · {0}", response.filename || ''), 'success', 3200);
    } catch (error) {
      toast(error.message || t("备份失败"), 'error');
    } finally {
      backupState.running = false;
      await loadBackups();
      renderAdminBackup(ctx);
    }
  });
  document.querySelector('[data-refresh-backup]')?.addEventListener('click', async () => {
    await loadBackups();
    renderAdminBackup(ctx);
  });
  document.querySelector('[data-auto-backup]')?.addEventListener('change', async (event) => {
    await saveBackupConfig({ enabled: event.target.checked }, ctx);
  });
  document.querySelectorAll('[data-interval] [data-value]').forEach((button) => {
    button.addEventListener('click', async () => {
      await saveBackupConfig({ intervalHours: Number(button.dataset.value) }, ctx);
    });
  });
  document.querySelectorAll('[data-retention] [data-value]').forEach((button) => {
    button.addEventListener('click', async () => {
      await saveBackupConfig({ retentionCount: Number(button.dataset.value) }, ctx);
    });
  });
  document.querySelectorAll('[data-delete-backup]').forEach((button) => {
    button.addEventListener('click', async () => {
      const name = button.dataset.deleteBackup;
      const ok = await confirmDialog({
        title: t("删除备份？"),
        message: t("{0}\n删除后无法恢复。", name),
        confirmText: t("删除"),
        danger: true,
      });
      if (!ok) return;
      try {
        const response = await api.deleteBackup(name);
        if (!response.ok) throw new Error(response.message || t("删除失败"));
        toast(t("备份已删除"), 'success');
      } catch (error) {
        toast(error.message || t("删除失败"), 'error');
      }
      await loadBackups();
      renderAdminBackup(ctx);
    });
  });
  document.querySelectorAll('[data-upload]').forEach((button) => {
    button.addEventListener('click', async () => {
      const name = button.dataset.upload;
      backupState.busyFile = name;
      button.disabled = true;
      try {
        const response = await api.uploadBackupToQuark(name);
        if (!response.ok) throw new Error(response.message || t("上传失败"));
        toast(t("已上传到网盘"), 'success');
      } catch (error) {
        toast(error.message || t("上传失败"), 'error', 3600);
      } finally {
        backupState.busyFile = '';
        await loadBackups();
        renderAdminBackup(ctx);
      }
    });
  });
  document.querySelector('[data-probe]')?.addEventListener('click', async (event) => {
    const button = event.currentTarget;
    setBusy(button, true, t("验证中…"));
    try {
      const response = await api.probeQuark();
      if (!response.ok) throw new Error(response.message || t("验证失败"));
      toast(t("网盘连接已验证"), 'success');
    } catch (error) {
      toast(error.message || t("验证失败"), 'error', 3600);
    } finally {
      setBusy(button, false);
      await loadBackups();
      renderAdminBackup(ctx);
    }
  });
  document.querySelector('[data-quark-enabled]')?.addEventListener('change', async (event) => {
    await saveQuark({ enabled: event.target.checked }, ctx);
  });
  document.querySelector('[data-quark-auto]')?.addEventListener('change', async (event) => {
    await saveQuark({ autoUpload: event.target.checked }, ctx);
  });
  document.querySelectorAll('[data-quark-dir] [data-value]').forEach((button) => {
    button.addEventListener('click', async () => {
      await saveQuark({ rootDir: button.dataset.value }, ctx);
    });
  });
}

async function saveQuark(patch, ctx) {
  const quark = backupState.quark || {};
  const payload = {
    enabled: patch.enabled !== undefined ? patch.enabled : Boolean(quark.enabled),
    autoUpload: patch.autoUpload !== undefined ? patch.autoUpload : Boolean(quark.autoUpload),
    rootDir: patch.rootDir !== undefined ? patch.rootDir : (quark.rootDir || 'FreezerBackup'),
  };
  try {
    const response = await api.saveQuarkConfig(payload);
    if (!response.ok) throw new Error(response.message || t("保存失败"));
    backupState.quark = response.config || { ...quark, ...payload };
    toast(t("网盘设置已保存"), 'success');
  } catch (error) {
    toast(error.message || t("保存失败"), 'error');
  }
  await loadBackups();
  renderAdminBackup(ctx);
}
