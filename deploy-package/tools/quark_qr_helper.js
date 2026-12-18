#!/usr/bin/env node
/**
 * quark_qr_helper.js —— 本机扫码登录夸克网盘，把 Cookie 交给冻存系统。
 *
 * 为什么要在宿主机跑：容器（python:3.12-slim）里既没有 node 也没有带界面的
 * 浏览器，扫码登录必须有真实浏览器。所以登录放在本机做，拿到 Cookie 后通过
 * 一次性 ticket 回传给容器 —— 助手本身**不需要**管理员密码。
 *
 * 移植自 tcia-monitor-v2.5.2/tools/quark_qr_login.js，去掉本地写文件的收尾，
 * 改为 POST 到 /api/admin/quark/login-cookie。
 *
 * 用法（在冻存系统设置里点「扫码登录」会给出完整命令）：
 *   node quark_qr_helper.js --host http://127.0.0.1:8362 --ticket <ticket>
 *                           [--profile <dir>] [--browser <exe>] [--timeout 300]
 *
 * 退出码：0 成功 / 1 参数或环境问题 / 2 等待登录超时
 */

const fs = require('fs');
const os = require('os');
const path = require('path');

let chromium;
try {
  ({ chromium } = require('playwright'));
} catch (e) {
  console.error('NO_PLAYWRIGHT: 请先 npm i playwright（并 npx playwright install chromium）');
  process.exit(1);
}

const PAN_URL = 'https://pan.quark.cn/';
const LOGIN_KEYS = ['__pus', '__puus', '__kp', '__kps'];

const arg = (name, def) => {
  const i = process.argv.indexOf('--' + name);
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : def;
};
const flag = (name) => process.argv.includes('--' + name);

const host = arg('host', 'http://127.0.0.1:8362').replace(/\/+$/, '');
const ticket = arg('ticket', '');
const timeoutS = Number(arg('timeout', '300'));
const profile = arg('profile', path.join(os.homedir(), '.freezer-quark-profile'));
const browserExe = arg('browser', '') || undefined;
const quiet = flag('quiet');

const say = (m) => { if (!quiet) console.log(m); };
const die = (code, m) => { console.error(m); process.exit(code); };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

if (!ticket) die(1, '缺少 --ticket（请从冻存系统设置页复制完整命令）');

/** 读浏览器里命中的夸克登录 Cookie。 */
async function readKeys(ctx) {
  const cs = {};
  for (const c of await ctx.cookies()) {
    if (c.domain.includes('quark.cn')) cs[c.name] = c.value;
  }
  const have = LOGIN_KEYS.filter((k) => cs[k]);
  return { cs, have };
}

function buildCookieHeader(cs) {
  return LOGIN_KEYS.map((k) => `${k}=${cs[k]}`).join('; ');
}

/** 等 cookie 里凑齐四个登录字段。 */
async function waitKeys(ctx, deadline, tag) {
  while (Date.now() < deadline) {
    const { have } = await readKeys(ctx);
    if (have.length === LOGIN_KEYS.length) return;
    await sleep(1000);
  }
  const { have } = await readKeys(ctx);
  say(`超时：仅取得 ${have.length}/${LOGIN_KEYS.length} 个字段 [${tag}]`);
}

async function findClickable(page, selectors) {
  for (const sel of selectors) {
    try {
      const loc = page.locator(sel).first();
      if (await loc.count()) return loc;
    } catch (e) { /* 选择器不支持时跳过 */ }
  }
  return null;
}

async function postCookie(cookie) {
  const url = host + '/api/admin/quark/login-cookie';
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ ticket, cookie }),
  });
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch (e) { data = { ok: false, message: text.slice(0, 200) }; }
  return { status: res.status, data };
}

(async () => {
  const deadline = Date.now() + timeoutS * 1000;
  say('▶ 启动浏览器，准备登录夸克网盘…');

  let ctx;
  try {
    ctx = await chromium.launchPersistentContext(profile, {
      headless: false,
      executablePath: browserExe,
      viewport: { width: 1200, height: 820 },
      args: ['--disable-blink-features=AutomationControlled'],
    });
  } catch (e) {
    die(1, '启动浏览器失败：' + e.message + '\n提示：可用 --browser 指定 Chrome 路径');
  }

  const page = ctx.pages()[0] || (await ctx.newPage());
  try {
    await page.goto(PAN_URL, { waitUntil: 'domcontentloaded', timeout: 45000 });
  } catch (e) {
    say('打开登录页较慢，继续等待…');
  }
  await sleep(2000);

  // 路径 A：持久化 profile 里已有登录态
  let { have } = await readKeys(ctx);
  if (have.length === LOGIN_KEYS.length) {
    say('✔ 复用已有登录态');
  } else {
    // 路径 B：本机夸克客户端已登录 → 页面弹「确认登录」
    const confirmBtn = await findClickable(page, [
      'button:has-text("确认登录")',
      'div[class*="confirm"]:has-text("登录")',
      'button[class*="confirm"]',
    ]);
    if (confirmBtn) {
      say('检测到「确认登录」按钮，自动点击…');
      await confirmBtn.click({ timeout: 5000 }).catch(() => {});
      await sleep(2000);
      ({ have } = await readKeys(ctx));
    }
  }

  // 路径 C：切到扫码登录，等用户用夸克 App 扫
  if (have.length !== LOGIN_KEYS.length) {
    const qrTab = await findClickable(page, [
      'div[class*="other-mode-item"]:has-text("扫码登录")',
      'div[class*="other-mode"] >> text=扫码登录',
    ]);
    if (qrTab) {
      await qrTab.click({ timeout: 5000, force: true }).catch(async () => {
        await qrTab.evaluate((b) => b.click()).catch(() => {});
      });
      await sleep(1500);
    }
    say('');
    say('👉 请在刚弹出的浏览器窗口里，用【夸克 App 扫码】登录。');
    say('   （窗口里若同时有「确认登录」按钮，直接点它更快。）');
    say('   登录成功会自动回传，不需要在终端里做任何操作。');
    say('');
    await waitKeys(ctx, deadline, 'qr');
    ({ have } = await readKeys(ctx));
  }

  if (have.length !== LOGIN_KEYS.length) {
    try { await ctx.close(); } catch (e) { /* 忽略 */ }
    die(2, `❌ 等待登录超时，未取得登录态（字段 ${have.length}/${LOGIN_KEYS.length}）`);
  }

  const { cs } = await readKeys(ctx);
  const cookie = buildCookieHeader(cs);
  say(`✔ 已取得登录态（${LOGIN_KEYS.length} 个字段，长度 ${cookie.length}）`);

  try {
    const { status, data } = await postCookie(cookie);
    try { await ctx.close(); } catch (e) { /* 忽略 */ }
    if (data && data.ok) {
      say('✅ 已回传给冻存系统，请回到设置页点击「校验」。');
      process.exit(0);
    }
    die(1, `回传失败 HTTP ${status}: ${(data && data.message) || '未知错误'}`);
  } catch (e) {
    try { await ctx.close(); } catch (err) { /* 忽略 */ }
    die(1, '回传失败：' + e.message);
  }
})().catch((e) => die(1, '未预期错误：' + e.message));
