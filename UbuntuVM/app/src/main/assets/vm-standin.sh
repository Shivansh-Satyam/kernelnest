#!/bin/sh
# Stands in for programs that cannot do their work inside an app, under their own names: BlueZ's hcitool, bluetoothctl, hciconfig and rfcomm, which look
# for a Bluetooth chip that Android keeps to itself, and notify-send and xdg-open, which look for a desktop. The app does it instead: see vm-help.
# The real program runs wherever it works.
me=${0##*/}; here=${0%/*}
NL='
'

# The real program of this name, further down in PATH.
real=
IFS=:; for d in $PATH; do [ "$d" != "$here" ] && [ -x "$d/$me" ] && { real=$d/$me; break; }; done; unset IFS

vm() { c=$1; shift; "$here/vm-$c" "$@"; }
sorry() { echo "$me: $1 needs the Bluetooth chip itself, and Android keeps that to itself. What works on this phone: vm-bluetooth --help" >&2; exit 1; }
address() { case $1 in [0-9A-Fa-f][0-9A-Fa-f]:*:*:*:*:*) return 0 ;; esac; echo "$me: \"$1\" is not an address like 11:22:33:44:55:66" >&2; return 1; }
OWN=02:00:00:00:00:00   # what Android tells apps about its own address
TAB=$(printf '\t')

# Runs a command for each device in the lines of vm-bluetooth ... --tsv, with $address, $state, $name and $class. Not with awk: many versions of it hold back
# what they read, and a search has to show its first device at once. A device that is found in two ways comes only once.
each() {
  all=' '
  while IFS= read -r l; do
    address=${l%%"$TAB"*}; l=${l#*"$TAB"}; l=${l#*"$TAB"}; state=${l%%"$TAB"*}; l=${l#*"$TAB"}; name=${l%%"$TAB"*}; class=${l##*"$TAB"}
    case $address in ??:??:??:??:??:??) ;; *) continue ;; esac
    case $all in *" $address "*) continue ;; esac; all="$all$address "
    "$@"
  done
}
found() { printf '\t%s\t%s\n' "$address" "${name:-n/a}"; }
asked() { printf '\t%s\tclock offset: 0x0000\tclass: %s\n' "$address" "${class:-0x000000}"; }
heard() { echo "$address ${name:-(unknown)}"; }
linked() { [ "$state" = connected ] && printf '\t> ACL %s handle 0 state 1 lm CENTRAL\n' "$address"; }

# ---- bluetoothctl ----
# $1: what comes first, $2: only devices in this state
device() { [ -n "$2" ] && [ "$state" != "$2" ] && return; [ -n "$name" ] || name=$(echo "$address" | tr : -); echo "$1Device $address $name"; }

