#!/bin/sh
# Java plans with a quarter of the memory it sees, and it sees the whole phone's. This tells it what the machine has, so a big program slows down instead of being closed.
# Used as java by the Virtual Machine app, which rewrites this file.
[ -x /usr/bin/java ] || { echo "Java is not installed yet. Install it with: apt install default-jre" >&2; exit 127; }
exec /usr/bin/java -XX:MaxRAM="$(awk '/^MemTotal/ { print $2 }' /proc/meminfo)k" -XX:MaxRAMPercentage=40 "$@"
