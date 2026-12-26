#!/bin/sh
# Runs after every installation. Adjusts programs that would not start in a machine without a kernel of its own, whatever version they have.
# Managed by the KernelNest app, which rewrites this file.
BIN=/usr/local/bin APPS=/usr/local/share/applications MARK="# Made by vm-wrap"

[ -e /usr/bin/java ] && ln -sf vm-java $BIN/java || { [ -L $BIN/java ] && rm -f /usr/local/bin/java; }

# Chromium reads its options from here.
[ -d /etc/chromium.d ] && [ ! -e /etc/chromium.d/virtual-machine ] && echo 'export CHROMIUM_FLAGS="$CHROMIUM_FLAGS --no-sandbox --test-type"' > /etc/chromium.d/virtual-machine

# Android closes everything when an app has more than 32 programs. Firefox alone starts ten or more, one for each website and several for itself.
# The user can still change all of this in about:config.
for d in /usr/lib/firefox /usr/lib/firefox-esr; do
  [ -d $d/defaults/pref ] || continue
  printf '%s\n' '// Made by the KernelNest app.' 'pref("general.config.filename", "virtual-machine.cfg");' 'pref("general.config.obscure_value", 0);' > $d/defaults/pref/virtual-machine.js
  cat > $d/virtual-machine.cfg <<'END'
// Made by the KernelNest app: fewer processes. Firefox reads this after its own defaults, and what the user chose after this.
defaultPref("toolkit.startup.max_resumed_crashes", -1);  // turning the machine off is not a crash
defaultPref("dom.ipc.processCount", 2);
defaultPref("dom.ipc.processCount.webIsolated", 1);
defaultPref("dom.ipc.processPrelaunch.enabled", false);
defaultPref("dom.ipc.forkserver.enable", false);
defaultPref("fission.autostart", false);
defaultPref("browser.tabs.remote.separatePrivilegedContentProcess", false);
defaultPref("browser.tabs.remote.separatePrivilegedMozillaWebContentProcess", false);
defaultPref("extensions.webextensions.remote", false);
defaultPref("media.rdd-process.enabled", false);
defaultPref("media.utility-process.enabled", false);
defaultPref("network.process.enabled", false);
defaultPref("layers.gpu-process.enabled", false);
END
done

wrap() { # program, options
  n=${1##*/}
  [ -e "$BIN/$n" ] && ! grep -qF "$MARK" "$BIN/$n" && return
  printf '#!/bin/sh\n%s: it cannot use its own sandbox here.\nexec "%s" %s "$@"\n' "$MARK" "$1" "$2" > "$BIN/$n"; chmod 755 "$BIN/$n"
  # Menu entries name the program with its full path, so they get a copy that starts the new one.
  mkdir -p $APPS
  grep -lE "^Exec=\"?$1( |\"|\$)" /usr/share/applications/*.desktop 2>/dev/null | while read -r f; do sed -E "s#^Exec=(\"?)$1#Exec=\1$BIN/$n#" "$f" > "$APPS/${f##*/}"; done
}

# Other browsers made of Chromium come with this helper. Programs made with Electron have it too, but listen to the environment.
for s in /opt/*/chrome-sandbox /opt/*/*/chrome-sandbox /usr/lib/*/chrome-sandbox /usr/share/*/chrome-sandbox; do
  d=${s%/*}
  [ -e "$s" ] && [ ! -e "$d/resources/app.asar" ] && [ ! -d "$d/resources/app" ] && [ "$d" != /usr/lib/chromium ] || continue
  for p in $(dpkg-query -S "$s" 2>/dev/null | cut -d: -f1); do
    for b in $(dpkg-query -L "$p" | grep '^/usr/bin/.'); do wrap "$b" "--no-sandbox --test-type"; done
  done
done
# It refuses to run as root without these.
for b in /usr/bin/code-oss /usr/bin/code /usr/bin/codium; do [ -e $b ] && wrap $b '--no-sandbox --user-data-dir="$HOME/.config/code"'; done

# What was removed leaves nothing behind.
for f in $(grep -lF "$MARK" $BIN/* 2>/dev/null); do
  p=$(sed -n 's/^exec "\([^"]*\)".*/\1/p' "$f"); [ -e "$p" ] && continue
  for d in $(grep -lF "Exec=$f" $APPS/*.desktop 2>/dev/null); do rm -f "$d"; done; rm -f "$f"
done
exit 0
