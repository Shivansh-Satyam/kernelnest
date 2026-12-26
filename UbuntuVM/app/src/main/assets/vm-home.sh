#!/usr/bin/python3
# The phone interface: a touch home screen for the machine's tools and apps. Managed by the KernelNest app, which rewrites this file.
import colorsys, ctypes, datetime, os, re, shlex, shutil, signal, socket, subprocess, sys, threading, time, zipfile
import gi
for name, version in (("Gdk", "3.0"), ("Gtk", "3.0"), ("Wnck", "3.0")): gi.require_version(name, version)   # some tools bring newer ones along
from gi.repository import Gdk, GdkPixbuf, Gio, GLib, Gtk, Pango, Wnck
SHARE = "/usr/local/share/virtual-machine/"

FIFO, FRONT = "/run/user/0/vm-home.fifo", "/run/user/0/vm-home.front"
RULE = "Use this only on systems you own or have permission to test."
MAIN, PANEL, LINE, TEXT, DIM, INK, RAISED, SECOND, WARN, BAD = "#16f2c0", "#10151c", "#3a4858", "#f6fbff", "#b4c2ce", "#04070a", "#12202b", "#2bc4ff", "#ffbe4d", "#ff6178"

def system():
    with open("/etc/os-release") as f: return dict(l.rstrip().replace('"', "").split("=", 1) for l in f if "=" in l)
OS = system()
KALI = OS.get("ID") == "kali"

SCALE, NAME = 1.0, ""
try:   # the look chosen in the app: accent panel line text dim percent name ink raised second
    with open("/usr/local/share/virtual-machine/look") as f: look = f.read().split()
    SCALE, NAME = int(look[5]) / 100, look[6]
    (MAIN, PANEL, LINE, TEXT, DIM), (INK, RAISED, SECOND) = look[:5], look[7:10]
except (OSError, ValueError, IndexError): pass

def mix(colour, part):
    """A part of the colour over the surface of a panel."""
    return "#" + "".join("%02x" % round(int(colour[i:i + 2], 16) * part + int(PANEL[i:i + 2], 16) * (1 - part)) for i in (1, 3, 5))

def frame(where, fill, line, cut=9, lit=None, to=None):
    """A box with two cut corners, like the app's own. GTK has no such border, so two small pictures cover the corners: only those few pixels cost anything.
    lit: the colour of the cut edges. to: the fill runs from left to right into this colour."""
    n = cut * 2; w = 2 if lit else 1; lit = lit or line
    corner = "linear-gradient(%%ddeg, %s %dpx, %s %dpx, %s %dpx, transparent %dpx)" % (INK, cut, lit, cut, lit, cut + w, cut + w)
    layers = [(corner % 135, "%dpx %dpx" % (n, n), "0 0"), (corner % 315, "%dpx %dpx" % (n, n), "100% 100%")]
    layers += [("linear-gradient(%s, %s)" % (line, line), size, at) for size, at in (("100% 1px", "0 0"), ("100% 1px", "0 100%"), ("1px 100%", "0 0"), ("1px 100%", "100% 0"))]
    if to: layers.append(("linear-gradient(to right, %s, %s)" % (fill, to), "100% 100%", "0 0"))
    return where + " { border: 0; border-radius: 0; box-shadow: none; background-color: %s; background-image: %s; background-size: %s; background-position: %s; background-repeat: no-repeat; }\n" % (fill, *(", ".join(l[k] for l in layers) for k in range(3)))

def shade(colour, n):
    """The colour of a subgroup: a neighbour of the group's own."""
    if NAME == "contrast": return MAIN
    h, l, k = colorsys.rgb_to_hls(*(int(colour[i:i + 2], 16) / 255 for i in (1, 3, 5)))
    c = colorsys.hls_to_rgb((h + n * 13 / 360) % 1, l, k)
    light = lambda c: sum(p * (v / 12.92 if v <= .04045 else ((v + .055) / 1.055) ** 2.4) for p, v in zip((.2126, .7152, .0722), c))
    while light(c) < .38: c = [v * .93 + .07 for v in c]   # blue and red are darker than green at the same strength, so they get some white
    return "#" + "".join("%02x" % round(255 * v) for v in c)
# As in the app, each group of boxes has one colour, and its boxes are built alike. Subgroups differ by a shade: five for tools, three for what the row of buttons starts, three readings, and the programs.
TOOL, START, READ, APPS = 0, 5, 8, 11
HUES = [shade(MAIN, n) for n in range(5)] + [shade("#ffd23d", -n) for n in range(3)] + [shade("#2bc4ff", n) for n in range(3)] + [shade("#b57bff", 0)]

CSS = """
* { font-family: "JetBrains Mono", monospace; }
window.home, window.home box, window.home viewport, window.home stack, window.home flowbox, window.home overlay, window.home scrolledwindow { background: INK; color: TEXT; }
window.home label, window.home label:backdrop { font-size: 21px; color: TEXT; }
window.home box.page { padding: 22px; }

window.home undershoot, window.home overshoot { background: none; }
window.home .clock, window.home .clock:backdrop { font-size: 64px; font-weight: 800; letter-spacing: -3px; }
window.home .title, window.home .title:backdrop { font-size: 28px; font-weight: 800; }
window.home .name, window.home .name:backdrop { font-size: 22px; font-weight: 700; }
window.home .head, window.home .head:backdrop { font-size: 18px; font-weight: 700; color: MAIN; }
window.home .state, window.home .state:backdrop { font-size: 18px; font-weight: 600; color: MAIN; }
window.home .dim, window.home .dim:backdrop { font-size: 18px; color: DIM; }
window.home .warn, window.home .warn:backdrop { font-size: 19px; color: WARN; }
window.home .value, window.home .value:backdrop { font-size: 22px; font-weight: 700; color: MAIN; }
window.home button { color: TEXT; text-shadow: none; padding: 12px; min-height: 0; }
window.home button box, window.home .strip box { background: transparent; }
window.home button.app { background: transparent; padding: 10px 2px; border: 0; box-shadow: none; }
window.home button.back label { font-size: 28px; }
window.home button.app label { font-size: 15px; } window.home button.app label.off, window.home button.app label.off:backdrop { color: DIM; } window.home button.app label.on, window.home button.app label.on:backdrop { color: TEXT; font-weight: 700; }
window.home button.app:active { background: RAISED; border-radius: 0; }
window.home button.tab { padding: 10px 14px; }
window.home button.go { padding: 15px; }
window.home button.go label { color: #03080b; font-weight: 700; }
window.home button.go:disabled label { color: DIM; }
window.home button.tab:checked label { color: MAIN; font-weight: 700; }
window.home entry, window.home combobox button { background: PANEL; color: TEXT; border: 1px solid LINE; border-radius: 0; font-size: 21px; min-height: 48px; padding: 0 14px; box-shadow: none; caret-color: MAIN; }
window.home entry:focus { border-color: MAIN; }
window.home entry.command { font-family: "JetBrains Mono", monospace; font-size: 18px; }
window.home progressbar trough { min-height: 6px; background: LINE; border: 0; border-radius: 0; } window.home progressbar progress { min-height: 6px; background: MAIN; border: 0; border-radius: 0; margin: 0; }
window.home .bad, window.home .bad:backdrop { font-size: 19px; color: BAD; }
window.home .chips, window.home .chips flowboxchild { margin: 0; padding: 0; } window.home button.back { min-width: 60px; min-height: 40px; } window.home button.chip { padding: 12px 10px; } window.home button.chip label { font-size: 19px; }
menu { background: PANEL; border: 1px solid LINE; } menuitem { padding: 12px; } menuitem label { font-size: 20px; } menuitem:hover { background: SEL; }
""".replace("TEXT", TEXT).replace("DIM", DIM).replace("PANEL", PANEL).replace("LINE", LINE).replace("MAIN", MAIN).replace("SEL", mix(MAIN, .3)).replace("RAISED", RAISED).replace("INK", INK).replace("WARN", WARN).replace("BAD", BAD)
CSS += frame("window.home button:not(.app)", PANEL, LINE, 10, MAIN) + frame("window.home button.tab", RAISED, mix(MAIN, .5)) + frame("window.home button.chip", RAISED, LINE)
CSS += frame("window.home button:not(.app):active", mix(MAIN, .25), MAIN) + frame("window.home button.tab:checked", mix(MAIN, .22), MAIN)
CSS += frame("window.home button.go", MAIN, MAIN, to=SECOND) + frame("window.home button.go:active", TEXT, TEXT) + frame("window.home button.go:disabled", PANEL, LINE)
CSS += frame("window.home .strip", PANEL, LINE, 12, "#2bc4ff" if NAME != "contrast" else MAIN) + frame("window.home .badge", mix(MAIN, .2), MAIN, 6)
CSS += "window.home .badge, window.home .badge:backdrop { color: %s; font-size: 24px; font-weight: 800; min-width: 46px; min-height: 46px; }\n" % MAIN

for n, c in enumerate(HUES):
    CSS += frame("window.home button.hue%d:not(.tab)" % n, PANEL if NAME == "contrast" else mix(c, .055), LINE if NAME == "contrast" else mix(c, .32), 10, c) + frame("window.home button.tab.hue%d" % n, mix(c, .14), mix(c, .6)) + frame("window.home button.hue%d:active" % n, mix(c, .3), c) + frame("window.home button.tab.hue%d:checked" % n, mix(c, .3), c)
    CSS += frame("window.home button.hue%d .badge" % n, mix(c, .22), c, 6) + "window.home button.hue%d .badge, window.home button.hue%d .badge:backdrop, window.home .hue%d.head, window.home .hue%d.head:backdrop, window.home .hue%d.value, window.home .hue%d.value:backdrop, window.home button.tab.hue%d label, window.home button.tab.hue%d label:backdrop { color: %s; }\n" % (*[n] * 8, c)
    CSS += frame("window.home button.new.hue%d:not(.tab)" % n, INK, mix(LINE, .7), 10, mix(c, .55))   # not installed yet: the same box, but unlit

