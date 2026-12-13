#!/usr/bin/env python3
"""Make the built-in Wine asset wine.tzst from a Wine .wcp.

wine.tzst holds the .wcp's bin/, lib/ and share/ under opt/x86_64-wine/,
with /data/data/<old package> paths rewritten like rebrand_tzst.py does,
without the tools for building Windows programs and with the programs in
bin/ stripped. Afterwards increment RootFSInstaller.WINE_VERSION, so phones
replace their Wine (the rootfs version stays as it is).

usage: pack_wine.py wine.wcp [assets dir] [--old com.winlator --new com.winlutus] [--build TEXT]

--build writes TEXT (e.g. the Wine commit) to opt/x86_64-wine/.build, shown in About.
"""
import argparse, io, os, subprocess, sys, tarfile, tempfile, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rebrand_tzst import swap

WINE_DIR = './opt/x86_64-wine/'
WCP_DIRS = ('./bin/', './lib/', './share/')
BUILD_TOOLS = {'widl', 'winebuild', 'winedump', 'winegcc', 'winecpp', 'wineg++',
               'wmc', 'wrc', 'winemaker', 'function_grep.pl'}

def strip_elf(data):
    if data[:4] != b'\x7fELF': return data
    with tempfile.NamedTemporaryFile(delete=False) as t:
        t.write(data)
    try:
        subprocess.run(['strip', '--strip-unneeded', t.name], check=True, capture_output=True)
        with open(t.name, 'rb') as f: return f.read()
    finally:
        os.remove(t.name)

def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument('wcp')
    ap.add_argument('assets', nargs='?', default=os.path.join(here, '..', 'app', 'src', 'main', 'assets'))
    ap.add_argument('--old', default='com.winlator')
    ap.add_argument('--new', default='com.winlutus')
    ap.add_argument('--level', type=int, default=19)
    ap.add_argument('--build', help='build description written to .build')
    a = ap.parse_args()
    if len(a.old) != len(a.new):
        sys.exit('old and new package names must have the same length')
    pairs = [(('/data/data/' + a.old).encode(), ('/data/data/' + a.new).encode()),
             (('data/' + a.old + '/').encode(), ('data/' + a.new + '/').encode()),
             (('/' + a.old + '/files').encode(), ('/' + a.new + '/files').encode())]

    out_path = os.path.join(a.assets, 'wine.tzst')
    tmp_path = out_path + '.new'
    added = hits = 0
    with open(tmp_path, 'wb') as out_file:
        dst = subprocess.Popen(['zstd', '-q', '-T0', '-%d' % a.level, '-c'], stdin=subprocess.PIPE, stdout=out_file)
        src = subprocess.Popen(['zstd', '-dcq', a.wcp], stdout=subprocess.PIPE)
        with tarfile.open(fileobj=src.stdout, mode='r|') as twcp, \
             tarfile.open(fileobj=dst.stdin, mode='w|', format=tarfile.GNU_FORMAT) as tout:
            folder = tarfile.TarInfo(WINE_DIR.rstrip('/'))
            folder.type, folder.mode, folder.mtime = tarfile.DIRTYPE, 0o755, int(time.time())
            tout.addfile(folder)
            if a.build:
                info = (a.build.strip() + '\n').encode()
                build = tarfile.TarInfo(WINE_DIR + '.build')
                build.size, build.mode, build.mtime = len(info), 0o644, int(time.time())
                tout.addfile(build, io.BytesIO(info))
            for e in twcp:
                # tarfile drops the trailing / of folder names
                if not (e.name + '/').startswith(WCP_DIRS):
                    continue
                if e.name.startswith('./bin/') and os.path.basename(e.name) in BUILD_TOOLS:
                    continue
                d = twcp.extractfile(e).read() if e.isreg() else None
                if d is not None:
                    d, n = swap(d, pairs)
                    hits += n
                    if e.name.startswith('./bin/'):
                        d = strip_elf(d)
                    e.size = len(d)
                if e.issym() or e.islnk():
                    link, n = swap(e.linkname.encode(), pairs)
                    hits += n
                    e.linkname = link.decode()
                    if e.islnk():
                        e.linkname = WINE_DIR + e.linkname[2:]
                e.name = WINE_DIR + e.name[2:]
                tout.addfile(e, io.BytesIO(d) if d is not None else None)
                added += 1
        if src.wait():
            sys.exit('zstd failed on ' + a.wcp)
        dst.stdin.close()
        if dst.wait():
            sys.exit('zstd failed writing ' + tmp_path)
    if not added:
        os.remove(tmp_path)
        sys.exit('no Wine in ' + a.wcp)
    os.replace(tmp_path, out_path)

    print('%d entries, %d paths rewritten' % (added, hits))

if __name__ == '__main__':
    main()
