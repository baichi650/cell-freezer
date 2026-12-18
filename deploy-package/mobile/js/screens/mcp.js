// MCP endpoint and per-user token management. This screen is intentionally
// usable from the login screen: a valid MCP Bearer token is enough to manage
// that user's tokens, so a phone does not have to keep an app session alive.
import { api } from '../api.js';
import { navigate } from '../router.js';
import { store } from '../store.js';
import { esc, icon } from '../util.js';
import { confirmDialog, toast } from '../ui.js';
import { htmlText, t } from '../i18n.js';

const MANAGE_TOKEN_KEY = 'freezer.mcp.manageToken';

function serverOrigin() {
  return String(store.settings.origin || api.origin || '').replace(/\/+$/, '');
}

function sessionToken() {
  return String(store.session?.token || '');
}

function storedToken() {
  try { return String(sessionStorage.getItem(MANAGE_TOKEN_KEY) || ''); } catch { return ''; }
}

function saveStoredToken(token) {
  try {
    if (token) sessionStorage.setItem(MANAGE_TOKEN_KEY, token);
    else sessionStorage.removeItem(MANAGE_TOKEN_KEY);
  } catch { /* private mode: token stays only in memory for this render */ }
}

function effectiveToken() {
  return sessionToken() || storedToken();
}

function mcpEndpoint(base = serverOrigin()) {
  return base ? `${base}/api/mcp` : '';
}

function maskToken(token) {
  const value = String(token || '');
  if (!value) return '';
  return `${value.slice(0, 8)}…${value.slice(-4)}`;
}

function formatDate(value) {
  const text = String(value || '').trim();
  if (!text) return '';
  const date = new Date(text);
  if (Number.isNaN(date.getTime())) return text;
  return date.toLocaleString();
}

async function copyText(text) {
  const value = String(text || '');
  if (!value) return false;
  try {
    await navigator.clipboard.writeText(value);
    return true;
  } catch {
    const area = document.createElement('textarea');
    area.value = value;
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { ok = false; }
    area.remove();
    return ok;
  }
}

async function request(path, options = {}) {
  const base = serverOrigin();
  if (!base) throw new Error('未配置服务器地址');
  const token = effectiveToken();
  const response = await fetch(`${base}${path}`, {
    cache: 'no-store',
    ...options,
    headers: {
      Accept: 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(options.body ? { 'Content-Type': 'application/json' } : {}),
      ...(options.headers || {}),
    },
  });
  const text = await response.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = null; }
  if (!response.ok || (data && data.ok === false)) {
    const error = new Error(data?.message || `HTTP ${response.status}`);
    error.status = response.status;
    throw error;
  }
  return data || {};
}

function statusHtml(online) {
  return `<span class="mcp-status ${online ? 'online' : 'offline'}"><i></i>${online ? htmlText('服务器在线') : htmlText('服务器不可达')}</span>`;
}

