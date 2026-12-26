#!/bin/bash
# The desktop. Managed by the KernelNest app, which rewrites this file at every start.
SOCK=/tmp/.vm-desktop.sock READY=/var/lib/vm-desktop-ready
PKGS="tigervnc-standalone-server xauth xfce4-session xfwm4 xfce4-panel xfce4-settings xfdesktop4 xfce4-terminal xfce4-appfinder
 xfce4-taskmanager thunar mousepad ristretto dbus-x11 x11-xserver-utils fonts-dejavu-core fonts-noto-color-emoji
 greybird-gtk-theme elementary-xfce-icon-theme librsvg2-common tzdata python3-gi gir1.2-gtk-3.0 gir1.2-wnck-3.0"
SOUND="xfce4-pulseaudio-plugin pulseaudio-utils"   # the volume on the bar. The sound itself comes from the app
PKGS="$PKGS $SOUND"
# What a desktop is expected to have: a trash, small pictures of files, messages, screenshots, archives, a calculator and PDF files.
EXTRAS="gvfs tumbler xfce4-notifyd xfce4-screenshooter xarchiver thunar-archive-plugin zip unzip galculator evince ca-certificates"

# Kali and Ubuntu get their own official look. Others keep the plain one.
ID=$(. /etc/os-release; echo "$ID") V=   # V: raised when a look changed so much that it has to be put in place again
[ "$ID" = ubuntu ] && V=" 2"
XF=$HOME/.config/xfce4 CH=$HOME/.config/xfce4/xfconf/xfce-perchannel-xml KX=/usr/share/kali-themes/etc/xdg/xfce4

