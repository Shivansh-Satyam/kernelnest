#!/bin/sh
# Runs after every installation. Adjusts programs that would not start in a machine without a kernel of its own, whatever version they have.
# Managed by the Virtual Machine app, which rewrites this file.
BIN=/usr/local/bin APPS=/usr/local/share/applications MARK="# Made by vm-wrap"

[ -e /usr/bin/java ] && ln -sf vm-java $BIN/java || { [ -L $BIN/java ] && rm -f /usr/local/bin/java; }

# Chromium reads its options from here.
[ -d /etc/chromium.d ] && [ ! -e /etc/chromium.d/virtual-machine ] && echo 'export CHROMIUM_FLAGS="$CHROMIUM_FLAGS --no-sandbox --test-type"' > /etc/chromium.d/virtual-machine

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