export function renderMcp(ctx = {}, options = {}) {
  const standalone = Boolean(options.standalone);
  const base = serverOrigin();
  const session = Boolean(sessionToken());
  const token = effectiveToken();
  const endpoint = mcpEndpoint(base);
  const appbar = document.getElementById('appbar');
  const view = document.getElementById('view');
  const tabbar = document.getElementById('tabbar');
  if (!appbar || !view) return;
  appbar.className = 'appbar';
  appbar.innerHTML = `
    <button class="icon-btn" type="button" data-mcp-back aria-label="${htmlText('返回')}">${icon('arrowLeft')}</button>
    <div class="appbar-title"><h1>${htmlText('MCP 配置')}</h1><p>${htmlText('端点、令牌与客户端接入')}</p></div>`;
  if (tabbar) tabbar.innerHTML = '';
  view.classList.remove('no-scroll');
  view.innerHTML = `<div class="view-inner mcp-view">
    <section class="card card-pad mcp-hero">
      <div class="mcp-hero-head">
        <div>
          <div class="mcp-kicker">${htmlText('MCP ENDPOINT')}</div>
          <h2>${htmlText('Freezer MCP')}</h2>
        </div>
        <span data-mcp-status>${statusHtml(false)}</span>
      </div>
      <div class="mcp-endpoint-box">
        <code data-mcp-endpoint>${esc(endpoint || t('未配置服务器地址'))}</code>
        <button class="btn btn-sm btn-quiet" type="button" data-mcp-copy-endpoint ${endpoint ? '' : 'disabled'}>${htmlText('复制')}</button>
      </div>
      <p class="field-note">${htmlText('MCP 客户端使用 Authorization: Bearer <令牌> 连接；不需要保持网页或 App 登录。')}</p>
    </section>

    <section class="group">
      <div class="group-title">${htmlText('服务器')}</div>
      <div class="group-card">
        <div class="form-field" style="padding:12px">
          <label for="mcp-origin">${htmlText('服务器地址')}</label>
          <div class="mcp-inline">
            <input id="mcp-origin" class="input" type="url" value="${esc(base)}" placeholder="https://example.com" autocomplete="off" />
            <button class="btn btn-sm btn-primary" type="button" data-mcp-save-origin>${htmlText('保存')}</button>
          </div>
          <p class="field-note">${htmlText('与登录页使用同一服务器地址；保存后可在未登录状态管理 MCP。')}</p>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText('管理凭证')}</div>
      <div class="group-card">
        <div class="form-field" style="padding:12px">
          ${session
    ? `<p class="mcp-auth-line">${htmlText('当前使用登录会话管理令牌。')}</p>`
    : `<label for="mcp-manage-token">${htmlText('MCP 管理令牌')}</label>
       <div class="mcp-inline">
         <input id="mcp-manage-token" class="input" type="password" placeholder="${htmlText('rmmcp_…')}" autocomplete="off" value="${esc(storedToken())}" />
         <button class="btn btn-sm btn-primary" type="button" data-mcp-connect>${htmlText('连接')}</button>
         <button class="btn btn-sm btn-quiet" type="button" data-mcp-disconnect>${htmlText('清除')}</button>
       </div>
       <p class="field-note">${htmlText('令牌仅在本次会话保存；任何有效 MCP 令牌都可管理该账号的令牌，请妥善保管。')}</p>`}
          <p class="mcp-auth-meta">${htmlText('当前凭证')}：${token ? esc(maskToken(token)) : htmlText('未设置')}</p>
        </div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText('令牌')}</div>
      <div class="group-card">
        <div class="mcp-create">
          <input id="mcp-label" class="input" type="text" maxlength="80" placeholder="${htmlText('客户端名称，例如 Claude Desktop')}" />
          <button class="btn btn-primary" type="button" data-mcp-create ${token ? '' : 'disabled'}>${htmlText('创建令牌')}</button>
        </div>
        <div class="mcp-reveal hidden" data-mcp-reveal>
          <b>${htmlText('新令牌只显示一次')}</b>
          <code data-mcp-reveal-value></code>
          <div class="mcp-reveal-actions">
            <button class="btn btn-sm btn-primary" type="button" data-mcp-copy-token>${htmlText('复制令牌')}</button>
            <button class="btn btn-sm btn-quiet" type="button" data-mcp-hide-token>${htmlText('隐藏')}</button>
          </div>
        </div>
        <div class="mcp-token-list" data-mcp-list><div class="mcp-empty">${htmlText('正在加载…')}</div></div>
      </div>
    </section>

    <section class="group">
      <div class="group-title">${htmlText('客户端配置示例')}</div>
      <div class="group-card">
        <pre class="mcp-snippet" data-mcp-snippet></pre>
        <p class="field-note">${htmlText('把示例中的 URL 和令牌替换为上面的值。')}</p>
      </div>
    </section>
  </div>`;

  const viewEl = view;
  const statusEl = viewEl.querySelector('[data-mcp-status]');
  const listEl = viewEl.querySelector('[data-mcp-list]');
  const revealEl = viewEl.querySelector('[data-mcp-reveal]');
  const revealValue = viewEl.querySelector('[data-mcp-reveal-value]');
  let revealed = '';

  const updateSnippet = () => {
    const snippet = viewEl.querySelector('[data-mcp-snippet]');
    if (!snippet) return;
    snippet.textContent = JSON.stringify({
      mcpServers: {
        freezer: {
          url: endpoint || '<server>/api/mcp',
          headers: { Authorization: 'Bearer <MCP_TOKEN>' },
        },
      },
    }, null, 2);
  };
  updateSnippet();

  const renderStatus = (online) => {
    if (statusEl) statusEl.innerHTML = statusHtml(online);
  };

  const checkHealth = async () => {
    if (!base) { renderStatus(false); return; }
    try {
      const response = await fetch(`${base}/api/health`, { cache: 'no-store' });
      renderStatus(response.ok);
    } catch {
      renderStatus(false);
    }
  };

  const renderTokens = (rows) => {
    if (!listEl) return;
    if (!token) {
      listEl.innerHTML = `<div class="mcp-empty">${htmlText('设置管理令牌后可查看和管理令牌。')}</div>`;
      return;
    }
    if (!rows.length) {
      listEl.innerHTML = `<div class="mcp-empty">${htmlText('还没有 MCP 令牌。')}</div>`;
      return;
    }
    listEl.innerHTML = rows.map((row) => {
      const id = String(row.id || '');
      const label = String(row.label || 'MCP Client');
      const revoked = Boolean(row.revoked);
      const expired = Boolean(row.expired);
      const status = revoked ? t('已撤销') : expired ? t('已过期') : t('有效');
      const meta = [
        row.createdAt ? `${t('创建')} ${formatDate(row.createdAt)}` : '',
        row.lastUsedAt ? `${t('最近使用')} ${formatDate(row.lastUsedAt)}` : t('从未使用'),
        row.expiresAt ? `${t('到期')} ${formatDate(row.expiresAt)}` : revoked ? '' : t('永不过期'),
      ].filter(Boolean).join(' · ');
      return `<div class="mcp-token ${revoked || expired ? 'disabled' : ''}">
        <div class="mcp-token-main">
          <b>${esc(label)}</b>
          <span>${esc(meta)}</span>
        </div>
        <span class="mcp-token-state">${esc(status)}</span>
        ${revoked ? '' : `<button class="btn btn-sm btn-quiet" type="button" data-mcp-revoke="${esc(id)}">${htmlText('撤销')}</button>`}
      </div>`;
    }).join('');
    listEl.querySelectorAll('[data-mcp-revoke]').forEach((button) => {
      button.addEventListener('click', () => { void revokeToken(button.dataset.mcpRevoke); });
    });
  };

  const loadTokens = async () => {
    if (!token) { renderTokens([]); return; }
    try {
      const data = await request('/api/mcp/tokens');
      renderTokens(Array.isArray(data.tokens) ? data.tokens : []);
    } catch (error) {
      if (listEl) listEl.innerHTML = `<div class="mcp-empty error">${esc(error.message || t('加载失败'))}</div>`;
    }
  };

  const revokeToken = async (id) => {
    if (!id) return;
    const ok = await confirmDialog({
      title: t('撤销 MCP 令牌'),
      message: t('撤销后使用该令牌的客户端将立即断开，且无法恢复。'),
      confirmText: t('撤销'),
      danger: true,
    });
    if (!ok) return;
    try {
      await request(`/api/mcp/tokens/${encodeURIComponent(id)}`, { method: 'DELETE' });
      toast(t('令牌已撤销'), 'success', 2200);
      await loadTokens();
    } catch (error) {
      toast(error.message || t('撤销失败'), 'error', 3000);
    }
  };

  viewEl.querySelector('[data-mcp-back]')?.addEventListener('click', () => {
    if (standalone) {
      try { window.history.replaceState(null, '', `${window.location.pathname}${window.location.search}`); } catch { /* ignore */ }
      window.location.reload();
    } else {
      navigate('/account');
    }
  });
  viewEl.querySelector('[data-mcp-save-origin]')?.addEventListener('click', () => {
    const input = viewEl.querySelector('#mcp-origin');
    const value = String(input?.value || '').trim().replace(/\/+$/, '');
    if (!/^https?:\/\//i.test(value)) { toast(t('请输入完整的 http(s) 服务器地址'), 'error', 3000); return; }
    store.saveSettings({ origin: value, host: value.replace(/^https?:\/\//i, ''), scheme: value.startsWith('https') ? 'https' : 'http' });
    toast(t('服务器地址已保存'), 'success', 2000);
    renderMcp(ctx, options);
  });
  viewEl.querySelector('[data-mcp-copy-endpoint]')?.addEventListener('click', async () => {
    if (await copyText(endpoint)) toast(t('端点已复制'), 'success', 1800);
  });
  viewEl.querySelector('[data-mcp-connect]')?.addEventListener('click', () => {
    const input = viewEl.querySelector('#mcp-manage-token');
    const value = String(input?.value || '').trim();
    if (!value) { toast(t('请输入 MCP 令牌'), 'error', 2200); return; }
    saveStoredToken(value);
    renderMcp(ctx, options);
  });
  viewEl.querySelector('[data-mcp-disconnect]')?.addEventListener('click', () => {
    saveStoredToken('');
    toast(t('本机 MCP 令牌已清除'), 'success', 2000);
    renderMcp(ctx, options);
  });
  viewEl.querySelector('[data-mcp-create]')?.addEventListener('click', async () => {
    const input = viewEl.querySelector('#mcp-label');
    const label = String(input?.value || '').trim();
    if (!label) { input?.focus(); toast(t('请输入客户端名称'), 'error', 2200); return; }
    const button = viewEl.querySelector('[data-mcp-create]');
    if (button) button.disabled = true;
    try {
      const data = await request('/api/mcp/tokens', { method: 'POST', body: JSON.stringify({ label }) });
      revealed = String(data?.token?.token || '');
      if (revealValue) revealValue.textContent = revealed;
      revealEl?.classList.remove('hidden');
      if (input) input.value = '';
      toast(t('令牌已创建'), 'success', 2200);
      await loadTokens();
    } catch (error) {
      toast(error.message || t('创建失败'), 'error', 3000);
    } finally {
      if (button) button.disabled = false;
    }
  });
  viewEl.querySelector('[data-mcp-copy-token]')?.addEventListener('click', async () => {
    if (await copyText(revealed)) toast(t('令牌已复制'), 'success', 1800);
  });
  viewEl.querySelector('[data-mcp-hide-token]')?.addEventListener('click', () => {
    revealEl?.classList.add('hidden');
    if (revealValue) revealValue.textContent = '';
    revealed = '';
  });

  void checkHealth();
  void loadTokens();
}
