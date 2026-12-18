#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""质粒表中名称以「去内」结尾的行，在 `内毒素` 列（J 列）填「是」。

用法:
    python mark_endo.py <工作簿.xlsx> [更多工作簿...]

说明:
- 只处理名称含「质粒」的工作表。
- 名称保留「去内」；仅对以「去内」结尾的行写 `内毒素=是`。
- 临时目录由 tempfile 创建，结束后自动清理；输出文件通过临时文件原子替换。
"""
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


def col_num(ref):
    n = 0
    for ch in re.match(r'[A-Z]+', ref).group():
        n = n * 26 + (ord(ch) - 64)
    return n


def normalize_target(target):
    target = str(target or '').lstrip('/')
    if not target.startswith('xl/'):
        target = 'xl/' + target
    return target


def mark_endo(path):
    tmp = tempfile.mkdtemp(prefix='freezer-xl-endo-')
    tmp_out = path + '.tmp'
    try:
        with zipfile.ZipFile(path) as z:
            z.extractall(tmp)
        ET.register_namespace('', NS)
        ET.register_namespace('r', 'http://schemas.openxmlformats.org/officeDocument/2006/relationships')
        sst = []
        sst_path = os.path.join(tmp, 'xl/sharedStrings.xml')
        if os.path.exists(sst_path):
            root_s = ET.parse(sst_path).getroot()
            for si in root_s.findall(q('si')):
                sst.append(''.join(t.text or '' for t in si.iter(q('t'))))
        wb = ET.parse(os.path.join(tmp, 'xl/workbook.xml')).getroot()
        rels = ET.parse(os.path.join(tmp, 'xl/_rels/workbook.xml.rels')).getroot()
        rid2t = {x.get('Id'): x.get('Target') for x in rels}
        sheets = []
        for sh in wb.iter(q('sheet')):
            if '质粒' in (sh.get('name') or ''):
                tgt = rid2t[sh.get(RID)]
                tgt = normalize_target(tgt)
                sheets.append(os.path.join(tmp, tgt))
        if not sheets:
            return 0

        total = 0
        for fp in sheets:
            tree = ET.parse(fp)
            root = tree.getroot()
            sd = root.find(q('sheetData'))
            if sd is None:
                continue
            rows = {int(r.get('r')): r for r in sd.findall(q('row'))}
            style = {}
            if 2 in rows:
                for c in rows[2].findall(q('c')):
                    if c.get('s'):
                        style[re.match(r'[A-Z]+', c.get('r')).group()] = c.get('s')

            def text(ref, row):
                ex = [c for c in row.findall(q('c')) if c.get('r') == ref]
                if not ex:
                    return ''
                isel = ex[0].find(q('is'))
                v = ex[0].find(q('v'))
                if isel is not None:
                    return ''.join(x.text or '' for x in isel.iter(q('t')))
                if v is None:
                    return ''
                if ex[0].get('t') == 's':
                    try:
                        return sst[int(v.text)]
                    except Exception:
                        return ''
                return v.text or ''

            def put(ref, val, row):
                ex = [c for c in row.findall(q('c')) if c.get('r') == ref]
                if ex:
                    c = ex[0]
                    for ch in list(c):
                        c.remove(ch)
                else:
                    c = ET.SubElement(row, q('c'))
                    c.set('r', ref)
                col = re.match(r'[A-Z]+', ref).group()
                if col in style:
                    c.set('s', style[col])
                c.set('t', 'inlineStr')
                isel = ET.SubElement(c, q('is'))
                t = ET.SubElement(isel, q('t'))
                t.text = str(val)

            changed = False
            for rn, row in rows.items():
                if rn < 2:
                    continue
                name = text('G%d' % rn, row).strip()
                if name.endswith('去内'):
                    put('J%d' % rn, '是', row)
                    total += 1
                    changed = True
            if changed:
                for row in rows.values():
                    cells = sorted(row.findall(q('c')), key=lambda c: col_num(c.get('r')))
                    for c in list(row.findall(q('c'))):
                        row.remove(c)
                    for c in cells:
                        row.append(c)
                tree.write(fp, encoding='UTF-8', xml_declaration=True)

        if total:
            with zipfile.ZipFile(tmp_out, 'w', zipfile.ZIP_DEFLATED) as z:
                for base, _, files in os.walk(tmp):
                    for f in files:
                        full = os.path.join(base, f)
                        rel = os.path.relpath(full, tmp).replace('\\', '/')
                        z.write(full, rel)
            os.replace(tmp_out, path)
        return total
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        if os.path.exists(tmp_out):
            try:
                os.remove(tmp_out)
            except OSError:
                pass


if __name__ == '__main__':
    for p in sys.argv[1:]:
        print(os.path.basename(p), '去内标记', mark_endo(p))