# Installs what is missing of the extras, and a browser. A failure is not worth stopping for: the next update tries again.
extras() {
  local want=() p
  for p in $EXTRAS; do dpkg -s "$p" >/dev/null 2>&1 || { apt-cache show "$p" >/dev/null 2>&1 && want+=("$p"); }; done
  [ ${#want[@]} = 0 ] || apt-get install -y --no-install-recommends -o Acquire::Retries=5 "${want[@]}"
  browser
}

# Ubuntu's own firefox and chromium packages only fetch a snap, and snaps need a kernel of their own. Mozilla has a real package.
browser() {
  local b key=/etc/apt/keyrings/packages.mozilla.org.asc
  for b in firefox-esr chromium google-chrome brave-browser epiphany falkon; do command -v $b >/dev/null 2>&1 && return; done
  [ -x /usr/lib/firefox/firefox ] && return
  if [ "$ID" != ubuntu ]; then apt-get install -y --no-install-recommends firefox-esr; return; fi
  mkdir -p /etc/apt/keyrings
  [ -s $key ] || { /usr/lib/apt/apt-helper download-file https://packages.mozilla.org/apt/repo-signing-key.gpg $key.new && mv $key.new $key && chmod 644 $key; } || return
  echo "deb [signed-by=$key] https://packages.mozilla.org/apt mozilla main" > /etc/apt/sources.list.d/mozilla.list
  printf 'Package: firefox*\nPin: origin packages.mozilla.org\nPin-Priority: 1000\n' > /etc/apt/preferences.d/mozilla   # or an update would bring the snap back
  apt-get update -o Dir::Etc::sourcelist=/etc/apt/sources.list.d/mozilla.list -o Dir::Etc::sourceparts=- -o APT::Get::List-Cleanup=0
  apt-get install -y --no-install-recommends --allow-downgrades firefox
}

look_install() {
  local keep=() i
  case "$ID" in
  kali) # The packages hold every colour in tens of thousands of small files; one colour is enough.
    for i in Green Orange Pink Purple Red Slate Teal Yellow; do keep+=(-o "Dpkg::Options::=--path-exclude=/usr/share/icons/Flat-Remix-$i*" -o "Dpkg::Options::=--path-exclude=/usr/share/themes/Kali-$i*"); done
    apt-get install -y --no-install-recommends "${keep[@]}" kali-themes xfce4-whiskermenu-plugin kali-menu ;;
  ubuntu)
    for i in bark blue magenta olive prussiangreen purple red sage viridian wartybrown yellow; do keep+=(-o "Dpkg::Options::=--path-exclude=/usr/share/icons/Yaru-$i*" -o "Dpkg::Options::=--path-exclude=/usr/share/themes/Yaru-$i*"); done
    apt-get install -y --no-install-recommends "${keep[@]}" yaru-theme-gtk yaru-theme-icon fonts-ubuntu || return
    # Only the standard picture: the package also wants 40 MB of others.
    ls /usr/share/backgrounds/warty-final-ubuntu.png >/dev/null 2>&1 || (cd /tmp && apt-get download ubuntu-wallpapers 2>/dev/null && dpkg-deb --fsys-tarfile ubuntu-wallpapers_*.deb | tar -x -C / --wildcards './usr/share/backgrounds/warty*'; rm -f ubuntu-wallpapers_*.deb)
    # The programs here are Xfce's. They wear the icons of the ones Ubuntu has in their place.
    local d pair
    for d in /usr/share/icons/Yaru/*x*/apps; do
      for pair in thunar=Nautilus terminal=Terminal terminalemulator=Terminal mousepad=TextEditor settings.manager=Settings taskmanager=SystemMonitor ristretto=eog; do
        [ -e "$d/org.gnome.${pair#*=}.png" ] && ln -sf "org.gnome.${pair#*=}.png" "$d/org.xfce.${pair%%=*}.png"
      done
      [ -e "$d/../actions/view-app-grid.png" ] && ln -sf ../actions/view-app-grid.png "$d/org.xfce.appfinder.png"
    done
    command -v gtk-update-icon-cache >/dev/null && gtk-update-icon-cache -qf /usr/share/icons/Yaru ;;
  esac
}

p() { printf '<property name="%s" type="%s" value="%s"/>' "$@"; }
open_() { printf '<property name="%s" type="%s"%s>' "$1" "${2:-empty}" "${3:+ value=\"$3\"}"; }
arr() { local n=$1 t=$2 v; shift 2; open_ "$n" array; for v in "$@"; do printf '<value type="%s" value="%s"/>' "$t" "$v"; done; printf '</property>'; }
wall() { # the picture on every workspace; TigerVNC calls its monitor VNC-0
  local w; open_ backdrop; open_ screen0; open_ monitorVNC-0
  for w in 0 1 2 3; do open_ workspace$w; p last-image string "$1"; p image-style int 5; p color-style int 0; arr rgba1 double 0.17 0 0.12 1; printf '</property>'; done
  printf '</property></property></property>'
}
app() { local f; for f in "$@"; do [ -e "/usr/share/applications/$f" ] && { echo "$f"; return; }; done; }

# Puts the system's own look in place once. Earlier desktop settings stay next to it in xfce4.before.
look() {
  [ "$(cat "$HOME/.config/vm-look" 2>/dev/null)" = "$ID$V" ] && return
  case "$ID" in
  kali) [ -d /usr/share/themes/Kali-Dark ] && [ -e $KX/panel/default.xml ] || return ;;
  ubuntu) [ -d /usr/share/themes/Yaru/gtk-3.0 ] && [ -d /usr/share/icons/Yaru ] || return ;;
  *) return ;;
  esac
  [ -d "$XF" ] && { rm -rf "$XF.before"; mv "$XF" "$XF.before"; }
  mkdir -p "$CH" "$XF/terminal"; rm -f "$HOME/.config/vm-scale"
  printf 'TerminalEmulator=xfce4-terminal\nFileManager=thunar\n' > "$XF/helpers.rc"
  if [ "$ID" = kali ]; then
    cp $KX/xfconf/xfce-perchannel-xml/{xsettings,xfwm4,thunar}.xml "$CH"
    cp $KX/terminal/terminalrc "$XF/terminal/"
    [ -d $KX/whiskermenu ] && cp -r $KX/whiskermenu "$XF/"
    sed -i "s|<property name=\"Xft\" type=\"empty\">|&$(p DPI int "$1")|" "$CH/xsettings.xml"
    sed -i "s|<property name=\"general\" type=\"empty\">|&$(p use_compositing bool false)|" "$CH/xfwm4.xml"
    # Kali's own bar, without the parts that need hardware access or programs that are not here.
    sed -E '/<!--/,/-->/d; /<value type="int" value="(6|13|15|17|18)"\/>/d' $KX/panel/default.xml > "$CH/xfce4-panel.xml"
    conf xfce4-desktop "$(wall /usr/share/backgrounds/kali-16x9/default)"
    # Kali's two-line prompt, unless the user changed the file.
    cmp -s "$HOME/.bashrc" /etc/skel/.bashrc.original && cp /etc/skel/.bashrc "$HOME/.bashrc"
  else
    conf xsettings "$(open_ Net; p ThemeName string Yaru; p IconThemeName string Yaru; echo '</property>'; open_ Xft; p DPI int "$1"; p Antialias int 1; p HintStyle string hintslight; echo '</property>'; open_ Gtk; p FontName string 'Ubuntu 11'; p MonospaceFontName string 'Ubuntu Mono 13'; p CursorThemeName string Yaru; echo '</property>')"
    conf xfwm4 "$(open_ general; p theme string Yaru; p title_font string 'Ubuntu Bold 11'; p button_layout string '|HMC'; p use_compositing bool false; p workspace_count int 1; echo '</property>')"
    conf xfce4-desktop "$(wall /usr/share/backgrounds/warty-final-ubuntu.png)"
    printf '[Configuration]\nFontName=Ubuntu Mono 13\nColorForeground=#ffffff\nColorBackground=#300a24\nColorPalette=#2e3436;#cc0000;#4e9a06;#c4a000;#3465a4;#75507b;#06989a;#d3d7cf;#555753;#ef2929;#8ae234;#fce94f;#729fcf;#ad7fa8;#34e2e2;#eeeeec\n' > "$XF/terminal/terminalrc"
    local dark="$(p background-style uint 1)$(arr background-rgba double 0.075 0.075 0.075 1)$(p position-locked bool true)"
    launch() { open_ "plugin-$1" string launcher; arr items string "$2"; echo '</property>'; }
    conf xfce4-panel "$(p configver int 2; open_ panels array; echo '<value type="int" value="1"/><value type="int" value="2"/>'; p dark-mode bool true
      open_ panel-1; p position string 'p=6;x=0;y=0'; p length uint 100; p size uint 28; echo "$dark"; arr plugin-ids int 1 2 3 4 5 6; echo '</property>'
      open_ panel-2; p mode uint 1; p position string 'p=8;x=0;y=0'; p length uint 94; p size uint 52; echo "$dark"; arr plugin-ids int 11 12 13 14 15 16 17 18; echo '</property></property>'
      open_ plugins
      open_ plugin-1 string applicationsmenu; p button-title string Activities; p button-icon string start-here; echo '</property>'
      for i in 2 4 17; do open_ plugin-$i string separator; p expand bool true; p style uint 0; echo '</property>'; done
      open_ plugin-3 string clock; p mode uint 2; p digital-layout uint 3; p digital-time-format string '%b %-d  %H:%M'; p digital-time-font string 'Ubuntu Bold 11'; p digital-format string '%b %-d  %H:%M'; echo '</property>'
      p plugin-5 string systray; open_ plugin-6 string actions; p appearance uint 1; p button-title uint 3; p custom-title string $'\u23fb'; echo '</property>'
      launch 11 "$(app thunar.desktop org.xfce.thunar.desktop)"; launch 12 "$(app xfce4-terminal.desktop org.xfce.terminal.desktop)"; launch 13 "$(app org.xfce.mousepad.desktop mousepad.desktop)"; launch 14 "$(app xfce-settings-manager.desktop)"
      open_ plugin-15 string separator; p style uint 1; echo '</property>'
      open_ plugin-16 string tasklist; p show-labels bool false; p show-handle bool false; p grouping uint 1; echo '</property>'
      launch 18 "$(app xfce4-appfinder.desktop)"; echo '</property>')"
  fi
  echo "$ID$V" > "$HOME/.config/vm-look"
}

