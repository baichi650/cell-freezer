// 冰箱切换"调频轮盘"：底部导航栏上方的毛玻璃刻度盘，按住左右滑动切换冰箱。
// 对齐 android-app 的 FridgeDial / FridgePager：
//   * 按下即可拖动（不等 touch slop，也不需要长按）；
//   * 拖动中跨过半个刻度就立刻 onSelect，页面马上渲染那台冰箱；
//   * 松手后吸附到最近刻度；
//   * 选择不循环：index 夹在 0..N-1，越过两端按 0.3 阻尼（越拖越沉，最多再溢出 1 格）。
//
// DOM 结构（renderFridgeDial 产出；样式在 app.css）：
//   <div class="fridge-dial" data-dial style="--count:N;--index:i">
//     <b class="dial-label">名称</b>            ← 轮盘上方，闲置时隐藏；触摸时以透明胶囊显示
//     <div class="dial-track"><span class="dial-tick" data-dial-tick="0">…</div>
//     <i class="dial-needle"></i>
//   </div>
// 轮盘本身没有外框、底色和阴影（只展示刻度），冰箱数量不再显示。
//
// 为什么手势状态放在模块作用域：
//   onSelect 会触发 home 的整页重渲染（需求 3：轮盘一动立刻换冰箱），旧轮盘 DOM 随即被
//   销毁。若把拖动状态绑在元素上，手指还没抬起手势就断了。所以"当前手势"记在模块级
//   session 里，pointermove/pointerup 挂在 document 上，重渲染后的新轮盘 bindFridgeDial
//   时直接接管同一个手势继续拖。
//
// 本模块不 import 运行时依赖（esc 在本地实现），可独立测试。

const PX_PER_STEP = 42; // 每台冰箱对应的水平拖动距离（px），与原生 42dp 一致
const EDGE_DAMPING = 0.3; // 越界阻尼：指针只走实际位移的 30%
const OVERFLOW_STEPS = 1; // 越界最多再溢出 1 格（视觉上"顶住"边界）
const COMMIT_HYSTERESIS = 0.06; // 半刻度附近的抖动死区，避免边界来回重渲染
const SETTLE_MS = 220; // 松手吸附时长
const AXIS_LOCK_PX = 8; // 方向锁：位移超过 8px 判定主轴，竖向优先让页面滚动
const STEP_KEYS = ['ArrowLeft', 'ArrowRight'];

