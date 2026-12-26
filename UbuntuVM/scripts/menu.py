#!/usr/bin/python3
"""Makes the tools menu of the phone layout out of Kali's own: assets/menu.tsv (categories, and how each tool is opened) and assets/icons.zip.
usage: menu.py UNPACKED-KALI-MENU-PACKAGE FOLDER-WITH-MORE-SVG CHROME ASSETS
The first is the unpacked binary package (.deb) that is built from the source in third-party. Its links between icons are read from that source, as Windows does not unpack them.
The package comes from https://http.kali.org/kali/pool/main/k/kali-menu/ (GPL-3). A browser without a window draws the vector files, as they are too slow to draw on a phone."""
import base64, glob, html, os, re, shlex, subprocess, sys, tarfile, tempfile, zlib, xml.etree.ElementTree as X, zipfile
root, more, chrome, assets = sys.argv[1:]
SIZE = 112
share = os.path.join(root, "usr/share"); hic = os.path.join(share, "icons/hicolor/scalable")
def pixels(png):
    """The bare pixels of a PNG with 8 bits each of red, green, blue and opacity, which is what the browser makes."""
    at, data = 8, b""
    while at < len(png):
        n = int.from_bytes(png[at:at + 4], "big"); kind, part = png[at + 4:at + 8], png[at + 8:at + 8 + n]; at += n + 12
        if kind == b"IHDR": assert part == SIZE.to_bytes(4, "big") * 2 + b"\x08\x06\0\0\0"
        if kind == b"IDAT": data += part
    data = zlib.decompress(data); row = SIZE * 4; out, up = bytearray(), bytearray(row)
    for y in range(SIZE):
        way, l = data[y * (row + 1)], bytearray(data[y * (row + 1) + 1:(y + 1) * (row + 1)])
        for x in range(row):
            a, b, c = l[x - 4] if x > 3 else 0, up[x], up[x - 4] if x > 3 else 0; p = a + b - c
            l[x] = (l[x] + (0, a, b, (a + b) // 2, min((a, b, c), key=lambda v: abs(p - v)))[way]) & 255
        out += l; up = l
    return bytes(out)
def desktop(f): return dict(re.findall(r"^([\w-]+)=(.*)$", open(f, encoding="utf8").read(), re.M))
svg = {os.path.basename(f)[:-4]: f for d in (hic + "/apps", hic + "/categories", more) for f in glob.glob(d + "/*.svg")}
with tarfile.open(glob.glob(os.path.join(os.path.dirname(os.path.abspath(more)), "kali-menu_*.tar.xz"))[0]) as t:
    links = {os.path.basename(m.name)[:-4]: os.path.basename(m.linkname)[:-4] for m in t if m.issym() and m.name.endswith(".svg")}
def real(k):
    while k in links and k not in svg: k = links[k]
    return k
SKIP = {"kali-kali-offsec-links", "kali-usual-applications"}
# These commands do more than show a tool, or need something that a phone does not have.
OPEN = {"metasploit-framework": "msfconsole", "wireshark": "wireshark", "armitage": "armitage", "havoc": "havoc -h", "impacket-scripts": "ls /usr/bin/impacket-*",
        "passing-the-hash": "ls /usr/bin/pth-*", "readpe": "readpe --help", "john": "john -h; echo; echo 'More programs of john:'; (cd /usr/sbin; ls -C *2john 2>/dev/null; cd /usr/bin; ls -C *2john 2>/dev/null)", "hydra": "hydra -h"}
# Tools that Kali's menu lacks, and those of the other systems.
MORE = [("dig", "bind9-dnsutils", "", "tool-dig", "kali-network-information-dns", "dig -h"), ("whois", "whois", "", "tool-whois", "kali-network-information", "whois --help"),
        ("exiftool", "libimage-exiftool-perl", "", "tool-exiftool", "kali-digital-forensics", "echo ExifTool $(exiftool -ver)"), ("python3", "python3", "", "tool-python3", "", "python3"),
        ("gcc", "build-essential", "", "tool-gcc", "", "gcc --version"), ("git", "git", "", "tool-git", "", "git --help"), ("node", "nodejs", "", "tool-node", "", "node")]
# Where Kali's menu names another package than the one the program is in, and a program by the name of its package.
MOVED = {"impacket-mssqlclient": "impacket-scripts", "impacket-psexec": "impacket-scripts", "impacket-smbexec": "impacket-scripts", "impacket-smbserver": "impacket-scripts", "photorec": "photorec", "stunnel4": "stunnel4"}
RENAMED = {"shell-gpt": "sgpt --help"}
lines, used = [], set()
def walk(m, depth):
    for s in m.findall("Menu"):
        d = desktop(os.path.join(share, "desktop-directories", s.findtext("Directory"))); key = s.findtext("Directory")[:-10]
        if key in SKIP: continue
        icon = d.get("Icon", ""); icon = icon if icon in svg else key if key in svg else ""
        used.add(icon); lines.append("\t".join(("@" if depth == 0 else "=", key, re.sub(r"^(•|\d+ -)\s*", "", d["Name"]), icon))); walk(s, depth + 1)
menu = X.parse(os.path.join(root, "etc/xdg/menus/applications-merged/kali-applications.menu")).getroot()
walk(menu, 0)
keys = {l.split("\t")[1] for l in lines}; seen = set()
for f in sorted(glob.glob(share + "/kali-menu/applications/*.desktop"), key=lambda f: desktop(f)["Name"].lower()):
    d = desktop(f); cats = [c for c in d.get("Categories", "").split(";") if c in keys]; package = d.get("X-Kali-Package", "")
    if not cats or not package or "x-www-browser" in d["Exec"] or "install-packages" in d["Exec"] or package == "kali-menu": continue
    m = re.match(r'/usr/share/kali-menu/exec-in-shell "(.*)"$', d["Exec"]); command = m[1] if m else d["Exec"]
    kind = "" if m else "window"; script = re.search(r"helper-scripts/([\w-]+)\.sh", command)
    if script: command = OPEN[script[1]]
    if d["Name"] == "sqlmap": command = "sqlmap -h"
    command = re.sub(r"\s*%\w", "", re.sub(r"(?<![\w-])(sudo|pkexec) ", "", command)).replace("\\\\", "\\").strip()
    command = RENAMED.get(command, command); package = MOVED.get(command.split()[0], package)
    icon = real(d.get("Icon", "")); icon = icon if icon in svg else next((i for i in ("kali-" + d["Name"], "kali-" + package, "kali-" + re.sub(r"-(stop|start|server|cli|papers|parser|gui|ng|ce-python|common-binaries|sql\w*)$", "", d["Name"]), "kali-" + d["Name"].split("-")[0]) if i in svg), "") or next((i for i in sorted(svg) if i.split("-")[:2] == ["kali", re.split(r"\W", package)[0]]), "")
    row = (d["Name"], package, kind, icon, ",".join(dict.fromkeys(cats)), command)
    if row in seen: continue
    seen.add(row); used.add(icon); lines.append("\t".join(row))
lines += ["\t".join(r) for r in MORE]
used |= {os.path.basename(f)[:-4] for f in glob.glob(more + "/*.svg")}; used.discard("")
page = "<body><script>const L={%s};(async()=>{let o='';for(const k in L){const i=new Image();i.src=L[k];try{await i.decode()}catch(e){o+=k+' failed\\n';continue}const c=document.createElement('canvas');c.width=c.height=%d;const g=c.getContext('2d');g.imageSmoothingQuality='high';const w=i.naturalWidth||1,h=i.naturalHeight||1,s=%d/Math.max(w,h);g.drawImage(i,(%d-w*s)/2,(%d-h*s)/2,w*s,h*s);o+=k+' '+c.toDataURL('image/png')+'\\n'}const p=document.createElement('pre');p.id='out';p.textContent=o;document.body.append(p);document.title='done'})()</script>" % (
    ",".join('"%s":"data:image/svg+xml;base64,%s"' % (k, base64.b64encode(open(svg[k], "rb").read()).decode()) for k in sorted(used)), SIZE, SIZE, SIZE, SIZE)
with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as t:
    p = os.path.join(t, "page.html"); open(p, "w").write(page)
    out = subprocess.run([chrome, "--headless=new", "--disable-gpu", "--user-data-dir=" + os.path.join(t, "u"), "--virtual-time-budget=60000", "--dump-dom", "file:///" + p.replace("\\", "/")], capture_output=True, text=True, timeout=60).stdout
got = re.findall(r"^(?:.*<pre id=\"out\">)?(\S+) data:image/png;base64,(\S+)$", out, re.M)
with zipfile.ZipFile(os.path.join(assets, "icons.zip"), "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:   # bare pixels, four bytes each
    for k, b in got: z.writestr(zipfile.ZipInfo(k), pixels(base64.b64decode(b)), zipfile.ZIP_DEFLATED, 9)
missing = used - {k for k, _ in got}
with open(os.path.join(assets, "menu.tsv"), "w", encoding="utf8", newline="\n") as f:
    f.write("# Kali's menu, made by scripts/menu.py from the package kali-menu (GPL-3). @ category, = part of it: key, title, icon. Tools: name, package, kind, icon, categories, command.\n" + "\n".join(lines) + "\n")
print(len(got), "icons,", len(lines), "lines; not drawn:", missing, "; without icon:", sum(1 for l in lines if l[0] not in "@=" and not l.split("\t")[3]))