conf() { # file, xml body: only the first time, so the user's own changes stay
  local d=$HOME/.config/xfce4/xfconf/xfce-perchannel-xml; mkdir -p "$d"
  [ -e "$d/$1.xml" ] || printf '<?xml version="1.0" encoding="UTF-8"?>\n<channel name="%s" version="1.0">%s</channel>\n' "$1" "$2" > "$d/$1.xml"
}

# Puts the volume on the bar, next to the small icons, once. Desktops from before there was sound do not have it.
volume() {
  local done_=$HOME/.config/vm-volume
  [ -e "$done_" ] && return
  ls /usr/lib/*/xfce4/panel/plugins /usr/lib/xfce4/panel/plugins 2>/dev/null | grep -q libpulseaudio || return
  mkdir -p "${done_%/*}"; touch "$done_"
  [ -e "$CH/xfce4-panel.xml" ] && python3 - "$CH/xfce4-panel.xml" <<'END'
import sys, xml.etree.ElementTree as E
tree = E.parse(sys.argv[1]); find = tree.getroot().find
plugins = {p.get('name')[7:]: p for p in find("property[@name='plugins']")}
bars = [b for b in tree.getroot().iter('property') if b.get('name') == 'plugin-ids' and len(b)]
kind = lambda v: plugins[v.get('value')].get('value') if v.get('value') in plugins else ''
sound = next((n for n, p in plugins.items() if p.get('value') == 'pulseaudio'), str(max(map(int, plugins)) + 1))
if sound not in plugins: plugins[sound] = E.SubElement(find("property[@name='plugins']"), 'property', name='plugin-' + sound, type='string', value='pulseaudio')
if not any(p.get('name') == 'mixer-command' for p in plugins[sound]): E.SubElement(plugins[sound], 'property', name='mixer-command', type='string', value='vm-sound mixer')
if not any(v.get('value') == sound for b in bars for v in b):
    bar = next((b for b in bars if any(kind(v) == 'systray' for v in b)), bars[0])
    at = next((i + 1 for i, v in enumerate(bar) if kind(v) == 'systray'), len(bar))
    bar.insert(at, E.Element('value', type='int', value=sound))
tree.write(sys.argv[1], encoding='UTF-8', xml_declaration=True)
END
}

# Puts the browser first on Ubuntu's bar, once.
web() {
  local done_=$HOME/.config/vm-web
  [ "$ID" = ubuntu ] && [ ! -e "$done_" ] && [ -e /usr/share/applications/firefox.desktop ] || return
  mkdir -p "${done_%/*}"; touch "$done_"
  grep -qs '^WebBrowser=' "$XF/helpers.rc" || echo 'WebBrowser=firefox' >> "$XF/helpers.rc"
  [ -e "$CH/xfce4-panel.xml" ] && ! grep -q 'firefox' "$CH/xfce4-panel.xml" && python3 - "$CH/xfce4-panel.xml" <<'END'
import sys, xml.etree.ElementTree as E
tree = E.parse(sys.argv[1]); plugins = tree.getroot().find("property[@name='plugins']")
bars = [b for b in tree.getroot().iter('property') if b.get('name') == 'plugin-ids' and len(b)]
if bars and plugins is not None:
    n = str(max(int(p.get('name')[7:]) for p in plugins if p.get('name', '')[7:].isdigit()) + 1)
    p = E.SubElement(plugins, 'property', name='plugin-' + n, type='string', value='launcher')
    E.SubElement(E.SubElement(p, 'property', name='items', type='array'), 'value', type='string', value='firefox.desktop')
    bars[-1].insert(0, E.Element('value', type='int', value=n))
    tree.write(sys.argv[1], encoding='UTF-8', xml_declaration=True)
END
}

# Sizes that do not follow the DPI by themselves. Only runs when the DPI changed, so the user's own later changes stay.
scale() {
  local d=$1 s=$HOME/.config/vm-scale t=Greybird top=26 dock=48 l=$(sed 's/ .*//' "$HOME/.config/vm-look" 2>/dev/null)
  [ "$(cat "$s" 2>/dev/null)" = "$d" ] && return
  set_() { xfconf-query -c "$1" -p "$2" -n -t "$3" -s "$4"; }
  for i in $(seq 60); do xfconf-query -c xfce4-panel -p /panels/panel-1/size >/dev/null 2>&1 && break; sleep 0.5; done
  [ "$d" -ge 140 ] && t=Default-hdpi; [ "$d" -ge 200 ] && t=Default-xhdpi
  case "$l" in
  kali) top=34 dock= t=Kali-Dark; [ "$d" -ge 180 ] && t=Kali-Dark-xHiDPI ;;
  ubuntu) top=28 dock=52 t=Yaru; [ "$d" -ge 140 ] && t=Yaru-hdpi; [ "$d" -ge 200 ] && t=Yaru-xhdpi ;;
  esac
  set_ xsettings /Xft/DPI int $d
  set_ xsettings /Gtk/CursorThemeSize int $((24 * d / 110))
  set_ xfwm4 /general/theme string $t
  set_ xfce4-panel /panels/panel-1/size uint $((top * d / 110))
  [ -n "$l" ] || set_ xfce4-panel /panels/panel-1/icon-size uint $((16 * d / 110))
  [ "$l" = kali ] && set_ xfce4-panel /plugins/plugin-14/size-max uint $((22 * d / 110))
  [ -n "$dock" ] && set_ xfce4-panel /panels/panel-2/size uint $((dock * d / 110))
  set_ xfce4-desktop /desktop-icons/icon-size uint $((48 * d / 110))
  echo "$d" > "$s"
}

