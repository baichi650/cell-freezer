// Fridge visualisation: M80 shelves, H80 drawers, LN2 racks and low-temperature
// zones. Counts are always samples / sample capacity; slot counts are shown
// separately where the hardware has physical slots.

import { boxName, state, temperatureColor } from '../model.js';
import { esc, icon, pct } from '../util.js';
import { boxCapacity, occupiedCount } from '../vial.js';
import { occupancyColor, occBarHtml } from '../ui.js';

import { htmlText, t } from "../i18n.js";

export function boxCardHtml(box, options = {}) {
  const { compact = false, path = '', current = false } = options;
  const used = occupiedCount(box);
  const capacity = boxCapacity(box);
  const percent = pct(used, capacity);
  const locked = box.isPlaceholder || box._noAccess;
  const color = occupancyColor(percent);
  return `
    <button class="box-card${compact ? ' compact' : ''}${locked ? ' locked' : ''}${current ? ' current' : ''}" type="button"
      data-box="${esc(box.id)}" ${locked ? 'data-locked="1"' : ''}${current ? ' aria-current="true"' : ''} aria-label="${esc(boxName(box))}${htmlText("，已用")} ${used}${htmlText("，容量")} ${capacity}">
      <span class="box-card-bar" style="background:${locked ? 'var(--ink-3)' : color}"></span>
      <span class="box-card-body">
        <span class="box-card-title">${locked ? icon('lock', 'lock-glyph') : ''}<span>${esc(boxName(box))}</span></span>
        ${path && !compact ? `<span class="box-card-sub">${esc(path)}</span>` : ''}
        <span class="box-card-occ">${occBarHtml(used, capacity, color)}<b>${used}/${capacity} · ${percent}%</b></span>
      </span>
    </button>`;
}

export function fridgeTabsHtml(fridges, currentId) {
  if (fridges.length <= 1) return '';
  return `<div class="fridge-switch" role="tablist" aria-label="${htmlText("切换冰箱")}">
    ${fridges.map((fridge) => `
      <button class="fridge-tick ${fridge.id === currentId ? 'active' : ''}" type="button"
        role="tab" aria-selected="${fridge.id === currentId}" data-fridge="${esc(fridge.id)}">
        <i></i>${esc(fridge.short)} · ${esc(fridge.name)}
      </button>`).join('')}
  </div>`;
}

function emptyStructure(model) {
  return `<div class="card"><div class="empty">
    <strong>${model.spec === 'ln2' ? t("还没有冻存架") : t("还没有储存结构")}</strong>
    <p>${htmlText("可在桌面端配置结构；同步后这里会显示实际位置。")}</p>
  </div></div>`;
}

// 占用率一律按"样本占用"算（used/capacity），与原生 slotPercent 一致，
// 也和卡片底部、顶栏用的是同一套口径。盒子个数只用于 1/4 这类计数。
function drawerPercent(boxes) {
  const used = (boxes || []).reduce((sum, box) => sum + occupiedCount(box), 0);
  const capacity = (boxes || []).reduce((sum, box) => sum + boxCapacity(box), 0);
  return pct(used, capacity);
}

// 原生用 occupancyColor(...).copy(alpha = .10/.55) 做底与描边，CSS 里等价于 rgba()
function withAlpha(hex, alpha) {
  const match = /^#([0-9a-f]{6})$/i.exec(String(hex || ''));
  if (!match) return `rgba(120, 120, 128, ${alpha})`;
  const value = parseInt(match[1], 16);
  return `rgba(${(value >> 16) & 255}, ${(value >> 8) & 255}, ${value & 255}, ${alpha})`;
}

