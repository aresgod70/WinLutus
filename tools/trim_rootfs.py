#!/usr/bin/env python3
"""Drop files nothing loads at run time from rootfs.tzst (in place).

The patterns are in rootfs_unused.txt next to this script (one fnmatch
pattern per line, relative to the rootfs, '#' starts a comment; a pattern
ending in / drops that folder and everything in it, a line starting with !
keeps a path an earlier pattern would drop). Symbolic links whose
target was dropped go too. Programs in opt/x86_64-wine/bin that still have
their symbols are stripped. Everything else is copied as it is, owners and
modes included.

usage: trim_rootfs.py rootfs.tzst [--dry-run]
"""
import argparse, fnmatch, io, os, posixpath, subprocess, sys, tarfile, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
STRIP_DIR = 'opt/x86_64-wine/bin/'

def load_patterns():
    pats = []
    with open(os.path.join(HERE, 'rootfs_unused.txt')) as f:
        for line in f:
            line = line.split('#', 1)[0].strip()
            if line: pats.append(line)
    return pats

def matches(name, p):
    if p.endswith('/'): return name == p[:-1] or name.startswith(p)
    return fnmatch.fnmatchcase(name, p)

def dropped(name, pats):
    if any(matches(name, p[1:]) for p in pats if p.startswith('!')): return False
    return any(matches(name, p) for p in pats if not p.startswith('!'))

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
    ap = argparse.ArgumentParser()
    ap.add_argument('rootfs')
    ap.add_argument('--dry-run', action='store_true')
    ap.add_argument('--level', type=int, default=19)
    a = ap.parse_args()
    pats = load_patterns()

    # first pass: names, so links into dropped files can go too
    members = {}
    src = subprocess.Popen(['zstd', '-dcq', a.rootfs], stdout=subprocess.PIPE)
    with tarfile.open(fileobj=src.stdout, mode='r|') as tin:
        for m in tin:
            members[m.name[2:] if m.name.startswith('./') else m.name] = m
    src.wait()
    drop = {n for n in members if dropped(n, pats)}
    changed = True
    while changed:
        changed = False
        for n, m in members.items():
            if n in drop or not m.issym(): continue
            t = posixpath.normpath(posixpath.join(posixpath.dirname(n), m.linkname)) if not m.linkname.startswith('/') else m.linkname[1:]
            if t in drop or (t not in members and dropped(t, pats)):
                drop.add(n); changed = True
    size = sum(members[n].size for n in drop if members[n].isreg())
    print('dropping %d entries, %.1f MB' % (len(drop), size / 1048576))
    if a.dry_run:
        for n in sorted(drop): print(' ', n)
        return

    out_path = a.rootfs + '.new'
    src = subprocess.Popen(['zstd', '-dcq', a.rootfs], stdout=subprocess.PIPE)
    stripped = 0
    with open(out_path, 'wb') as out_file:
        dst = subprocess.Popen(['zstd', '-q', '-T0', '-%d' % a.level, '-c'], stdin=subprocess.PIPE, stdout=out_file)
        with tarfile.open(fileobj=src.stdout, mode='r|') as tin, \
             tarfile.open(fileobj=dst.stdin, mode='w|', format=tarfile.GNU_FORMAT) as tout:
            for m in tin:
                n = m.name[2:] if m.name.startswith('./') else m.name
                if n in drop: continue
                data = tin.extractfile(m).read() if m.isreg() else None
                if data is not None and n.startswith(STRIP_DIR):
                    new = strip_elf(data)
                    if len(new) != len(data): stripped += 1
                    data = new
                    m.size = len(data)
                tout.addfile(m, io.BytesIO(data) if data is not None else None)
        dst.stdin.close()
        if src.wait() or dst.wait():
            os.remove(out_path)
            sys.exit('zstd failed on ' + a.rootfs)
    os.replace(out_path, a.rootfs)
    print('stripped %d programs' % stripped)

if __name__ == '__main__':
    main()
