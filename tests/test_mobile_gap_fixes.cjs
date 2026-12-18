/**
 * Mobile web regression tests for docs/ANDROID_WEB_FUNCTIONAL_GAP_AUDIT.md.
 *
 * Why this test exists
 * --------------------
 * The audit lists eight behavioural differences between the Kotlin client and the
 * HTML client (`deploy-package/mobile/`). Most of them are pure mapping or write
 * decisions, so they can be exercised without a browser: this harness imports the
 * real ES modules with in-memory browser stubs, seeds them with the same test data
 * the audit used, and asserts the branch that now runs.
 *
 * Cases that need a real layout (grid geometry, sheet animations) are NOT covered
 * here; for those the file asserts the CSS/source rule that was added instead, and
 * says so in the case name. Nothing in this file proves on-device behaviour.
 *
 * Usage:
 *   node tests/test_mobile_gap_fixes.cjs
 */

'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const ROOT = path.resolve(__dirname, '..');
const MOBILE = path.join(ROOT, 'deploy-package', 'mobile');

const failures = [];
const checks = [];

function check(condition, message) {
  checks.push(message);
  if (condition) {
    console.log('OK   ' + message);
  } else {
    failures.push(message);
    console.log('FAIL ' + message);
  }
}

function url(relative) {
  return pathToFileURL(path.join(MOBILE, relative)).href;
}

// --------------------------------------------------------------------- stubs ---
function memoryStorage() {
  const map = new Map();
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => { map.set(key, String(value)); },
    removeItem: (key) => { map.delete(key); },
    clear: () => map.clear(),
    key: (index) => Array.from(map.keys())[index] || null,
    get length() { return map.size; },
    _map: map,
  };
}

class FakeElement {
  constructor(tag = 'div') {
    this.tagName = tag.toUpperCase();
    this.innerHTML = '';
    this.textContent = '';
    this.className = '';
    this.hidden = false;
    this.disabled = false;
    this.dataset = {};
    this.style = { setProperty() {}, removeProperty() {} };
    this.children = [];
    this.classList = {
      add: () => {},
      remove: () => {},
      toggle: () => {},
      contains: () => false,
    };
  }

  addEventListener() {}
  removeEventListener() {}
  appendChild(child) { this.children.push(child); return child; }
  removeChild() {}
  remove() {}
  querySelector() { return null; }
  querySelectorAll() { return []; }
  closest() { return null; }
  focus() {}
  scrollIntoView() {}
  getBoundingClientRect() { return { top: 0, left: 0, width: 0, height: 0 }; }
  get firstElementChild() { return null; }
}

function installBrowserStubs() {
  globalThis.localStorage = memoryStorage();
  globalThis.sessionStorage = memoryStorage();
  const elements = new Map();
  for (const selector of ['#app-shell', '#view', '#appbar', '#tabbar', '#scrim', '#sidebar', '#boot', '#overlay-root']) {
    elements.set(selector, new FakeElement());
  }
  const fakeWindow = {
    location: { hash: '#/home', pathname: '/mobile/index.html', search: '', origin: 'http://127.0.0.1' },
    history: null,
    addEventListener(type, handler) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(handler);
    },
    removeEventListener(type, handler) {
      listeners.get(type)?.delete(handler);
    },
    innerWidth: 390,
    innerHeight: 844,
  };
  const listeners = new Map();
  const emit = (type, event) => {
    for (const handler of listeners.get(type) || []) handler(event);
  };
  const history = {
    state: null,
    entries: [{ state: null, hash: '#/home', pathname: '/mobile/index.html', search: '' }],
    index: 0,
    pending: Promise.resolve(),
    get length() { return this.entries.length; },
    _parts(target) {
      const text = String(target || '');
      const hashAt = text.indexOf('#');
      const before = hashAt >= 0 ? text.slice(0, hashAt) : text;
      const hash = hashAt >= 0 ? text.slice(hashAt) : '#/home';
      const queryAt = before.indexOf('?');
      return {
        pathname: queryAt >= 0 ? before.slice(0, queryAt) : (before || fakeWindow.location.pathname),
        search: queryAt >= 0 ? before.slice(queryAt) : '',
        hash,
      };
    },
    _apply(entry) {
      fakeWindow.location.pathname = entry.pathname;
      fakeWindow.location.search = entry.search;
      fakeWindow.location.hash = entry.hash;
    },
    reset(hash = '#/home') {
      this.entries = [{ state: null, ...this._parts(hash) }];
      this.index = 0;
      this.state = null;
      this._apply(this.entries[0]);
    },
    pushState(state, _title, target) {
      const entry = { state, ...this._parts(target) };
      this.entries = this.entries.slice(0, this.index + 1);
      this.entries.push(entry);
      this.index = this.entries.length - 1;
      this.state = state;
      this._apply(entry);
    },
    replaceState(state, _title, target) {
      const entry = { state, ...this._parts(target) };
      this.entries[this.index] = entry;
      this.state = state;
      this._apply(entry);
    },
    back() {
      this.pending = Promise.resolve().then(() => {
        if (this.index <= 0) return;
        this.index -= 1;
        const entry = this.entries[this.index];
        this.state = entry.state;
        this._apply(entry);
        emit('popstate', { state: entry.state });
        emit('hashchange', {});
      });
      return this.pending;
    },
    whenSettled() { return this.pending; },
  };
  fakeWindow.history = history;
  globalThis.window = fakeWindow;
  globalThis.document = {
    body: new FakeElement('body'),
    documentElement: new FakeElement('html'),
    title: '',
    hidden: false,
    querySelector: (selector) => elements.get(selector) || null,
    querySelectorAll: () => [],
    getElementById: (id) => elements.get('#' + id) || null,
    createElement: (tag) => new FakeElement(tag),
    addEventListener() {},
    removeEventListener() {},
  };
  globalThis.requestAnimationFrame = (fn) => { if (typeof fn === 'function') fn(0); return 0; };
  return fakeWindow;
}