control() {
  case $1 in
  '') ;;
  list) echo "Controller $OWN $(vm bluetooth state --tsv | cut -f2) [default]" ;;
  show) vm bluetooth state --tsv | awk -F '\t' -v a=$OWN '{ print "Controller " a " (public)\n\tName: " $2 "\n\tAlias: " $2 "\n\tPowered: " ($1 == "on" ? "yes" : "no") "\n\tDiscoverable: " ($3 == "visible" ? "yes" : "no") "\n\tPairable: yes\n\tDiscovering: no" }' ;;
  power) vm bluetooth "$2" && echo "Changing power $2 succeeded" ;;
  devices) case $2 in Connected) vm bluetooth list --tsv | each device '' connected ;; '') vm bluetooth list --all --tsv | each device ;; *) vm bluetooth list --tsv | each device ;; esac ;;
  paired-devices) vm bluetooth list --tsv | each device ;;
  scan) case $2 in
    off) [ -n "$scan" ] && kill "$scan" 2>/dev/null; scan=; echo "Discovery stopped" ;;
    on|le|bredr) echo "Discovery started"; [ "$2" = le ] && k=--le; [ "$2" = bredr ] && k=--classic
      if [ -n "$asks" ]; then [ -n "$scan" ] && kill "$scan" 2>/dev/null; "$here/vm-bluetooth" scan --tsv -t 0 ${k:-} > "$asks" 2>&1 & scan=$!; k=
      else "$here/vm-bluetooth" scan --tsv -t "${time:-0}" ${k:-} | each device '[NEW] '; k=; fi ;;
    *) echo "Say scan on or scan off" >&2; return 1 ;; esac ;;
  info) address "$2" || return 1; vm bluetooth info "$2" --classic | awk -v a="$2" '
      BEGIN { print "Device " a " (public)" } /^Name:/ { sub("Name: *", ""); print "\tName: " $0 "\n\tAlias: " $0 } /^Paired:/ { print "\tPaired: " $2 "\n\tBonded: " $2 }
      /^Connected:/ { print "\tConnected: " $2 } /^  / { u = $1; $1 = ""; sub("^ ", ""); if (length(u) == 4) u = "0000" u "-0000-1000-8000-00805f9b34fb"; printf "\tUUID: %-26s(%s)\n", $0 == "" ? "Vendor specific" : $0, u }' ;;
  pair) address "$2" || return 1; echo "Attempting to pair with $2"; if vm bluetooth pair "$2"; then echo "Pairing successful"; else echo "Failed to pair: org.bluez.Error.AuthenticationFailed"; return 1; fi ;;
  remove) address "$2" || return 1; vm bluetooth unpair "$2" && echo "Device has been removed" ;;
  connect) address "$2" || return 1; echo "Android connects headphones, keyboards and the like itself: do it in its Bluetooth settings.${NL}For a serial connection: vm-bluetooth connect $2" >&2; return 1 ;;
  discoverable) [ "$2" = off ] || vm bluetooth visible 180 ;;
  trust|untrust) echo "Changing $2 $1 succeeded" ;;
  agent|default-agent|pairable) echo "Android asks about pairing itself" ;;
  version) echo "vm-bluetooth, in place of bluetoothctl" ;;
  help) printf '%s\n' "list, show, devices [Paired|Connected], scan on|off|le|bredr, info ADDRESS," "pair ADDRESS, remove ADDRESS, power on|off, discoverable on, quit" "More, such as serial connections and low-energy devices: vm-bluetooth --help" ;;
  *) echo "Invalid command: $1. help lists what works on this phone; vm-bluetooth can do more." >&2; return 1 ;;
  esac
}

# A prompt like the real one. A search goes on in the background and tells what it finds.
conversation() {
  asks=$(mktemp "${TMPDIR:-/tmp}/bluetoothctl.XXXXXX") || exit 1; scan=; told=0
  trap '[ -n "$scan" ] && kill "$scan" 2>/dev/null; rm -f "$asks"' EXIT; trap 'exit 130' INT TERM HUP
  news() { n=$(wc -l < "$asks"); [ "$n" -gt "$told" ] && { tail -n +$((told + 1)) "$asks" | each device '[NEW] '; told=$n; }; }
  while :; do
    news
    [ -t 0 ] && printf '[bluetooth]# '
    IFS= read -r line || break
    set -f; set -- $line; set +f
    news
    case $1 in quit|exit) break ;; scan) [ "$2" = off ] || { : > "$asks"; told=0; }; control "$@" ;; *) control "$@" ;; esac
  done
}

# ---- hcitool, hciconfig, rfcomm ----
hcitool() {
  [ "$1" = -i ] && shift 2
  c=$1; [ $# -gt 0 ] && shift
  case $c in
  dev) printf 'Devices:\n\thci0\t%s\n' $OWN ;;
  scan) t=12; for o; do case $o in --length=*) t=$(( ${o#*=} * 128 / 100 )) ;; esac; done
    echo "Scanning ..."; vm bluetooth scan --classic --tsv -t $t | each found ;;
  inq) echo "Inquiring ..."; vm bluetooth scan --classic --tsv | each asked ;;
  lescan) echo "LE Scan ..."; vm bluetooth scan --le --tsv -t 0 | each heard ;;
  name) address "$1" && vm bluetooth info "$1" --classic | sed -n 's/^Name: *//p' ;;
  info) address "$1" && vm bluetooth info "$1" ;;
  con) echo "Connections:"; vm bluetooth list --tsv | each linked ;;
  ''|-h|--help) printf '%s\n' "hcitool, through the app: dev, scan [--length=N], inq, lescan, name ADDRESS, info ADDRESS, con" "More: vm-bluetooth --help" ;;
  *) sorry "$c" ;;
  esac
}