// -80 立式冻存架的缩略图，规则与原生 FridgeView 的 mini drawer grid 一致：
//   固定 64px 预览高度 + 列宽等分 + 列内每格等分 → 3 格位那列是 3 个高格、5 格位那列 5 个矮格，
//   两列填满同一高度。异形架（每列抽屉数不同）靠这个"等分"表达，不能用正方形锁死。
//   颜色：空抽屉 = surface + 细边；非空 = 该抽屉的样本占用色、无边框。
function miniDrawerGrid(rack) {
  const columns = [];
  for (const drawer of rack.drawers) {
    if (!columns[drawer.col]) columns[drawer.col] = [];
    columns[drawer.col].push(drawer);
  }
  return `<div class="drawer-mini" aria-hidden="true">${columns
    .filter((col) => col && col.length)
    .map((col) => `
    <div class="col">${col.map((drawer) => {
    if (!drawer.boxes.length) return '<span class="cell"></span>';
    return `<span class="cell on" style="background:${occupancyColor(drawerPercent(drawer.boxes))}"></span>`;
  }).join('')}</div>`).join('')}</div>`;
}

function rackCard(rack) {
  return `
    <button class="rack-card" type="button" data-rack="${esc(rack.id)}" aria-label="${esc(rack.name)}，${rack.boxCount} ${htmlText("个容器，占用")} ${rack.usage}%">
      <span class="rack-card-top"><b>${esc(rack.name)}</b><span class="pct">${rack.usage}%</span></span>
      ${miniDrawerGrid(rack)}
      <span class="rack-card-foot">${occBarHtml(rack.usedSamples, rack.sampleCapacity, occupancyColor(rack.usage))}<span>${rack.boxCount}/${rack.capacity} ${htmlText("容器")}</span></span>
    </button>`;
}

function m80Overview(model, view) {
  if (!model.tiers.length) return emptyStructure(model);
  return model.tiers.map((tier) => `
    <section class="tier-band${tier.placeholder ? ' placeholder' : ''}"${view.tierId && tier.folder?.id === view.tierId ? ' data-preview-tier' : ''}>
      <div class="tier-head">
        <span class="tier-no">${tier.no}</span>
        <span class="tier-name">${esc(tier.name)}</span>
        <span class="tier-count">${tier.placeholder ? t("空层") : t("{0} 架 · {1} 容器", tier.racks.length, tier.racks.reduce((n, r) => n + r.boxCount, 0))}</span>
      </div>
      <div class="tier-body">
        ${tier.racks.length
    ? `<div class="rack-grid">${tier.racks.map(rackCard).join('')}</div>`
    : `<div class="center-note">${tier.placeholder ? t("尚未配置层，请在桌面端添加层与冻存架。") : t("本层暂无冻存架")}</div>`}
      </div>
    </section>`).join('');
}

function findRack(model, rackId) {
  for (const tier of model.tiers || []) {
    const rack = tier.racks.find((row) => row.id === rackId);
    if (rack) return { rack, tier };
  }
  const rack = (model.racks || []).find((row) => row.id === rackId);
  return rack ? { rack, tier: null } : null;
}

// 架详情的抽屉网格，对齐原生 M80DrawerFace：
//   行高由"最高的一列"决定（44px/格 + 6px 间距），列宽等分、列内每格等分；
//   抽屉面 = 占用色 10% 底 + 55% 描边 + 同色圆点 + 同色计数 + 3px 进度条；展开态用强调色。
function drawerColumnsHtml(rack, openIndex, model, tier) {
  const columns = [];
  for (const drawer of rack.drawers) {
    if (!columns[drawer.col]) columns[drawer.col] = [];
    columns[drawer.col].push(drawer);
  }
  const tallest = columns.reduce((max, col) => Math.max(max, (col || []).length), 1);
  return `<div class="drawer-grid" style="--rows:${tallest}">${columns.map((col) => `
    <div class="drawer-col">${(col || []).map((drawer) => {
    const boxes = drawer.boxes.length;
    const capacity = Math.max(1, drawer.capacity || 1);
    const percent = drawerPercent(drawer.boxes);
    const occ = occupancyColor(percent);
    const open = drawer.index === openIndex;
    const label = drawer.name || drawer.label;
    const theme = open
      ? ''
      : ` style="--occ-bg:${boxes ? withAlpha(occ, 0.10) : 'var(--canvas)'};--occ-bd:${boxes ? withAlpha(occ, 0.55) : 'var(--border)'}"`;
    return `
      <button class="drawer-face ${open ? 'open' : ''}" type="button"
        data-drawer="${drawer.index}" aria-pressed="${open}"
        aria-label="${esc(t("{0}，{1}/{2} 容器，占用 {3}%", label, boxes, capacity, percent))}"${theme}>
        <span class="drawer-face-top">
          <b>${esc(label)}</b>
          ${boxes ? `<i class="drawer-dot" style="background:${occ}"></i>` : ''}
        </span>
        <small style="color:${boxes ? occ : 'var(--ink-3)'}">${boxes}/${capacity} · ${percent}%</small>
        ${occBarHtml(percent, 100, occ)}
      </button>`;
  }).join('')}</div>`).join('')}</div>`;
}

