# Drives Volt in the PC emulator: starts QEMU over adb, types on its console, answers its control channel and shows its screen as plain text.
# Needs the engines in /data/local/tmp/volt/{x64,arm} of the emulator (see test.py).
import atexit, os, re, socket, subprocess, sys, threading, time, unicodedata

ADB = os.environ.get('ADB', 'C:/virtual machine/toolchain/sdk/platform-tools/adb.exe')
DEV = os.environ.get('DEVICE', 'emulator-5580')
DIR = '/data/local/tmp/volt'


def adb(*a, **k):
    r = subprocess.run([ADB, '-s', DEV, *a], capture_output=True, timeout=k.get('timeout', 100))
    return (r.stdout + r.stderr).decode('utf8', 'replace').replace('\r\n', '\n')


def sh(cmd, timeout=100):
    return adb('shell', cmd, timeout=timeout)


class Screen:
    """A small terminal: enough of xterm to see what a person would see."""
    def __init__(self, cols=80, rows=24):
        self.cols, self.rows, self.x, self.y, self.top, self.bot = cols, rows, 0, 0, 0, rows - 1
        self.g = [[(' ', '')] * cols for _ in range(rows)]
        self.sgr, self.saved, self.alt, self.wrap, self.cursor, self.buf, self.gone, self.lines = '', (0, 0), None, False, True, '', [], False

    def resize(self, cols, rows):
        while len(self.g) > rows and self.y < len(self.g) - 1: self.g.pop()
        while len(self.g) > rows: self.gone.append(self.g.pop(0)); self.y -= 1
        self.g = [(r + [(' ', '')] * cols)[:cols] for r in self.g] + [[(' ', '')] * cols for _ in range(rows - len(self.g))]
        self.cols, self.rows, self.top, self.bot, self.x, self.y = cols, rows, 0, rows - 1, min(self.x, cols - 1), min(self.y, rows - 1)

    def up(self, n=1):
        for _ in range(n):
            r = self.g.pop(self.top); self.g.insert(self.bot, [(' ', '')] * self.cols)
            if self.top == 0 and self.alt is None: self.gone.append(r)

    def down(self, n=1):
        for _ in range(n): self.g.pop(self.bot); self.g.insert(self.top, [(' ', '')] * self.cols)

    def feed(self, s):
        s = self.buf + s; self.buf = ''; i = 0
        while i < len(s):
            c = s[i]
            if c == '\x1b':
                m = re.compile(r'\x1b(\[[0-?]*[ -/]*[@-~]|\][^\x07\x1b]*(?:\x07|\x1b\\)|[()][0-9A-Za-z]|[^\[\]()])', re.S).match(s, i)
                if not m:
                    self.buf = s[i:]; return
                self.esc(m.group(1)); i = m.end(); continue
            i += 1
            if c == '\r': self.x = 0; self.wrap = False
            elif c in '\n\x0b\x0c':
                self.wrap = False
                if self.y == self.bot: self.up()
                elif self.y < self.rows - 1: self.y += 1
            elif c == '\b': self.x = max(0, self.x - 1); self.wrap = False
            elif c == '\t': self.x = min(self.cols - 1, (self.x // 8 + 1) * 8)
            elif c >= ' ' and c != '\x7f':
                w = 0 if unicodedata.combining(c) or c in '\ufe0f\u200d' else 2 if unicodedata.east_asian_width(c) in 'WF' else 1
                if not w: continue
                if self.wrap or self.x + w > self.cols:
                    self.x = 0; self.wrap = False
                    if self.y == self.bot: self.up()
                    elif self.y < self.rows - 1: self.y += 1
                self.g[self.y][self.x] = (c, self.sgr)
                if w == 2 and self.x + 1 < self.cols: self.g[self.y][self.x + 1] = ('', self.sgr)
                if self.x + w >= self.cols: self.x = self.cols - 1; self.wrap = True
                else: self.x += w

    def esc(self, e):
        if e == '7': self.saved = (self.x, self.y); return
        if e == '8': self.x, self.y = self.saved; return
        if e == 'M':
            if self.y == self.top: self.down()
            else: self.y = max(0, self.y - 1)
            return
        if e == 'c': self.__init__(self.cols, self.rows); return
        if e[0] != '[': return
        k = e[-1]; q = e[1:-1]; self.wrap = False
        n = [int(v) if v.isdigit() else 0 for v in q.lstrip('?>=').split(';')]; a = max(1, n[0]); blank = (' ', '')
        if k == 'A': self.y = max(0, self.y - a)
        elif k in 'Be': self.y = min(self.rows - 1, self.y + a)
        elif k in 'Ca': self.x = min(self.cols - 1, self.x + a)
        elif k == 'D': self.x = max(0, self.x - a)
        elif k == 'E': self.x = 0; self.y = min(self.rows - 1, self.y + a)
        elif k == 'F': self.x = 0; self.y = max(0, self.y - a)
        elif k in 'G`': self.x = min(self.cols, a) - 1
        elif k == 'd': self.y = min(self.rows, a) - 1
        elif k in 'Hf': self.y = min(self.rows, a) - 1; self.x = min(self.cols, max(1, n[1]) if len(n) > 1 else 1) - 1
        elif k == 'J':
            if n[0] == 0: self.g[self.y][self.x:] = [blank] * (self.cols - self.x)
            if n[0] == 1: self.g[self.y][:self.x + 1] = [blank] * (self.x + 1)
            for r in range(self.y + 1, self.rows) if n[0] == 0 else range(self.y) if n[0] == 1 else range(self.rows): self.g[r] = [blank] * self.cols
        elif k == 'K':
            r = self.g[self.y]
            if n[0] == 0: r[self.x:] = [blank] * (self.cols - self.x)
            elif n[0] == 1: r[:self.x + 1] = [blank] * (self.x + 1)
            else: self.g[self.y] = [blank] * self.cols
        elif k == 'L':
            for _ in range(a): self.g.pop(self.bot); self.g.insert(self.y, [blank] * self.cols)
        elif k == 'M':
            for _ in range(a): self.g.pop(self.y); self.g.insert(self.bot, [blank] * self.cols)
        elif k == 'P': r = self.g[self.y]; del r[self.x:self.x + a]; r += [blank] * (self.cols - len(r))
        elif k == '@': r = self.g[self.y]; r[self.x:self.x] = [blank] * a; del r[self.cols:]
        elif k == 'X': self.g[self.y][self.x:self.x + a] = [blank] * min(a, self.cols - self.x)
        elif k == 'S': self.up(a)
        elif k == 'T': self.down(a)
        elif k == 'r': self.top, self.bot = a - 1, (n[1] if len(n) > 1 and n[1] else self.rows) - 1; self.x = self.y = 0
        elif k == 's': self.saved = (self.x, self.y)
        elif k == 'u': self.x, self.y = self.saved
        elif k == 'm': self.sgr = q if q not in ('', '0') else ''
        elif k in 'hl' and q.startswith('?'):
            for v in n:
                if v == 25: self.cursor = k == 'h'
                if v in (47, 1047, 1049):
                    if k == 'h' and self.alt is None: self.alt = (self.g, self.x, self.y); self.g = [[blank] * self.cols for _ in range(self.rows)]
                    elif k == 'l' and self.alt is not None:
                        g, x, y = self.alt; self.alt = None; c, r = self.cols, self.rows; self.g = [(l + [blank] * c)[:c] for l in g][:r]
                        self.g += [[blank] * c for _ in range(r - len(self.g))]; self.x, self.y = min(x, c - 1), min(y, r - 1)

    def text(self, history=False):
        return '\n'.join(''.join(c for c, _ in r).rstrip() for r in (self.gone if history else []) + self.g).rstrip('\n')

    def show(self, title=''):
        out = ['+' + (title[:self.cols - 2] + ' ').center(self.cols, '-') + '+']
        for r in self.g: out.append('|' + ''.join(c for c, _ in r) + '|')
        return '\n'.join(out + ['+' + '-' * self.cols + '+'])


class VM:
    count = 0

    def __init__(self, arch='x64', mem=512, smp=2, disk=None, net=True, cols=80, rows=24, words='', share=None, kernel=None, initrd=None, extra='', name=None, size=True, cpu=None, log=False, restart=False, late=False):
        VM.count += 1; self.name = name or 'vm%d' % VM.count; self.arch = arch; self.lines = []; self.raw = b''; self.out = ''; self.t = {}
        self.screen = Screen(cols, rows); self.lock = threading.RLock(); self.dead = self.closed = False; self.mark = 0; self.code = self.con = self.ctl = None
        d = DIR + '/run'; n = '%s/%s' % (d, self.name); self.n = n
        q = {'x64': 'x64/qemu-system-x86_64 -M q35 -cpu %s' % (cpu or 'max'), 'arm': 'arm/qemu-system-aarch64 -M virt -cpu %s' % (cpu or 'cortex-a72')}[arch]
        words = 'console=hvc0 quiet vm.size=%dx%d vm.tz=Asia/Kolkata vm.host=volt %s %s' % (cols, rows, 'vm.share=1' if share else '', words)
        a = ['-L %s/bios -accel tcg,thread=multi -smp %d -m %d -display none -nodefaults %s -pidfile %s.pid' % (DIR, smp, mem, '' if restart else '-no-reboot', n),
             '-kernel %s -initrd %s' % (kernel or '%s/boot/%s/kernel' % (DIR, arch), initrd or '%s/boot/%s/initrd' % (DIR, arch)), '-append "%s"' % words,
             '-chardev socket,id=con,path=%s.con,server=on,wait=on -device virtio-serial-pci -device virtconsole,chardev=con' % n,
             '-chardev socket,id=ctl,path=%s.ctl,server=on,wait=%s -device virtserialport,chardev=ctl,name=vm.control' % (n, 'off' if late else 'on'),
             '-qmp unix:%s.qmp,server=on,wait=off' % n, '-device virtio-rng-pci']
        if log: a.append('-serial file:%s.log' % n)
        if disk: a.append('-drive file=%s,if=none,id=d0,format=raw,cache=writeback,discard=unmap -device virtio-blk-pci,drive=d0' % disk)
        if net: a.append('-netdev user,id=n0%s -device virtio-net-pci,netdev=n0,romfile=' % (net if isinstance(net, str) else ''))
        if share: a.append('-fsdev local,id=f0,path=%s,security_model=none -device virtio-9p-pci,fsdev=f0,mount_tag=phone' % share)
        sh('mkdir -p %s; rm -f %s.con %s.ctl %s.qmp %s.pid %s.log' % (d, n, n, n, n, n))
        self.cmd = 'cd %s; export LD_LIBRARY_PATH=%s/%s/lib; exec ./%s %s %s' % (DIR, DIR, q.split('/')[0], q, ' '.join(a), extra)
        self.p = subprocess.Popen([ADB, '-s', DEV, 'shell', self.cmd], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        self.err = b''; self.ports = []; threading.Thread(target=self.errs, daemon=True).start(); atexit.register(self.close)   # no machine is left behind when a test fails
        self.con = self.join('con')
        if not late: self.ctl = self.join('ctl')
        self.t0 = time.time(); threading.Thread(target=self.reader, daemon=True).start()
        if not late: threading.Thread(target=self.control, daemon=True).start()
        if size and not late: self.say('size %d %d' % (cols, rows))

    def connect(self): self.ctl = self.join('ctl'); threading.Thread(target=self.control, daemon=True).start()

    def errs(self):
        for l in self.p.stdout: self.err += l
        self.code = self.p.wait()

    def join(self, what):
        for _ in range(150):
            if self.n + '.' + what in sh('ls %s.%s 2>/dev/null' % (self.n, what)): break
            if self.p.poll() is not None: raise SystemExit('QEMU ended: ' + self.err.decode('utf8', 'replace'))
            time.sleep(0.05)
        port = adb('forward', 'tcp:0', 'localfilesystem:%s.%s' % (self.n, what)).strip(); self.ports.append(port)
        s = socket.create_connection(('127.0.0.1', int(port))); s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1); return s

    def reader(self):
        import codecs; dec = codecs.getincrementaldecoder('utf8')('replace')
        while True:
            try: b = self.con.recv(65536)
            except OSError: b = b''
            if not b: self.dead = True; self.t['end'] = time.time() - self.t0; return
            with self.lock:
                if 'first' not in self.t: self.t['first'] = time.time() - self.t0
                self.raw += b; s = dec.decode(b); self.out += s; self.screen.feed(s)

    def control(self):
        buf = b''
        while True:
            try: b = self.ctl.recv(4096)
            except OSError: b = b''
            if not b: return
            buf += b
            while b'\n' in buf:
                l, buf = buf.split(b'\n', 1); l = l.decode('utf8', 'replace'); self.lines.append(l); self.t.setdefault(l.split(' ')[0], time.time() - self.t0)

    def say(self, line): self.ctl.sendall((line + '\n').encode())

    def type(self, s): self.con.sendall(s.encode())

    def ready(self, timeout=60):
        end = time.time() + timeout
        while 'ready' not in self.t:
            if self.dead or time.time() > end: raise AssertionError('not ready\n' + self.screen.show() + self.err.decode('utf8', 'replace'))
            time.sleep(0.02)
        return self.t['ready']

    def wait(self, pattern, timeout=20, screen=False):
        """Waits for text on the console since the last wait (or on the screen)."""
        end = time.time() + timeout
        while True:
            with self.lock: s = self.screen.text() if screen else re.sub(r'\x1b(\[[0-?]*[ -/]*[@-~]|\][^\x07\x1b]*(\x07|\x1b\\)|[()].)', '', self.out[self.mark:])
            m = re.search(pattern, s, re.S)
            if m:
                self.mark = len(self.out) if not screen else self.mark; return m
            if time.time() > end or (self.dead and time.time() > end - timeout + 1): raise AssertionError('waited for %r\n%s\n%s' % (pattern, self.screen.show(), self.err.decode('utf8', 'replace')))
            time.sleep(0.02)

    def run(self, cmd, timeout=30):
        """Runs a command in the shell and returns (exit code, output)."""
        self.mark = len(self.out); k = '%d' % (time.time() * 1000 % 1e9)
        self.type(" echo B''%s; { %s; } 2>&1; echo; echo E''%s $?\r" % (k, cmd, k))
        m = self.wait(r'B%s\r?\n(.*?)\r?\nE%s (\d+)' % (k, k), timeout)
        return int(m.group(2)), m.group(1).replace('\r\n', '\n').rstrip('\n')

    def still(self, quiet=0.4, timeout=10):
        """Waits until the screen has stopped changing."""
        end = time.time() + timeout; n = -1
        while time.time() < end:
            if n == len(self.out): return self
            n = len(self.out); time.sleep(quiet)
        return self

    def show(self, title=''):
        self.still(); print(self.screen.show(title)); return self

    def size(self, cols, rows): self.screen.resize(cols, rows); self.say('size %d %d' % (cols, rows))

    def wait_end(self, timeout=30):
        end = time.time() + timeout
        while self.code is None and time.time() < end: time.sleep(0.05)
        self.close(); return self.code

    def kill(self): sh('kill -9 $(cat %s.pid)' % self.n); return self.wait_end(5)

    def close(self):
        if self.closed: return
        self.closed = True
        sh('[ -e %s.pid ] && kill -9 $(cat %s.pid) 2>/dev/null; rm -f %s.pid %s.con %s.ctl %s.qmp' % ((self.n,) * 6))
        for s in (self.con, self.ctl):
            if s: s.close()
        for p in self.ports: adb('forward', '--remove', 'tcp:' + p)
        self.ports = []

    def __enter__(self): return self

    def __exit__(self, *a): self.close()
