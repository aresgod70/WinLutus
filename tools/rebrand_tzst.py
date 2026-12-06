#!/usr/bin/env python3
"""Rewrite the app data path inside .tzst packages (rootfs, Box64, drivers, ...).

Programs in these packages have /data/data/<package> built in (ELF interpreter,
library paths, scripts, links). The new package name has the same length as
the old one, so the path is replaced byte for byte in file contents and link
targets; everything else in the tar is kept.

usage: rebrand_tzst.py [--old com.winlator] [--new com.winlutus] file.tzst...
"""
import argparse, io, subprocess, sys, tarfile

def swap(data, pairs):
    n = 0
    for old, new in pairs:
        c = data.count(old)
        if c:
            n += c
            data = data.replace(old, new)
    return data, n

def rebrand(path, pairs, level):
    src = subprocess.Popen(['zstd', '-dcq', path], stdout=subprocess.PIPE)
    out_path = path + '.new'
    with open(out_path, 'wb') as out_file:
        dst = subprocess.Popen(['zstd', '-q', '-T0', '-%d' % level, '-c'], stdin=subprocess.PIPE, stdout=out_file)
        hits = 0
        with tarfile.open(fileobj=src.stdout, mode='r|') as tin, \
             tarfile.open(fileobj=dst.stdin, mode='w|', format=tarfile.GNU_FORMAT) as tout:
            for m in tin:
                data = None
                if m.isreg():
                    data, n = swap(tin.extractfile(m).read(), pairs)
                    hits += n
                # names too: gdb keeps scripts under auto-load/<full library path>
                name, n = swap(m.name.encode(), pairs)
                if n:
                    hits += n
                    m.name = name.decode()
                if m.issym() or m.islnk():
                    link, n = swap(m.linkname.encode(), pairs)
                    if n:
                        hits += n
                        m.linkname = link.decode()
                tout.addfile(m, io.BytesIO(data) if data is not None else None)
        dst.stdin.close()
        if src.wait() or dst.wait():
            sys.exit('zstd failed on ' + path)
    return out_path, hits

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--old', default='com.winlator')
    ap.add_argument('--new', default='com.winlutus')
    ap.add_argument('--level', type=int, default=19)
    ap.add_argument('files', nargs='+')
    a = ap.parse_args()
    if len(a.old) != len(a.new):
        sys.exit('old and new package names must have the same length')
    # the full data path, and pieces of it that string tables sometimes keep
    pairs = [(('/data/data/' + a.old).encode(), ('/data/data/' + a.new).encode()),
             (('data/' + a.old + '/').encode(), ('data/' + a.new + '/').encode()),
             (('/' + a.old + '/files').encode(), ('/' + a.new + '/files').encode())]
    import os
    for f in a.files:
        out, hits = rebrand(f, pairs, a.level)
        if hits:
            os.replace(out, f)
        else:
            os.remove(out)
        print('%s: %d replaced' % (f, hits))

if __name__ == '__main__':
    main()
