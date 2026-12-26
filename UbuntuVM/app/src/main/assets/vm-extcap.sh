#!/bin/sh
# Managed by the Virtual Machine app.
# Adds the phone's traffic to the interfaces of Wireshark and tshark. They run every program in this folder and ask it what it can record:
# https://www.wireshark.org/docs/wsdg_html_chunked/ChCaptureExtcap.html
grep -q '^Uid:[[:space:]]*0[[:space:]]' /proc/self/status && exit 0   # really root: Wireshark sees the network cards themselves
do= iface= fifo= filter= check=
while [ $# -gt 0 ]; do
  o=$1 v=
  case $o in
    --extcap-interface=*|--fifo=*|--extcap-capture-filter=*) v=${o#*=} o=${o%%=*} ;;
    --extcap-interface|--fifo|--extcap-capture-filter) v=$2; [ $# -gt 1 ] && shift ;;
  esac
  case $o in
    --extcap-interfaces|--extcap-dlts|--extcap-config|--capture) do=$o ;;
    --extcap-interface) iface=$v ;;
    --fifo) fifo=$v ;;
    --extcap-capture-filter) filter=$v check=1 ;;
  esac
  shift
done
case $do in
  --extcap-interfaces)
    echo "extcap {version=1.0}{display=Traffic of this phone}"
    echo "interface {value=vm-linux}{display=Linux programs (this phone)}"
    echo "interface {value=vm-phone}{display=Whole phone}"
    exit 0 ;;
esac
case $iface in vm-linux) phone= ;; vm-phone) phone=--phone ;; *) echo "Unknown interface \"$iface\"" >&2; exit 1 ;; esac
case $do in
  --extcap-dlts) echo "dlt {number=12}{name=RAW}{display=Raw IP}" ;;
  --extcap-config) ;;   # nothing to choose, so a double click starts
  --capture)
    [ -n "$fifo" ] || { echo "Where to? --fifo is missing" >&2; exit 1; }
    exec /usr/local/bin/vm-capture -q -w "$fifo" $phone "$filter" ;;
  *) [ -z "$check" ] || vm-packets --check "$filter" 2>&1 ;;   # Wireshark takes any text for a mistake in the filter
esac