case "$1" in
scale)
  export DISPLAY=:1 XAUTHORITY=$HOME/.Xauthority XDG_RUNTIME_DIR=/run/user/0 DBUS_SESSION_BUS_ADDRESS=$(cat /run/user/0/vm-bus)
  scale "$2" ;;
phone-scale)
  export DISPLAY=:1 XAUTHORITY=$HOME/.Xauthority XDG_RUNTIME_DIR=/run/user/0 DBUS_SESSION_BUS_ADDRESS=$(cat /run/user/0/vm-bus)
  xfconf-query -c xsettings -p /Xft/DPI -n -t int -s "$2" ;;
phone) # the phone interface: one program at a time, filling the screen, with vm-home behind them
  echo "$DBUS_SESSION_BUS_ADDRESS" > /run/user/0/vm-bus
  export GDK_SCALE=2
  rm -f "$HOME/.config/vm-scale"   # so the PC-style desktop sets its own sizes again
  xfconf-query -c xsettings -p /Xft/DPI -n -t int -s "$2"
  xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s 48
  xfconf-query -c xfwm4 -p /general/theme -n -t string -s Default-xhdpi
  for k in borderless_maximize titleless_maximize; do xfconf-query -c xfwm4 -p /general/$k -n -t bool -s true; done
  xsetroot -solid black 2>/dev/null
  xfsettingsd --replace & xfwm4 --compositor=off --replace &
  # It is started again when it ends. Only one that ends at once, several times, is given up.
  n=0
  while :; do
    s=$(date +%s); PYTHONFAULTHANDLER=1 /usr/local/bin/vm-home 2> /var/log/vm-home.log; echo "The phone layout ended with $?." | tee -a /var/log/vm-home.log
    tail -c 20000 /var/log/vm-home.log > /var/log/vm-home.last
    [ $(($(date +%s) - s)) -gt 5 ] && n=0 || n=$((n + 1))
    [ $n -lt 4 ] || { cat /var/log/vm-home.last; exit 1; }
    sleep 0.3
  done ;;
