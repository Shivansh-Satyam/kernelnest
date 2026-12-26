#!/bin/sh
# On phones with an older Linux kernel, systemd's tool does not find its files by name, only by their path, and then packages such as gvfs cannot be set up.
# So this looks for them itself, in the same places and the same order.
# Installed as systemd-tmpfiles by the KernelNest app, which rewrites this file at every start.
real=/usr/bin/systemd-tmpfiles
[ -x $real ] || exit 0
n=$#
while [ "$n" -gt 0 ]; do
  a=$1; shift; n=$((n - 1))
  case "$a" in
  */*|-*) ;;
  *.conf) for d in /etc/tmpfiles.d /run/tmpfiles.d /usr/local/lib/tmpfiles.d /usr/lib/tmpfiles.d; do [ -e "$d/$a" ] && { a=$d/$a; break; }; done ;;
  esac
  set -- "$@" "$a"
done
exec $real "$@"
