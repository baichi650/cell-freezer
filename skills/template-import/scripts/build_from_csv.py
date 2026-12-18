#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 CSV（位置,样本名称）写入登记模板副本的目标类型表。

用法:
    python build_from_csv.py <模板.xlsx> <输出.xlsx> <工作表名关键字> <CSV路径> <容器名称> <行数> <列数> [位置编号占位示例 P001]

说明:
- CSV 需包含表头「位置」「样本名称」，空行自动跳过。
- 按 Freezer 默认模板列位写入：A 位置编号（未传入时用占位示例 P001，请按实际模板填写）、C 容器名称、D 行数、E 列数、
  F 位置、G 样本名称；H 备注列保持为空。
- 写入前清空目标表第 2 行及之后的旧数据（含模板示例行），避免示例字段残留。
- 临时目录由 tempfile 创建，结束后自动清理；输出文件通过临时文件原子替换。
"""
import csv
import os
import re
import shutil
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET


NS = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
RID = '{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id'


def q(tag):
    return '{%s}%s' % (NS, tag)


def col_letters(ref):
    m = re.match(r'([A-Z]+)', ref or '')
    if not m:
        raise ValueError('invalid cell reference: %r' % (ref,))
    return m.group(1)


def normalize_target(target):
    target = str(target or '').lstrip('/')
    if not target.startswith('xl/'):
        target = 'xl/' + target
    return target


def build(template, out, sheet_kw, csv_path, container, rows, cols, prefix='P001', blank=('H',)):
    data = []
    with open(csv_path, encoding='utf-8-sig', newline='') as f:
        for rec in csv.DictReader(f):
            pos = (rec.get('位置') or '').strip()
            name = (rec.get('样本名称') or '').strip()
            if not pos and not name:
                continue
            data.append((pos, name))

    tmp = tempfile.mkdtemp(prefix='freezer-xl-build-')
    tmp_out = out + '.tmp'
    try:
        with zipfile.ZipFile(template) as z:
            z.extractall(tmp)
        ET.register_namespace('', NS)
        ET.register_namespace('r', 'http://schemas.openxmlformats.org/officeDocument/2006/relationships')
        wb = ET.parse(os.path.join(tmp, 'xl/workbook.xml')).getroot()
        rels = ET.parse(os.path.join(tmp, 'xl/_rels/workbook.xml.rels')).getroot()
        rid2t = {x.get('Id'): x.get('Target') for x in rels}
        target = None
        for sh in wb.iter(q('sheet')):
            if sheet_kw in (sh.get('name') or ''):
                target = rid2t[sh.get(RID)]
                break
        if not target:
            raise RuntimeError('sheet not found: ' + sheet_kw)
        target = normalize_target(target)
        path = os.path.join(tmp, target)
        tree = ET.parse(path)
        root = tree.getroot()
        sd = root.find(q('sheetData'))
        if sd is None:
            raise RuntimeError('sheetData missing: ' + target)

        # 保存原第 2 行的单元格样式，用于新写入的数据行。
        style = {}
        for row in sd.findall(q('row')):
            if row.get('r') == '2':
                for cell in row.findall(q('c')):
                    if cell.get('s'):
                        style[col_letters(cell.get('r'))] = cell.get('s')

        # 清空第 2 行及之后的所有行，避免模板示例或旧数据残留。
        for row in list(sd.findall(q('row'))):
            try:
                rn = int(row.get('r'))
            except (TypeError, ValueError):
                continue
            if rn >= 2:
                sd.remove(row)

        rowmap = {}
        for rn in range(2, len(data) + 2):
            el = ET.SubElement(sd, q('row'))
            el.set('r', str(rn))
            rowmap[rn] = el

        def put(ref, val):
            if val is None or val == '':
                return
            m = re.match(r'([A-Z]+)(\d+)$', ref)
            if not m:
                raise ValueError('invalid cell reference: %r' % (ref,))
            col, rn = m.group(1), int(m.group(2))
            row_el = rowmap.get(rn)
            if row_el is None:
                row_el = ET.SubElement(sd, q('row'))
                row_el.set('r', str(rn))
                rowmap[rn] = row_el
            c = ET.SubElement(row_el, q('c'))
            c.set('r', ref)
            if col in style:
                c.set('s', style[col])
            c.set('t', 'inlineStr')
            isel = ET.SubElement(c, q('is'))
            t = ET.SubElement(isel, q('t'))
            t.text = str(val)

        for i, (pos, name) in enumerate(data):
            r = i + 2
            put('A%d' % r, prefix)
            put('C%d' % r, container)
            put('D%d' % r, rows)
            put('E%d' % r, cols)
            put('F%d' % r, pos)
            put('G%d' % r, name)
            for col in blank:
                put('%s%d' % (col, r), '')

        tree.write(path, encoding='UTF-8', xml_declaration=True)
        with zipfile.ZipFile(tmp_out, 'w', zipfile.ZIP_DEFLATED) as z:
            for base, _, files in os.walk(tmp):
                for f in files:
                    full = os.path.join(base, f)
                    rel = os.path.relpath(full, tmp).replace('\\', '/')
                    z.write(full, rel)
        os.replace(tmp_out, out)
        return len(data)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        if os.path.exists(tmp_out):
            try:
                os.remove(tmp_out)
            except OSError:
                pass


if __name__ == '__main__':
    if len(sys.argv) < 8:
        print(__doc__)
        raise SystemExit(2)
    tpl, out, kw, csvp, cont, rows, cols = sys.argv[1:8]
    prefix = sys.argv[8] if len(sys.argv) > 8 else 'P001'
    print('rows:', build(tpl, out, kw, csvp, cont, int(rows), int(cols), prefix=prefix))
