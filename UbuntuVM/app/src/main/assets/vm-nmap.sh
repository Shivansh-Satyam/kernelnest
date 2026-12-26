#!/bin/sh
# Managed by the Virtual Machine app.
# Android refuses raw packets to apps, so nmap must not think it is really root; Kali sets the first variable, which would say so.
# Its usual way of watching connections (epoll) stops with "Unable to register IOD" here; poll works.
[ -x /usr/bin/nmap ] || { echo "nmap is not installed yet. Install it with: apt install nmap" >&2; exit 127; }
unset NMAP_PRIVILEGED
export NMAP_UNPRIVILEGED=1
exec /usr/bin/nmap --nsock-engine poll "$@"
