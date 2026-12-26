# Tests of Volt in the PC emulator, for both processor types.
#
#   python volt/test/test.py x64|arm [NAME ...]      all tests, or only those with these names
#
# Needed in the emulator (adb as root), in /data/local/tmp/volt:
#   x64/qemu-system-x86_64, arm/qemu-system-aarch64   the app's engines, each with its lib folder (both are programs for the emulator's processor)
#   bios/                                             QEMU's bios-256k.bin and linuxboot_dma.bin, for x64
#   boot/x64/{kernel,initrd}, boot/arm/{kernel,initrd}   what build.sh made
# Every test starts its own machine with its own disk. The PC emulator has no even clock over its processors, hence "notsc" for x64.
import inspect, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from vm import *

ARCH = sys.argv[1] if len(sys.argv) > 1 else 'arm'
RUN = DIR + '/run'
SCREENS = os.environ.get('SCREENS')   # a folder: the screens are written there as text


def disk(name, size='4G', keep=False):
    f = '%s/%s-%s.img' % (RUN, ARCH, name)
    if not keep: sh('mkdir -p %s; rm -f %s; truncate -s %s %s' % (RUN, f, size, f))
    return f


def vm(**k):
    k['words'] = k.get('words', '') + (' notsc' if ARCH == 'x64' else '')
    k.setdefault('cols', 48); k.setdefault('rows', 30)
    return VM(ARCH, **k)


def check(what, ok, more=''):
    if not ok: raise AssertionError('%s %s' % (what, more))


def ok(v, cmd, want=None, timeout=60):
    r, o = v.run(cmd, timeout)
    check(cmd, r == 0, '-> %d\n%s' % (r, o[-1500:]))
    if want is not None: check(cmd, re.search(want, o), 'should give %r, gave\n%s' % (want, o[-1500:]))
    return o


def save(v, name):
    v.still()
    if SCREENS: open('%s/%s-%s.txt' % (SCREENS, ARCH, name), 'w', encoding='utf8').write(v.screen.show(name) + '\n')


def press(v, *keys):   # keys with what must be on the screen after each: 'key', 'regex', ...
    names = {'ESC': '\x1b', 'ENTER': '\r', 'UP': '\x1b[A', 'DOWN': '\x1b[B', 'LEFT': '\x1b[D', 'RIGHT': '\x1b[C', 'DEL': '\x7f'}
    for k, want in zip(keys[::2], keys[1::2]):
        v.type(names.get(k, k))
        if want: v.wait(want, 60, screen=True)


def test_first():
    """An empty disk: it is formatted, the start is quick, the facts are right."""
    d = disk('first'); t = []
    with vm(disk=d) as v:
        t.append(v.ready(120)); save(v, 'start-48')
        ok(v, 'mount | grep " / "', 'overlay'); ok(v, 'df -k /disk | tail -1', '/dev/vda'); ok(v, 'uname -r', 'virt'); ok(v, 'date +%Z', 'IST')
        check('clock', abs(int(ok(v, 'date +%s')) - time.time()) < 5); check('hostname', ok(v, 'hostname') == 'volt')
        first = ok(v, 'volt boot'); check('formatted', 'formatted (0)' in first and 'first start' in first, first)
        v.say('poweroff'); check('exit code', v.wait_end() == 0, str(v.code))
    with vm(disk=d) as v:
        t.append(v.ready(120)); second = ok(v, 'volt boot'); check('formatted again', 'formatted' not in second and 'recover' not in ok(v, 'dmesg | grep EXT4'), second)
    return 'QEMU start to prompt: first %.1f s, second %.1f s; inside the machine %s s and %s s' % (t[0], t[1], first.split('\n')[-1].split()[0], second.split('\n')[-1].split()[0])


def test_keep():
    """Files, packages and settings are there after switching off, which works from both sides."""
    d = disk('keep')
    with vm(disk=d) as v:
        v.ready(120); ok(v, 'echo hello > ~/a.txt; echo x > /etc/volt/mine; apk add tree', 'OK:', 120); ok(v, 'tree --version', 'tree v')
        v.type('poweroff\r'); check('exit code', v.wait_end() == 0, str(v.code)); check('told the app', 'poweroff' in v.lines, str(v.lines))
    with vm(disk=d) as v:
        v.ready(120); ok(v, 'cat ~/a.txt /etc/volt/mine; tree --version', 'hello\nx\ntree v'); ok(v, 'dmesg | grep EXT4', 'mounted'); check('clean', 'recovery' not in ok(v, 'dmesg | grep EXT4'))


