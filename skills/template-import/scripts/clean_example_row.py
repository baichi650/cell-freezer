#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""清理工作簿中未写入类型表第 2 行的模板示例数据。

用法:
    python clean_example_row.py <工作簿.xlsx> [本次写入的目标表名关键字]

说明:
- 针对 Freezer 默认登记模板（Samples + 6 张类型专用表 + 位置字典 + 说明）。
- 未写入的类型表：删除第 2 行整行示例数据。
- 目标表：仅保留该类型允许的列，其余示例列（如质粒的示例序列/浓度）一并清掉。
- `位置字典` 与 `说明` 不处理；`位置字典` 第 2 行是真实字典条目。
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


def normalize_target(target):
    target = str(target or '').lstrip('/')
    if not target.startswith('xl/'):
        target = 'xl/' + target
    return target


TYPES = ['Samples', '细胞_Cell', '病毒_Virus', '引物_Primer', '质粒_Plasmid', '细菌_Bacteria', '抗体_Antibody']
SKIP = ['位置字典', '说明']
# 各表允许保留的列（其余列在数据行里一律清空）。
ALLOW = {
    'Samples': 'ABCDEFGHIJK',
    '细胞_Cell': 'ACDEFGJ',        # 位置编号/容器/行列/位置/名称/日期
    '病毒_Virus': 'ACDEFGJ',
    '引物_Primer': 'ACDEFGIJ',     # 含序列、日期
    '质粒_Plasmid': 'ACDEFGJ',     # J=内毒素，去内条目需要保留
    '细菌_Bacteria': 'ACDEFGK',
    '抗体_Antibody': 'ACDEFGN',
}


def clean(path, target=None):
    tmp = tempfile.mkdtemp(prefix='freezer-xl-clean-')
    tmp_out = path + '.tmp'
    try:
        with zipfile.ZipFile(path) as z:
            z.extractall(tmp)
        ET.register_namespace('', NS)
        ET.register_namespace('r', 'http://schemas.openxmlformats.org/officeDocument/2006/relationships')
        wb = ET.parse(os.path.join(tmp, 'xl/workbook.xml')).getroot()
        rels = ET.parse(os.path.join(tmp, 'xl/_rels/workbook.xml.rels')).getroot()
        rid2t = {x.get('Id'): x.get('Target') for x in rels}
        removed = []
        for sh in wb.iter(q('sheet')):
            name = sh.get('name')
            if name in SKIP or name not in TYPES:
                continue
            t = rid2t[sh.get(RID)]
            t = normalize_target(t)
            fp = os.path.join(tmp, t)
            tree = ET.parse(fp)
            root = tree.getroot()
            sd = root.find(q('sheetData'))
            if sd is None:
                continue
            rows = {int(r.get('r')): r for r in sd.findall(q('row'))}
            changed = False
            if target and target in name:
                allow = set(ALLOW.get(name, 'ABCDEFGHIJK'))
                for rn, row in rows.items():
                    if rn < 2:
                        continue
                    for c in list(row.findall(q('c'))):
                        col = re.match(r'[A-Z]+', c.get('r')).group()
                        if col not in allow:
                            row.remove(c)
                            changed = True
                            removed.append((name, c.get('r')))
                    if not row.findall(q('c')):
                        sd.remove(row)
            else:
                # 未写入的类型表：整行 2 的示例数据全部清掉
                row = rows.get(2)
                if row is not None:
                    for c in list(row.findall(q('c'))):
                        row.remove(c)
                        changed = True
                        removed.append((name, c.get('r')))
                    sd.remove(row)
            if changed:
                tree.write(fp, encoding='UTF-8', xml_declaration=True)
        if removed:
            with zipfile.ZipFile(tmp_out, 'w', zipfile.ZIP_DEFLATED) as z:
                for base, _, files in os.walk(tmp):
                    for f in files:
                        full = os.path.join(base, f)
                        rel = os.path.relpath(full, tmp).replace('\\', '/')
                        z.write(full, rel)
            os.replace(tmp_out, path)
        return removed
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        if os.path.exists(tmp_out):
            try:
                os.remove(tmp_out)
            except OSError:
                pass


if __name__ == '__main__':
    result = clean(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
    print(len(result), 'cells removed')
    for item in result[:10]:
        print(' ', item[0], item[1])