// 面包屑：架详情只有这一行路径，点它退回冻存架总览（需求 2-5：删掉旁边的返回按钮）。
function detailCrumbHtml(model, tail) {
  return `<div class="rack-detail-head">
      <button class="detail-crumb" type="button" data-back-rack aria-label="${htmlText("返回冻存架总览")}">
        ${icon('chevronLeft')}<span>${esc(model.name)}</span>
        ${tail ? `<i class="crumb-sep" aria-hidden="true">${icon('chevronRight')}</i><b>${esc(tail)}</b>` : ''}
      </button>
    </div>`;
}

function drawerSlotsHtml(drawer, rack, tier, model) {
  if (!drawer) return '';
  const capacity = Math.max(1, Number(drawer.capacity) || 1);
  const slots = Array.from({ length: capacity }, () => null);
  const boxes = Array.isArray(drawer.boxes) ? drawer.boxes.slice() : [];
  boxes.forEach((box, fallback) => {
    let index = Number(box.rackPosition && box.rackPosition.slotIndex);
    if (!Number.isInteger(index) || index < 0 || index >= capacity || slots[index]) {
      index = slots.findIndex((item) => !item);
    }
    if (index >= 0) slots[index] = box;
    else if (fallback < capacity) slots[fallback] = box;
  });
  const shelfId = tier && tier.folder ? tier.folder.id : model.id;
  const createFolder = drawer.folder ? drawer.folder.id : rack.id;
  return slots.map((box, index) => {
    const target = `data-drawer-slot="${index}" data-drop-slot="m80" data-drawer-index="${drawer.index}" data-rack-id="${esc(rack.id)}" data-fridge-id="${esc(model.id)}" data-shelf-id="${esc(shelfId)}"`;
    if (!box) {
      return `<div class="drawer-slot empty" ${target}
        data-slot-create="m80" data-create-folder="${esc(createFolder)}" data-create-fridge="${esc(model.id)}"
        data-create-rack="${esc(rack.id)}" data-create-drawer="${drawer.index}" data-create-slot="${index}" data-create-drawer-id="${esc(shelfId)}"
        role="button" tabindex="0" aria-label="${esc(t("空位 {0}，长按新建容器", index + 1))}">
        <span class="drawer-slot-index">${index + 1}</span>
        <span class="drawer-slot-empty-label">${htmlText("空位")} <i>${htmlText("长按新建")}</i></span>
      </div>`;
    }
    return `<div class="drawer-slot occupied" ${target} data-slot-occupied="1">
      <div class="drawer-box-drag" data-box-drag="${esc(box.id)}" data-kind="m80"
        data-source-fridge="${esc(model.id)}" data-source-rack="${esc(rack.id)}" data-source-drawer="${drawer.index}"
        data-source-slot="${index}" data-source-drawer-id="${esc(shelfId)}">
        ${boxCardHtml(box, { compact: true })}
      </div>
    </div>`;
  }).join('');
}

/**
 * H80/LN2 rack detail rows. Empty rows are creation targets; occupied rows are
 * drag handles carrying the exact stored position so a move can be written back
 * without re-deriving it from the DOM.
 */