def test_size():
    """The app changes the size of the screen: the shell, a program in front and the panel follow."""
    with vm(disk=disk('size')) as v:
        v.ready(120); ok(v, 'stty size', '^30 48$'); v.size(100, 40); time.sleep(1); ok(v, 'stty size', '^40 100$')
        v.type('volt\r'); v.wait('Services', 20, screen=True); save(v, 'panel-100'); v.size(48, 30); time.sleep(2.5); v.still(); save(v, 'panel-48')
        check('width', max(len(l) for l in v.screen.text().split('\n')) <= 48 and 'Power' in v.screen.text(), v.screen.show()); v.size(40, 20); time.sleep(2.5); save(v, 'panel-40')
        check('small', 'Power' in v.screen.text() and 'Close' in v.screen.text(), v.screen.show()); v.type('q'); v.size(48, 30); time.sleep(1); ok(v, 'stty size', '^30 48$')


def test_kill():
    """Stopped hard while it writes: what was written a few seconds before is there, the disk is in order."""
    d = disk('kill')
    with vm(disk=d) as v:
        v.ready(120); time.sleep(6); n = 'cut -d" " -f1 /proc/fs/jbd2/vda-8/info | head -1'; a = int(ok(v, n)); t = time.time()
        ok(v, 'for i in 1 2 3 4 5 6 7 8 9; do echo "number $i" > ~/n$i; done; mkdir ~/many')
        while int(ok(v, n)) == a: check('written by itself', time.time() - t < 60); time.sleep(0.5)   # normally within 5 s; a busy PC emulator needs longer for its own disk
        t = time.time() - t; time.sleep(3)
        v.type('i=0; while :; do i=$((i+1)); echo $i > ~/many/$i; done\r'); time.sleep(4); v.kill()
    with vm(disk=d) as v:
        v.ready(120); print(ok(v, 'volt boot')) if v.run('cat ~/n9')[0] else None; ok(v, 'cat ~/n?', '(?s)number 1\n.*number 9'); ok(v, 'ls ~/many | wc -l', r'^\d{2,}$'); ok(v, 'dmesg | grep EXT4', 'recovery complete')
        ok(v, 'echo works > ~/after; sync; cat ~/after', 'works'); v.say('poweroff'); v.wait_end()
    with vm(disk=d) as v:   # a look at the disk with the tool of the base, before it is in use
        v.ready(120); ok(v, 'mount -o remount,ro /disk 2>/dev/null; e2fsck -fn /dev/vda 2>&1 | tail -3', 'files')
    return 'written to the disk after %.0f s' % t


def test_small():
    """256 MB and one processor."""
    with vm(disk=disk('small'), mem=256, smp=1) as v:
        t = v.ready(150); time.sleep(4); m = ok(v, 'free -m | grep Mem'); ok(v, 'nproc', '^1$'); ok(v, 'apk add jq && echo "[1,2]" | jq length', '2', 240); ok(v, 'swapon -s 2>/dev/null || cat /proc/swaps', 'zram')
        return 'prompt after %.1f s; %s' % (t, ' '.join(m.split()))


def test_four():
    """Four processors."""
    with vm(disk=disk('four'), smp=4) as v: t = v.ready(150); ok(v, 'nproc', '^4$'); return 'prompt after %.1f s' % t


def test_nodisk():
    """No disk: works, and says that nothing is kept."""
    with vm() as v: v.ready(120); save(v, 'nodisk'); check('says so', 'nothing is kept' in v.screen.text(), v.screen.show()); ok(v, 'echo a > ~/a; echo b > /etc/b; cat ~/a /etc/b', 'a\nb'); v.say('poweroff'); check('exit code', v.wait_end() == 0)


