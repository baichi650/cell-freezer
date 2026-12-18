// The active page stays interactive until a horizontal drag is confirmed.
const START_DISTANCE = 8;
const SWITCH_DISTANCE = 60;
const EDGE_GUARD = 24;
const CLICK_GUARD = 400;
const EXCLUDED = 'input, select, textarea, [contenteditable], [data-dial], [data-no-swipe], .stat-capsule, .crumb-row';
const translate = (x) => `translate3d(${x}px, 0, 0)`;

/**
 * @param {HTMLElement} root Gesture surface including the header and navigation.
 * @param {HTMLElement} scroller Vertical content scroller.
 * @param {HTMLElement} current Current fridge content (the fixed dial is a sibling).
 * @param {{pageFor: (direction: number) => {id: string, html: string} | null,
 *          select: (id: string) => void}} callbacks
 * @returns {() => void} Removes listeners, previews and pending animations.
 */
export function bindFridgeSwipe(root, scroller, current, { pageFor, select }) {
  const motion = matchMedia('(prefers-reduced-motion: reduce)');
  let gesture = null;
  let preview = null;
  let page = null;
  let direction = 0;
  let frame = 0;
  let offset = 0;
  let animations = [];
  let paging = false;
  let suppressUntil = 0;

  function removePreview() {
    preview?.parentElement.remove();
    preview = null;
  }

  function clearVisuals() {
    cancelAnimationFrame(frame);
    frame = 0;
    for (const animation of animations) animation.cancel();
    animations = [];
    paging = false;
    removePreview();
    page = null;
    direction = 0;
    offset = 0;
    current.style.removeProperty('transform');
    root.classList.remove('fridge-swipe-active');
  }

  function draw(dx, layout) {
    const nextDirection = Math.sign(dx);
    if (nextDirection && nextDirection !== direction) {
      direction = nextDirection;
      page = pageFor(direction);
      removePreview();
      if (page && !motion.matches) {
        const clip = document.createElement('div');
        clip.className = 'fridge-swipe-preview';
        clip.setAttribute('aria-hidden', 'true');
        clip.inert = true;
        Object.assign(clip.style, {
          left: `${layout.viewport.left}px`, top: `${layout.viewport.top}px`,
          width: `${layout.viewport.width}px`, height: `${layout.viewport.height}px`,
        });
        preview = document.createElement('div');
        preview.className = 'fridge-section';
        preview.innerHTML = page.html;
        Object.assign(preview.style, {
          width: `${layout.width}px`, marginLeft: `${layout.left}px`, marginTop: `${layout.top}px`,
        });
        clip.append(preview);
        root.append(clip);
      }
    }
    if (motion.matches) return;
    const stride = layout.viewport.width;
    offset = page ? Math.max(-stride, Math.min(stride, dx)) : Math.max(-40, Math.min(40, dx * 0.25));
    current.style.transform = translate(offset);
    if (preview) preview.style.transform = translate(offset - direction * stride);
  }

  function stopTracking() {
    const active = gesture;
    gesture = null;
    document.removeEventListener('pointermove', onMove, true);
    document.removeEventListener('pointerup', onEnd, true);
    document.removeEventListener('pointercancel', onEnd, true);
    document.removeEventListener('pointerdown', onAdditionalPointer, true);
    if (active && root.hasPointerCapture(active.id)) root.releasePointerCapture(active.id);
    return active;
  }

  function settle(active, dx, cancelled) {
    cancelAnimationFrame(frame);
    frame = 0;
    if (!cancelled) draw(dx, active.layout);
    const id = !cancelled && Math.abs(dx) >= SWITCH_DISTANCE ? page?.id : null;
    const complete = () => {
      clearVisuals();
      if (id) select(id);
    };
    if (motion.matches || !offset || !current.animate) {
      complete();
      return;
    }
    const stride = direction * active.layout.viewport.width;
    const destination = id ? stride : 0;
    const timing = { duration: id ? 220 : 175, easing: 'cubic-bezier(.22,.61,.36,1)', fill: 'forwards' };
    paging = Boolean(id);
    animations = [current.animate([{ transform: translate(offset) }, { transform: translate(destination) }], timing)];
    if (preview) {
      animations.push(preview.animate([
        { transform: translate(offset - stride) }, { transform: translate(destination - stride) },
      ], timing));
    }
    Promise.all(animations.map((animation) => animation.finished)).then(complete, () => {});
  }

  function onDown(event) {
    if (event.isPrimary === false || event.button !== 0 || gesture) return;
    suppressUntil = 0;
    if (paging) return;
    if (animations.length) clearVisuals();
    if (event.clientX < EDGE_GUARD || event.clientX > window.innerWidth - EDGE_GUARD) return;
    if (event.target.closest(EXCLUDED) || document.querySelector('#scrim.show, #overlay-root .overlay')) return;
    gesture = { id: event.pointerId, x: event.clientX, y: event.clientY, dx: 0, layout: null };
    document.addEventListener('pointermove', onMove, { capture: true, passive: false });
    document.addEventListener('pointerup', onEnd, true);
    document.addEventListener('pointercancel', onEnd, true);
    document.addEventListener('pointerdown', onAdditionalPointer, true);
  }

  function onMove(event) {
    const active = gesture;
    if (!active || event.pointerId !== active.id) return;
    const dx = event.clientX - active.x;
    const dy = event.clientY - active.y;
    if (!active.layout) {
      if (Math.max(Math.abs(dx), Math.abs(dy)) < START_DISTANCE) return;
      if (Math.abs(dx) <= Math.abs(dy)) { stopTracking(); return; }
      const viewport = scroller.getBoundingClientRect();
      const bounds = current.getBoundingClientRect();
      active.layout = {
        viewport, width: bounds.width, left: bounds.left - viewport.left,
        top: bounds.top - viewport.top + scroller.scrollTop,
      };
      root.classList.add('fridge-swipe-active');
      root.setPointerCapture(active.id);
    }
    if (event.cancelable) event.preventDefault();
    active.dx = dx;
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      draw(active.dx, active.layout);
    });
  }

  function onEnd(event) {
    if (!gesture || event.pointerId !== gesture.id) return;
    const active = stopTracking();
    if (!active.layout) return;
    const cancelled = event.type !== 'pointerup';
    if (!cancelled) suppressUntil = performance.now() + CLICK_GUARD;
    settle(active, event.clientX - active.x, cancelled);
  }

  function onLostCapture(event) {
    if (event.target === root) onEnd(event);
  }

  function onAdditionalPointer(event) {
    if (event.isPrimary === false) abort();
  }

  function onClick(event) {
    if (event.detail === 0 || performance.now() >= suppressUntil) return;
    suppressUntil = 0;
    event.preventDefault();
    event.stopPropagation();
  }

  function abort() {
    stopTracking();
    clearVisuals();
  }

  root.classList.add('fridge-swipe-surface');
  scroller.classList.add('fridge-swipe-view');
  root.addEventListener('pointerdown', onDown, true);
  root.addEventListener('lostpointercapture', onLostCapture);
  root.addEventListener('click', onClick, true);
  root.addEventListener('contextmenu', abort, true);
  window.addEventListener('resize', abort);
  return () => {
    abort();
    root.classList.remove('fridge-swipe-surface');
    scroller.classList.remove('fridge-swipe-view');
    root.removeEventListener('pointerdown', onDown, true);
    root.removeEventListener('lostpointercapture', onLostCapture);
    root.removeEventListener('click', onClick, true);
    root.removeEventListener('contextmenu', abort, true);
    window.removeEventListener('resize', abort);
  };
}