// ----------------------------------------------------------------- data seeds ---
function fridgeFolder(id, spec, extra = {}) {
  return {
    id, name: id, parentId: null, displayType: 'fridge', fridgeSpec: spec, sortOrder: 1, ...extra,
  };
}

function plainFolder(id, parentId, extra = {}) {
  return { id, name: id, parentId, sortOrder: 1, ...extra };
}

function mkBox(id, folderId, extra = {}) {
  return {
    id, name: id, folderId, rows: 2, cols: 2, vials: {}, boxRev: 1, contentHash: 'h1', ...extra,
  };
}

function seed(model, { folders = [], boxes = [] }) {
  model.state.folders = folders;
  model.state.folderMap = {};
  for (const folder of folders) model.state.folderMap[folder.id] = folder;
  model.state.boxes = {};
  for (const box of boxes) model.state.boxes[box.id] = model.normalizeBox(box);
  model.state.manifestRevision = 5;
  model.state.indexRevision = 5;
  model.state.indexHash = 'index-hash';
  model.state.user = { username: 'admin', displayName: 'Admin', role: 'admin' };
  model.state.permissions = {};
}

function slotBoxIds(rack) {
  return rack.slots.map((slot) => (slot ? slot.id : null));
}

// ---------------------------------------------------------------------- main ---
async function main() {
  const fakeWindow = installBrowserStubs();

  const model = await import(url('js/model.js'));
  const apiModule = await import(url('js/api.js'));
  const write = await import(url('js/write.js'));
  const storeModule = await import(url('js/store.js'));
  const router = await import(url('js/router.js'));

  const { ApiError, api } = apiModule;
  const { store } = storeModule;

  // ---------------------------------------------------------------- H80 ------
  {
    const fridge = fridgeFolder('f1', 'h80', { h80Drawers: 2, h80SlotCount: 2 });
    const mappedRack = plainFolder('rack-a', 'f1', { h80DrawerPosition: { fridgeId: 'f1', drawerIndex: 0 } });
    const otherFridge = fridgeFolder('f2', 'h80', { h80Drawers: 1, h80SlotCount: 2 });
    const looseFolder = plainFolder('loose', 'f1');
    const boxes = [
      // Valid stored position inside the mapped drawer.
      mkBox('placed', 'rack-a', { h80Position: { fridgeId: 'f1', drawerIndex: 0, slotIndex: 1 } }),
      // Stored position names ANOTHER fridge: must not occupy this fridge's slots.
      mkBox('foreign', 'loose', { h80Position: { fridgeId: 'f2', drawerIndex: 0, slotIndex: 0 } }),
      // No position and no mapped drawer folder: it used to be dropped into the
      // first rack with a free slot.
      mkBox('orphan', 'loose'),
    ];
    seed(model, { folders: [fridge, mappedRack, otherFridge, looseFolder], boxes });
    const structure = model.mapFridge(fridge);
    const rack = structure.racks[0];
    check(rack.name === 'rack-a', 'H80: a folder with h80DrawerPosition names the rack');
    check(rack.slots[1] && rack.slots[1].id === 'placed', 'H80: a valid stored position keeps its slot');
    check(!rack.slots[0], 'H80: an unowned box no longer takes the first free slot');
    const unmappedIds = structure.unmapped.map((box) => box.id).sort();
    check(unmappedIds.join(',') === 'foreign,orphan', 'H80: unowned boxes are reported as 未定位容器');
  }

  // ---------------------------------------------------------------- LN2 ------
  {
    const tank = fridgeFolder('ln2', 'ln2', { ln2SlotCount: 3 });
    const rackFolder = plainFolder('k1', 'ln2', { displayType: 'rack', ln2SlotCount: 3 });
    const outside = plainFolder('elsewhere', null);
    const boxes = [
      // Folder moved out of the tank subtree; the stored position still names its rack.
      mkBox('legacy', 'elsewhere', { ln2Position: { fridgeId: 'ln2', rackId: 'k1', slotIndex: 1 } }),
      mkBox('insider', 'k1', { ln2Position: { fridgeId: 'ln2', rackId: 'k1', slotIndex: 0 } }),
    ];
    seed(model, { folders: [tank, rackFolder, outside], boxes });
    const structure = model.mapFridge(tank);
    const rack = structure.racks[0];
    check(slotBoxIds(rack)[0] === 'insider' && slotBoxIds(rack)[1] === 'legacy',
      'LN2: a legacy ln2Position outside the subtree still lands in its rack slot');
    check(structure.unmapped.length === 0, 'LN2: no legacy box disappears from both the grid and 未定位');
  }

  // ---------------------------------------------------------------- M80 ------
  {
    const fridge = fridgeFolder('m80', 'm80', { tierCount: 1 });
    const tier = plainFolder('tier-1', 'm80', { displayType: 'tier', tierIndex: 1 });
    const plainRack = plainFolder('rack-plain', 'tier-1', {
      displayType: 'rack', rackDrawerCols: 2, rackDrawerRows: 2, rackDrawerBoxCount: 4,
    });
    const directRack = plainFolder('rack-direct', 'tier-1', {
      displayType: 'rack', rackDrawerCols: 1, rackDrawerRows: 2, rackDrawerBoxCount: 1,
    });
    const boxes = [
      // Non-direct rack + out-of-range stored drawer: it must NOT be pushed into a
      // spare drawer of this rack.
      mkBox('stray', 'rack-plain', { rackPosition: { fridgeId: 'm80', rackId: 'rack-plain', drawerIndex: 99, slotIndex: 0 } }),
      // Direct rack + out-of-range stored drawer: pinned to the LAST drawer.
      mkBox('direct-overflow', 'rack-direct', { rackPosition: { fridgeId: 'm80', rackId: 'rack-direct', drawerIndex: 7, slotIndex: 0 } }),
      // A legitimate direct-rack box in drawer 0.
      mkBox('direct-ok', 'rack-direct', { rackPosition: { fridgeId: 'm80', rackId: 'rack-direct', drawerIndex: 0, slotIndex: 0 } }),
    ];
    seed(model, { folders: [fridge, tier, plainRack, directRack], boxes });
    const structure = model.mapFridge(fridge);
    const plain = structure.tiers[0].racks.find((rack) => rack.id === 'rack-plain');
    const direct = structure.tiers[0].racks.find((rack) => rack.id === 'rack-direct');

    const plainBoxes = plain.drawers.flatMap((drawer) => drawer.boxes.map((box) => box.id));
    check(!plainBoxes.includes('stray'), 'M80: a non-direct rack never absorbs a stray container');
    check(structure.unmapped.some((box) => box.id === 'stray'), 'M80: that container is reported as 未定位容器');

    const lastDrawer = direct.drawers[direct.drawers.length - 1];
    check(lastDrawer.boxes.some((box) => box.id === 'direct-overflow'),
      'M80: a direct-box rack pins an out-of-range drawer to the last drawer');
    check(direct.drawers[0].boxes.some((box) => box.id === 'direct-ok'),
      'M80: an in-range direct-box drawer is preserved');
  }

  // --------------------------------------------------------------- search ----
  {
    const fridge = fridgeFolder('f9', 'm80');
    const folder = plainFolder('样本库', 'f9');
    const box = mkBox('b-search', '样本库', {
      vials: {
        '1-1': { name: 'HepG2', type: 'cell', date: '2026-03-01', concentration: '500 ng/µL' },
        '1-2': { name: 'Ab1-HepG2', type: 'antibody', date: '2025-11-02', concentration: '1 mg/mL' },
      },
    });
    seed(model, { folders: [fridge, folder], boxes: [box] });

    check(model.localSearch('2026-03').length === 1, 'search: the 日期 field is in the local index');
    check(model.localSearch('ng/µl').length === 1, 'search: the 浓度 field is in the local index');
    check(model.localSearch('样本库').length === 2, 'search: the folder name is in the local index');
    check(model.localSearch('抗体').length === 1, 'search: the 类型 label is in the local index');

    // Both records contain "hepg2": the exact name must sort first.
    const ranked = model.localSearch('hepg2');
    check(ranked.length === 2 && ranked[0].name === 'HepG2',
      'search: complete matches rank above mid-string matches');
  }

  // ------------------------------------------------------------ create guard --
  {
    const root = plainFolder('root', null);
    const existing = plainFolder('dup', 'root');
    seed(model, { folders: [root, existing], boxes: [] });
    let saveCalls = 0;
    api.bootstrap = async () => ({
      folders: [root, existing], boxesFull: {}, manifestRevision: 5, indexHash: 'index-hash',
    });
    api.saveState = async () => { saveCalls += 1; return { ok: true }; };

    const folderResult = await write.createFolder({ name: ' DUP ', parentId: 'root' });
    check(folderResult.ok === false && /同名/.test(folderResult.message),
      'create: a case-insensitive duplicate folder name is rejected up front');
    check(saveCalls === 0, 'create: nothing is posted when the duplicate check fails');

    const blank = await write.createFolder({ name: '   ', parentId: 'root' });
    check(blank.ok === false && /不能为空/.test(blank.message), 'create: an empty folder name is rejected');

    api.bootstrap = async () => ({
      folders: [root], boxesFull: { 'b-existing': mkBox('b-existing', 'root') }, manifestRevision: 5, indexHash: 'index-hash',
    });
    const boxResult = await write.createBox({ name: 'b-EXISTING', folderId: 'root', rows: 9, cols: 9 });
    check(boxResult.ok === false && /同名容器/.test(boxResult.message),
      'create: a duplicate container name in the same folder is rejected');
  }

  // ------------------------------------------------- 409 manifest-only retry --
  {
    const baseBox = mkBox('bx', 'f1', { boxRev: 7, contentHash: 'h7' });
    const folder = plainFolder('f1', null);

    // (a) refreshing shows the SAME box lock -> safe to resend once.
    seed(model, { folders: [folder], boxes: [baseBox] });
    let commits = 0;
    api.box = async () => ({
      box: { ...baseBox, boxRev: 7, contentHash: 'h7' },
      boxMeta: { boxRev: 7, contentHash: 'h7' },
      manifest: { revision: 9, indexHash: 'ih9' },
    });
    api.commitCell = async () => {
      commits += 1;
      if (commits === 1) throw new ApiError('conflict', 'manifest only', { status: 409, remote: { manifestRevision: 9 } });
      return {
        ok: true,
        boxMeta: { boxRev: 8, contentHash: 'h8' },
        authoritative: { mode: 'full_box', boxData: { ...baseBox, boxRev: 8, contentHash: 'h8', vials: { '1-1': { name: 'A', type: 'cell' } } } },
        manifestRevision: 9,
        indexHash: 'ih9',
      };
    };
    api.appendLogs = async () => ({ ok: true });
    const retried = await write.saveCell({ boxId: 'bx', pos: '1-1', record: { name: 'A', type: 'cell' } });
    check(retried.status === 'saved' && commits === 2,
      '409: a manifest-only conflict with an unchanged box lock is retried once');

    // (b) refreshing shows a CHANGED box lock -> report a real conflict, no resend.
    seed(model, { folders: [folder], boxes: [baseBox] });
    commits = 0;
    api.box = async () => ({
      box: { ...baseBox, boxRev: 8, contentHash: 'h8' },
      boxMeta: { boxRev: 8, contentHash: 'h8' },
      manifest: { revision: 9, indexHash: 'ih9' },
    });
    api.commitCell = async () => {
      commits += 1;
      throw new ApiError('conflict', 'manifest only', { status: 409, remote: { manifestRevision: 9 } });
    };
    const conflicted = await write.saveCell({ boxId: 'bx', pos: '1-1', record: { name: 'A', type: 'cell' } });
    check(conflicted.status === 'conflict' && commits === 1,
      '409: if the box itself moved during the refresh, the old record is not re-sent');
  }

  // -------------------------------------------------------- batch behaviour ---
  {
    const folder = plainFolder('f1', null);
    const baseBox = mkBox('bb', 'f1', { rows: 3, cols: 3, boxRev: 2, contentHash: 'h2' });
    api.appendLogs = async () => ({ ok: true });
    api.box = async () => ({
      box: { ...baseBox },
      boxMeta: { boxRev: 2, contentHash: 'h2' },
      manifest: { revision: 5, indexHash: 'index-hash' },
    });

    // (a) 500 on the first attempt for each cell: retried instead of dropped.
    seed(model, { folders: [folder], boxes: [baseBox] });
    const attempts = new Map();
    let commits = 0;
    api.commitCell = async (body) => {
      commits += 1;
      attempts.set(body.pos, (attempts.get(body.pos) || 0) + 1);
      if (attempts.get(body.pos) === 1) throw new ApiError('server', 'busy', { status: 500 });
      return {
        ok: true,
        boxMeta: { boxRev: 3, contentHash: 'h3' },
        authoritative: { mode: 'cell', cellRecord: { name: 'X', type: 'cell' } },
        manifestRevision: 6,
        indexHash: 'ih6',
      };
    };
    const busyResult = await write.batchPut({
      boxId: 'bb', positions: ['1-1', '1-2'], record: { name: 'X', type: 'cell' },
    });
    check(busyResult.successes.length === 2, 'batch: a 500 no longer drops the cell that hit it');
    check(commits === 4, 'batch: each 500 cell is retried once before moving on');

    // (b) a 409 stops the batch but the untouched cells stay in the retry list.
    seed(model, { folders: [folder], boxes: [baseBox] });
    api.commitCell = async (body) => {
      if (body.pos === '2-2') throw new ApiError('conflict', 'changed', { status: 409, remote: { boxRev: 9 } });
      return {
        ok: true,
        boxMeta: { boxRev: 3, contentHash: 'h3' },
        authoritative: { mode: 'cell', cellRecord: { name: 'X', type: 'cell' } },
        manifestRevision: 6,
        indexHash: 'ih6',
      };
    };
    const stopResult = await write.batchPut({
      boxId: 'bb', positions: ['1-1', '2-2', '3-3'], record: { name: 'X', type: 'cell' },
    });
    const failedPositions = stopResult.failed.map((row) => row.pos).sort();
    check(failedPositions.join(',') === '2-2,3-3',
      'batch: cells after the stopping conflict are reported for the retry list');
    check(stopResult.successes.length === 1, 'batch: cells written before the conflict are kept');
  }

  // ------------------------------------------------ session expiry vs cache ---
  {
    const accountKey = 'http://127.0.0.1|u';
    const draftsKey = `freezer.mobile.cache.v1:drafts:${accountKey}`;
    const logsKey = `freezer.mobile.cache.v1:logs:${accountKey}`;
    const session = { origin: 'http://127.0.0.1', token: 'tok', user: { username: 'u' } };

    store.saveSession(session, true);
    await store.saveDraft('bx', '1-1', { name: 'draft', type: 'cell' });
    await store.addPendingLogs([{ at: '2026-11-26T00:00:00Z', boxId: 'bx', pos: '1-1' }]);
    check(localStorage.getItem(draftsKey) !== null, 'cache: a draft is written for the account');
    check(localStorage.getItem(logsKey) !== null, 'cache: a pending audit log is queued');

    await store.endSession({ clearCache: false });
    check(localStorage.getItem(draftsKey) !== null, 'session: a 401 expiry keeps the draft');
    check(localStorage.getItem(logsKey) !== null, 'session: a 401 expiry keeps the pending audit log');
    check(store.session === null, 'session: the token is gone after expiry');

    store.saveSession(session, true);
    await store.endSession({ clearCache: true });
    check(localStorage.getItem(draftsKey) === null, 'session: an explicit sign-out still clears drafts');
    check(localStorage.getItem(logsKey) === null, 'session: an explicit sign-out still clears pending logs');

    const appSource = fs.readFileSync(path.join(MOBILE, 'js', 'app.js'), 'utf8');
    check(appSource.includes('store.endSession({ clearCache: !silent })'),
      'session: app.js keeps the cache only for the silent (401) path [source check]');
  }

  // A low-temperature cabinet can use a legacy type and direct shelves.
  {
    const cold = fridgeFolder('cold', 'm20');
    const shelf = plainFolder('cold-shelf', 'cold');
    const child = plainFolder('cold-child', shelf.id);
    const m80 = fridgeFolder('m80', 'm80');
    const denied = plainFolder('cold-denied', 'cold', { _noAccess: true });
    seed(model, { folders: [cold, shelf, child, m80, denied] });
    check(model.fridgeForFolder(cold.id) === cold, 'lowtemp: the cabinet root resolves to its overview');
    check(model.fridgeForFolder(child.id) === cold, 'lowtemp: nested folders resolve to the same legacy cabinet');
    check(model.fridgeForFolder(m80.id) === m80 && !model.fridgeForFolder(denied.id),
      'tree: cabinet types resolve and inaccessible folders have no preview target');
  }

  // --------------------------------------------------------------- routing ---
  {
    fakeWindow.history.reset('#/search');
    fakeWindow.addEventListener('popstate', (event) => router.syncNavigationFromHistory(event.state));
    router.navigate('/box/b1?pos=1-1');
    check(fakeWindow.location.hash === '#/box/b1?pos=1-1', 'router: box navigation updates the hash');
    check(router.backTarget('/home') === '#/search', 'router: back from a box opened in search returns to search');

    router.navigate('/box/b2');
    check(router.backTarget('/home') === '#/search', 'router: box → box does not create a back loop');

    check(router.goBack('/home') === true, 'router: goBack requests a real history traversal');
    await fakeWindow.history.whenSettled();
    check(fakeWindow.location.hash === '#/search', 'router: goBack lands on the previous list route');
    check(router.backTarget('/home') === '/home', 'router: a second back falls back instead of bouncing');
  }

  // ------------------------------------------------------- static layout QA --
  {
    const css = fs.readFileSync(path.join(MOBILE, 'css', 'app.css'), 'utf8');
    const grid = fs.readFileSync(path.join(MOBILE, 'js', 'views', 'grid.js'), 'utf8');
    const boxScreen = fs.readFileSync(path.join(MOBILE, 'js', 'screens', 'box.js'), 'utf8');

    check(/display:\s*block;[^}]*font-size:\s*13\.5px/.test(css) || /\.search-result-name\s*\{[^}]*display:\s*block/.test(css),
      'layout: search results stack the name above the path [CSS check]');
    check(/button\.row\s*\{[^}]*width:\s*100%/.test(css),
      'layout: a row rendered as a <button> fills the group [CSS check]');
    check(/\.sample-facts div\s*\{[^}]*grid-template-columns:\s*92px minmax\(0, 1fr\)/.test(css),
      'layout: every sample fact keeps a label/value pair on one row [CSS check]');
    check(/max-height:\s*560px\)\s*and\s*\(orientation:\s*landscape/.test(css),
      'layout: landscape phones get a compact tab bar and grid height [CSS check]');
    check(/min-width:\s*1024px\)\s*and\s*\(max-width:\s*1279px/.test(css),
      'layout: 1024–1279px drops the always-on position panel [CSS check]');
    check(grid.includes('batchPositions') && grid.includes("classes.push('batch')"),
      'grid: the batch selection reaches the cell renderer [source check]');
    check(boxScreen.includes('view.gridHandle?.destroy()'),
      'zoom: the previous grid mount is destroyed before re-mounting [source check]');
  }

  // ----------------------------------------------------------------- report ---
  console.log('');
  console.log(`${checks.length - failures.length}/${checks.length} checks passed`);
  if (failures.length) {
    console.log('Failures:');
    for (const failure of failures) console.log(' - ' + failure);
    process.exitCode = 1;
  }
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