def test_foreign():
    """A disk with something else on it is left alone."""
    d = disk('foreign', '64M'); sh('echo "something else" | dd of=%s conv=notrunc 2>/dev/null' % d); a = sh('sha256sum %s' % d)
    with vm(disk=d) as v: v.ready(120); save(v, 'foreign'); check('says so', 'left alone' in v.screen.text(), v.screen.show()); v.say('poweroff'); v.wait_end()
    check('untouched', sh('sha256sum %s' % d) == a)


def test_nonet():
    """No network card: the start does not wait for one, the panel says what is wrong."""
    with vm(disk=disk('nonet'), net=False) as v:
        t = v.ready(120); ok(v, 'ip -o link | wc -l', '^1$'); check('no address', not any(l.startswith('ip') for l in v.lines)); r, o = v.run('apk update', 60); check('apk fails', r != 0)
        v.type('volt network\r'); v.wait('no answer', 30, screen=True); save(v, 'nonet'); press(v, 'q', None); return 'prompt after %.1f s' % t


def test_full():
    """A full disk: the shell lives, the next start works, deleting helps."""
    d = disk('full', '256M')
    with vm(disk=d) as v:
        v.ready(120); r, o = v.run('dd if=/dev/zero of=~/big bs=1M', 90); check('full', 'No space' in o, o); r, o = v.run('echo more > ~/more; cp /bin/busybox ~/x'); check('full', r != 0)
        ok(v, 'df /disk | tail -1', '100%'); v.type('volt\r'); v.wait('Services', 20, screen=True); save(v, 'full'); press(v, 'q', None); v.say('poweroff'); check('exit code', v.wait_end() == 0)
    with vm(disk=d) as v: v.ready(120); ok(v, 'df /disk | tail -1', '100%'); ok(v, 'rm ~/big; sync; echo fine > ~/fine; cat ~/fine', 'fine'); ok(v, 'df /disk | tail -1', r' \d\d?% ')


def test_grow():
    """The app made the disk bigger: the file system follows by itself."""
    d = disk('grow', '512M')
    with vm(disk=d) as v: v.ready(120); a = int(ok(v, 'df -k /disk | tail -1').split()[1]); v.say('poweroff'); v.wait_end()
    sh('truncate -s 3G %s' % d)
    with vm(disk=d) as v:
        v.ready(120)
        for _ in range(20):
            b = int(ok(v, 'df -k /disk | tail -1').split()[1])
            if b > 2500000: break
            time.sleep(1)
        check('grown', b > 2500000, '%d -> %d KB' % (a, b)); return '%d MB -> %d MB' % (a >> 10, b >> 10)


def test_share():
    """The phone's storage at /sdcard."""
    s = RUN + '/share'; sh('rm -rf %s; mkdir -p %s/Download; echo "from the phone" > "%s/Download/a b.txt"; dd if=/dev/urandom of=%s/big bs=1M count=20 2>/dev/null' % (s, s, s, s))
    with vm(disk=disk('share'), share=s) as v:
        v.ready(120); ok(v, 'cat "/sdcard/Download/a b.txt"', 'from the phone'); ok(v, 'echo "from Volt" > /sdcard/Download/v.txt; mkdir /sdcard/new; cp /sdcard/big ~/big; cmp /sdcard/big ~/big; mv /sdcard/Download/v.txt /sdcard/new/')
        check('written', sh('cat %s/new/v.txt' % s).strip() == 'from Volt'); v.type('volt files\r'); v.wait('Phone', 20, screen=True); press(v, 's', 'Download'); save(v, 'files-phone'); press(v, 'q', None)
    sh('rm -rf %s' % s)