session)
  echo "$DBUS_SESSION_BUS_ADDRESS" > /run/user/0/vm-bus
  xfconf-query -c xfwm4 -p /general/titleless_maximize -n -t bool -s false
  scale "$2" &
  # Panel and window titles that start before the settings service would keep the wrong text size.
  xfsettingsd & for i in $(seq 40); do xrdb -query 2>/dev/null | grep -q Xft.dpi && break; sleep 0.1; done
  exec xfce4-session ;;
look)
  look_install
  dpkg -s xfce4-pulseaudio-plugin >/dev/null 2>&1 || apt-get install -y --no-install-recommends $SOUND
  extras ;;
install)
  export DEBIAN_FRONTEND=noninteractive
  echo "Installing the desktop. Keep the app open; this can take several minutes."
  dpkg --configure -a
  for n in 1 2 3 4 5; do
    # Older and newer versions lack some of the optional parts, so ask only for what exists.
    apt-get update && apt-cache pkgnames | sort > /tmp/vm-pkgs && \
      apt-get install -y --no-install-recommends -o Acquire::Retries=5 $(for p in $PKGS; do grep -qx "$p" /tmp/vm-pkgs && echo "$p"; done) && \
      command -v Xtigervnc >/dev/null && command -v xfce4-session >/dev/null && ok=1 && break
    echo "That did not finish. Trying again..."; sleep 4
  done
  [ -n "$ok" ] || { echo; echo "The desktop could not be installed. Check the internet connection and try again."; exit 1; }
  echo "Adding the look of $ID..."; look_install || echo "The look could not be added. Choose Install all updates to try it again."
  echo "Adding a browser and small helpers..."; extras || echo "Some of them could not be added. Choose Install all updates to try it again."
  apt-get clean
  touch $READY
  echo "The desktop is installed." ;;