def tool(name, program, package, detail, note="", fields=(), modes=(), window=False):
    return dict(name=name, program=program, package=package, detail=detail, note=note, fields=fields, modes=modes, window=window)
URL, HOST, FILE = ("url", "Web address", "http://192.168.1.10"), ("host", "Name or address", "192.168.1.10"), ("file", "File", "/sdcard/Download/file")
# modes: (label, command). {field} is replaced by what was typed, quoted.
KALI_TOOLS = [
 ("Look around", [
  tool("Nmap", "nmap", "nmap", "Finds devices, open ports and services", "Uses normal connections. Raw-packet scans need a rooted phone.", [("host", "Name, address or network", "192.168.1.0/24")],
       [("Devices on a network", "nmap -sn {host}"), ("Quick: the 100 most used ports", "nmap -F {host}"), ("Services and versions", "nmap -sV {host}"), ("Every port (slow)", "nmap -p- {host}"), ("Common weaknesses", "nmap -sV --script vuln {host}")]),
  tool("DNS lookup", "dig", "bind9-dnsutils", "Addresses, mail and name servers of a domain", "", [("host", "Domain", "example.com")],
       [("Everything useful", "for t in A AAAA MX NS TXT; do echo \"== $t\"; dig +short {host} $t; done"), ("Only the address", "dig +short {host}"), ("Mail servers", "dig +short {host} MX"), ("Name of an address", "dig +short -x 1.1.1.1")]),
  tool("Whois", "whois", "whois", "Who registered a domain or address", "", [("host", "Domain or address", "example.com")], [("Look up", "whois {host}")]),
  tool("WhatWeb", "whatweb", "whatweb", "Recognises what a website is built with", "", [URL], [("Quick look", "whatweb {url}"), ("Detailed", "whatweb -v {url}")]),
  tool("theHarvester", "theHarvester", "theharvester", "Public names and addresses of an organisation", "", [("host", "Domain", "example.com")], [("Search public sources", "theHarvester -d {host} -b crtsh,duckduckgo")]),
 ]),
 ("Websites", [
  tool("Burp Suite", "burpsuite", "burpsuite", "Inspects and changes web traffic", "Big and slow to start on a phone; give the machine at least 2 GB RAM.", window=True, modes=[("Open", "burpsuite")]),
  tool("sqlmap", "sqlmap", "sqlmap", "Tests a page for database injection", "", [("url", "Page with a parameter", "http://192.168.1.10/item?id=1")], [("Test the page", "sqlmap -u {url}"), ("Ask me step by step", "sqlmap --wizard")]),
  tool("Nikto", "nikto", "nikto", "Checks a web server for known problems", "", [URL], [("Check", "nikto -h {url}")]),
  tool("Gobuster", "gobuster", "gobuster dirb", "Looks for hidden pages", "", [URL, ("list", "Word list", "/usr/share/dirb/wordlists/common.txt")], [("Pages and folders", "gobuster dir -u {url} -w {list}")]),
 ]),
 ("Passwords", [
  tool("John the Ripper", "john", "john", "Tests how strong saved passwords are", "", [("file", "File with password hashes", "/sdcard/Download/hashes.txt")], [("Automatic", "john {file}"), ("Show what was found", "john --show {file}")]),
  tool("Hydra", "hydra", "hydra", "Tests logins of network services", "", modes=[("Open a terminal with its help", "hydra -h")]),
  tool("hashID", "hashid", "hashid", "Tells what kind of hash something is", "", [("hash", "Hash", "5f4dcc3b5aa765d61d8327deb882cf99")], [("Identify", "hashid {hash}")]),
 ]),
 ("Networks", [
  tool("Wireshark", "wireshark", "wireshark", "Reads recorded network traffic", "Opens saved recordings. Live capture needs a rooted phone.", window=True, modes=[("Open", "wireshark")]),
  tool("NetExec", "nxc", "netexec", "Checks Windows networks", "", modes=[("Open a terminal with its help", "nxc -h")]),
  tool("Aircrack-ng", "aircrack-ng", "aircrack-ng", "Tests Wi-Fi passwords from a recording", "Recording Wi-Fi needs a rooted phone and a special adapter.", [("file", "Recording (.cap)", "/sdcard/Download/wifi.cap"), ("list", "Word list", "/sdcard/Download/words.txt")], [("Test", "aircrack-ng -w {list} {file}")]),
  tool("Responder", "responder", "responder", "Answers network name requests", "Does not work without a rooted phone: it needs protected ports.", modes=[("Open a terminal with its help", "responder -h")]),
  tool("Netcat", "nc", "netcat-traditional", "Opens a plain connection", "", [HOST, ("port", "Port", "80")], [("Connect", "nc -v {host} {port}"), ("Wait for a connection", "nc -v -l -p {port}")]),
 ]),
 ("Weaknesses and files", [
  tool("Metasploit", "msfconsole", "metasploit-framework", "The best-known testing framework", "The first start takes a minute or more.", modes=[("Open", "msfconsole -q"), ("Set up its database", "msfdb init"), ("Is the database running?", "msfdb status")]),
  tool("Exploit database", "searchsploit", "exploitdb", "Searches known weaknesses offline", "", [("word", "Program and version", "apache 2.4")], [("Search", "searchsploit {word}")]),
  tool("ExifTool", "exiftool", "libimage-exiftool-perl", "Shows hidden details in photos and files", "", [FILE], [("Show details", "exiftool {file}"), ("Remove them, for example before sharing a photo", "exiftool -all= {file}")]),
  tool("Binwalk", "binwalk", "binwalk", "Finds what is packed inside a file", "", [FILE], [("Look inside", "binwalk {file}")]),
 ]),
]

# Pages with forms for tools that are not on the start page. Every tool without one gets a page made from what the machine knows about it.
IMAGE, RECORDING, PROGRAM = ("file", "Disk image", "/sdcard/Download/card.img"), ("file", "Recording (.pcap)", "/sdcard/Download/traffic.pcap"), ("file", "Program", "/usr/bin/ls")
APK, DOCUMENT, SITE = ("file", "App (.apk)", "/sdcard/Download/app.apk"), ("file", "Document", "/sdcard/Download/document.pdf"), ("host", "Name of the server", "example.com")
MORE_TOOLS = [
  tool("SSLScan", "sslscan", "sslscan", "Shows which encryption a web server offers", fields=[SITE], modes=[("Check", "sslscan {host}")]),
  tool("testssl", "testssl", "testssl.sh", "Checks how well a web server encrypts", fields=[SITE], modes=[("Only the certificate", "testssl -S {host}"), ("Everything (several minutes)", "testssl {host}")]),
  tool("Traceroute", "traceroute", "traceroute", "Shows the way through the internet to a server", fields=[SITE], modes=[("Show the way", "traceroute -n {host}")]),
  tool("TShark", "tshark", "tshark", "Wireshark for the terminal", fields=[RECORDING], modes=[("Which protocols are in it", "tshark -r {file} -q -z io,phs"), ("Who talked to whom", "tshark -r {file} -q -z conv,ip"), ("The first 100 packets", "tshark -r {file} -c 100")]),
  tool("tcpdump", "tcpdump", "tcpdump", "Shows network traffic as text", fields=[RECORDING], modes=[("Show a recording", "tcpdump -nn -r {file} | less")]),
  tool("Foremost", "foremost", "foremost", "Finds deleted files in a disk image", fields=[IMAGE], modes=[("Save what it finds in your home folder", "foremost -T -i {file} -o ~/foremost")]),
  tool("TestDisk and PhotoRec", "testdisk", "testdisk", "Brings back lost partitions, photos and files", fields=[IMAGE], modes=[("Photos and files", "photorec {file}"), ("Partitions", "testdisk {file}")]),
  tool("Sleuth Kit", "fls", "sleuthkit", "Looks into disk images, also at deleted files", fields=[IMAGE], modes=[("Partitions in it", "mmls {file}"), ("Every file, deleted ones with a star", "fls -r -p {file} | less"), ("What kind it is", "fsstat {file} | less")]),
  tool("Bulk Extractor", "bulk_extractor", "bulk-extractor", "Collects addresses, links and numbers from a disk image", fields=[IMAGE], modes=[("Save them in your home folder", "bulk_extractor -o ~/bulk-$(date +%s) {file}")]),
  tool("Hashdeep", "hashdeep", "hashdeep", "Makes fingerprints of files, to see later whether they changed", fields=[FILE], modes=[("Show its fingerprints", "hashdeep {file}")]),
  tool("YARA", "yara", "yara", "Recognises files by a description you write", fields=[("rules", "File with rules", "/sdcard/Download/rules.yar"), FILE], modes=[("Compare", "yara -s {rules} {file}")]),
  tool("PDFiD", "pdfid", "pdfid", "Shows whether a PDF contains scripts or other active parts", fields=[DOCUMENT], modes=[("Check", "pdfid {file}")]),
  tool("oletools", "olevba", "oletools", "Finds macros in Office documents", fields=[("file", "Document", "/sdcard/Download/document.doc")], modes=[("Is there anything suspicious?", "oleid {file}"), ("Show the macros", "olevba {file} | less -R")]),
  tool("Radare2", "r2", "radare2", "Takes programs apart", fields=[PROGRAM], modes=[("Facts about it", "rabin2 -I {file}"), ("Readable text in it", "rabin2 -z {file} | less"), ("Open it (q to leave)", "r2 {file}")]),
  tool("GDB", "gdb", "gdb", "Follows a program step by step", fields=[PROGRAM], modes=[("Open it (q to leave)", "gdb -q {file}")]),
  tool("Binutils", "objdump", "binutils", "Looks into program files", fields=[PROGRAM], modes=[("Facts about it", "readelf -hld {file} | less"), ("Readable text in it", "strings {file} | less"), ("Its machine code", "objdump -d {file} | less")]),
  tool("Apktool", "apktool", "apktool", "Unpacks Android apps", fields=[APK], modes=[("Unpack it to your home folder", "apktool d -f -o ~/unpacked {file} && ls ~/unpacked")]),
  tool("JADX", "jadx", "jadx", "Turns Android apps back into source code", fields=[APK], modes=[("Save it in your home folder", "jadx -d ~/source {file}; ls ~/source")]),
  tool("dex2jar", "d2j-dex2jar", "dex2jar", "Turns Android apps into Java files", fields=[APK], modes=[("Save it in your home folder", "d2j-dex2jar -f -o ~/app.jar {file}")]),
  tool("Hashcat", "hashcat", "hashcat", "Tests how strong saved passwords are", modes=[("How fast is this phone?", "hashcat -b -m 0"), ("What it can use here", "hashcat -I"), ("Open a terminal with its help", "hashcat --help | less")]),
  tool("Word lists", "wordlists", "wordlists", "Lists of words for testing passwords", modes=[("Show the lists", "ls -lhL /usr/share/wordlists"), ("Unpack the rockyou list", "gunzip -kf /usr/share/wordlists/rockyou.txt.gz && ls -lh /usr/share/wordlists/rockyou.txt")]),
  tool("Lynis", "lynis", "lynis", "Checks how safe a Linux system is set up", modes=[("Check this machine", "lynis audit system --quick")]),
  tool("Steghide", "steghide", "steghide", "Hides files in pictures and sounds", fields=[("file", "Picture (.jpg)", "/sdcard/Download/picture.jpg")], modes=[("Is something hidden in it?", "steghide info {file}")]),
  tool("Tor", "tor", "tor", "Hides where you are on the internet", modes=[("Start it", "systemctl start tor"), ("Stop it", "systemctl stop tor"), ("Is it running?", "systemctl status tor")]),
  tool("ProxyChains", "proxychains4", "proxychains4", "Sends the traffic of a program through Tor", fields=[("words", "Command", "curl https://example.com")], modes=[("Start", "proxychains4 -q sh -c {words}")]),
  tool("FFmpeg", "ffmpeg", "ffmpeg", "Reads and converts nearly every video and sound file", fields=[("file", "Video or sound", "/sdcard/Download/video.mp4")], modes=[("What is in it", "ffprobe -hide_banner {file}"), ("Only the sound, as MP3", "ffmpeg -i {file} -vn ~/sound.mp3")]),
  tool("QR code", "qrencode", "qrencode", "Makes a QR code of any text", fields=[("text", "Text or web address", "https://www.kali.org")], modes=[("Show it", "qrencode -t ANSIUTF8 {text}")]),
  tool("SQLite", "sqlite3", "sqlite3", "Opens the small databases that apps use", fields=[("file", "Database", "/sdcard/Download/data.db")], modes=[("Its tables", "sqlite3 {file} .tables"), ("Open it (.quit to leave)", "sqlite3 {file}")]),
]