def test_services():
    """Services start with Volt, come back when they end, and can be switched off."""
    d = disk('services')
    with vm(disk=d) as v:
        v.ready(120); ok(v, 'volt add beat "sh -c \'while :; do date; sleep 1; done\'"'); time.sleep(4); a = ok(v, 'volt services', r'beat\ton\truns\t(\d+)').split('\t')[3]; ok(v, 'volt log beat | wc -l', r'^[2-9]$')
        ok(v, 'kill -9 %s; sleep 4' % a); b = ok(v, 'volt services', r'beat\ton\truns\t(\d+)').split('\t')[3]; check('a new one', a != b); ok(v, 'volt add bad /bin/false; sleep 6'); ok(v, 'volt services | grep bad', r'waits|failed|runs')
        v.type('volt services\r'); v.wait('beat', 20, screen=True); save(v, 'services'); press(v, 'ENTER', 'Switch off', '2', 'is off', '', r'○ off', 'q', None); time.sleep(1); ok(v, 'volt services | grep beat', r'beat\toff\tstopped'); ok(v, 'volt on beat; volt remove bad'); time.sleep(1)
        v.say('poweroff'); v.wait_end()
    with vm(disk=d) as v: v.ready(120); time.sleep(3); o = ok(v, 'volt services', r'beat\ton\truns'); check('gone', 'bad' not in o)


def test_fresh():
    """Start fresh: programs and settings go, the user's files stay."""
    with vm(disk=disk('fresh'), extra='') as v:
        v.ready(120); ok(v, 'echo keep > ~/keep; echo mine > /etc/volt/name; apk add figlet', 'OK:', 120); v.say('poweroff'); v.wait_end()
    with vm(disk=disk('fresh', keep=True)) as v:
        v.ready(120); ok(v, 'hostname', 'mine'); v.type('volt fresh\r'); v.wait('Enter: yes'); v.type('\r'); v.wait_end()   # -no-reboot: a restart ends QEMU
    with vm(disk=disk('fresh', keep=True)) as v:
        v.ready(120); ok(v, 'cat ~/keep', 'keep'); r, o = v.run('ls /usr/bin/figlet /etc/volt/name'); check('gone', r != 0 and o.count('No such') == 2, o); time.sleep(5); r, o = v.run('ls /disk/old'); check('old changes deleted', r != 0, o)


def test_reboot():
    """Start again without leaving QEMU: the app hears "ready" twice."""
    with vm(disk=disk('reboot'), restart=True) as v:
        v.ready(120); v.type('reboot\r'); end = time.time() + 120
        while v.lines.count('ready') < 2: check('second start', time.time() < end and not v.dead, v.screen.show()); time.sleep(0.1)
        ok(v, 'cat /proc/uptime')


def test_missing():
    """A command that is not there: Volt knows the package and installs it."""
    with vm(disk=disk('missing')) as v:
        v.ready(120); v.type('figlet Hi\r'); v.wait('is not installed. Install the package figlet'); v.type('\r'); v.wait(r'_   _ _', 120); v.still(); save(v, 'missing')
        v.type('nosuchthing\r'); v.wait('No package has it', 90); v.type('cowthink\r'); v.wait('No package has it|Install the package'); v.type('n\r'); v.type('sudo echo as root\r'); v.wait('not needed.*as root'); v.type('systemctl\r'); v.wait('volt services')


