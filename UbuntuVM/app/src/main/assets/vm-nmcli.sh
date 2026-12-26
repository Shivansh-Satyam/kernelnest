#!/bin/sh
# Managed by the Virtual Machine app.
# NetworkManager cannot run here, because Android itself looks after the phone's connections. So the app answers the usual questions in its place.
if [ -x /usr/bin/nmcli ] && pidof NetworkManager >/dev/null 2>&1; then exec /usr/bin/nmcli "$@"; fi
exec vm-net nmcli "$@"
