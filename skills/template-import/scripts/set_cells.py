#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""批量设置工作簿单元格：参数为 ref=value 对。

用法:
    python set_cells.py <工作簿.xlsx> <工作表名关键字> <单元格>=<值> [...]

说明:
- 例如：python set_cells.py book.xlsx 质粒 J2=是 J5=是
- 值为空字符串表示清空该单元格（例如 `J2=`）。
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


def set_cells(path, sheet_kw, pairs):
    tmp = tempfile.mkdtemp(prefix='freezer-xl-cells-')
    tmp_out = path + '.tmp'
    try:
        with zipfile.ZipFile(path) as z:
            z.extractall(tmp)
        ET.register_namespace('', NS)
        ET.register_namespace('r', 'http://schemas.openxmlformats.org/officeDocument/2006/relationships')
        wb = ET.parse(os.path.join(tmp, 'xl/workbook.xml')).getroot()
        rels = ET.parse(os.path.join(tmp, 'xl/_rels/workbook.xml.rels')).getroot()
        rid2t = {x.get('Id'): x.get('Target') for x in rels}
        tgt = None
        for sh in wb.iter(q('sheet')):
            if sheet_kw in (sh.get('name') or ''):
                tgt = rid2t[sh.get(RID)]
                break
        if not tgt:
            raise RuntimeError('sheet not found: ' + sheet_kw)
        tgt = normalize_target(tgt)
        fp = os.path.join(tmp, tgt)
        tree = ET.parse(fp)
        root = tree.getroot()
        sd = root.find(q('sheetData'))
        if sd is None:
            raise RuntimeError('sheetData missing: ' + tgt)
        rows = {int(r.get('r')): r for r in sd.findall(q('row'))}
        style = {}
        if 2 in rows:
            for c in rows[2].findall(q('c')):
                if c.get('s'):
                    style[re.match(r'[A-Z]+', c.get('r')).group()] = c.get('s')
        done = []
        for ref, val in pairs:
            rn = int(re.sub(r'\D', '', ref))
            row = rows.get(rn)
            if row is None:
                row = ET.SubElement(sd, q('row'))
                row.set('r', str(rn))
                rows[rn] = row
            ex = [c for c in row.findall(q('c')) if c.get('r') == ref]
            if val == '':
                if ex:
                    row.remove(ex[0])
                    done.append(ref)
                continue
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
            done.append(ref)

        for rn in sorted(rows):
            row = rows[rn]
            sd.remove(row)
        for rn in sorted(rows):
            row = rows[rn]
            cells = sorted(row.findall(q('c')), key=lambda c: col_num(c.get('r')))
            for c in list(row.findall(q('c'))):
                row.remove(c)
            for c in cells:
                row.append(c)
            sd.append(row)

        tree.write(fp, encoding='UTF-8', xml_declaration=True)
        with zipfile.ZipFile(tmp_out, 'w', zipfile.ZIP_DEFLATED) as z:
            for base, _, files in os.walk(tmp):
                for f in files:
                    full = os.path.join(base, f)
                    rel = os.path.relpath(full, tmp).replace('\\', '/')
                    z.write(full, rel)
        os.replace(tmp_out, path)
        return done
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        if os.path.exists(tmp_out):
            try:
                os.remove(tmp_out)
            except OSError:
                pass


if __name__ == '__main__':
    if len(sys.argv) < 3:
        print(__doc__)
        raise SystemExit(2)
    path, kw = sys.argv[1], sys.argv[2]
    pairs = []
    for item in sys.argv[3:]:
        ref, val = item.split('=', 1)
        pairs.append((ref, val))
    print(os.path.basename(path), set_cells(path, kw, pairs))