function rackSlotsHtml(rack, model) {
  const isLn2 = model.spec === 'ln2';
  const kind = isLn2 ? 'ln2' : 'h80';
  const createFolder = rack.folder ? rack.folder.id : model.id;
  const rows = rack.slots.map((slot, index) => ({ slot, index })).reverse();
  return rows.map(({ slot, index }) => {
    const no = String(index + 1).padStart(2, '0');
    const target = `data-drop-slot="${kind}" data-fridge-id="${esc(model.id)}" data-rack-id="${esc(rack.id)}"
      data-drawer-index="${rack.index}" data-slot-index="${index}"`;
    if (!slot) {
      return `<div class="slot-detail slot-create" ${target}
        data-slot-create="${kind}" data-create-folder="${esc(createFolder)}" data-create-fridge="${esc(model.id)}"
        data-create-rack="${esc(rack.id)}" data-create-drawer="${rack.index}" data-create-slot="${index}"
        role="button" tabindex="0" aria-label="${esc(t("空位 {0}，长按新建容器", index + 1))}">
        <span class="pos-badge">${no}</span>
        <span class="slot-detail-main"><span class="slot-detail-name muted">${htmlText("空闲格位")} · ${htmlText("长按新建")}</span></span>
      </div>`;
    }
    const used = occupiedCount(slot);
    const capacity = boxCapacity(slot);
    const percent = pct(used, capacity);
    return `<div class="hw-slot" ${target} data-slot-occupied="1">
      <button class="slot-detail tappable" type="button" data-box="${esc(slot.id)}"
        data-box-drag="${esc(slot.id)}" data-kind="${kind}"
        data-source-fridge="${esc(model.id)}" data-source-rack="${esc(rack.id)}"
        data-source-drawer="${rack.index}" data-source-slot="${index}" data-source-drawer-id="${esc(createFolder)}">
        <span class="pos-badge">${no}</span>
        <span class="slot-detail-main">
          <span class="slot-detail-name">${esc(boxName(slot))}</span>
          <span class="slot-detail-sub">${used}/${capacity} · ${percent}%</span>
        </span>
        <span class="slot-detail-bar">${occBarHtml(used, capacity, occupancyColor(percent))}</span>
        ${icon('chevronRight', 'row-chevron')}
      </button>
    </div>`;
  }).join('');
}

function m80RackDetail(model, found, view) {
  const { rack, tier } = found;
  const openIndex = Number.isFinite(Number(view.drawerIndex)) ? Number(view.drawerIndex) : 0;
  const drawer = rack.drawers.find((row) => row.index === openIndex) || rack.drawers[0];
  return `
    ${detailCrumbHtml(model, tier ? tier.name : '')}
    <h2 style="font-size:19px;font-weight:800;margin:2px 0 10px">${esc(rack.name)}</h2>
    <div class="stat-capsule">
      <span><b>${rack.drawerCount}</b> ${htmlText("抽屉")}</span>
      <i class="sep"></i>
      <span><b>${rack.boxCount}/${rack.capacity}</b> ${htmlText("容器")}</span>
      <i class="sep"></i>
      <span><b>${rack.usedSamples}/${rack.sampleCapacity}</b> ${htmlText("样本")}</span>
      <span class="capsule-pct" style="color:${occupancyColor(rack.usage)}"><b>${rack.usage}%</b></span>
    </div>
    <div class="card card-pad">
      ${drawerColumnsHtml(rack, drawer ? drawer.index : 0, model, tier)}
      <div class="drawer-panel">
        <div class="drawer-panel-head">
          <b>${htmlText("抽屉")} ${esc(drawer ? (drawer.name || drawer.label) : '')}</b>
          <span>${drawer ? t("{0}/{1} 容器 · {2}%", drawer.boxes.length, drawer.capacity, pct(drawer.boxes.length, drawer.capacity)) : ''}</span>
        </div>
        ${drawer
    ? drawerSlotsHtml(drawer, rack, tier, model)
    : ('<div class="center-note">' + htmlText("此抽屉暂无容器") + '</div>')}
        ${drawer && drawer.boxes.length
    ? (`<p class="drawer-drag-hint">${htmlText("长按容器拖到别的格位可排序或交换；长按空位新建容器。")}</p>`)
    : (`<p class="drawer-drag-hint">${htmlText("长按空位可直接在本抽屉新建容器。")}</p>`)}
      </div>
    </div>`;
}

