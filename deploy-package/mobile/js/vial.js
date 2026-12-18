// Vial record semantics: field catalogue, legacy alias folding, per-type field
// trimming and the "is this cell really empty" test. These rules mirror the
// server's normalize_vial_record and the Android VialFields object.

import { t } from "./i18n.js";

export const TYPE_ORDER = ['cell', 'virus', 'primer', 'plasmid', 'bacteria', 'antibody'];

export const TYPE_LABELS = {
  cell: '细胞',
  virus: '病毒',
  primer: '引物',
  plasmid: '质粒',
  bacteria: '菌液',
  antibody: '抗体',
  '': '未分类',
};

export const FIELD_LABELS = {
  name: '名称',
  type: '类型',
  p: '代次',
  date: '冻存日期',
  sequence: '序列',
  plasmidName: '质粒名',
  strainName: '菌株',
  endotoxinFree: '无内毒素',
  concentration: '浓度',
  remark: '备注',
  host: '宿主',
  clonality: '克隆性',
  application: '应用',
  manufacturer: '厂商',
  catalogNumber: '货号',
  antibodyManufacturer: '厂商',
  antibodyCatalogNumber: '货号',
  antibodySpecies: '宿主',
  attachments: '附件',
};

export const FORM_SPEC = {
  cell: {
    primary: ['name', 'p', 'date', 'remark'],
    more: [],
    placeholders: { name: '例如 HepG2', p: '例如 P3', date: '2026-03-01', remark: '传代情况、冻存位置…' },
  },
  virus: {
    primary: ['name', 'p', 'date', 'remark'],
    more: [],
    placeholders: { name: '例如 Ad-GFP', p: '例如 P2', date: '2026-03-01', remark: '滴度、包装情况…' },
  },
  primer: {
    primary: ['name', 'sequence', 'date', 'remark'],
    more: [],
    placeholders: { name: '例如 GAPDH-F', sequence: 'ACGT…', date: '2026-03-01', remark: '退火温度、用途…' },
  },
  plasmid: {
    primary: ['name', 'remark'],
    more: ['endotoxinFree', 'concentration'],
    placeholders: { name: '例如 pEGFP-N1', remark: '构建信息、保存条件…', endotoxinFree: '是 / 否', concentration: '例如 500 ng/µL' },
  },
  bacteria: {
    primary: ['name', 'plasmidName', 'strainName', 'date', 'remark'],
    more: [],
    placeholders: { name: '例如 DH5α', plasmidName: '例如 pUC19', strainName: '例如 DH5α', date: '2026-03-01', remark: '抗性、培养条件…' },
  },
  antibody: {
    primary: ['name', 'manufacturer', 'catalogNumber', 'date', 'remark'],
    more: ['host', 'clonality', 'application'],
    placeholders: { name: '例如 Anti-GAPDH', manufacturer: '例如 CST', catalogNumber: '例如 5174', date: '2026-03-01', remark: '稀释比例、保存条件…', host: '例如 Rabbit', clonality: '单抗 / 多抗', application: 'WB / IHC / IF' },
  },
  '': {
    primary: ['name', 'remark'],
    more: [],
    placeholders: { name: '样本名称', remark: '备注…' },
  },
};

export const KNOWN_KEYS = [
  'type', 'name', 'p', 'date', 'sequence', 'endotoxinFree', 'concentration',
  'plasmidName', 'strainName', 'remark', 'host', 'clonality', 'application',
  'manufacturer', 'catalogNumber', 'antibodyManufacturer', 'antibodyCatalogNumber',
  'antibodySpecies', 'attachments',
];

const TEXT_FIELDS = KNOWN_KEYS.filter((key) => key !== 'type' && key !== 'attachments');

const NOT_APPLICABLE = {
  plasmid: ['antibodyManufacturer', 'antibodyCatalogNumber', 'antibodySpecies'],
  antibody: ['endotoxinFree', 'concentration'],
};

export function typeLabel(type) {
  return TYPE_LABELS[String(type || '')] || String(type || '') || t("未分类");
}

export function typeClass(type) {
  return TYPE_ORDER.includes(type) ? type : 'unknown';
}

/** Field value with legacy antibody aliases folded in (read side). */
export function fieldValue(record, key) {
  if (!record || typeof record !== 'object') return '';
  const direct = record[key];
  if (direct != null && String(direct).trim() !== '') return String(direct);
  if (key === 'host') return clean(record.antibodySpecies);
  if (key === 'manufacturer') return clean(record.antibodyManufacturer);
  if (key === 'catalogNumber') return clean(record.antibodyCatalogNumber);
  return '';
}

function clean(value) {
  return value == null ? '' : String(value).trim();
}

export function attachmentsCount(record) {
  if (!record || !Array.isArray(record.attachments)) return 0;
  return record.attachments.filter((item) => item && typeof item === 'object' && clean(item.path)).length;
}