OTHER_TOOLS = [
 ("Build things", [
  tool("Python", "python3", "python3", "Programs and quick calculations", modes=[("Open", "python3")]),
  tool("C and C++", "gcc", "build-essential gdb", "Compiler, make and a debugger", fields=[("file", "Program file (.c)", "/sdcard/Download/hello.c")], modes=[("Compile and run", "gcc -Wall -o /tmp/program {file} && /tmp/program")]),
  tool("Git", "git", "git", "Copies and tracks source code", fields=[("url", "Address of the project", "https://github.com/torvalds/linux")], modes=[("Copy it here", "git clone --depth 1 {url}")]),
  tool("Node.js", "node", "nodejs npm", "JavaScript outside the browser", modes=[("Open", "node")]),
 ]),
 ("Network", [t for g, l in KALI_TOOLS for t in l if t["name"] in ("Nmap", "DNS lookup", "Whois", "Netcat")]),
 ("Files", [t for g, l in KALI_TOOLS for t in l if t["name"] in ("ExifTool", "Binwalk")]),
]
TOOLS = KALI_TOOLS if KALI else OTHER_TOOLS
FIRST = ("Nmap", "Metasploit", "Wireshark", "Burp Suite", "John the Ripper", "Hydra", "sqlmap", "Aircrack-ng", "DNS lookup", "Whois", "Netcat", "Exploit database")   # what the start page of Kali has

class Menu:
    """Kali's own menu: its categories with their parts, the tools in them, and how each one is opened there. The icons are the tools' own."""
    def __init__(self):
        self.groups, self.tools, self.icons, self.zip = [], [], {}, None
        try:
            with open(SHARE + "menu.tsv", encoding="utf-8") as f:
                for w in (l.rstrip("\n").split("\t") for l in f if l[0] != "#"):
                    if w[0] == "@": self.groups.append(dict(key=w[1], name=w[2], icon=w[3], parts=[]))
                    elif w[0] == "=": self.groups[-1]["parts"].append(dict(key=w[1], name=w[2], icon=w[3]))
                    else: self.tools.append(dict(name=w[0], package=w[1], window=w[2] == "window", icon=w[3], groups=w[4].split(","), run=w[5]))
            self.zip = zipfile.ZipFile(SHARE + "icons.zip")
        except (OSError, IndexError, zipfile.BadZipFile): pass
    def within(self, key): return [t for t in self.tools if key in t["groups"]]
    def named(self, guide):
        """What a page of this file is in the menu. The page has the better name."""
        some = [t for t in self.tools if t["package"] == guide["package"].split()[0]]
        t = next((t for t in some if t["name"] == guide["program"]), some[0] if some else None)
        return dict(t or dict(window=guide["window"], icon="", groups=[], run=guide["modes"][0][1]), name=guide["name"], package=guide["package"])
    def image(self, name, letter, size=56):
        """An icon, sharp at every scale. A tool that has none gets its first letter."""
        if name not in self.icons and self.zip:
            try:
                self.icons[name] = GdkPixbuf.Pixbuf.new_from_bytes(GLib.Bytes.new(self.zip.read(name)), GdkPixbuf.Colorspace.RGB, True, 8, 112, 112, 448)   # bare pixels: reading a PNG starts one more process, and Android counts them
            except KeyError: self.icons[name] = None
        p = self.icons.get(name)
        if p is None:
            l = Gtk.Label(label=letter.upper(), halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER); l.get_style_context().add_class("badge"); l.set_size_request(size, size); return l
        i = Gtk.Image.new_from_gicon(p, Gtk.IconSize.DIALOG); i.set_pixel_size(size); return i
MENU = Menu()
PAGES = {t["package"].split()[0]: t for t in [t for _, l in KALI_TOOLS + OTHER_TOOLS for t in l] + MORE_TOOLS}
SETS = (("top10", "Top 10", "The ten best-known ones", "kali-tools-top10"), ("default", "Kali's standard tools", "What a new Kali PC comes with", "kali-linux-default"),
        ("large", "Kali's large set", "Many more, for every kind of work", "kali-linux-large"), ("everything", "Everything", "This takes hours", "kali-linux-everything"))

DESKTOP = {"python3-gi", "gir1.2-gtk-3.0", "gir1.2-wnck-3.0", "xfwm4", "xfce4-settings", "xfce4-session", "xfce4-terminal", "tigervnc-standalone-server", "dbus-x11", "thunar"}

# Parts of the PC-style desktop that change nothing in this layout.
USELESS = {n + ".desktop" for n in ("xfce4-session-logout", "panel-desktop-handler", "panel-preferences", "xfce-backdrop-settings", "xfce-session-settings", "xfce-wm-settings", "xfce-wmtweaks-settings",
                                    "xfce-workspaces-settings", "xfce-display-settings", "xfce4-run", "xfce4-appfinder", "xfce4-accessibility-settings", "xfce4-color-settings", "xfce-ui-settings")}

SHELL = shlex.quote(os.environ.get("SHELL") or "bash")

def smaller():
    """Everything is drawn at twice its size here, and the text setting made for this window comes on top. With both, most programs would be wider than the
    phone, and a window that does not fit cannot fill the screen. So their text goes back to its normal part."""
    return "%.2f" % min(1, 96 * 1024 / max(1, Gtk.Settings.get_default().get_property("gtk-xft-dpi")))

def fit(command):
    """Since 4.6 Wireshark's start page has a panel at its side, with links and advertising. With it the window is wider than the phone, so it is folded away."""
    if "wireshark" not in command or not os.path.isdir("/usr/libexec/wireshark"): return
    path = os.path.join(GLib.get_user_config_dir(), "wireshark", "recent_common"); text = ""
    try:
        if os.path.exists(path):
            with open(path, encoding="utf-8", errors="surrogateescape") as f: text = f.read()
        new = text
        for part in ("learn", "tips"):
            key = "gui.welcome_page.sidebar.%s_visible: " % part
            new = new.replace(key + "true", key + "false") if key in new else new + key + "false\n"
        if new != text:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8", errors="surrogateescape") as f: f.write(new)
    except OSError: pass   # then the window is too wide, but it works

def start(*command):
    """Starts something that has a life of its own. The thread is there for its end, or it would stay in the list of processes."""
    env = dict(os.environ) if command[0] == "xfce4-terminal" else dict(os.environ, GDK_DPI_SCALE=smaller())   # the terminal's text has its own size
    fit(" ".join(command))
    threading.Thread(target=subprocess.run, args=(command,), kwargs=dict(start_new_session=True, env=env), daemon=True).start()

def launch(a):
    fit(a.get_commandline() or "")
    c = Gdk.Display.get_default().get_app_launch_context(); c.setenv("GDK_DPI_SCALE", smaller()); a.launch([], c)