function rackRowHtml(rack, model) {
  return `<button class="slot-row" type="button" data-rack="${esc(rack.id)}"
    aria-label="${esc(rack.name)}，${rack.usedSlots}/${rack.slotCount} ${htmlText("格位")}">
    <span class="slot-dot" style="background:${rack.color}"></span>
    <span class="slot-name">${esc(rack.name)}</span>
    <span class="slot-meta">${rack.usedSlots}/${rack.slotCount} ${htmlText("格位")}</span>
    <span class="slot-strip">${rack.slots.slice().reverse().map((slot) => `<i class="${slot ? 'on' : ''}"></i>`).join('')}</span>
    <b class="small" style="min-width:34px;text-align:right">${rack.usage}%</b>
    ${icon('chevronRight', 'row-chevron')}
  </button>`;
}

function rackListHtml(model) {
  const isLn2 = model.spec === 'ln2';
  // H80 can grow beyond its configured drawer count: creating a rack appends a
  // drawer (up to 20), so the entry stays available even when every configured
  // drawer is already mapped.
  const canAdd = isLn2 || model.racks.length < 20;
  return `<div class="card card-body tight">
    ${model.racks.map((rack) => rackRowHtml(rack, model)).join('')}
    ${canAdd ? `<button class="slot-row rack-add-row" type="button" data-rack-create="${isLn2 ? 'ln2' : 'h80'}"
      aria-label="${htmlText(isLn2 ? "新建提篮" : "新建抽屉架")}">
      <span class="rack-add-icon">${icon('plus')}</span>
      <span class="rack-add-main">
        <span class="slot-name">${htmlText(isLn2 ? "新建提篮" : "新建抽屉架")}</span>
        <span class="rack-add-sub">${htmlText(isLn2 ? "映射到本液氮罐" : "映射一个空抽屉")}</span>
      </span>
      ${icon('chevronRight', 'row-chevron')}
    </button>` : ''}
  </div>`;
}

function rackDetailHtml(model, rack, view) {
  return `
    ${detailCrumbHtml(model, '')}
    <h2 style="font-size:19px;font-weight:800;margin:2px 0 10px">${esc(rack.name)}</h2>
    <div class="stat-capsule">
      <span><b>${rack.usedSlots}/${rack.slotCount}</b> ${htmlText("格位")}</span>
      <i class="sep"></i>
      <span><b>${rack.usedSamples}/${rack.sampleCapacity}</b> ${htmlText("样本")}</span>
      <i class="sep"></i>
      <span><b>${Math.max(0, rack.slotCount - rack.usedSlots)}</b> ${htmlText("空闲格位")}</span>
      <span class="capsule-pct" style="color:${occupancyColor(rack.usage)}"><b>${rack.usage}%</b></span>
    </div>
    <div class="card card-body tight">${rackSlotsHtml(rack, model)}</div>
    <p class="drawer-drag-hint">${htmlText("长按容器拖到另一个格位可排序或交换；长按空位新建容器。")}</p>`;
}

function lowtempDrawerHtml(drawer, layer) {
  const boxes = Array.isArray(drawer && drawer.boxes) ? drawer.boxes : [];
  const used = boxes.reduce((sum, box) => sum + occupiedCount(box), 0);
  const capacity = boxes.reduce((sum, box) => sum + boxCapacity(box), 0);
  const percent = pct(used, capacity);
  const color = occupancyColor(percent);
  const label = drawer && (drawer.name || drawer.label) ? (drawer.name || drawer.label) : t("抽屉");
  const emptyLabel = layer && layer.placeholder ? t("尚未配置层") : t("暂无容器");
  return `
    <div class="layer-drawer lowtemp-drawer-lane" role="group" aria-label="${esc(label)}">
      <div class="lowtemp-drawer-head">
        <span>${esc(label)}</span>
        <b>${boxes.length} ${htmlText("容器")}</b>
      </div>
      <div class="layer-boxes lowtemp-drawer-boxes">
        ${boxes.length
    ? boxes.map((box) => `<div class="lowtemp-box">${boxCardHtml(box, { compact: true })}</div>`).join('')
    : `<span class="lowtemp-drawer-empty">${emptyLabel}</span>`}
      </div>
      <div class="lowtemp-drawer-foot">
        ${occBarHtml(used, capacity, color)}
        <span>${percent}%</span>
      </div>
    </div>`;
}

