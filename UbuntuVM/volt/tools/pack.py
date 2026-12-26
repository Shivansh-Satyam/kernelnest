# The parts of Volt's build that are easier in Python. Called by build.sh; needs nothing but Python 3.8.
import concurrent.futures, gzip, hashlib, io, os, struct, subprocess, sys, tarfile, time, urllib.request, zlib

MIRROR = 'https://dl-cdn.alpinelinux.org/alpine'
ARCHS = ('aarch64', 'x86_64')


def load(path):
    """An Alpine package is several gzip streams with one tar archive in them."""
    return tarfile.open(fileobj=io.BytesIO(gzip.decompress(open(path, 'rb').read())), ignore_zeros=True)


def lock(out, branch, *groups):
    """Writes the list of packages: which version, with which checksum. groups: NAME:ARCHS:package,package"""
    index, lines = {}, []
    for a in ARCHS:
        for repo in ('community', 'main'):
            b = urllib.request.urlopen(f'{MIRROR}/v{branch}/{repo}/{a}/APKINDEX.tar.gz', timeout=90).read()
            t = tarfile.open(fileobj=io.BytesIO(gzip.decompress(b)), ignore_zeros=True)
            for block in t.extractfile('APKINDEX').read().decode().split('\n\n'):
                d = dict(l.split(':', 1) for l in block.split('\n') if ':' in l)
                if 'P' in d: index[a, d['P']] = (repo, d['V'])
    todo = [(g, a, p) for g, archs, ps in (x.split(':') for x in groups) for a in (ARCHS if archs == 'all' else archs.split(',')) for p in ps.split(',')]

    def one(t):
        g, a, p = t; repo, v = index[a, p]; path = f'v{branch}/{repo}/{a}/{p}-{v}.apk'
        return f'{g} {a} {path} {hashlib.sha256(urllib.request.urlopen(f"{MIRROR}/{path}", timeout=90).read()).hexdigest()}'
    with concurrent.futures.ThreadPoolExecutor(8) as ex: lines = list(ex.map(one, todo))
    open(out, 'w', newline='\n').write('# Made by "build.sh update". What for, processor, file at %s, SHA-256\n' % MIRROR + '\n'.join(lines) + '\n')


def fetch(lockfile, cache):
    def one(l):
        g, a, path, sha = l.split(); f = os.path.join(cache, a, os.path.basename(path))
        if not os.path.exists(f):
            os.makedirs(os.path.dirname(f), exist_ok=True)
            try: b = urllib.request.urlopen(f'{MIRROR}/{path}', timeout=90).read()
            except urllib.error.HTTPError as e: raise SystemExit(f'{path}: {e}. Alpine has a newer version: run "build.sh update", then build again.')
            open(f + '.new', 'wb').write(b); os.replace(f + '.new', f)
        if hashlib.sha256(open(f, 'rb').read()).hexdigest() != sha: os.unlink(f); raise SystemExit(f'{path}: wrong checksum, deleted. Run this again.')
    with concurrent.futures.ThreadPoolExecutor(8) as ex: list(ex.map(one, (l for l in open(lockfile) if l[:1] not in '#\n')))


def unpack(out, *files):
    """Only plain files; good enough for headers, libraries and kernels."""
    for p in files:
        for m in (t := load(p)):
            if m.isfile() and not m.name.startswith('.'):
                f = os.path.join(out, m.name); os.makedirs(os.path.dirname(f), exist_ok=True); open(f, 'wb').write(t.extractfile(m).read())


class Tar:
    """A tar archive in which everything belongs to root, whatever the PC thinks of owners and modes."""
    def __init__(self): self.b = io.BytesIO(); self.t = tarfile.open(fileobj=self.b, mode='w', format=tarfile.GNU_FORMAT); self.seen = set()

    def dirs(self, name):
        d = os.path.dirname(name)
        if d and d not in self.seen: self.dirs(d); self.seen.add(d); i = tarfile.TarInfo(d); i.type = tarfile.DIRTYPE; i.mode = 0o755; i.mtime = time.time(); self.t.addfile(i)

    def file(self, name, data, mode=0o644): self.dirs(name); i = tarfile.TarInfo(name); i.size = len(data); i.mode = mode; i.mtime = time.time(); self.t.addfile(i, io.BytesIO(data))

    def link(self, name, to): self.dirs(name); i = tarfile.TarInfo(name); i.type = tarfile.SYMTYPE; i.linkname = to; i.mtime = time.time(); self.t.addfile(i)

    def save(self, path): self.t.close(); open(path, 'wb').write(self.b.getvalue())