def terminal(command, title, show=None):
    """Runs a command in its own window, which stays open afterwards. show: what to print when the command itself is hard to read."""
    show = "printf '\\033[1;34m$ %%s\\033[0m\\n' %s" % shlex.quote(show or command)
    end = "printf '\\n\\033[1;34m%s\\033[0m\\n' 'Finished. You can type more commands here.'"
    start("xfce4-terminal", "--maximize", "--hide-menubar", "--hide-scrollbar", "--font", "JetBrains Mono 8", "--color-bg", "#000000", "--title", title, "-x", "bash", "-c",
          f"trap : INT; {show}; {command}; {end}; exec {SHELL} -l" if command else f"exec {SHELL} -l")

opened = {}
def open_tool(e, screen):
    """As Kali's menu does it: the tool says what it can do, and below that waits a prompt to use it, as often as you like. A window that is open already comes back."""
    title = e["name"]
    program = os.path.basename(e["run"].split()[0]).lower() if e["window"] else ""   # these choose their own titles, but the class of the window has the program's name
    program = {"burpsuite": "burp"}.get(program, program)
    for w in screen.get_windows():
        if w.get_window_type() != Wnck.WindowType.NORMAL or w.get_pid() == os.getpid(): continue
        if w.get_name() == title or program and program in (w.get_class_group_name() or "").lower(): w.activate(Gtk.get_current_event_time()); return
    if time.monotonic() - opened.get(title, -99) < (15 if program else 2): return   # its window is on the way
    opened[title] = time.monotonic()
    if program:
        def came(s, w):
            if program in (w.get_class_group_name() or "").lower(): opened.pop(title, None); s.disconnect(there)
        there = screen.connect("window-opened", came)
    if e["window"]: start("sh", "-c", e["run"]); return
    guide = PAGES.get(e["package"].split()[0]); tips = []
    for name, command in guide["modes"] if guide else ():
        for key, _, hint in guide["fields"]: command = command.replace("{" + key + "}", hint)
        if len(command) < 60 and command != e["run"]: tips.append((command, name))
    say = "printf '\\033[1;36m$ %%s\\033[0m\\n' %s; " % shlex.quote(e["run"])
    if tips: end = "printf '\\n\\033[1;33mFor example\\033[0m\\n'; printf '  \\033[1;32m%%s\\033[0m\\n    %%s\\n' %s; echo; " % " ".join(shlex.quote(x) for t in tips[:3] for x in t)
    else: end = "echo; "
    start("xfce4-terminal", "--maximize", "--hide-menubar", "--hide-scrollbar", "--font", "JetBrains Mono 8", "--color-bg", "#000000", "--dynamic-title-mode", "none", "--title", title, "-x", "bash", "-c", "trap : INT; " + say + "eval " + shlex.quote(e["run"]) + "; " + end + f"exec {SHELL} -i")

def app(*words):
    """Asks something of the Android app around this machine."""
    threading.Thread(target=subprocess.run, args=(["vm-app", *words],), kwargs=dict(stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True), daemon=True).start()

def field(e):
    """Touching a text field opens the keyboard, as everywhere on a phone."""
    e.connect("button-press-event", lambda *_: app("keyboard", "on")); return e

def label(text, *classes, wrap=True):
    l = Gtk.Label(label=text, xalign=0)
    if wrap: l.set_line_wrap(True); l.set_line_wrap_mode(Pango.WrapMode.WORD_CHAR); l.set_max_width_chars(10); l.set_hexpand(True)
    for c in classes: l.get_style_context().add_class(c)
    return l

def button(child, action, *classes):
    b = Gtk.Button(label=child) if isinstance(child, str) else Gtk.Button()
    if not isinstance(child, str): b.add(child)
    for c in classes: b.get_style_context().add_class(c)
    b.connect("clicked", lambda _: action())
    return b

def box(vertical=True, spacing=10, *children):
    b = Gtk.Box(orientation=Gtk.Orientation.VERTICAL if vertical else Gtk.Orientation.HORIZONTAL, spacing=spacing)
    for c in children: b.pack_start(c, False, False, 0)
    return b

class Page(Gtk.ScrolledWindow):
    """A page that follows the finger (follow), and glides instead of jumping with a mouse wheel."""
    def __init__(self):
        super().__init__(hscrollbar_policy=Gtk.PolicyType.NEVER)
        self.goal = None
        self.body = box(True, 12)
        self.body.get_style_context().add_class("page")
        self.add(self.body)
        self.get_child().set_focus_vadjustment(Gtk.Adjustment())   # otherwise it jumps to whatever has the focus
        self.connect("scroll-event", self.wheel)
        for s in ("value-changed", "changed"): self.get_vadjustment().connect(s, lambda *_: hasattr(self.get_toplevel(), "remark") and self.get_toplevel().remark())
    def wheel(self, _, e):
        way = {Gdk.ScrollDirection.UP: -1, Gdk.ScrollDirection.DOWN: 1}.get(e.direction)
        if way is None: return False
        a = self.get_vadjustment()
        moving = self.goal is not None
        self.goal = max(0, min(a.get_upper() - a.get_page_size(), (self.goal if moving else a.get_value()) + way * 45))
        if not moving: self.add_tick_callback(self.glide)
        return True
    def follow(self, pixels):
        """The finger moved: the page moves with it, by the same distance."""
        self.goal = None; a = self.get_vadjustment(); a.set_value(max(0, min(a.get_upper() - a.get_page_size(), a.get_value() - pixels)))
    def glide(self, *_):
        if self.goal is None: return False
        a = self.get_vadjustment(); left = self.goal - a.get_value()
        if abs(left) < 1: a.set_value(self.goal); self.goal = None; return False
        a.set_value(a.get_value() + left * 0.35)
        return True

