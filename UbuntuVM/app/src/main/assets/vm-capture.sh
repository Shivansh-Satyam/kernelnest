#!/bin/sh
# Managed by the Virtual Machine app.
# Records network traffic without root. The app does the recording, and vm-packets brings it here in the format of Wireshark and tcpdump.
help() { cat <<'END'
vm-capture records what goes over the network. It needs no root.

  vm-capture -w FILE        records what Linux programs send and receive, until Ctrl+C
  vm-capture                shows the packets as text instead (needs tcpdump)

  --phone                   all apps of the phone, not only Linux programs
  -t SECONDS                ends by itself after this time
  -q                        says nothing except when something goes wrong
  host NAME, port 443, tcp, udp, icmp, src, dst, and, or, not
                            only the packets that match, for example:
                            vm-capture -w web.pcap host kali.org and port 443

Open the file in Wireshark, or read it with: tcpdump -n -r FILE
These work as usual too: tcpdump -i any, tcpdump -i phone, tshark, and Wireshark.
While it records, Android shows a key at the top of the screen, because the app uses
Android's VPN function for this. Nothing is sent to anyone.
END
}
wrong() { echo "$1 See: vm-capture --help" >&2; exit 64; }

file= phone= time= words= say=--verbose card=any
while [ $# -gt 0 ]; do
  case $1 in
    -w) [ $# -gt 1 ] || wrong "After -w comes the name of a file."; file=$2; shift ;;
    -w?*) file=${1#-w} ;;
    -t) [ $# -gt 1 ] || wrong "After -t comes a number of seconds."; time=$2; shift ;;
    -t?*) time=${1#-t} ;;
    --phone) phone=--phone card=phone ;;
    -q) say= ;;
    -h|--help) help; exit 0 ;;
    --) ;;
    -*) wrong "vm-capture does not know $1." ;;
    *) words="$words $1" ;;
  esac
  shift
done
case $time in *[!0-9]*) wrong "\"$time\" is not a number of seconds." ;; esac

if [ -z "$file" ] && [ -t 1 ]; then
  [ -x /usr/bin/tcpdump ] || [ -x /usr/sbin/tcpdump ] || wrong "Choose a file with -w FILE, or install tcpdump to see the packets as text."
  # shellcheck disable=SC2086   # the words of a filter
  VM_CAPTURE_SECONDS=$time exec tcpdump -n -i $card $words
fi
new=
if [ -n "$file" ] && [ "$file" != - ] && [ ! -e "$file" ]; then new=1; fi

# The recording ends when its input does. This script holds the other end, so it also ends if this script is killed.
d=$(mktemp -d) && mkfifo "$d/end" || exit 1
exec 9<>"$d/end"
trap 'exec 9>&-' INT TERM HUP
(
  trap '' INT TERM HUP
  [ -z "$file" ] || [ "$file" = - ] || exec > "$file"
  exec vm-packets --stdin $say $phone ${time:+--seconds "$time"} "$words" < "$d/end" 9>&-
) & p=$!
wait $p; code=$?
while kill -0 $p 2>/dev/null; do wait $p; code=$?; done
rm -rf "$d"
if [ -n "$new" ] && [ ! -s "$file" ]; then rm -f "$file"; fi   # nothing was recorded
exit $code