def drivers(tree, objcopy, wanted, early, out):
    """Picks the drivers with everything they need, takes out the debug data (and with it the signature, which costs time and is not required)."""
    v = os.listdir(tree + '/lib/modules')[0]; top = f'{tree}/lib/modules/{v}/'; dep, where = {}, {}
    norm = lambda s: s.replace('-', '_')
    for l in open(top + 'modules.dep'):
        f, d = l.rstrip('\n').split(':'); dep[f] = d.split(); where[norm(os.path.basename(f).split('.ko')[0])] = f
    built = {norm(os.path.basename(l.strip())[:-3]) for l in open(top + 'modules.builtin')}
    t = Tar(); os.makedirs(early, exist_ok=True); done, first, missing = {}, [], []
    for l in open(wanted):
        w = l.split('#')[0].split()
        for n in w[1:]:
            if norm(n) not in where:
                if norm(n) not in built: missing.append(n)
                continue
            for f in [where[norm(n)]] + dep[where[norm(n)]]:
                if f in done: continue
                raw = early + '/x.ko'; open(raw, 'wb').write(gzip.decompress(open(top + f, 'rb').read()))
                subprocess.run([objcopy, '--strip-debug', '--remove-section=.BTF', '--remove-section=.BTF.base', '--remove-section=.comment', raw], check=True)
                b = open(raw, 'rb').read(); os.unlink(raw)
                done[f] = len(b)
                if w[0] == 'base': t.file(f'lib/modules/{v}/{f[:-3]}', b)
                else: open(f'{early}/{norm(os.path.basename(f)[:-6])}.ko', 'wb').write(b); first.append(f[:-3])
    # The early ones are always there already, so for "modprobe" they are part of the kernel.
    t.file(f'lib/modules/{v}/modules.builtin', open(top + 'modules.builtin', 'rb').read() + ''.join(f + '\n' for f in first).encode())
    t.file(f'lib/modules/{v}/modules.order', open(top + 'modules.order', 'rb').read())
    t.save(out)
    print(f'{v}: {len(done)} drivers, {sum(done.values()) >> 10} KB' + (', not in this kernel: ' + ' '.join(missing) if missing else ''))


def zones(package, out):
    """The rule of every time zone that counts today, without its history: 4 KB instead of 1.5 MB."""
    r, seen = {}, {}
    for m in (t := load(package)):
        n = m.name.replace('usr/share/zoneinfo/', '')
        if not m.name.startswith('usr/share/zoneinfo/') or n.startswith(('right/', 'posix/')) or not (m.isfile() or m.islnk() or m.issym()): continue
        b = t.extractfile(m).read() if m.isfile() else None
        if b is None: seen[n] = os.path.normpath(os.path.join(os.path.dirname(n), m.linkname)).replace('\\', '/') if m.issym() else m.linkname.replace('usr/share/zoneinfo/', '')
        elif b[:4] == b'TZif' and b[-1:] == b'\n': r[n] = b[:-1].rsplit(b'\n', 1)[1].decode()
    for n, to in seen.items():
        if to in r: r[n] = r[to]
    open(out, 'w', newline='\n').write(''.join(f'{n} {r[n]}\n' for n in sorted(r)))
    print(len(r), 'time zones')


def overlay(out, version, branch, *parts):
    """Volt's own files. parts: FOLDER, or FILE=PLACE:MODE for programs."""
    t = Tar()
    for p in parts:
        if '=' in p: f, to = p.split('='); to, mode = to.split(':'); t.file(to, open(f, 'rb').read(), int(mode, 8)); continue
        for d, _, fs in sorted(os.walk(p)):
            for f in sorted(fs):
                n = os.path.relpath(os.path.join(d, f), p).replace('\\', '/'); b = open(os.path.join(d, f), 'rb').read().replace(b'\r\n', b'\n')
                if n == 'links':
                    for l in b.decode().split('\n'):
                        if l and l[0] != '#': t.link(*l.split())
                    continue
                t.file(n, b.replace(b'@VERSION@', version.encode()).replace(b'@BRANCH@', branch.encode()), 0o755 if b[:2] == b'#!' else 0o644)
    t.save(out)


def cpio(out, compressed_name, *entries):
    """The initrd. entries: DIR/ or FILE=NAME:MODE. compressed_name: a second file with the part that is worth packing."""
    def make(es):
        b = bytearray(); n = 0

        def add(name, mode, data=b'', dev=(0, 0)):
            nonlocal n; n += 1; k = name.encode() + b'\0'
            b.extend(b'070701' + b''.join(b'%08X' % v for v in (n, mode, 0, 0, 1, 0, len(data), 0, 0, dev[0], dev[1], len(k), 0)) + k); b.extend(bytes(-len(b) % 4)); b.extend(data); b.extend(bytes(-len(b) % 4))
        for e in es:
            if e.endswith('/'): add(e[:-1], 0o40755)
            elif e == 'console': add('dev/console', 0o20600, dev=(5, 1))
            else: f, to = e.rsplit('=', 1); to, mode = to.split(':'); add(to, 0o100000 | int(mode, 8), open(f, 'rb').read())
        add('TRAILER!!!', 0); b.extend(bytes(-len(b) % 512)); return bytes(b)
    i = entries.index('--'); open(compressed_name, 'wb').write(make(entries[:i])); open(out, 'wb').write(make(entries[i + 1:]))


def image(kernel, out):
    """arm64: the bare kernel out of Alpine's packed one."""
    d = open(kernel, 'rb').read(); assert d[4:8] == b'zimg' and d[24:28] == b'gzip'; off, size = struct.unpack_from('<II', d, 8)
    open(out, 'wb').write(zlib.decompress(d[off:off + size], 31))


def zboot(packed, out):
    """arm64: the frame in which QEMU expects a packed kernel. QEMU unpacks it itself, much faster than the machine it emulates could."""
    z = open(packed, 'rb').read(); h = bytearray(64); h[0:2] = b'MZ'; h[4:8] = b'zimg'; struct.pack_into('<II', h, 8, 64, len(z)); h[24:28] = b'zstd'
    h[56:60] = b'\xcd\x23\x82\x81'; struct.pack_into('<I', h, 60, 64); open(out, 'wb').write(bytes(h) + z)


if __name__ == '__main__': globals()[sys.argv[1]](*sys.argv[2:])