function esc(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

function clamp(value, lo, hi) {
  if (!Number.isFinite(value)) return lo;
  return Math.min(hi, Math.max(lo, value));
}

// easeOutCubic：起步快、收尾稳，观感接近原生的 spring(0.78, 300)
function easing(t) {
  return 1 - Math.pow(1 - t, 3);
}

function prefersReducedMotion() {
  try {
    return Boolean(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  } catch {
    return false;
  }
}

function boundsOf(root) {
  const count = Math.max(0, Number(root.style.getPropertyValue('--count')) || 0);
  return { count, last: Math.max(0, count - 1) };
}

function currentIndex(root, last) {
  return clamp(Math.round(Number(root.style.getPropertyValue('--index')) || 0), 0, last);
}

function applyPosition(root, value, last) {
  root.style.setProperty('--index', String(Number(value.toFixed(4))));
  root.classList.toggle('dial-at-start', value < -0.001);
  root.classList.toggle('dial-at-end', value > last + 0.001);
}

/**
 * 轮盘 HTML。
 * @param {Array<{id: string, name?: string, short?: string}>} fridges 冰箱列表，顺序即刻度顺序
 * @param {string} [currentId] 当前冰箱 id
 * @returns {string} 轮盘 HTML；不足 2 台时返回 ''（调用方据此不渲染）
 */
export function renderFridgeDial(fridges, currentId) {
  const list = Array.isArray(fridges) ? fridges : [];
  if (list.length < 2) return '';
  const found = list.findIndex((item) => item && item.id === currentId);
  const index = found < 0 ? 0 : found;
  const current = list[index] || {};
  const label = current.name || current.short || '';
  const ticks = list.map((item, i) => {
    const cls = `dial-tick${i === 0 || i === list.length - 1 ? ' edge' : ''}${i === index ? ' active' : ''}`;
    // --i 供 CSS 计算该刻度相对指针的位移：translateX((var(--i) - var(--index)) * 间距)
    return `<span class="${cls}" data-dial-tick="${i}" style="--i:${i}" aria-hidden="true"></span>`;
  }).join('');
  return `
    <div class="fridge-dial" data-dial role="slider" tabindex="0"
      aria-label="切换冰箱" aria-orientation="horizontal"
      aria-valuemin="0" aria-valuemax="${list.length - 1}" aria-valuenow="${index}"
      aria-valuetext="${esc(label)}"
      style="--count:${list.length};--index:${index}">
      <b class="dial-label" aria-hidden="true">${esc(label)}</b>
      <div class="dial-track">${ticks}</div>
      <i class="dial-needle" aria-hidden="true"></i>
    </div>`;
}

// ---------------------------------------------------------------- session ----
// 当前手势（模块级，跨重渲染存活）。字段：
//   pointerId  startX/startY  startPos  position  committed  axis('x'|'y'|null)
//   dragging  root（当前挂载的轮盘）  raf（吸附动画句柄）  onSelect(index)
let session = null;

function detachDocument() {
  document.removeEventListener('pointermove', onSessionMove, true);
  document.removeEventListener('pointerup', onSessionEnd, true);
  document.removeEventListener('pointercancel', onSessionEnd, true);
}

function cancelSettle() {
  if (session && session.raf) {
    cancelAnimationFrame(session.raf);
    session.raf = 0;
  }
}

function settle(root, target, last) {
  if (!session) return;
  cancelSettle();
  const from = Number(session.position) || 0;
  const goal = clamp(Math.round(target), 0, last);
  if (prefersReducedMotion() || Math.abs(goal - from) < 0.001) {
    session.position = goal;
    applyPosition(root, goal, last);
    root.classList.remove('dial-settling');
    return;
  }
  const gen = session.gen;
  const started = performance.now();
  root.classList.add('dial-settling');
  const step = () => {
    if (!session || !session.gen || session.gen !== gen) return;
    session.raf = 0;
    const progress = Math.min(1, (performance.now() - started) / SETTLE_MS);
    const next = from + (goal - from) * easing(progress);
    session.position = next;
    applyPosition(session.root || root, next, last);
    if (progress >= 1) {
      session.position = goal;
      applyPosition(session.root || root, goal, last);
      (session.root || root).classList.remove('dial-settling');
      return;
    }
    session.raf = requestAnimationFrame(step);
  };
  session.raf = requestAnimationFrame(step);
}

function onSessionMove(event) {
  if (!session || !session.dragging) return;
  if (event.pointerId != null && event.pointerId !== session.pointerId) return;
  const root = session.root;
  // 旧轮盘已被替换、新轮盘还没接管（home 重渲染的中间态）：这一帧先不画，
  // 也不结束手势——新轮盘 bind 时会把位置接回去。
  if (!root || !root.isConnected) return;
  const { last } = boundsOf(root);
  const dx = event.clientX - session.startX;
  const dy = event.clientY - session.startY;

  // 方向锁：起手 8px 内先判定主轴；竖向占优就交还给页面滚动，轮盘不抢
  if (!session.axis) {
    if (Math.abs(dx) < AXIS_LOCK_PX && Math.abs(dy) < AXIS_LOCK_PX) return;
    session.axis = Math.abs(dx) > Math.abs(dy) ? 'x' : 'y';
    if (session.axis === 'y') { onSessionEnd(null); return; }
  }
  if (session.axis !== 'x' || !dx) return;

  // 确认是水平拖动后才阻止默认滚动（CSS 上轮盘已设 touch-action: pan-y）
  if (event.cancelable) event.preventDefault();

  const raw = session.startPos - dx / PX_PER_STEP;
  let next = raw;
  // 边界：0..last 正常 1:1；越界按 0.3 阻尼，最多溢出 1 格
  if (raw < 0) next = Math.max(-OVERFLOW_STEPS, raw * EDGE_DAMPING);
  else if (raw > last) next = Math.min(last + OVERFLOW_STEPS, last + (raw - last) * EDGE_DAMPING);

  session.position = next;
  applyPosition(root, next, last);

  // 跨过半个刻度（带死区）立刻 commit → 页面即时切换，不等松手
  const clamped = clamp(next, 0, last);
  const rounded = Math.round(clamped);
  if (rounded !== session.committed && Math.abs(clamped - session.committed) > 0.5 + COMMIT_HYSTERESIS) {
    session.committed = rounded;
    root.setAttribute('aria-valuenow', String(rounded));
    if (typeof session.onSelect === 'function') session.onSelect(rounded);
  }
}

function onSessionEnd(event) {
  if (!session) return;
  if (event && event.pointerId != null && session.pointerId != null
    && event.pointerId !== session.pointerId) return;
  const root = session.root;
  detachDocument();
  session.dragging = false;
  session.pointerId = null;
  session.axis = null;
  if (!root) { session = null; return; }
  const { last } = boundsOf(root);
  root.classList.remove('dial-dragging', 'dial-at-start', 'dial-at-end');
  // 松手后才吸附；手指按住期间绝不与手势竞争
  settle(root, session.position, last);
  // 松手后名称胶囊再停留一会儿，然后回到闲置（缩小 + 隐藏名称）
  setIdleTimer(root, 900);
}

/** 延后把轮盘恢复成闲置态（缩小、隐藏名称）。同一个元素只保留一个定时器。 */
function setIdleTimer(root, delay) {
  if (root._dialIdle) clearTimeout(root._dialIdle);
  root._dialIdle = setTimeout(() => {
    root._dialIdle = 0;
    if (root.isConnected) root.classList.remove('dial-active');
  }, delay);
}

/**
 * 绑定轮盘手势。
 *
 * 交互参数：
 *   - 每台冰箱 42px 水平位移（PX_PER_STEP = 42），按下即跟随，无 touch slop、无长按；
 *   - 方向锁 8px：水平占优才接管，竖向占优直接放行给页面竖向滚动；
 *   - 拖动中 --index 连续更新，越过"半刻度 + 0.06 死区"立刻 onSelect（不等松手）；
 *   - 方向与原生一致：手指左滑 → 指针右移 → 下一台（index 增大）；
 *   - 越界 0.3 阻尼，最多溢出 1 格，视觉上"顶住"边界；
 *   - 松手吸附最近刻度：easeOutCubic / 220ms；prefers-reduced-motion 时瞬切；
 *   - ←/→ 键切一格（键盘与无障碍）。
 *
 * @param {HTMLElement|null} root renderFridgeDial 产出的根元素
 * @param {{onSelect?: (index: number) => void}} [options] onSelect 收到刻度索引
 * @returns {() => void} dispose：解绑本元素监听并收尾吸附动画
 */
export function bindFridgeDial(root, options = {}) {
  if (!root || typeof root.addEventListener !== 'function') return () => {};
  const { last } = boundsOf(root);
  if (last < 1) return () => {};
  const onSelect = typeof options.onSelect === 'function' ? options.onSelect : null;

  // 闲置态：轮盘缩小、名称隐藏；手指按住/拖动/键盘操作时展开并显示名称胶囊。
  // 重渲染会换掉 DOM，所以 "active" 要跟着 session 一起接管，否则拖动到一半
  // 名称会突然消失。
  const setActive = (on, delay = 0) => {
    if (root._dialIdle) { clearTimeout(root._dialIdle); root._dialIdle = 0; }
    if (!on) {
      if (delay > 0) setIdleTimer(root, delay);
      else root.classList.remove('dial-active');
      return;
    }
    if (root.isConnected) root.classList.add('dial-active');
  };

  if (session && session.dragging) {
    // 接管进行中的手势（onSelect 触发的整页重渲染）：
    // 把 session 里的连续位置写回新元素，指针不会跳回整数刻度。
    session.root = root;
    applyPosition(root, session.position, last);
    setActive(true);
  } else {
    cancelSettle();
    const initial = currentIndex(root, last);
    session = {
      gen: (session ? session.gen + 1 : 1),
      pointerId: null, startX: 0, startY: 0, startPos: initial,
      position: initial, committed: initial, axis: null, dragging: false,
      raf: 0, root, onSelect,
    };
    setActive(false);
  }
  session.onSelect = onSelect;

  const onPointerDown = (event) => {
    if (event.pointerType === 'mouse' && event.button != null && event.button !== 0) return;
    if (event.isPrimary === false) return; // 多指手势交给浏览器（页面缩放）
    cancelSettle();
    setActive(true);
    const start = currentIndex(root, last);
    session.dragging = true;
    session.pointerId = event.pointerId;
    session.startX = event.clientX;
    session.startY = event.clientY;
    session.startPos = start;
    session.position = start;
    session.committed = start;
    session.axis = null;
    session.root = root;
    root.classList.add('dial-dragging');
    root.classList.remove('dial-settling');
    // 故意不 setPointerCapture：轮盘会被重渲染替换，捕获目标一销毁手势就断；
    // 改用 document 级监听，保证跨重渲染连续拖动。
    document.addEventListener('pointermove', onSessionMove, { capture: true, passive: false });
    document.addEventListener('pointerup', onSessionEnd, { capture: true, passive: true });
    document.addEventListener('pointercancel', onSessionEnd, { capture: true, passive: true });
  };

  const onKeyDown = (event) => {
    if (!STEP_KEYS.includes(event.key)) return;
    event.preventDefault();
    cancelSettle();
    const current = currentIndex(root, last);
    const next = clamp(current + (event.key === 'ArrowLeft' ? -1 : 1), 0, last);
    if (next === current) return;
    setActive(true);
    setIdleTimer(root, 900);
    session.position = next;
    session.committed = next;
    applyPosition(root, next, last);
    root.setAttribute('aria-valuenow', String(next));
    if (onSelect) onSelect(next);
  };

  root.addEventListener('pointerdown', onPointerDown, { passive: true });
  root.addEventListener('keydown', onKeyDown);
  root.addEventListener('focus', () => setActive(true));

  root.setAttribute('aria-valuenow', String(currentIndex(root, last)));

  return function dispose() {
    root.removeEventListener('pointerdown', onPointerDown);
    root.removeEventListener('keydown', onKeyDown);
    root.classList.remove('dial-dragging', 'dial-at-start', 'dial-at-end');
    if (root._dialIdle) { clearTimeout(root._dialIdle); root._dialIdle = 0; }
    if (!session) return;
    if (session.root === root) {
      if (session.dragging) {
        // 手势进行中（home 正在重渲染）：保留 session，新轮盘 bind 时接管并写回位置。
        // 不能在这里清空，否则拖动会被拦腰截断。
        session.root = null;
        return;
      }
      cancelSettle();
      detachDocument();
      session = null;
    }
  };
}
