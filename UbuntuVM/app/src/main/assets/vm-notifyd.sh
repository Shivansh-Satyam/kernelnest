#!/usr/bin/python3
"""Messages of desktop programs appear on the phone. D-Bus starts this when the first one comes, and it ends when nothing is left to wait for.
A notification program that somebody installs, such as xfce4-notifyd or dunst, is used instead."""
import glob, os, re, shlex, signal, time, warnings

NAME, PATH = "org.freedesktop.Notifications", "/org/freedesktop/Notifications"
for f in glob.glob("/usr/share/dbus-1/services/*.service"):
    try: text = open(f, encoding="utf-8", errors="replace").read()
    except OSError: continue
    run = re.search(r"^Exec=(.+)$", text, re.M)
    if re.search(r"^Name=" + re.escape(NAME) + r"\s*$", text, re.M) and run and os.path.exists(shlex.split(run[1])[0]):
        os.execv(shlex.split(run[1])[0], shlex.split(run[1]))

from gi.repository import Gio, GLib
warnings.simplefilter("ignore")   # newer libraries complain about names that the older ones need

XML = """<node><interface name="org.freedesktop.Notifications">
<method name="GetCapabilities"><arg direction="out" type="as"/></method>
<method name="Notify"><arg direction="in" type="s"/><arg direction="in" type="u"/><arg direction="in" type="s"/><arg direction="in" type="s"/><arg direction="in" type="s"/>
<arg direction="in" type="as"/><arg direction="in" type="a{sv}"/><arg direction="in" type="i"/><arg direction="out" type="u"/></method>
<method name="CloseNotification"><arg direction="in" type="u"/></method>
<method name="GetServerInformation"><arg direction="out" type="s"/><arg direction="out" type="s"/><arg direction="out" type="s"/><arg direction="out" type="s"/></method>
<signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal><signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
</interface></node>"""
last = int(time.time()) % 1000000 * 100   # so that a message of an earlier run is not replaced by chance
waiting = {}   # a message's number and the vm-notify that waits for its buttons
loop, idle, turns = GLib.MainLoop(), 0, int(time.time() * 1000)


def rest():
    global idle
    if idle: GLib.source_remove(idle)
    idle = 0 if waiting else GLib.timeout_add_seconds(60, loop.quit)


def turn():
    """Several helpers can overtake each other, so the app needs to know which one is the latest."""
    global turns
    turns += 1
    return ["--turn", str(turns)]


def plain(s):
    return re.sub(r"<[^>]*>", "", s).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", '"').replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&")


def notify(bus, app, replaces, icon, title, body, actions, hints, timeout):
    global last
    last += 1
    n = replaces or last
    pairs = [(actions[i], actions[i + 1]) for i in range(0, len(actions) - 1, 2)]
    a = ["/usr/local/bin/vm-notify", "--id", "desktop%d" % n, "-t", title or app or "Linux"] + turn()
    if pairs: a.append("--wait")
    if hints.get("urgency") == 0 or hints.get("suppress-sound"): a.append("--silent")
    for key, text in [p for p in pairs if p[0] != "default"][:3]: a += ["-b", key + "=" + text]
    try: p = Gio.Subprocess.new(a + ["--", plain(body) or " "], Gio.SubprocessFlags.STDOUT_PIPE)
    except GLib.Error: return n
    if n in waiting: waiting[n].send_signal(signal.SIGTERM)
    waiting[n] = p

    def done(p, result):
        try: _, out, _ = p.communicate_utf8_finish(result)
        except GLib.Error: out = ""
        if waiting.get(n) is not p: return   # another message has taken its place
        del waiting[n]
        rest()
        if not pairs: return   # it stays on the phone, and nobody tells when it goes
        if out and out.strip(): bus.emit_signal(None, PATH, NAME, "ActionInvoked", GLib.Variant("(us)", (n, out.strip())))
        bus.emit_signal(None, PATH, NAME, "NotificationClosed", GLib.Variant("(uu)", (n, 2)))
    p.communicate_utf8_async(None, None, done)
    return n


def call(bus, sender, path, interface, method, args, answer):
    a = args.unpack()
    if method == "Notify": answer.return_value(GLib.Variant("(u)", (notify(bus, *a),)))
    elif method == "GetCapabilities": answer.return_value(GLib.Variant("(as)", (["actions", "body", "persistence"],)))
    elif method == "GetServerInformation": answer.return_value(GLib.Variant("(ssss)", ("Virtual Machine", "Virtual Machine", "1", "1.2")))
    else:
        p = waiting.pop(a[0], None)
        if p: p.force_exit()
        Gio.Subprocess.new(["/usr/local/bin/vm-notify", "--close", "--id", "desktop%d" % a[0]] + turn(), Gio.SubprocessFlags.NONE)
        bus.emit_signal(None, PATH, NAME, "NotificationClosed", GLib.Variant("(uu)", (a[0], 3)))
        answer.return_value(None)
    rest()


def start(bus, name):
    bus.set_exit_on_close(False)   # the end of the desktop also ends the loop below, and with it those who wait
    bus.register_object(PATH, Gio.DBusNodeInfo.new_for_xml(XML).interfaces[0], call)


Gio.bus_own_name(Gio.BusType.SESSION, NAME, Gio.BusNameOwnerFlags.DO_NOT_QUEUE, start, None, lambda bus, name: loop.quit())
for s in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP): GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, s, loop.quit)
rest()
loop.run()
for p in waiting.values(): p.send_signal(signal.SIGTERM)   # nobody would hear of their buttons any more