function lowtempLayerHtml(layer) {
  const drawers = Array.isArray(layer.drawers) ? layer.drawers : [];
  const percent = pct(layer.usedSamples, layer.sampleCapacity);
  const summary = layer.placeholder
    ? (layer.boxCount ? t("{0} 容器 · 未配置层文件夹", layer.boxCount) : t("空层"))
    : t("{0} 容器 · {1}%", layer.boxCount, percent);
  return `
    <article class="layer-row lowtemp-layer lowtemp-tier${layer.placeholder ? ' placeholder' : ''}">
      <div class="layer-title lowtemp-tier-head">
        <span class="lowtemp-tier-no">${layer.no}</span>
        <div class="lowtemp-tier-label">
          <b>${esc(layer.name)}</b>
          <span>${summary}</span>
        </div>
        <strong>${percent}%</strong>
      </div>
      <div class="layer-drawers lowtemp-drawers" style="--drawer-count:${Math.max(1, drawers.length)}">
        ${drawers.length
    ? drawers.map((drawer) => lowtempDrawerHtml(drawer, layer)).join('')
    : `<div class="layer-drawer lowtemp-drawer-lane"><span class="lowtemp-drawer-empty">${t("暂无容器")}</span></div>`}
      </div>
    </article>`;
}

function lowtempHtml(model) {
  if (!model.zones.length) return emptyStructure(model);
  return `
    <div class="lowtemp-overview" aria-label="${htmlText("温区")}">
      <div class="lowtemp-zone-stack">
        ${model.zones.map((zone) => {
    const zonePercent = pct(zone.usedSamples, zone.sampleCapacity);
    return `
          <section class="zone-card lowtemp-zone" style="--zone-tone:${zone.color}">
            <div class="zone-head lowtemp-zone-head">
              <span class="zone-stripe" aria-hidden="true"></span>
              <div class="lowtemp-zone-title">
                <b>${esc(zone.name)}</b>
                <span>${zone.temperature}°C</span>
              </div>
              <span class="lowtemp-zone-meta">${zone.layers.length} ${htmlText("层 ·")} ${zone.boxCount} ${htmlText("容器")} · ${zonePercent}%</span>
            </div>
            ${zone.layers.length
    ? zone.layers.map((layer) => lowtempLayerHtml(layer)).join('')
    : `<div class="center-note">${htmlText("本温区暂无层结构")}</div>`}
          </section>`;
  }).join('')}
      </div>
    </div>`;
}

function unmappedHtml(model) {
  if (!model.unmapped || !model.unmapped.length) return '';
  return `
    <section class="fridge-section">
      <div class="fridge-section-head"><h2>${htmlText("未定位容器")}</h2><span>${model.unmapped.length} ${htmlText("个")}</span></div>
      <div class="banner warn">${icon('alert')}${htmlText("这些容器仍保留在数据中，但当前结构无法为其分配位置。")}</div>
      <div class="unplaced-grid">${model.unmapped.map((box) => boxCardHtml(box, { compact: true, path: t("未分配位置") })).join('')}</div>
    </section>`;
}

export function renderFridgeBody(model, view = {}) {
  if (!model) return '';
  if (model.spec === 'm80') {
    if (view.rackId) {
      const found = findRack(model, view.rackId);
      if (found) return m80RackDetail(model, found, view) + unmappedHtml(model);
    }
    return m80Overview(model, view) + unmappedHtml(model);
  }
  if (model.spec === 'h80' || model.spec === 'ln2') {
    if (view.rackId) {
      const rack = model.racks.find((row) => row.id === view.rackId);
      if (rack) return rackDetailHtml(model, rack, view) + unmappedHtml(model);
    }
    if (!model.racks.length) return emptyStructure(model);
    return `<div class="fridge-section-head"><h2>${model.spec === 'ln2' ? t("冻存架") : t("抽屉架")}</h2><span>${model.racks.length} ${htmlText("个")}</span></div>`
      + rackListHtml(model) + unmappedHtml(model);
  }
  return lowtempHtml(model) + unmappedHtml(model);
}

export function fridgeList() {
  return state.folders.filter((folder) => folder.fridgeSpec);
}

export { temperatureColor };
