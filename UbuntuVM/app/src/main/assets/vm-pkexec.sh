#!/bin/sh
# Programs ask pkexec to run something as root after a password. Everyone is root in this machine, and the service that asks cannot run here.
# Managed by the Virtual Machine app, which rewrites this file.
while :; do
  case "$1" in
  --user|-u) shift 2 ;;
  --disable-internal-agent|--keep-cwd) shift ;;
  --version) echo "pkexec version 0 (stand-in of the Virtual Machine app)"; exit ;;
  *) break ;;
  esac
done
[ $# -gt 0 ] || { echo "usage: pkexec PROGRAM [ARGUMENTS...]" >&2; exit 127; }
exec "$@"
