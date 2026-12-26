# Draws docs/images/architecture.svg. Run: python docs/draw.py
import html, os
G, B, O, R, T, D = '#2cf6b3', '#4c8dff', '#ffb454', '#ff5d73', '#f2f8f9', '#b3c3c8'
o = []
def text(x, y, s, size=15, fill=T, weight=400, anchor='middle'):
    o.append(f'<text x="{x}" y="{y}" font-size="{size}" fill="{fill}" font-weight="{weight}" text-anchor="{anchor}">{html.escape(s)}</text>')
def box(x, y, w, h, colour, title, *lines, fill='#0d1417'):
    c = 10
    o.append(f'<path d="M{x+c},{y}H{x+w}V{y+h-c}L{x+w-c},{y+h}H{x}V{y+c}Z" fill="{fill}" stroke="{colour}" stroke-width="1.5"/>')
    top = y + h / 2 - (len(lines) * 19) / 2 + 5
    text(x + w / 2, top, title, 16, T, 700)
    for i, l in enumerate(lines): text(x + w / 2, top + 20 + i * 19, l, 13.5, D)
def layer(y, h, number, name, colour):
    o.append(f'<rect x="50" y="{y}" width="900" height="{h}" fill="{colour}" fill-opacity=".05" stroke="{colour}" stroke-opacity=".35"/>')
    text(66, y + 23, f'{number}  {name}', 13.5, colour, 700, 'start')
def arrow(x, y1, y2, colour=D, label='', both=False, dash=False, side=1):
    o.append(f'<path d="M{x},{y1}V{y2}" stroke="{colour}" stroke-width="2" fill="none" marker-end="url(#{colour[1:]})"' + (f' marker-start="url(#{colour[1:]})"' if both else '') + (' stroke-dasharray="6 5"' if dash else '') + '/>')
    if label: text(x + 12 * side, (y1 + y2) / 2 + 5, label, 13, colour, 400, 'start' if side > 0 else 'end')

box(400, 16, 200, 46, G, 'You')
arrow(500, 62, 122, G, 'tap, type, touch')
o.append(f'<rect x="28" y="84" width="944" height="668" rx="4" fill="none" stroke="{G}" stroke-width="2.5"/>')
text(44, 108, 'ANDROID\'S SANDBOX FOR THIS APP: THE REAL WALL', 13.5, G, 700, 'start')
layer(124, 112, 1, 'SCREENS', G)
for i, (a, b) in enumerate((('Home', 'all machines'), ('Explore', 'get a system'), ('Desktop', 'and phone layout'), ('Terminal', 'text only'), ('Code', 'editor, languages'))): box(66 + i * 175, 160, 160, 60, G, a, b)
arrow(500, 236, 270)
layer(272, 112, 2, 'CORE', B)
for i, (a, b) in enumerate((('Installer', 'downloads and unpacks'), ('VmService', 'keeps machines alive'), ('Guard', 'watches memory, storage'))): box(66 + i * 293, 308, 276, 60, B, a, b)
arrow(278, 384, 418); arrow(722, 384, 418)
layer(420, 146, 3, 'MACHINES: ONE RUNS AT A TIME', O)
box(66, 456, 424, 94, O, 'Normal machine', 'PRoot, on the phone\'s own kernel', 'full speed, desktop, camera and sound')
box(510, 456, 424, 94, O, 'Machine with its own kernel', 'QEMU, a whole computer in software', 'slower, own network card, no desktop')
arrow(278, 566, 612, D, 'private socket', True)
layer(614, 122, 4, 'GATEWAY', G)
box(66, 650, 424, 70, G, 'Bridge, and Pulse for sound', 'same app?  switch on?  Android agrees?')
text(722, 676, 'The only way to the phone\'s hardware.', 14, T)
text(722, 700, 'Each permission can be taken back.', 13.5, D)
arrow(174, 752, 818, G, 'if allowed'); arrow(500, 752, 818, R, 'off by default', dash=True); arrow(826, 752, 798, R)
o.append(f'<path d="M812,798L840,812M840,798L812,812" stroke="{R}" stroke-width="3"/>'); text(850, 785, 'never', 13, R, 400, 'start')
box(40, 820, 268, 84, G, 'Phone hardware', 'camera, sound, Wi-Fi,', 'Bluetooth, USB, sensors')
box(366, 820, 268, 84, R, 'Photos and downloads', 'only after Android\'s own', '"All files" switch is on')
box(692, 820, 268, 84, R, 'Other apps and Android', 'data of other apps is closed,', 'system files are read-only')
marks = ''.join(f'<marker id="{c[1:]}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M0,0L10,5L0,10Z" fill="{c}"/></marker>' for c in (G, D, R))
open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'images', 'architecture.svg'), 'w', encoding='utf8', newline='\n').write(
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1000 924" font-family="ui-monospace,Menlo,Consolas,monospace" role="img" aria-label="System design in four layers inside Android\'s sandbox"><defs>' + marks + '</defs><rect width="1000" height="924" fill="#05090a"/>' + '\n'.join(o) + '</svg>\n')