def test_panel():
    """Every page of the panel, a search with an installation, files, a user, SSH. By keys and by touch."""
    with vm(disk=disk('panel'), net=',hostfwd=tcp:127.0.0.1:18022-:22', words='vm.ssh=18022') as v:
        v.ready(120); ok(v, 'echo "print(42)" > hello.py; echo "a text" > "my notes.txt"; mkdir -p Projects'); v.type('volt\r'); v.wait('Services', 20, screen=True); save(v, 'home')
        press(v, '1', 'Programs and load'); time.sleep(2.5); save(v, 'programs'); press(v, 'ENTER', 'End it', 'ESC', 'By memory', 'ESC', 'Services')
        press(v, '2', 'hello.py'); save(v, 'files'); y = 1 + [i for i, l in enumerate(v.screen.text().split('\n')) if 'my notes.txt' in l][0]
        press(v, '\x1b[<0;10;%dM' % y, 'Rename'); save(v, 'file'); press(v, '1', 'a text', 'ESC', 'hello.py', 'n', 'A folder', '2', 'What should it be called', 'New one\r', 'New one/', 'd', 'Delete\\?', '1', 'my notes'); check('deleted', 'New one' not in v.still().screen.text(), v.screen.show()); press(v, 'ESC', 'Services')
        press(v, '3', 'works \\('); save(v, 'network'); press(v, 'ESC', 'Services', '4', 'Alpine Linux has', '2', 'keeps the history'); save(v, 'picks'); press(v, 'ESC', 'Alpine Linux has', '1', 'A word such as', 'tree\r', 'shows? .*tree|recursive|tree'); v.wait('packages, ', 60, screen=True); save(v, 'search')
        press(v, 'ENTER', 'Install', '1', 'Done.*Enter goes back', 'ENTER', '● *\n', 'ESC', 'Alpine Linux has', '3', 'alpine-baselayout'); save(v, 'installed'); press(v, 'ESC', 'Alpine Linux has', 'ESC', 'Services')
        press(v, '7', 'log in from', 'ENTER', 'needs a password', '1', 'A new password', 'secret7\r', 'Once more', 'secret7\r', 'SSH is on'); save(v, 'ssh'); press(v, 'ENTER', '● on'); save(v, 'users')
        press(v, 'n', 'A short name', 'anna\r', 'A new password for anna', 'ESC', 'anna .*no password', 'ESC', 'Services', '5', 'ssh .*runs'); save(v, 'services-ssh'); press(v, 'ESC', 'Services', '6', 'Tidy up', '1', 'usr'); save(v, 'biggest'); press(v, 'q', 'Tidy up', 'ESC', 'Services', '8', 'Colour', '1', 'Amber', '3', 'New shells', '', 'Own commands', 'ESC', 'Services', '9', 'What is Volt'); save(v, 'help')
        press(v, 'ESC', 'Services', '0', 'Switch Volt off'); save(v, 'power'); press(v, 'ESC', 'Services', 'q', None); time.sleep(0.5)
        ok(v, 'tree --version; id anna; grep -c "255;190;92" /etc/volt/look', 'tree v.*anna.*\n1'); check('banner', 'SSH-2.0' in sh('(sleep 3) | nc -w 4 127.0.0.1 18022 | head -c 30; true')); v.type('bash -l\r'); v.still(); v.type('volt poweroff\r'); check('exit code', v.wait_end() == 0)


def test_nano():
    """The editor: opens, saves, closes, and looks as it should."""
    with vm(disk=disk('nano')) as v:
        v.ready(120); v.type('nano a.py\r'); v.wait('Exit', 20, screen=True); v.type('def f(x):\rreturn "text"  # comment'); v.still(); save(v, 'nano'); v.type('\x0f\r'); v.wait('Wrote', 20, screen=True); v.type('\x18'); v.still(); ok(v, 'cat a.py', r'def f\(x\):\nreturn'); check('no complaints', 'rror' not in v.screen.text(), v.screen.show())


def test_late():
    """The app opens its control channel only after the start: nothing it has to know is lost."""
    with vm(disk=disk('late'), late=True) as v:
        v.wait('volt ~', 120, screen=True); time.sleep(3); v.connect(); v.ready(20); check('address', any(l.startswith('ip 10.0.2.15') for l in v.lines), str(v.lines)); v.say('size 60 25'); v.screen.resize(60, 25); time.sleep(1); ok(v, 'stty size', '^25 60$')


if __name__ == '__main__':
    all_ = {n[5:]: f for n, f in inspect.getmembers(sys.modules[__name__], inspect.isfunction) if n.startswith('test_')}
    order = sorted(all_, key=lambda n: inspect.getsourcelines(all_[n])[1]); names = sys.argv[2:] or order; bad = 0
    for n in names:
        t = time.time(); load = sh('cat /proc/loadavg').split()[0]
        try: r = all_[n]() or ''; print('ok    %-9s %5.0f s  load %-5s %s %s' % (n, time.time() - t, load, all_[n].__doc__, r), flush=True)
        except (AssertionError, OSError, SystemExit, IndexError, ValueError) as e: bad += 1; print('FAIL  %-9s %5.0f s  load %-5s %s\n%s' % (n, time.time() - t, load, all_[n].__doc__, e), flush=True)
        sh('rm -f %s/%s-%s.img' % (RUN, ARCH, n if n != 'fresh' else 'fresh'))
    print('%d of %d passed' % (len(names) - bad, len(names))); sys.exit(bad > 0)