class Shop:
    """All the tools there are for this machine, which of them it has, and what is being installed. vm-tools does the work, in threads that never hold up the screen."""
    LIST, STATUS, QUEUE = "/var/cache/vm-tools/list", "/var/lib/dpkg/status", "/var/cache/vm-tools/queue"

    def __init__(self, changed):
        self.changed, self.groups, self.limits, self.tools, self.mine, self.jobs, self.sizes, self.stamp = changed, {}, {}, {}, None, [], {}, None
        threading.Thread(target=self.load, daemon=True).start()

    def load(self):
        self.read(); self.look()   # what was there last time shows at once
        before = os.path.exists(self.LIST) and os.stat(self.LIST).st_mtime
        subprocess.run(["vm-tools", "refresh"], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if os.path.exists(self.LIST) and os.stat(self.LIST).st_mtime != before: self.read()
        GLib.idle_add(self.go_on)

    def read(self):
        groups, limits, tools = {}, {}, {}
        try:
            with open(self.LIST, encoding="utf-8", errors="replace") as f:
                for line in f:
                    w = line.rstrip("\n").split("\t")
                    if w[0][0] == "@": groups[w[0][1:]] = w[1]
                    elif w[0][0] == "!": limits[w[0][1:]] = w[1]
                    elif len(w) > 9:
                        t = dict(name=w[0], groups=w[1].split(","), limits=[x for x in w[2].split(",") if x], kind=w[3], run=w[0] + " -h" if w[4] == "=" else w[4], programs=w[5].split(), detail=w[6][:1].upper() + w[6][1:] if w[6].split(" ")[0].islower() else w[6], size=int(w[7] or 0), here=w[9] != "0")
                        guide = PAGES.get(w[0], {}); t["text"] = " ".join((w[0], w[5], w[6], guide.get("name", ""), guide.get("detail", ""), *(groups.get(g, "") for g in t["groups"]))).lower(); tools[w[0]] = t
        except (OSError, ValueError, IndexError): pass
        def use():
            self.groups, self.limits, self.tools = groups, limits, {n: t for n, t in tools.items() if t["here"] or KALI or n in (self.mine or ())}
            self.changed()
        GLib.idle_add(use)

    def look(self):
        """Which packages are installed. Quick to call: it only reads the list when it has changed."""
        try:
            stamp = os.stat(self.STATUS).st_mtime_ns
            if stamp == self.stamp: return
            with open(self.STATUS, encoding="utf-8", errors="replace") as f: mine = set(re.findall(r"^Package: (\S+)\nStatus: \S+ \S+ installed$", f.read(), re.M))
            self.stamp = stamp
            GLib.idle_add(lambda: (setattr(self, "mine", mine), self.changed()) and False)
        except OSError: pass

    def has(self, packages, program=None):
        if self.mine is None: return bool(program and shutil.which(program))
        return all(p in self.mine for p in packages.split())

    def in_group(self, key): return [t for t in self.tools.values() if key in t["groups"]]

    def size(self, words, then):
        """What it takes with everything it needs: (bytes to download, bytes on the phone), or None. apt has to think about it, so the answer comes later."""
        key = (tuple(words), self.stamp)
        if key in self.sizes: then(self.sizes[key]); return
        def ask():
            out = subprocess.run(["vm-tools", "size", *words], stdin=subprocess.DEVNULL, capture_output=True, text=True).stdout.split()
            self.sizes[key] = (int(out[0]), int(out[1])) if len(out) == 2 else None
            GLib.idle_add(lambda: then(self.sizes[key]) and False)
        threading.Thread(target=ask, daemon=True).start()

    # ---- One installation after another. They go on while other pages show, and the next start continues what was cut off. ----
    def get(self, title, *words):
        self.jobs = [j for j in self.jobs if j["words"] != words or j["state"] == "runs"]
        if not self.job(*words): self.jobs.append(dict(title=title, words=words, state="waits", percent=0, text="Waiting"))
        self.save(); self.next()
    def job(self, *words): return next((j for j in self.jobs if j["words"] == words), None)
    def now(self): return next((j for j in self.jobs if j["state"] == "runs"), None)
    def drop(self, j):
        if j["state"] == "runs":
            if self.may_stop(j): j["stopped"] = True; os.killpg(j["pid"], signal.SIGTERM)
        else: self.jobs.remove(j); self.save(); self.changed()
    def may_stop(self, j): return j["state"] == "runs" and "pid" in j and not re.match("Installing|Finishing|Removing", j["text"])   # half-installed programs would be left behind
    def save(self):
        try:
            with open(self.QUEUE, "w") as f: f.writelines("\t".join((j["title"], *j["words"])) + "\n" for j in self.jobs if j["state"] in ("runs", "waits"))
        except OSError: pass
    def go_on(self):
        try:
            with open(self.QUEUE) as f: left = [l.rstrip("\n").split("\t") for l in f if "\t" in l]
        except OSError: return
        for title, *words in left: self.get(title, *words)

    def next(self):
        j = next((j for j in self.jobs if j["state"] == "waits"), None)
        if j and not self.now(): j.update(state="runs", percent=0, text="Starting"); threading.Thread(target=self.work, args=(j,), daemon=True).start()
        self.changed()
    def work(self, j):
        last = ["failed", "It stopped unexpectedly. Try again."]
        with subprocess.Popen(["vm-tools", "--plain", *j["words"]], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, start_new_session=True) as p:
            j["pid"] = p.pid
            for line in p.stdout:
                last = line.rstrip("\n").split("\t", 1)
                if last[0].isdigit(): GLib.idle_add(self.told, j, int(last[0]), last[-1])
        self.look()
        GLib.idle_add(self.ended, j, last[0] == "100", last[-1])
    def told(self, j, percent, text):
        if j["state"] == "runs": j.update(percent=percent, text=text); self.changed()
    def ended(self, j, good, text):
        if j.get("stopped"): self.jobs.remove(j)
        else: j.update(state="done" if good else "failed", percent=100, text=text if good or text else "It stopped unexpectedly. Try again.")
        self.save(); self.next()

def free_(): s = os.statvfs("/"); return s.f_bavail * s.f_frsize

def bytes_(n): return "%.1f GB" % (n / 1e9) if n >= 999.5e6 else "%d MB" % round(n / 1e6) if n >= 999.5e3 else "%d kB" % max(1, round(n / 1e3))

class Rows(Gtk.Box):
    """A long list. Drawing hundreds of rows would take seconds, so each is made shortly before it scrolls into view."""
    def __init__(self, page, make):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.page, self.make, self.rest, self.busy = page, make, [], False
        for s in ("value-changed", "changed"): page.get_vadjustment().connect(s, self.more)
    def fill(self, items, none=""):
        for c in self.get_children(): c.destroy()
        self.rest = list(items)
        if none and not self.rest: l = label(none, "dim"); l.show(); self.pack_start(l, False, False, 0)
        self.some(12)
    def some(self, n):
        for t in self.rest[:n]: w = self.make(t); w.show_all(); self.pack_start(w, False, False, 0)
        del self.rest[:n]; self.busy = False
        return False
    def more(self, *_):
        a = self.page.get_vadjustment()
        if self.rest and not self.busy and self.get_visible() and a.get_upper() - a.get_value() < 2.5 * a.get_page_size(): self.busy = True; GLib.idle_add(self.some, 5)

class Home(Gtk.Window):
    def __init__(self):
        super().__init__(title="Home", decorated=False, skip_taskbar_hint=True, skip_pager_hint=True)
        self.set_role("vm-home"); self.get_style_context().add_class("home")
        self.connect("delete-event", lambda *_: True)
        self.screen_ = Wnck.Screen.get_default()
        self.screen_.connect("window-opened", self.opened)
        self.stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.NONE)   # two pages through each other are hard to read, and slow to draw
        self.asked = 0
        self.moved, self.drawing, self.followed, self.marked = 0, False, 0, None; self.mark = Gtk.Image(halign=Gtk.Align.START, valign=Gtk.Align.END); self.stack.connect("notify::transition-running", self.remark)
        self.pages = []   # what lies on top of the start page; Back takes one away
        self.shop = Shop(self.changed)
        self.bar = button(self.bar_content(), self.downloads); self.bar.set_no_show_all(True); self.bar.set_property("margin", 8)
        whole = box(True, 0); whole.pack_start(self.stack, True, True, 0); whole.pack_end(self.bar, False, False, 0); over = Gtk.Overlay(); over.add(whole); over.add_overlay(self.mark); over.set_overlay_pass_through(self.mark, True); self.add(over)
        self.front(); self.maximize(); self.show_all(); self.set_focus(None)
        self.showing("tools")
        os.path.exists(FIFO) and os.unlink(FIFO)
        os.mkfifo(FIFO, 0o600)
        self.pipe = os.open(FIFO, os.O_RDWR | os.O_NONBLOCK)
        GLib.io_add_watch(self.pipe, GLib.IO_IN, self.told)
        self.screen_.connect("active-window-changed", self.in_front); self.in_front()
        self.get_frame_clock().connect("after-paint", lambda _: self.drawing and self.drawn())
        GLib.timeout_add_seconds(5, self.tick)
        Gio.AppInfoMonitor.get().connect("changed", lambda _: self.fill_apps())

    # ---- What the app's own buttons ask for ----
    def told(self, *_):
        moved = 0
        for word in os.read(self.pipe, 65536).decode(errors="ignore").split():
            if word.startswith("scroll:"):
                try: moved += int(word[7:])
                except ValueError: pass
            if word == "home": self.go_home()
            elif word == "windows": self.windows()
            elif word == "close": self.close_front()
            elif word == "back": self.step_back()
        self.moved += moved
        if self.moved and not self.drawing: self.move()
        return True
    def move(self):
        moved, self.moved, self.drawing = self.moved, 0, True
        self.followed = (self.followed + moved) & 0xffffff
        self.stack.get_visible_child().follow(moved / 10 / self.get_scale_factor()); self.remark()
        GLib.timeout_add(100, self.drawn, self.followed)   # should nothing be drawn, because the window is covered
    def drawn(self, *way):
        """Goes on only when the screen has finished this picture. Otherwise more and more of them would wait there, and the page would lag behind the finger."""
        if self.drawing and way in ((), (self.followed,)):
            self.get_display().sync(); self.drawing = False
            if self.moved: self.move()
        return False
    def remark(self, *_):
        """The app moves the picture itself, at once, and needs to know how much of the finger's way each new picture already shows. Four squares
        in the lower left corner say so: a sign that they are there, the way followed, the room above and below, and the page's height. The app hides them."""
        page = self.stack.get_visible_child()
        if not page: return False
        k = self.get_scale_factor(); a = page.get_vadjustment(); room = lambda v: max(0, min(4095, int(v * k)))
        now = (0x4b4e31, self.followed, room(a.get_value()) << 12 | room(a.get_upper() - a.get_page_size() - a.get_value()), 0 if self.stack.get_transition_running() else page.get_allocated_height() * k)
        if now != self.marked:
            self.marked = now; row = b"".join(v.to_bytes(3, "big") * 4 for v in now)
            self.mark.set_from_pixbuf(GdkPixbuf.Pixbuf.new_from_bytes(GLib.Bytes.new(row * 4), GdkPixbuf.Colorspace.RGB, False, 8, 16, 4, 48))
        return False
    def in_front(self, *_):
        """Tells the app whether this window is in front: then it sends how far the finger moved instead of wheel steps."""
        w = self.screen_.get_active_window()
        if w is None or w.get_pid() == os.getpid(): open(FRONT, "w").close(); self.shop.look()   # something may have been installed in a terminal
        elif os.path.exists(FRONT): os.unlink(FRONT)

    def opened(self, _, w):
        if self.other(w): w.maximize()
    def other(self, w): return w.get_window_type() == Wnck.WindowType.NORMAL and w.get_pid() != os.getpid()
    def raise_(self): self.present_with_time(Gdk.X11.get_server_time(self.get_window()) if hasattr(Gdk, "X11") else Gdk.CURRENT_TIME)
    def go_home(self):
        if self.is_active():
            self.search.set_text("")
            while self.pages: self.drop()
            self.back()
        self.raise_()
    def close_front(self):
        w = self.screen_.get_active_window()
        if w and w.get_pid() != os.getpid(): w.close(Gtk.get_current_event_time())
        else: self.back()
    def step_back(self):
        """The phone's own Back: from a program to this window, from a page to the start, and from there out of the phone interface."""
        if not self.is_active(): self.raise_()
        elif self.stack.get_visible_child_name() != "front" or self.search.get_text(): self.search.set_text(""); self.back()
        else: app("leave")
    def back(self):
        """To the page before. On the start page: to its top, freshly drawn so that newly installed tools count."""
        front = self.stack.get_child_by_name("front")
        if self.pages: self.drop()
        else: front.goal = None; front.get_vadjustment().set_value(0)
        if not self.pages: self.fill_tools(); self.filter()
        self.stack.set_visible_child(self.pages[-1] if self.pages else front); self.set_focus(None); self.changed()

    # ---- Pages ----
    def put(self, name, page):
        """Shows a page on top of the others, or in place of the one on top when that has the same name."""
        page.name_ = name; again = self.pages and self.pages[-1].name_ == name
        if again: self.drop()
        page.show_all(); self.stack.add(page); self.pages.append(page); self.stack.set_visible_child(page); self.set_focus(None); self.changed()
    def drop(self):
        page = self.pages.pop(); page.live = []
        GLib.idle_add(lambda: page.destroy() and False)   # once the one below shows
    def header(self, title):
        l = label(title, "title", wrap=False); l.set_ellipsize(Pango.EllipsizeMode.END); h = box(False, 14, button("\u2190", self.back, "back")); h.pack_start(l, True, True, 0); return h

    def changed(self):
        """Something was installed, or has come further: brings what is showing up to date."""
        j = self.shop.now() or next((j for j in self.shop.jobs[::-1] if j["state"] == "failed" and not j.get("seen")), None)
        self.bar.set_visible(j is not None and not (self.pages and self.pages[-1].name_ == "downloads"))
        if j:
            waiting = sum(x["state"] == "waits" for x in self.shop.jobs)
            self.bar_name.set_text(j["title"] + (", then %d more" % waiting if waiting else "")); self.bar_text.set_text("%d%%" % j["percent"] if j["state"] == "runs" else "")
            self.bar_bad.set_visible(j["state"] == "failed"); self.bar_line.set_fraction(j["percent"] / 100)
            self.bar_line.set_visible(j["state"] == "runs")
        page = self.pages[-1] if self.pages else getattr(self, "front_", None)
        for f in list(getattr(page, "live", ())): f()
        return False
    def bar_content(self):
        self.bar_name, self.bar_text, self.bar_bad, self.bar_line = label("", "name", wrap=False), label("", "value", wrap=False), label("failed", "bad", wrap=False), Gtk.ProgressBar()
        self.bar_name.set_ellipsize(Pango.EllipsizeMode.END)
        top = box(False, 10); top.pack_start(self.bar_name, True, True, 0); top.pack_end(self.bar_text, False, False, 0); top.pack_end(self.bar_bad, False, False, 0)
        c = box(True, 8, top, self.bar_line); c.show_all(); return c

    def front(self):
        p = self.front_ = Page(); p.live = []; self.clock = label("", "clock", wrap=False); self.date = label("", "dim", wrap=False)
        self.last, self.facts = None, {}
        strip = box(False, 0); strip.get_style_context().add_class("strip"); 
        for n, key in enumerate(("processor", "memory", "address")):
            v = self.facts[key] = label("", "value", "hue%d" % (READ + n), wrap=False); 
            c = box(True, 2, v, label(key.capitalize(), "dim", wrap=False)); c.set_property("margin", 12); strip.pack_start(c, n < 2, True, 0)   # an address is long
        self.search = field(Gtk.Entry(placeholder_text="Search, or type a command")); self.search.connect("changed", lambda _: self.filter()); self.search.connect("activate", self.entered)
        self.tabs = {}
        for key, text in (("tools", "Tools"), ("apps", "Apps")):
            t = Gtk.ToggleButton(label=text); t.get_style_context().add_class("tab"); t.get_style_context().add_class("hue%d" % (TOOL if key == "tools" else APPS)); t.connect("clicked", lambda _, k=key: self.showing(k)); self.tabs[key] = t
        quick = box(False, 10, button("Terminal", lambda: terminal("", "Terminal"), "tab", "hue%d" % START), button("Files", lambda: start("thunar", "/sdcard" if os.path.isdir("/sdcard") else "/root"), "tab", "hue%d" % (START + 1)),
                    button("Update", lambda: terminal("vm-setup", "Update"), "tab", "hue%d" % (START + 2))); quick.set_homogeneous(True); both = box(False, 10, *self.tabs.values()); both.set_homogeneous(True); [b.set_child_packing(c, True, True, 0, Gtk.PackType.START) for b in (quick, both) for c in b.get_children()]
        self.tools_, self.apps_ = box(True, 8), Gtk.FlowBox(max_children_per_line=4, min_children_per_line=4, homogeneous=True, selection_mode=Gtk.SelectionMode.NONE, row_spacing=6)
        self.found = Rows(p, lambda t: self.row(t, p)); self.found.set_no_show_all(True); self.wait = 0; self.hits = box(True, 4); self.hits.set_no_show_all(True); self.hits.show()
        for c in (self.clock, self.date, strip, self.search, quick, both, self.tools_, self.hits, self.found, self.apps_): p.body.pack_start(c, False, False, 0)
        self.fill_tools(); self.fill_apps(); self.tick()
        self.stack.add_named(p, "front")

    def tick(self):
        self.shop.look()
        n = datetime.datetime.now(); self.clock.set_text(n.strftime("%H:%M")); self.date.set_text(n.strftime("%A, %d %B") + ", " + OS.get("NAME", "Linux").replace(" GNU/Linux", " Linux"))
        try:
            with open("/proc/stat") as f: t = [int(x) for x in f.readline().split()[1:9]]
            if self.last:
                d = [x - y for x, y in zip(t, self.last)]
                if sum(d) > 0: self.facts["processor"].set_text("%d%%" % round(100 * (sum(d) - d[3] - d[4]) / sum(d)))
            else: self.facts["processor"].set_text("0%")
            self.last = t
            with open("/proc/meminfo") as f: m = {l.split(":")[0]: int(l.split()[1]) // 1024 for l in f}
            used = m["MemTotal"] - m["MemAvailable"]; self.facts["memory"].set_text("%d MB" % used if used < 1000 else "%.1f GB" % (used / 1024))
        except (OSError, ValueError, IndexError, KeyError): pass
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:   # nothing is sent; it only shows which address would be used
            try: s.connect(("192.0.2.1", 9)); a = s.getsockname()[0]
            except OSError: a = "offline"
            if a != "198.18.0.1": self.facts["address"].set_text(a); self.asked = 0
            elif time.monotonic() - self.asked > 60: self.asked = time.monotonic(); threading.Thread(target=self.outside, daemon=True).start()   # a program takes long enough to be felt while scrolling
        return True
    def outside(self):
        """The phone's address in its network. Under the firewall, programs only see the address of the tunnel it uses."""
        try: cards = subprocess.run(["ip", "-4", "-o", "addr"], capture_output=True, text=True, timeout=5).stdout
        except (OSError, subprocess.SubprocessError): cards = ""
        found = [m[1] for m in re.finditer(r"inet ([\d.]+)", cards) if not m[1].startswith(("127.", "198.18."))]
        GLib.idle_add(self.facts["address"].set_text, found[0] if found else "firewall")

    def fill_tools(self):
        for c in self.tools_.get_children(): c.destroy()
        self.front_.live = []
        every = label("", "dim"); self.every = self.card("\u2630", "All tools", every, self.catalogue)
        self.front_.live.append(lambda: every.set_text(self.counts(self.shop.tools.values()) if self.shop.tools else "Making the list..."))
        add = lambda w: self.tools_.pack_start(w, False, False, 0)
        def head(text, n): h = label(text, "head", "hue%d" % (TOOL + n % 5)); h.set_margin_top(10); add(h)
        if KALI and MENU.groups:
            guides = {t["name"]: t for _, l in KALI_TOOLS for t in l}
            head("Most used", 0); [add(r) for r in self.grid([MENU.named(guides[n]) for n in FIRST], self.front_)]
            head("Kali's menu", 2); [add(r) for r in self.grid(MENU.groups, self.front_)]
        else:
            for n, (group, tools) in enumerate(TOOLS): head(group, n); [add(r) for r in self.grid([MENU.named(t) for t in tools], self.front_)]
        add(label("Tap to open. Grey names are not installed yet: tap to get them. Hold an icon for ready-made commands, details and removal.", "dim")); add(self.every)
        self.tools_.show_all(); self.changed()

    # ---- Icons ----
    def grid(self, items, page, wide=4):
        """Rows of icons, each made when it is asked for."""
        for n in range(0, len(items), wide):
            r = Gtk.Box(homogeneous=True, spacing=2)
            for e in items[n:n + wide]: r.pack_start(self.icon(e, page), True, True, 0)
            for _ in range(wide - len(items[n:n + wide])): r.pack_start(Gtk.Box(), True, True, 0)
            yield r
    def icon(self, e, page):
        n = Gtk.Label(label={"Reconnaissance": "Recon", "Services and Other Tools": "Services"}.get(e["name"], e["name"]), wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, justify=Gtk.Justification.CENTER, lines=2, ellipsize=Pango.EllipsizeMode.END, max_width_chars=9, valign=Gtk.Align.START)
        c = box(True, 6, MENU.image(e["icon"], e["name"][0]), n); group = "parts" in e
        b = button(c, lambda: self.menu_page(e) if group else self.touch(e), "app"); b.set_valign(Gtk.Align.START)
        if group: n.get_style_context().add_class("on"); return b
        b.connect("button-press-event", lambda _, v: v.button == 3 and (self.about(e), True)[1])
        def show():
            j = self.shop.job("get", *e["package"].split()); has = self.shop.has(e["package"], e["run"].split()[0]); s = n.get_style_context()
            n.set_text(("%d%% " % j["percent"] if j and j["state"] == "runs" else "") + e["name"]); s.add_class("on" if has else "off"); s.remove_class("off" if has else "on")
        page.live.append(show); show(); b.connect("destroy", lambda _: show in page.live and page.live.remove(show))
        return b
    def touch(self, e):
        if self.shop.has(e["package"], e["run"].split()[0]): app("keyboard", "off"); open_tool(e, self.screen_)
        else: self.about(e)
    def about(self, e):
        package = e["package"].split()[0]; t = self.shop.tools.get(package)
        self.tool(PAGES.get(package) or (self.page_of(t) if t else tool(e["name"], e["run"].split()[0], e["package"], "Part of Kali's menu", modes=[("Open", e["run"])], window=e["window"])))
    def menu_page(self, g):
        """One category of Kali's menu, with its parts below each other. What is installed comes first."""
        p = Page(); p.live = []; mine = Gtk.ToggleButton(label="Installed"); mine.get_style_context().add_class("tab"); mine.set_valign(Gtk.Align.CENTER)
        def make(x):
            if isinstance(x, str): l = label(x, "head", "hue2"); l.set_margin_top(12); return l
            return next(self.grid(x, p))
        rows = Rows(p, make)
        def fill(*_):
            out = []
            for part in [g] + g["parts"]:
                has = lambda e: self.shop.has(e["package"], e["run"].split()[0])
                l = sorted((e for e in MENU.within(part["key"]) if not mine.get_active() or has(e)), key=lambda e: (not has(e), e["name"].lower()))
                if l and part is not g: out.append(part["name"])
                out += [l[n:n + 4] for n in range(0, len(l), 4)]
            rows.fill(out, "Nothing here is installed yet.")
        mine.connect("toggled", fill); h = self.header(g["name"]); h.pack_end(mine, False, False, 0)
        p.body.pack_start(h, False, False, 0); p.body.pack_start(rows, False, False, 0); fill(); self.put("menu", p)

    def card(self, letters, name, detail, action, state=None, hue=0):
        if isinstance(letters, str): badge = Gtk.Label(label=letters, valign=Gtk.Align.CENTER); badge.get_style_context().add_class("badge")
        else: badge = letters
        row = box(False, 14, badge); row.pack_start(box(True, 2, label(name, "name"), detail), True, True, 0)
        if state: row.pack_end(state, False, False, 4)
        b = button(row, action, "hue%d" % (TOOL + hue % 5))
        if state: state.connect("notify::label", lambda *_: (b.get_style_context().add_class if state.get_text() == "Get" else b.get_style_context().remove_class)("new")); state.notify("label")
        return b
    def state(self, packages, page, otherwise, program=None):
        """The word at the end of a row. It follows what is installed, and how far an installation is."""
        l = Gtk.Label(valign=Gtk.Align.CENTER); l.get_style_context().add_class("state")
        def show():
            j = self.shop.job("get", *packages.split()); has = self.shop.has(packages, program)
            l.set_text("%d%%" % j["percent"] if j and j["state"] == "runs" else "next" if j and j["state"] == "waits" else "" if has and otherwise == "Get" else "\u2713" if has else otherwise)
        page.live.append(show); show()
        l.connect("destroy", lambda _: show in page.live and page.live.remove(show))
        return l
    def row(self, t, page):
        guide = PAGES.get(t["name"]); name = (guide or t)["name"]
        own = next((e["icon"] for e in MENU.tools if e["package"] == t["name"] and e["icon"]), None)
        return self.card(MENU.image(own, name[0], 46) if own else name[0].upper(), name, label((guide or t)["detail"], "dim"), lambda: self.tool(guide or self.page_of(t)), self.state(t["name"], page, bytes_(t["size"]) + "+" if t["here"] else "not here"))   # and what it needs
    def counts(self, tools):
        n = len(tools); mine = sum(self.shop.has(t["name"]) for t in tools) if self.shop.mine is not None else 0
        return "%d %s" % (n, "tool" if n == 1 else "tools") + (", %d installed" % mine if mine else "")

    def fill_apps(self):
        for c in self.apps_.get_children(): c.destroy()
        # Kali's menu also lists every terminal program, which the Tools page does better.
        for a in sorted((a for a in Gio.AppInfo.get_all() if a.should_show() and a.get_id() not in USELESS and "kali-menu/exec-in-shell" not in (a.get_commandline() or "")), key=lambda a: a.get_name().lower()):
            n = Gtk.Label(label=a.get_name(), wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, justify=Gtk.Justification.CENTER, lines=2, ellipsize=Pango.EllipsizeMode.END, max_width_chars=9)
            i = Gtk.Image.new_from_gicon(a.get_icon() or Gio.ThemedIcon.new("application-x-executable"), Gtk.IconSize.DIALOG); i.set_pixel_size(52)
            c = Gtk.FlowBoxChild(); c.name_ = a.get_name().lower(); c.add(button(box(True, 6, i, n), lambda a=a: launch(a), "app")); self.apps_.add(c)
        self.apps_.show_all()

    def showing(self, key):
        if getattr(self, "busy", False): return
        self.busy = True; self.key = key
        for k, t in self.tabs.items(): t.set_active(k == key)
        self.busy = False; self.filter()

    def filter(self):
        q = self.search.get_text().strip().lower()
        some = False
        for c in self.hits.get_children(): c.destroy()
        names = set(); found = []
        for e in ([MENU.named(t) for _, l in TOOLS for t in l] + (MENU.tools if KALI else [])) if q else ():
            guide = PAGES.get(e["package"].split()[0], {}); text = " ".join((e["name"], e["package"], guide.get("name", ""), guide.get("detail", ""), guide.get("program", ""))).lower()
            k = (e["package"].split()[0], e["run"])
            if q in text and k not in names: names.add(k); found.append(e)
        found = sorted(found, key=lambda e: not e["name"].lower().startswith(q))[:12]; some = bool(found)
        for r in self.grid(found, self.front_): self.hits.pack_start(r, False, False, 0); r.show_all()
        for c in self.apps_.get_children(): c.set_visible(q in c.name_); some = some or q in c.name_
        self.tools_.set_visible(not q and self.key == "tools"); self.apps_.set_visible(bool(q) or self.key == "apps")
        self.found.set_visible(bool(q))
        if self.wait: GLib.source_remove(self.wait)
        self.wait = GLib.timeout_add(150, self.find, q, self.found, {e["package"].split()[0] for e in found}, "" if some else "No tool like this. Enter runs it as a command.")   # not at every letter
    def find(self, q, rows, but=(), none="Nothing found."):
        """Everything that has all the words, best first: the name itself, names that begin with it, names that contain it, and then the rest."""
        self.wait = 0; words = q.split()
        def rank(t): n = t["name"]; return (n != q, not n.startswith(q), q not in n, n)
        rows.fill(sorted((t for t in self.shop.tools.values() if t["name"] not in but and all(w in t["text"] for w in words)), key=rank) if q else (), none if q else "")
        return False

    def entered(self, _):
        q = self.search.get_text().strip()
        if q: self.search.set_text(""); terminal(q, q.split()[0])

    # ---- The catalogue ----
    def catalogue(self):
        p = Page(); p.live = []; add = lambda *w: [p.body.pack_start(x, False, False, 0) for x in w]
        entry = Gtk.Entry(placeholder_text="Search all tools"); mine = Gtk.ToggleButton(label="Installed"); mine.get_style_context().add_class("tab")
        rows = Rows(p, lambda t: self.row(t, p)); rows.set_no_show_all(True); groups = box(True, 10)
        def show(*_):
            q = entry.get_text().strip().lower(); mine_ = mine.get_active(); groups.set_visible(not q and not mine_); rows.set_visible(bool(q) or mine_)
            if self.wait: GLib.source_remove(self.wait); self.wait = 0
            if mine_: rows.fill(sorted((t for t in self.shop.tools.values() if self.shop.has(t["name"]) and all(w in t["text"] for w in q.split())), key=lambda t: t["name"]), "Nothing found." if q else "No tool is installed yet.")
            elif q: self.wait = GLib.timeout_add(150, self.find, q, rows)
            else: rows.fill(())
        entry.connect("changed", show); mine.connect("toggled", show)
        line = box(False, 10); line.pack_start(entry, True, True, 0); line.pack_end(mine, False, False, 0)
        add(self.header("All tools"), line, groups, rows)
        def group(key, title, n_):
            n = label("", "dim"); p.live.append(lambda: n.set_text(self.counts(self.shop.in_group(key))))
            return self.card(title[0], title, n, lambda: self.group(key), hue=n_)
        if KALI: groups.pack_start(self.card("+", "Many at once", label("Kali's own sets of tools", "dim"), self.sets), False, False, 0)
        all_ = [g for g in self.shop.groups.items() if self.shop.in_group(g[0])]
        for n, (key, title) in enumerate(all_):   # the shade moves slowly from the first to the last
            groups.pack_start(group(key, title, n * 5 // len(all_)), False, False, 0)
        self.put("catalogue", p); show()

    def group(self, key):
        p = Page(); p.live = []; tools = self.shop.in_group(key); n = label("", "dim"); p.live.append(lambda: n.set_text(self.counts(tools))); title = self.shop.groups[key]
        rows = Rows(p, lambda t: self.row(t, p)); mine = Gtk.ToggleButton(label="Installed"); mine.get_style_context().add_class("tab")
        mine.connect("toggled", lambda _: rows.fill((t for t in tools if not mine.get_active() or self.shop.has(t["name"])), "Nothing in this group is installed yet."))
        line = box(False, 10); line.pack_start(n, True, True, 0); line.pack_end(mine, False, False, 0)
        for c in (self.header(title), line, self.get_button(p, "Get the whole group", "Everything in this group is installed.", title, "get", "--group", key), rows): p.body.pack_start(c, False, False, 0)
        rows.fill(tools); self.put("group", p)

    def sets(self):
        p = Page(); p.live = []; add = lambda *w: [p.body.pack_start(x, False, False, 0) for x in w]
        add(self.header("Many at once"), label("Kali's own sets. An interrupted one continues where it was. Use Wi-Fi, and keep the phone charging for the big ones."))
        for key, name, detail, package in SETS:
            c = box(True, 8, box(True, 2, label(name, "name"), label(detail, "dim")), self.get_button(p, "Get it", "Installed.", name, "set", key, size=(package,), has=package)); c.set_margin_top(16); add(c)
        self.put("sets", p)

    def get_button(self, page, text, done, title, *words, size=None, has=None):
        """The button that installs something and says how big it is. While it works, the progress takes its place."""
        go = button(text, lambda: self.shop.get(title, *words), "go"); note, few, bad, line, step = label("Looking up how big it is...", "dim"), label("There is not enough free storage for it.", "warn"), label("", "bad"), Gtk.ProgressBar(), label("", "dim"); stop = button("Stop", lambda: self.shop.drop(self.shop.job(*words)))
        whole = box(True, 10, go, note, few, bad, line, step, stop); whole.known = None; whole.fits = True
        for c in whole.get_children(): c.set_no_show_all(True); c.show_all()
        def sized(s):
            if whole.known != "gone":
                whole.known = s or ()
                note.set_text("Try to get it to see how big it is." if s is None else "")
                if s: go.set_label(text + ", " + bytes_(s[0])); note.set_text("Takes %s on the phone, with everything it needs." % bytes_(s[1])); whole.fits = s[0] + s[1] + 3e8 < free_()
                go.set_sensitive(whole.fits); show()
        def show():
            j = self.shop.job(*words); state = j["state"] if j else ""; busy = state in ("runs", "waits"); there = self.shop.has(has) if has else whole.known == (0, 0)
            go.set_visible(not busy and not there); note.set_visible(not busy and not there and bool(note.get_text()) or there and not busy)
            if there: note.set_text(done)
            few.set_visible(go.get_visible() and not whole.fits)
            bad.set_visible(state == "failed" or state == "done" and "failed" in j["text"]); line.set_visible(busy); step.set_visible(busy); stop.set_visible(state == "waits" or bool(j) and self.shop.may_stop(j)); stop.set_label("Stop" if state == "runs" else "Cancel")
            if j: bad.set_text(j["text"]); line.set_fraction(j["percent"] / 100); step.set_text("%d%%  %s" % (j["percent"], j["text"]) if state == "runs" else "Waiting for the one before it"); j["seen"] = state == "failed"
        page.live.append(show); whole.connect("destroy", lambda _: setattr(whole, "known", "gone")); show()
        self.shop.size(size or words[1:], sized)
        return whole

    def downloads(self):
        p = Page(); p.live = []; rows = box(True, 14); shown = [None]
        def show():
            now = [(j["title"], j["state"]) for j in self.shop.jobs]
            if now == shown[0]: return
            shown[0] = now
            for c in rows.get_children(): c.destroy()
            p.live = [show]
            if not now: l = label("Nothing is being installed.", "dim"); l.show(); rows.pack_start(l, False, False, 0)
            for j in self.shop.jobs:
                text, line, away = label("", "bad" if j["state"] == "failed" else "dim"), Gtk.ProgressBar(), button("Stop" if j["state"] == "runs" else "Remove from this list", lambda j=j: self.shop.drop(j))
                c = box(True, 6, label(j["title"], "name"), text)
                if j["state"] == "runs": c.pack_start(line, False, False, 0)
                def follow(j=j, text=text, line=line, away=away):
                    text.set_text("%d%%  %s" % (j["percent"], j["text"]) if j["state"] == "runs" else j["text"]); line.set_fraction(j["percent"] / 100); j["seen"] = j["state"] == "failed"
                    away.set_visible(j["state"] in ("waits", "failed") or self.shop.may_stop(j))
                if j["state"] == "failed": c.pack_start(button("Try again", lambda j=j: self.shop.get(j["title"], *j["words"])), False, False, 0)
                c.pack_start(away, False, False, 0); rows.pack_start(c, False, False, 0); c.show_all(); p.live.append(follow); follow()
        p.live.append(show); show()
        for c in (self.header("Installing"), rows): p.body.pack_start(c, False, False, 0)
        rows.show_all(); rows.set_no_show_all(True); self.put("downloads", p)

    def page_of(self, t):
        """A page for a tool that has no hand-made one."""
        modes = [] if t["kind"] == "files" else [("Open" if t["kind"] == "window" else "Open a terminal with its help", t["run"])]
        return tool(t["name"], (t["run"].split() or [t["name"]])[0], t["name"], t["detail"], modes=modes, window=t["kind"] == "window")

    def tool(self, t):
        package = t["package"].split()[0]; known = self.shop.tools.get(package); limits = [self.shop.limits[l] for l in known["limits"] if l in self.shop.limits] if known else []
        p = Page(); p.live = []; add = lambda *w: [p.body.pack_start(x, False, False, 0) for x in w]
        add(self.header(t["name"]), label(t["detail"].rstrip(".") + "."))
        if known: add(label("In: " + ", ".join(self.shop.groups.get(g, g) for g in known["groups"]), "dim"))
        for l in dict.fromkeys(limits or [t["note"]]):
            if l: add(label(l, "warn"))
        there = self.shop.has(t["package"], t["program"]); was = there; security = known["groups"] != ["base"] if known else any(t in l for _, l in KALI_TOOLS)
        def follow():
            if self.shop.has(t["package"], t["program"]) != was: GLib.idle_add(lambda: self.pages and self.pages[-1] is p and self.tool(t) and False)   # just installed or removed
        p.live.append(follow)
        if not there:
            if known and not known["here"]: add(label("There is no version of it for this phone's processor.", "warn"))
            else: add(self.get_button(p, "Get it", "Installed.", t["name"], "get", *t["package"].split()))
            if known and known["programs"]: add(label("Programs in it", "head"), label(", ".join(known["programs"][:60]), "dim"))
            if security: add(label(RULE, "dim"))
            return self.put("tool", p)
        mine = MENU.named(t) if any(e["package"] == package for e in MENU.tools) else None
        if mine: add(button("Open" if mine["window"] else "Open in a terminal", lambda: self.touch(mine), "go"))
        if t["modes"] and not (mine and len(t["modes"]) == 1 and not t["fields"]): self.form(t, add)
        elif mine: pass
        else: add(label("It has no program to start. Its files are for other tools.", "dim"), button("Show its files", lambda: terminal("vm-tools open " + package, t["name"]), "go"))
        if security: add(label(RULE, "dim"))
        self.extras(t, p, package)
        self.put("tool", p)

    def extras(self, t, page, package):
        """All programs of an installed package, and the way to get rid of it."""
        some = box(True, 10); page.body.pack_start(some, False, False, 0)
        def show(names, gone):
            if page not in self.pages: return False
            if len(names) > 1:
                chips = Gtk.FlowBox(selection_mode=Gtk.SelectionMode.NONE, min_children_per_line=2, max_children_per_line=6, row_spacing=6, column_spacing=6); chips.get_style_context().add_class("chips")
                for n in names[:90]: b = button(n, lambda n=n: terminal(n + " --help", n), "chip"); b.get_child().set_ellipsize(Pango.EllipsizeMode.END); chips.add(b)
                some.pack_start(label("Programs in it, each opens its help", "head"), False, False, 0); some.pack_start(chips, False, False, 0)
            also = [n for n in gone if n != package and n in self.shop.tools]; sure = [False]
            def remove():
                if not sure[0]: sure[0] = True; b.set_label("Tap again to remove it"); return
                self.shop.get(t["name"], "remove", package)
            b = button("Remove it", remove)
            if package in gone and not DESKTOP & set(gone):   # never what this screen itself needs
                some.pack_start(b, False, False, 0)
                if also: some.pack_start(label("These need it and would go too: " + ", ".join(also) + ".", "dim"), False, False, 0)
            some.show_all()
            return False
        def ask():
            def lines(pattern, *command): return re.findall(pattern, subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True, text=True).stdout, re.M)
            names = sorted(set(lines(r"^/(?:usr/)?(?:s?bin|games)/([^/\n]+)$", "dpkg-query", "-L", package)))
            GLib.idle_add(show, names, lines(r"^Remv (\S+)", "apt-get", "-s", "remove", package) if package in self.shop.tools else [])
        threading.Thread(target=ask, daemon=True).start()

    def form(self, t, add):
        values, modes = {}, Gtk.ComboBoxText()
        command = field(Gtk.Entry()); command.get_style_context().add_class("command")
        def build(*_):
            text = t["modes"][max(0, modes.get_active())][1]
            for key, e in values.items(): text = text.replace("{" + key + "}", shlex.quote(e.get_text().strip()) if e.get_text().strip() else "")
            command.set_text(text); go.set_sensitive(all(e.get_text().strip() or "{" + k + "}" not in t["modes"][max(0, modes.get_active())][1] for k, e in values.items()))
        go = button("Start" if len(t["modes"]) > 1 else t["modes"][0][0], lambda: (app("keyboard", "off"), start("sh", "-c", command.get_text()) if t["window"] else terminal(command.get_text(), t["name"])), "go")
        for key, name, hint in t["fields"]:
            e = field(Gtk.Entry(placeholder_text="for example " + hint)); e.connect("changed", build); values[key] = e; add(label(name, "head"), e)
        for name, _ in t["modes"]: modes.append_text(name)
        modes.set_active(0); modes.connect("changed", build)
        if len(t["modes"]) > 1: add(label("What to do", "head"), modes)
        add(label("Command, which you can change", "head"), command, go)
        build()

    def windows(self):
        self.screen_.force_update(); p = Page(); p.body.pack_start(self.header("Open windows"), False, False, 0)
        found = [w for w in self.screen_.get_windows_stacked() if self.other(w)][::-1]
        if not found: p.body.pack_start(label("Nothing is open.", "dim"), False, False, 0)
        for w in found:
            i = Gtk.Image.new_from_pixbuf(w.get_icon()); row = box(False, 14, i); row.pack_start(label(w.get_name()), True, True, 0)
            line = box(False, 8); line.pack_start(button(row, lambda w=w: w.activate(Gtk.get_current_event_time())), True, True, 0)
            line.pack_end(button("\u2715", lambda w=w: (w.close(Gtk.get_current_event_time()), GLib.timeout_add(500, lambda: self.windows() and False))), False, False, 0)
            p.body.pack_start(line, False, False, 0)
        self.put("windows", p); self.raise_()

if __name__ == "__main__":
    ctypes.CDLL(None).prctl(15, b"vm-home", 0, 0, 0)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    os.chdir(os.path.expanduser("~"))
    style = Gtk.CssProvider(); style.load_from_data(re.sub(r"font-size: (\d+)px", lambda m: "font-size: %dpx" % round(int(m[1]) * SCALE), CSS).encode())
    Gtk.StyleContext.add_provider_for_screen(Gdk.Screen.get_default(), style, 800)
    Gtk.Settings.get_default().set_property("gtk-application-prefer-dark-theme", True)
    Home(); Gtk.main()
