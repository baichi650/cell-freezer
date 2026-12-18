// Login screen: server address, connection test, credentials and the data
// language switch. Mirrors the Android flow (scheme + host, never rewrite the
// typed host) and keeps the address for the next visit.

import { api, CONNECTION_RETRY_DELAYS, friendlyError, isConnectionFailure, normalizeOrigin, originFromLocation, splitOrigin } from '../api.js';
import { isNativeShell } from '../native.js';
import { applyShellLanguage, getLanguage, t } from '../i18n.js';
import { store } from '../store.js';
import { $, esc } from '../util.js';
import { setBusy, toast } from '../ui.js';

let bound = false;
let checkId = 0;
let checkingOrigin = '';

function defaultAddress() {
  // Inside the APK the document origin is the Capacitor shell (http://localhost),
  // never the Freezer server, so only a remembered address may prefill.
  return splitOrigin(isNativeShell() ? store.settings.origin : originFromLocation());
}

function currentOrigin() {
  const scheme = $('#login-scheme').value;
  const host = $('#login-host').value.trim().replace(/^https?:\/\//i, '').replace(/\/+$/, '');
  if (!host) return '';
  return normalizeOrigin(`${scheme}://${host}`);
}

export function showLogin() {
  $('#app-shell').classList.add('hidden');
  const screen = $('#login-screen');
  const wasHidden = screen.classList.contains('hidden');
  screen.classList.remove('hidden');
  screen.setAttribute('aria-hidden', 'false');
  document.body.classList.remove('app-ready');

  if (!bound) {
    bound = true;
    const address = defaultAddress();
    $('#login-scheme').value = address.scheme === 'https' ? 'https' : 'http';
    $('#login-host').value = address.host || '';
    $('#login-username').value = store.settings.lastUsername || '';
    $('#login-remember').checked = Boolean(store.settings.remember);
    updateHttpWarning();
    $('#login-scheme').addEventListener('change', () => {
      updateHttpWarning();
      clearConnectionResult();
    });
    $('#login-host').addEventListener('input', clearConnectionResult);
    $('#login-lang').addEventListener('click', toggleLanguage);
    $('#login-mcp')?.addEventListener('click', () => { window.location.hash = '#/mcp'; });
    $('#btn-test').addEventListener('click', () => checkLoginConnection(true));
    $('#login-form').addEventListener('submit', submitLogin);
    $('#login-host').addEventListener('keydown', (event) => {
      if (event.key === 'Enter') { event.preventDefault(); checkLoginConnection(true); }
    });
    $('#login-password').addEventListener('keydown', (event) => {
      if (event.key === 'Enter') { event.preventDefault(); submitLogin(event); }
    });
  }
  updateLanguagePill();
  if (wasHidden) {
    checkLoginConnection();
    setTimeout(() => { $('#login-username').focus({ preventScroll: true }); }, 80);
  }
}

export function hideLogin() {
  const screen = $('#login-screen');
  screen.classList.add('hidden');
  screen.setAttribute('aria-hidden', 'true');
}

function updateLanguagePill() {
  const button = $('#login-lang');
  applyShellLanguage();
  const isEn = getLanguage() === 'en';
  const zh = button.querySelector('.lang-pill-zh');
  const en = button.querySelector('.lang-pill-en');
  if (zh) zh.classList.toggle('is-active', !isEn);
  if (en) en.classList.toggle('is-active', isEn);
  button.classList.toggle('is-en', isEn);
  button.setAttribute('aria-label', isEn ? t('切换语言：当前 English，点击切换中文') : t('切换语言：当前中文，点击切换 English'));
  button.title = t('切换语言');
}

function toggleLanguage() {
  const next = getLanguage() === 'en' ? 'zh' : 'en';
  store.saveSettings({ language: next });
  updateLanguagePill();
}

function updateHttpWarning() {
  const warning = $('#login-http-warning');
  warning.hidden = $('#login-scheme').value !== 'http';
}

function clearConnectionResult() {
  checkId += 1;
  checkingOrigin = '';
  setBusy($('#btn-test'), false);
  $('#login-test-result').className = 'test-result';
  $('#login-test-result').textContent = '';
}

export async function checkLoginConnection(manual = false) {
  if ($('#login-screen').classList.contains('hidden')) return;
  const origin = currentOrigin();
  const result = $('#login-test-result');
  if (!origin) {
    if (!manual) return;
    result.className = 'test-result bad';
    result.textContent = t("请输入服务器地址");
    return;
  }
  if (!manual && checkingOrigin === origin) return;
  const attempt = ++checkId;
  checkingOrigin = origin;
  const button = $('#btn-test');
  if (manual) {
    setBusy(button, true, t("测试中…"));
    result.className = 'test-result';
    result.textContent = '';
  }
  const current = () => attempt === checkId && !$('#login-screen').classList.contains('hidden');
  try {
    let data;
    for (let index = 0; current(); index += 1) {
      try {
        data = await api.health(origin);
        if (data?.storageReady !== false || manual || index === CONNECTION_RETRY_DELAYS.length) break;
      } catch (error) {
        if (manual || !isConnectionFailure(error) || index === CONNECTION_RETRY_DELAYS.length) throw error;
      }
      if (!current()) return;
      await new Promise(resolve => setTimeout(resolve, CONNECTION_RETRY_DELAYS[index]));
    }
    if (!current()) return;
    if (data?.ok !== true) {
      result.className = 'test-result bad';
      result.textContent = t('服务器响应格式不正确，请核对服务器地址');
      return;
    }
    if (data.storageReady === false) {
      result.className = 'test-result bad';
      result.textContent = t('服务器可达，库存存储尚未就绪');
      return;
    }
    result.className = 'test-result ok';
    const auth = data.miniAuth && data.miniAuth.configured ? t("账号已配置") : t("账号未配置");
    result.textContent = `${t('服务器可达')} · ${auth}`;
  } catch (error) {
    if (!current()) return;
    result.className = 'test-result bad';
    result.textContent = friendlyError(error);
  } finally {
    if (attempt === checkId) {
      checkingOrigin = '';
      setBusy(button, false);
    }
  }
}

async function submitLogin(event) {
  if (event) event.preventDefault();
  const errorEl = $('#login-error');
  errorEl.textContent = '';
  const origin = currentOrigin();
  const username = $('#login-username').value.trim();
  const password = $('#login-password').value;
  if (!origin) { errorEl.textContent = t("请输入有效的服务器地址"); return; }
  if (!username) { errorEl.textContent = t("请输入用户名"); return; }
  if (!password) { errorEl.textContent = t("请输入密码"); return; }

  const button = $('#btn-login');
  setBusy(button, true, t("登录中…"));
  try {
    const data = await api.login(origin, username, password);
    if (!data || !data.token) throw new Error(data && data.message ? data.message : t("登录响应缺少令牌"));
    const session = data.session || {};
    const user = {
      username: session.username || username,
      displayName: session.displayName || session.username || username,
      role: session.role || 'user',
      permissions: session.permissions || {},
    };
    const remember = $('#login-remember').checked;
    store.saveSession({
      token: data.token,
      origin,
      user,
      savedAt: Date.now(),
    }, remember);
    store.saveSettings({
      origin,
      host: origin.replace(/^https?:\/\//, ''),
      scheme: origin.startsWith('https') ? 'https' : 'http',
      lastUsername: user.username,
      remember,
    });
    api.configure(origin, data.token);
    $('#login-password').value = '';
    hideLogin();
    const { onLoggedIn } = await import('../app.js');
    await onLoggedIn({ firstLogin: true });
  } catch (error) {
    console.error('login flow failed', error);
    errorEl.textContent = error.kind === 'unauthorized' ? error.message : friendlyError(error);
  } finally {
    setBusy(button, false);
  }
}

export function renderLoginHtml() {
  return `<p class="muted">${esc(t("请输入服务器地址和账号"))}</p>`;
}
