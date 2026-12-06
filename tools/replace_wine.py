#!/usr/bin/env python3
"""Replace the built-in Wine (/opt/x86_64-wine) in rootfs.tzst with a Wine .wcp.

The .wcp's bin/, lib/, share/ and include/ go to opt/x86_64-wine/ with the
owner of the old folder, and /data/data/<old package> paths are rewritten
like rebrand_tzst.py does. Everything else in the rootfs is kept as it is.

usage: replace_wine.py rootfs.tzst wine.wcp [--old com.winlator --new com.winlutus]
"""
import argparse, io, os, subprocess, sys, tarfile
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rebrand_tzst import swap

WINE_DIR = './opt/x86_64-wine/'
WCP_DIRS = ('./bin/', './lib/', './share/', './include/')

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('rootfs')
    ap.add_argument('wcp')
    ap.add_argument('--old', default='com.winlator')
    ap.add_argument('--new', default='com.winlutus')
    ap.add_argument('--level', type=int, default=19)
    a = ap.parse_args()
    if len(a.old) != len(a.new):
        sys.exit('old and new package names must have the same length')
    pairs = [(('/data/data/' + a.old).encode(), ('/data/data/' + a.new).encode()),
             (('data/' + a.old + '/').encode(), ('data/' + a.new + '/').encode()),
             (('/' + a.old + '/files').encode(), ('/' + a.new + '/files').encode())]

    out_path = a.rootfs + '.new'
    src = subprocess.Popen(['zstd', '-dcq', a.rootfs], stdout=subprocess.PIPE)
    with open(out_path, 'wb') as out_file:
        dst = subprocess.Popen(['zstd', '-q', '-T0', '-%d' % a.level, '-c'], stdin=subprocess.PIPE, stdout=out_file)
        removed = added = hits = 0
        with tarfile.open(fileobj=src.stdout, mode='r|') as tin, \
             tarfile.open(fileobj=dst.stdin, mode='w|', format=tarfile.GNU_FORMAT) as tout:
            owner = None
            for m in tin:
                if m.name.startswith(WINE_DIR):
                    removed += 1
                    continue
                data = tin.extractfile(m).read() if m.isreg() else None
                tout.addfile(m, io.BytesIO(data) if data is not None else None)
                if m.name.rstrip('/') == WINE_DIR.rstrip('/'):
                    owner = m
                    # put the new Wine right after its folder entry
                    w = subprocess.Popen(['zstd', '-dcq', a.wcp], stdout=subprocess.PIPE)
                    with tarfile.open(fileobj=w.stdout, mode='r|') as twcp:
                        for e in twcp:
                            # tarfile drops the trailing / of folder names
                            if not (e.name + '/').startswith(WCP_DIRS):
                                continue
                            d = twcp.extractfile(e).read() if e.isreg() else None
                            if d is not None:
                                d, n = swap(d, pairs)
                                hits += n
                            if e.issym() or e.islnk():
                                link, n = swap(e.linkname.encode(), pairs)
                                hits += n
                                e.linkname = link.decode()
                                if e.islnk():
                                    e.linkname = WINE_DIR + e.linkname[2:]
                            e.name = WINE_DIR + e.name[2:]
                            e.uid, e.gid, e.uname, e.gname = owner.uid, owner.gid, owner.uname, owner.gname
                            tout.addfile(e, io.BytesIO(d) if d is not None else None)
                            added += 1
                    if w.wait():
                        sys.exit('zstd failed on ' + a.wcp)
        dst.stdin.close()
        if src.wait() or dst.wait():
            sys.exit('zstd failed on ' + a.rootfs)
    if owner is None:
        os.remove(out_path)
        sys.exit('no %s folder in %s' % (WINE_DIR, a.rootfs))
    os.replace(out_path, a.rootfs)
    print('removed %d, added %d, %d paths rewritten' % (removed, added, hits))

if __name__ == '__main__':
    main()
