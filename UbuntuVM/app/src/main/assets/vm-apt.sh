#!/bin/sh
# An installation that was cut off, for example because its session was closed, makes apt refuse everything after it. This finishes it first.
# Installed as apt and apt-get by the Virtual Machine app, which rewrites this file at every start.
me=/usr/bin/${0##*/}
d=/var/lib/dpkg
if { [ -n "$(ls $d/updates 2>/dev/null)" ] || grep -qE '^Status: [a-z]+ reinstreq ' $d/status 2>/dev/null; } && ! grep -qx dpkg /proc/[0-9]*/comm 2>/dev/null; then
  printf '\033[1;33mAn earlier installation was interrupted. Finishing it first.\033[0m\n' >&2
  { DEBIAN_FRONTEND=noninteractive dpkg --configure -a
    /usr/bin/apt-get check -qq || DEBIAN_FRONTEND=noninteractive /usr/bin/apt-get -f install -y --no-install-recommends; } >&2
fi
# The app starts a kernel with a small memory disk of its own, so a new kernel needs no big one.
export INITRD=No
exec "$me" "$@"
