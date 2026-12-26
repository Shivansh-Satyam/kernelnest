#!/bin/sh
# Managed by the Virtual Machine app.
# Android shows no app the phone's network card, so tcpdump, tshark and dumpcap find nothing to listen to. The app can record all the same, see
# vm-capture. This script stands in front of the three: when one of them has to record, it gets the packets from there. Reading files stays as it is.
me=${0##*/}
for at in /usr/bin /usr/sbin /bin /sbin; do real=$at/$me; [ -x "$real" ] && break; done
if [ ! -x "$real" ]; then
  case $me in tshark) what=tshark other=wireshark-cli ;; dumpcap) what=wireshark-common other=wireshark-cli ;; *) what=$me other=$me ;; esac
  how="apt install $what"
  for i in "apk add $what" "pacman -S $other" "dnf install $other"; do command -v "${i%% *}" >/dev/null && how=$i; done
  echo "$me is not installed yet. Install it with: $how" >&2
  exit 127
fi
grep -q '^Uid:[[:space:]]*0[[:space:]]' /proc/self/status && exec "$real" "$@"   # really root: it can do everything itself

# Started by a script in the background, a shell could not react to "kill -INT", which is how such scripts end a recording.
if [ -z "$VM_SIGNALS" ] && grep -q '^SigIgn:.*[2367abef]$' /proc/self/status && env --default-signal=INT true 2>/dev/null; then
  VM_SIGNALS=1 exec env --default-signal=INT "$0" "$@"
fi
unset VM_SIGNALS

# For each: the options that have a value, the ones that say where and how to listen, and the ones with which it does not listen at all.
case $me in
  tcpdump) values=BcCEFGijmMQrsTVwWyzZ mine=iBjyQI idle=rVhdJL ;;
  tshark)  values=aAbBcCdeEfFGHijJKMNoOrRsStTuUwWXyYz mine=i idle=rhvGL ;;
  *)       values=aAbBcCfikNswyZ mine=iBysfpI idle=hvdSZL ;;
esac
iface= card=any snap= filter= list= monitor= listens=1

value() {
  case $1 in
    i) iface=$2 ;;
    s) snap=$2 ;;
    f) filter=$2 ;;
    Q) echo "$me: -Q does not work here. Use a filter instead, such as: src host 192.168.1.20" >&2; exit 1 ;;
  esac
}

# Goes through the options, and keeps those that are not mine. Comes back only when there is nothing to record.
sort_out() {
  n=$# next=
  while [ "$n" -gt 0 ]; do
    a=$1; shift; n=$((n - 1))
    if [ -n "$next" ]; then value "$next" "$a"; next=; continue; fi
    case $a in
      --) set -- "$@" --; while [ "$n" -gt 0 ]; do a=$1; shift; set -- "$@" "$a"; n=$((n - 1)); done ;;
      --interface) next=i ;;
      --interface=*) iface=${a#*=} ;;
      --list-interfaces) list=1 ;;
      --monitor-mode) monitor=1 ;;
      --immediate-mode) ;;
      --buffer-size|--time-stamp-type|--linktype) next=B ;;
      --buffer-size=*|--time-stamp-type=*|--linktype=*) ;;
      --direction|--direction=*) value Q ;;
      --snapshot-length=*) snap=${a#*=}; set -- "$@" "$a" ;;
      --help|--version|--list-*) listens=; set -- "$@" "$a" ;;
      -[!-]*)
        left=${a#-} kept=-
        while [ -n "$left" ]; do
          rest=${left#?}; o=${left%"$rest"}; left=$rest
          case $idle in *"$o"*) listens= ;; esac
          case $o in D) list=1 ;; I) monitor=1 ;; esac
          case $values in *"$o"*) ;; *) case $mine in *"$o"*) ;; *) kept=$kept$o ;; esac; continue ;; esac
          case $mine in
            *"$o"*) if [ -n "$left" ]; then value "$o" "$left"; else next=$o; fi ;;
            *) kept=$kept$o$left
               [ "$o" = s ] && snap=${left:-$1}
               if [ -z "$left" ] && [ "$n" -gt 0 ]; then set -- "$@" "$kept" "$1"; shift; n=$((n - 1)); kept=-; fi ;;
          esac
          left=
        done
        [ "$kept" = - ] || set -- "$@" "$kept" ;;
      *) set -- "$@" "$a" ;;
    esac
  done

  if [ -n "$list" ] && [ $me != tshark ]; then
    echo "1.any (Linux programs on this phone) [Up, Running]"
    echo "2.phone (All apps of this phone) [Up, Running]"
    exit 0
  fi
  [ -n "$listens$monitor" ] && [ -z "$list" ] || return
  case $iface in *mon|mon*|*mon[0-9]) monitor=1 ;; esac
  if [ -n "$monitor" ]; then echo "$me: The phone's own Wi-Fi has no monitor mode. It needs a USB Wi-Fi adapter and the full virtual machine." >&2; exit 1; fi
  case $iface in
    ''|any|linux|1|wl*|eth*|en*|rmnet*|ccmni*|wwan*|tun*|ppp*|rndis*|usb[0-9]*|vm-linux) ;;
    phone|2|vm-phone) card=phone ;;
    lo) echo "$me: What programs in this machine send to each other (lo) cannot be recorded on a phone without root." >&2; exit 1 ;;
    *) [ $me = tcpdump ] || return
       echo "$me: There is no network card named $iface. These work: any (Linux programs), phone (all apps of the phone)." >&2; exit 1 ;;
  esac
  case $me$card in   # tshark gets it from vm-extcap
    tsharkany) exec "$real" -i vm-linux "$@" ;;
    tsharkphone) exec "$real" -i vm-phone "$@" ;;
  esac
  record "$@"
}

record() {
  phone=; [ $card = phone ] && phone=--phone
  # The recording ends when its input does. This script holds the other end, so it also ends if this script is killed.
  d=$(mktemp -d) && mkfifo "$d/end" "$d/packets" "$d/words" || exit 1
  exec 9<>"$d/end"
  trap 'exec 9>&-' INT TERM HUP
  (trap '' INT TERM HUP; exec vm-packets --stdin $phone ${snap:+--snap "$snap"} ${VM_CAPTURE_SECONDS:+--seconds "$VM_CAPTURE_SECONDS"} "$filter" < "$d/end" > "$d/packets" 9>&-) & p=$!
  # In a session of its own, Ctrl+C does not reach it: it first shows what is still on its way.
  own=; command -v setsid >/dev/null && own=setsid
  if [ $me = tcpdump ]; then
    (
      trap '' INT TERM HUP
      exec 9>&-
      while IFS= read -r line; do
        case $line in
          "reading from file -"*) line="$me: listening on $card${line#reading from file -} bytes" ;;
          *"file header bytes, only got 0") continue ;;   # vm-packets has already said why there is nothing
        esac
        printf '%s\n' "$line" >&2
      done < "$d/words"
    ) & w=$!
    $own "$real" -r - "$@" < "$d/packets" 2> "$d/words" 9>&- & t=$!
  else
    $own "$real" -i - "$@" < "$d/packets" 9>&- & t=$!
    w=$t
  fi
  wait $t; code=$?
  while kill -0 $t 2>/dev/null; do wait $t; code=$?; done   # a signal ends only the waiting
  exec 9>&-
  wait $w $p
  rm -rf "$d"
  exit $code
}

sort_out "$@"
exec "$real" "$@"