hciconfig() {
  case $1 in hci*) [ "$1" = hci0 ] || { echo "Can't get device info: No such device" >&2; exit 1; }; shift ;; -a) shift ;; esac
  case $1 in
  ''|-a|name|features) vm bluetooth state --tsv | awk -F '\t' -v a=$OWN '{ print "hci0:\tType: Primary  Bus: Android\n\tBD Address: " a "\n\t" ($1 == "on" ? "UP RUNNING PSCAN" ($3 == "visible" ? " ISCAN" : "") : "DOWN") "\n\tName: \x27" $2 "\x27" }' ;;
  up) vm bluetooth on ;; down) vm bluetooth off ;; piscan) vm bluetooth visible 180 ;;
  *) sorry "$1" ;;
  esac
}

rfcomm() {
  while :; do case $1 in -i) shift 2 ;; -r|-A|-E|-M|--raw) shift ;; *) break ;; esac; done
  c=${1:-show}; n=${2#/dev/}; n=${n#rfcomm}
  case $c in
  show|-a) "$here/vm-bluetooth" bind | awk '/^\/dev/ { sub("/dev/", ""); print $1 ": " $2 " clean" }' ;;
  bind) address "$3" && vm bluetooth bind "$3" "$n" ${4:+--channel} $4 > /dev/null ;;
  release|unbind) vm bluetooth release "$n" ;;
  connect) address "$3" || exit 1
    vm bluetooth bind "$3" "$n" ${4:+--channel} $4 > /dev/null || exit 1
    up=; trap '[ -n "$up" ] || echo "The connection failed: is the device switched on and near the phone?" >&2; vm bluetooth release "$n"' EXIT; trap 'exit 0' INT TERM HUP
    exec 3<> "/dev/rfcomm$n"   # ends this script if it fails
    up=1; echo "Connected /dev/rfcomm$n to $3${NL}Press CTRL-C for hangup"
    while grep -qx "rfcomm$n" /run/vm/rfcomm/* 2>/dev/null; do sleep 1; done; echo "Disconnected" ;;
  listen|watch) echo "rfcomm: here this is: vm-bluetooth listen" >&2; exit 1 ;;
  *) printf '%s\n' "rfcomm, through the app: show, bind N ADDRESS [CHANNEL], connect N ADDRESS [CHANNEL], release N|all" "More: vm-bluetooth --help" ;;
  esac
}

# ---- notify-send, xdg-open ----
# The real one works when a desktop has a service for messages; otherwise the message appears on the phone.
message() {
  [ -n "$real" ] && [ -n "$DBUS_SESSION_BUS_ADDRESS" ] && "$real" "$@" 2>/dev/null && exit 0
  id=; quiet=; print=; wait=; title=; text=; plain=; n=0; set -- "$@" "$NL"
  while [ "$1" != "$NL" ]; do
    [ -z "$plain" ] || { n=$((n + 1)); [ $n = 1 ] && title=$1; [ $n = 2 ] && text=$1; shift; continue; }
    case $1 in -r|-u|-A|-t|-i|-c|-h|-a|-n|--replace-id|--urgency|--action|--expire-time|--icon|--category|--hint|--app-name|--app-icon)
      [ "$2" != "$NL" ] || { echo "Missing argument for $1" >&2; exit 1; } ;; esac
    case $1 in
    -r|--replace-id) id=$2; shift ;; --replace-id=*) id=${1#*=} ;;
    -u|--urgency) [ "$2" = low ] && quiet=1; shift ;; --urgency=low) quiet=1 ;;
    -p|--print-id) print=1 ;; -w|--wait) wait=1 ;; --) plain=1 ;;
    -A|--action) wait=1; set -- "$@" "-b$2"; shift ;; --action=*) wait=1; set -- "$@" "-b${1#*=}" ;;
    -h|--hint) case $2 in *synchronous:*) id=${2##*:} ;; esac; shift ;;   # volume keys and the like: the new message replaces the old one
    -t|-i|-c|-a|-n|--expire-time|--icon|--category|--app-name|--app-icon) shift ;;
    -\?|--help) echo "notify-send, through the app: notify-send [-u low] [-r ID] [-p] [-A KEY=BUTTON] TITLE [TEXT]"; exit 0 ;;
    -v|--version) echo "notify-send, through the app"; exit 0 ;;
    -e|--transient|--*=*) ;;
    *) n=$((n + 1)); [ $n = 1 ] && title=$1; [ $n = 2 ] && text=$1 ;;
    esac
    shift
  done
  shift   # what is left are the buttons
  [ $n = 0 ] && { echo "No summary specified." >&2; exit 1; }
  [ -n "$print" ] && { [ -n "$id" ] || id=$(($(date +%s) % 100000 * 10 + $$ % 10)); echo "$id"; }
  if [ $# -gt 0 ]; then b=; for o; do b=$b${b:+$NL}${o#-b}; done; set --; IFS=$NL; for o in $b; do set -- "$@" -b "$o"; done; unset IFS; fi
  # Services on a desktop show simple HTML; here it is only in the way.
  text=$(printf '%b' "$text" | sed 's/<[^>]*>//g; s/&lt;/</g; s/&gt;/>/g; s/&quot;/"/g; s/&amp;/\&/g')
  exec "$here/vm-notify" ${id:+--id} ${id:+"send$id"} ${quiet:+--silent} ${wait:+--wait} "$@" -t "$title" -- "${text:- }"
}

# A desktop knows its own programs for files. Links go to the phone's browser when Linux has none. VM_STANDIN: what is asked here must not ask back.
show() {
  [ "$1" = -- ] && shift
  case $1 in ''|--help|--manual) echo "xdg-open { file | URL }, through the app: vm-open --help"; [ -n "$1" ]; exit ;; --version) echo "xdg-open, through the app"; exit 0 ;; esac
  if [ -n "$DISPLAY$WAYLAND_DISPLAY" ]; then
    [ -n "$VM_STANDIN" ] && real=
    case $1 in
    http:*|https:*|www.*) for b in x-www-browser firefox firefox-esr chromium google-chrome brave-browser epiphany falkon; do
      command -v $b >/dev/null 2>&1 && { export VM_STANDIN=1; exec "${real:-$b}" "$1"; }; done ;;
    *) [ -n "$VM_STANDIN" ] || for o in "$real" "gio open" exo-open; do
      [ -n "$o" ] && command -v ${o% *} >/dev/null 2>&1 && VM_STANDIN=1 $o "$1" 2>/dev/null && exit 0; done ;;
    esac
  fi
  exec "$here/vm-open" "$1"
}

case $me in
notify-send) message "$@" ;;
xdg-open) show "$@" ;;
*)
  # A machine with a chip of its own, such as an adapter on a phone with real root, needs no help.
  for a in /sys/class/bluetooth/hci*; do [ -e "$a" ] && [ -n "$real" ] && exec "$real" "$@"; done
  case $me in
  hcitool|hciconfig|rfcomm) $me "$@" ;;
  bluetoothctl)
    while :; do case $1 in --timeout|-t) time=$2; shift 2 ;; --timeout=*) time=${1#*=}; shift ;; --agent|-a) shift 2 ;; --monitor|-m) shift ;; --version|-v) set -- version ;; --help|-h) set -- help ;; *) break ;; esac; done
    [ $# -gt 0 ] && { control "$@"; exit; }
    conversation ;;
  *) echo "$me is not one of the programs that this stands in for" >&2; exit 1 ;;
  esac ;;
esac
