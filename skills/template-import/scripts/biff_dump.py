#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""极简 BIFF8 (.xls) 读取器：只用标准库，输出指定列的非空行。

用法:
    python biff_dump.py file.xls [列字母,逗号分隔，默认 BC]
"""
import struct
import sys


def read_cfb_stream(path, wanted=('Workbook', 'Book')):
    with open(path, 'rb') as fh:
        d = fh.read()
    if d[:8] != b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1':
        raise ValueError('not an OLE2 file')
    ssz = 1 << struct.unpack_from('<H', d, 30)[0]
    mssz = 1 << struct.unpack_from('<H', d, 32)[0]
    n_fat = struct.unpack_from('<I', d, 44)[0]
    dir_start = struct.unpack_from('<I', d, 48)[0]
    mini_start = struct.unpack_from('<I', d, 60)[0]
    n_difat = struct.unpack_from('<I', d, 72)[0]
    difat_start = struct.unpack_from('<I', d, 68)[0]

    def sector(i):
        off = 512 + i * ssz
        return d[off:off + ssz]

    # DIFAT -> FAT sector list
    difat = list(struct.unpack_from('<109I', d, 76))
    nxt = difat_start
    while n_difat > 0 and nxt not in (0xFFFFFFFF, 0xFFFFFFFE) and nxt < 0xFFFFFFF0:
        s = sector(nxt)
        vals = list(struct.unpack_from('<%dI' % (ssz // 4), s, 0))
        difat.extend(vals[:-1])
        nxt = vals[-1]
        n_difat -= 1
    fat = []
    for i in difat[:n_fat]:
        if i >= 0xFFFFFFF0:
            continue
        fat.extend(struct.unpack_from('<%dI' % (ssz // 4), sector(i), 0))

    def chain(start):
        out, cur, guard = [], start, 0
        while cur < 0xFFFFFFF0 and guard < 100000:
            out.append(cur)
            cur = fat[cur] if cur < len(fat) else 0xFFFFFFFE
            guard += 1
        return out

    def read_chain(start):
        return b''.join(sector(i) for i in chain(start))

    dirdata = read_chain(dir_start)
    entries = []
    for off in range(0, len(dirdata), 128):
        e = dirdata[off:off + 128]
        if len(e) < 128:
            break
        nlen = struct.unpack_from('<H', e, 64)[0]
        name = e[:max(nlen - 2, 0)].decode('utf-16-le', 'ignore')
        etype = e[66]
        start = struct.unpack_from('<I', e, 116)[0]
        size = struct.unpack_from('<Q', e, 120)[0]
        entries.append((name, etype, start, size))

    root_start, root_size = 0, 0
    for name, etype, start, size in entries:
        if etype == 5:
            root_start, root_size = start, size
    ministream = read_chain(root_start) if root_start < 0xFFFFFFF0 else b''

    mini_fat = []
    if mini_start < 0xFFFFFFF0:
        mf = read_chain(mini_start)
        mini_fat = list(struct.unpack_from('<%dI' % (len(mf) // 4), mf, 0))

    def read_mini(start, size):
        out, cur, guard = [], start, 0
        while cur < 0xFFFFFFF0 and guard < 200000:
            off = cur * mssz
            out.append(ministream[off:off + mssz])
            cur = mini_fat[cur] if cur < len(mini_fat) else 0xFFFFFFFE
            guard += 1
        return b''.join(out)[:size]

    for name, etype, start, size in entries:
        if etype == 2 and name in wanted:
            if size < 4096:
                return read_mini(start, size)
            return read_chain(start)[:size]
    raise ValueError('no Workbook stream')


def parse_sst(blocks):
    """blocks: [sst_payload, cont1, ...] -> list[str]"""
    strings = []
    bi, off = 0, 8  # skip cchTotal + cstTotal
    total = struct.unpack_from('<I', blocks[0], 4)[0]

    def ensure():
        nonlocal bi, off
        while bi < len(blocks) and off >= len(blocks[bi]):
            bi += 1
            off = 0

    def take(n):
        nonlocal bi, off
        out = b''
        while n > 0:
            ensure()
            if bi >= len(blocks):
                return out
            avail = len(blocks[bi]) - off
            k = min(n, avail)
            out += blocks[bi][off:off + k]
            off += k
            n -= k
        return out

    while len(strings) < total:
        ensure()
        if bi >= len(blocks):
            break
        hdr = take(2)
        if len(hdr) < 2:
            break
        cch = struct.unpack('<H', hdr)[0]
        grbit = take(1)[0]
        rich = grbit & 0x08
        fareast = grbit & 0x04
        nrun = struct.unpack('<H', take(2))[0] if rich else 0
        cbext = struct.unpack('<I', take(4))[0] if fareast else 0
        chars = ''
        remaining = cch
        high = grbit & 0x01
        while remaining > 0:
            ensure()
            if bi >= len(blocks):
                break
            avail = len(blocks[bi]) - off
            if avail <= 0:
                continue
            if high:
                can = avail // 2
                k = min(remaining, can)
                raw = take(k * 2)
                chars += raw.decode('utf-16-le', 'ignore')
            else:
                k = min(remaining, avail)
                raw = take(k)
                chars += raw.decode('latin-1', 'ignore')
            remaining -= k
            if remaining > 0:
                # 跨 CONTINUE，新块首字节是新的 grbit
                while bi < len(blocks) and off >= len(blocks[bi]):
                    bi += 1
                    off = 0
                if bi >= len(blocks):
                    break
                high = take(1)[0] & 0x01
        if nrun:
            take(4 * nrun)
        if cbext:
            take(cbext)
        strings.append(chars)
    return strings


def decode_rk(rk):
    cents = rk & 1
    is_int = rk & 2
    if is_int:
        val = rk >> 2
        if val & 0x20000000:
            val -= 0x40000000
        v = float(val)
    else:
        v = struct.unpack('<d', struct.pack('<Q', (rk & 0xFFFFFFFC) << 32))[0]
    return v / 100 if cents else v


def read_xls(path):
    stream = read_cfb_stream(path)
    pos = 0
    sst = []
    sst_blocks = None
    cells = {}
    sheet = -1
    n = len(stream)
    while pos + 4 <= n:
        rectype, length = struct.unpack_from('<HH', stream, pos)
        data = stream[pos + 4:pos + 4 + length]
        pos += 4 + length
        if rectype == 0x0809:  # BOF
            sheet += 1
            continue
        if rectype == 0x00FC:  # SST
            sst_blocks = [data]
        elif rectype == 0x003C and sst_blocks is not None:  # CONTINUE
            sst_blocks.append(data)
        elif rectype == 0x000A:  # EOF of globals
            if sst_blocks is not None:
                try:
                    sst = parse_sst(sst_blocks)
                except Exception:
                    sst = []
                sst_blocks = None
        elif rectype == 0x00FD:  # LABELSST
            r, c, xf, idx = struct.unpack_from('<HHHI', data, 0)
            cells[(sheet, r, c)] = sst[idx] if idx < len(sst) else ''
        elif rectype == 0x0204:  # LABEL
            r, c, xf, cch = struct.unpack_from('<HHHH', data, 0)
            grbit = data[8]
            raw = data[9:]
            if grbit & 0x01:
                cells[(sheet, r, c)] = raw[:cch * 2].decode('utf-16-le', 'ignore')
            else:
                cells[(sheet, r, c)] = raw[:cch].decode('latin-1', 'ignore')
        elif rectype == 0x0203:  # NUMBER
            r, c, xf = struct.unpack_from('<HHH', data, 0)
            v = struct.unpack_from('<d', data, 6)[0]
            cells[(sheet, r, c)] = v
        elif rectype == 0x027E:  # RK
            r, c, xf, rk = struct.unpack_from('<HHHI', data, 0)
            cells[(sheet, r, c)] = decode_rk(rk)
        elif rectype == 0x00BD:  # MULRK
            r, c1 = struct.unpack_from('<HH', data, 0)
            k = (len(data) - 6) // 6
            for i in range(k):
                xf, rk = struct.unpack_from('<HI', data, 4 + i * 6)
                cells[(sheet, r, c1 + i)] = decode_rk(rk)
    return cells, sst


def col_idx(letter):
    n = 0
    for ch in letter.upper():
        n = n * 26 + (ord(ch) - 64)
    return n - 1


if __name__ == '__main__':
    path = sys.argv[1]
    cols = [col_idx(x) for x in (sys.argv[2] if len(sys.argv) > 2 else 'BC').split(',')]
    cells, sst = read_xls(path)
    rows = sorted({(s, r) for (s, r, c) in cells})
    print(f'# {path}  cells={len(cells)}  sst={len(sst)}  rows={len(rows)}')
    for sh, r in rows:
        vals = [str(cells.get((sh, r, c), '')).strip() for c in cols]
        if any(vals):
            print(f'{sh}:{r + 1}\t' + '\t'.join(vals))