start)
  [ -e "/usr/share/zoneinfo/$TZ" ] && { ln -sf "/usr/share/zoneinfo/$TZ" /etc/localtime; echo "$TZ" > /etc/timezone; }
  rm -f $SOCK /tmp/.X1-lock /tmp/.X11-unix/X1 /run/user/0/vm-home.fifo /run/user/0/vm-home.front   # left over from last time
  mkdir -p /tmp/.X11-unix /run/user/0; chmod 1777 /tmp/.X11-unix; chmod 700 /run/user/0
  look "$3"
  volume
  web
  conf xsettings "<property name=\"Net\" type=\"empty\"><property name=\"ThemeName\" type=\"string\" value=\"Greybird\"/><property name=\"IconThemeName\" type=\"string\" value=\"elementary-xfce\"/></property><property name=\"Xft\" type=\"empty\"><property name=\"DPI\" type=\"int\" value=\"$3\"/></property>"
  conf xfwm4 '<property name="general" type="empty"><property name="theme" type="string" value="Greybird"/><property name="use_compositing" type="bool" value="false"/><property name="workspace_count" type="int" value="1"/></property>'
  conf xfce4-session '<property name="general" type="empty"><property name="SaveOnExit" type="bool" value="false"/></property><property name="startup" type="empty"><property name="ssh-agent" type="empty"><property name="enabled" type="bool" value="false"/></property><property name="gpg-agent" type="empty"><property name="enabled" type="bool" value="false"/></property></property>'
  # Start all parts of the desktop together; one after another takes about 40 seconds here.
  sed -i -E '/name="Client[0-9]+_Priority"/s/value="[0-9]+"/value="15"/' /etc/xdg/xfce4/xfconf/xfce-perchannel-xml/xfce4-session.xml
  [ ! -x /usr/local/bin/vm-wrap ] || /usr/local/bin/vm-wrap &   # also for programs installed before this version of the app
  # Android closes everything beyond 32 programs. So the parts of the bar live inside it, and files and messages have their program only while someone needs it.
  sed -i 's/^X-XFCE-Internal=[Ff].*/X-XFCE-Internal=TRUE/' /usr/share/xfce4/panel/plugins/*.desktop
  sed -i -E 's/value="[Tt]hunar"/value="true"/' /etc/xdg/xfce4/xfconf/xfce-perchannel-xml/xfce4-session.xml
  [ -e /usr/share/dbus-1/services/org.xfce.xfce4-notifyd.Notifications.service ] && [ -e /etc/xdg/autostart/xfce4-notifyd.desktop ] && ! grep -q '^Hidden=true' /etc/xdg/autostart/xfce4-notifyd.desktop &&
    sed -i '/^\[Desktop Entry\]/a Hidden=true' /etc/xdg/autostart/xfce4-notifyd.desktop
  export DISPLAY=:1 XAUTHORITY=$HOME/.Xauthority XDG_RUNTIME_DIR=/run/user/0 XDG_CURRENT_DESKTOP=XFCE GTK_A11Y=none NO_AT_BRIDGE=1
  xauth -q add :1 . "$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
  # 384 is 0600: the server reads this number as decimal.
  # A private socket file inside the app's own storage: no network port, so no other app can connect.
  # Without MIT-SHM: PRoot imitates that kind of shared memory, and when the server comes too late for a piece of it, X ends the program that sent it.
  Xtigervnc :1 -extension MIT-SHM -geometry "$2" -depth 24 -dpi "$3" -auth "$XAUTHORITY" -SecurityTypes None -rfbport -1 -rfbunixpath $SOCK -rfbunixmode 384 \
    -nolisten tcp -nolisten local -AlwaysShared -CompareFB 0 -AcceptSetDesktopSize -desktop Ubuntu &
  x=$!
  for i in $(seq 100); do [ -S /tmp/.X11-unix/X1 ] && [ -S $SOCK ] && break; kill -0 $x 2>/dev/null || exit 1; sleep 0.1; done
  dbus-run-session -- "$0" "${4:-session}" "$3"
  kill $x 2>/dev/null; wait $x 2>/dev/null; rm -f $SOCK ;;
esac