export function attachmentsOf(record) {
  if (!record || !Array.isArray(record.attachments)) return [];
  return record.attachments.filter((item) => item && typeof item === 'object' && clean(item.path));
}

/**
 * Fold aliases and drop fields the server would drop for this type.
 * Used only for emptiness / display, never for writing.
 */
export function normalizeForType(record) {
  if (!record || typeof record !== 'object') return {};
  const out = { ...record };
  if (!out.host && out.antibodySpecies) out.host = out.antibodySpecies;
  if (!out.manufacturer && out.antibodyManufacturer) out.manufacturer = out.antibodyManufacturer;
  if (!out.catalogNumber && out.antibodyCatalogNumber) out.catalogNumber = out.antibodyCatalogNumber;
  const type = clean(out.type);
  for (const key of NOT_APPLICABLE[type] || []) delete out[key];
  if (type !== 'plasmid' && type !== 'antibody') delete out.attachments;
  return out;
}

export function hasContent(record) {
  if (!record || typeof record !== 'object') return false;
  const normalized = normalizeForType(record);
  if (attachmentsCount(normalized) > 0) return true;
  return TEXT_FIELDS.some((key) => clean(normalized[key]) !== '');
}

export function isEmptyCell(record) {
  if (!record || typeof record !== 'object') return true;
  if (clean(record.name) !== '') return false;
  return attachmentsCount(record) === 0;
}

export function occupiedCount(box) {
  if (!box || !box.vials) return 0;
  return Object.values(box.vials).filter((record) => !isEmptyCell(record)).length;
}

export function boxCapacity(box) {
  const rows = Number(box && box.rows) || 0;
  const cols = Number(box && box.cols) || 0;
  return Math.max(0, rows * cols);
}

/**
 * Merge form values onto a deep copy of the original record.
 * Unknown keys survive; fields the type does not use are removed exactly as
 * the server does.
 */
export function mergeRecord(original, type, values) {
  const record = original && typeof original === 'object' ? JSON.parse(JSON.stringify(original)) : {};
  const nextType = clean(type);
  if (nextType) record.type = nextType; else delete record.type;

  for (const [key, value] of Object.entries(values || {})) {
    if (!KNOWN_KEYS.includes(key) || key === 'type' || key === 'attachments') continue;
    const text = clean(value);
    if (text) record[key] = text; else delete record[key];
  }

  for (const key of NOT_APPLICABLE[nextType] || []) delete record[key];
  if (nextType !== 'plasmid' && nextType !== 'antibody') delete record.attachments;

  for (const key of TEXT_FIELDS) {
    if (typeof record[key] === 'string' && record[key].trim() === '') delete record[key];
  }
  return record;
}

/** Fields that would actually disappear when switching from `from` to `to`. */
export function fieldsLostOnTypeChange(record, from, to) {
  if (!record) return [];
  const current = normalizeForType({ ...record, type: from || record.type });
  const lost = [];
  if (to !== 'plasmid' && to !== 'antibody' && attachmentsCount(current) > 0) lost.push(t("附件"));
  for (const key of NOT_APPLICABLE[to] || []) {
    if (clean(current[key]) !== '') lost.push(FIELD_LABELS[key] || key);
  }
  if (to !== 'plasmid' && to !== 'antibody') {
    if (clean(current.endotoxinFree) && to !== 'plasmid') lost.push(FIELD_LABELS.endotoxinFree);
    if (clean(current.concentration) && to !== 'plasmid') lost.push(FIELD_LABELS.concentration);
  }
  return Array.from(new Set(lost));
}

/** Read-only facts for the sample sheet, ordered by the form spec. */
export function recordFacts(record) {
  const normalized = normalizeForType(record);
  const type = clean(normalized.type);
  const spec = FORM_SPEC[type] || FORM_SPEC[''];
  const keys = [...spec.primary, ...spec.more];
  const facts = [];
  for (const key of keys) {
    if (key === 'remark') continue;
    const value = key === 'name' ? clean(normalized.name) : fieldValue(normalized, key);
    if (value) facts.push([FIELD_LABELS[key] || key, value, key]);
  }
  if (clean(normalized.remark)) facts.push([t("备注"), normalized.remark, 'remark']);
  const atts = attachmentsOf(normalized);
  if (atts.length) facts.push([t("附件"), t("{0} 个", atts.length)]);
  return facts;
}

/** Last committed record used by "复制上一次". */
export function editableFields(record) {
  const normalized = normalizeForType(record);
  const out = {};
  for (const key of TEXT_FIELDS) {
    const value = key === 'name' ? clean(normalized.name) : fieldValue(normalized, key);
    if (value) out[key] = value;
  }
  return out;
}
