#!/bin/sh
# Many phones have an older Linux kernel than systemd's tool accepts, and then packages such as udev cannot be set up.
# This tries systemd's tool first, and otherwise creates the users and groups itself.
# Installed as systemd-sysusers by the Virtual Machine app, which rewrites this file at every start.
real=/usr/bin/systemd-sysusers
[ -x $real ] && $real "$@" 2>/dev/null && exit 0
set -f
files=
for a in "$@"; do case "$a" in -?*) ;; *) files="$files $a" ;; esac; done
[ -n "$files" ] || files=$(set +f; cd /usr/lib/sysusers.d 2>/dev/null && echo *.conf)
number() { case "$1" in ''|*[!0-9]*) return 1 ;; esac; }
group() { getent group "$1" >/dev/null || { number "$2" && ! getent group "$2" >/dev/null && groupadd -r -g "$2" "$1"; } || getent group "$1" >/dev/null || groupadd -r "$1"; }
for f in $files; do
  case "$f" in
  -) cat ;;
  /*) cat "$f" ;;
  *) for d in /etc/sysusers.d /run/sysusers.d /usr/lib/sysusers.d; do [ -e "$d/$f" ] && { cat "$d/$f"; break; }; done ;;
  esac
done | while read -r line; do
  case "$line" in ''|'#'*) continue ;; esac
  eval "set -- $line"   # the text comes from an installed package; its names can be in quotes
  type=$1 name=$2 id=$3 about=$4 home=$5 shell=$6
  case "$type" in
  g*) group "$name" "$id" ;;
  u*)
    getent passwd "$name" >/dev/null && continue
    uid=${id%%:*}; group "$name" "$uid"
    number "$uid" && ! getent passwd "$uid" >/dev/null && u="-u $uid" || u=
    [ "${home:--}" = - ] && home=/; [ "${shell:--}" = - ] && shell=/usr/sbin/nologin
    useradd -r $u -g "$name" -d "$home" -M -s "$shell" -c "${about#-}" "$name" ;;
  m*) group "$id" -; getent passwd "$name" >/dev/null && usermod -aG "$id" "$name" ;;
  esac
done
exit 0
