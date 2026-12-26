#!/bin/bash
# Reads a Linux ISO or squashfs image from standard input and writes its files as tar to standard output.
# Managed by the Virtual Machine app, which rewrites this file at every start.
set -o pipefail
if ! command -v bsdtar >/dev/null || ! command -v sqfs2tar >/dev/null; then
  export DEBIAN_FRONTEND=noninteractive
  { apt-get update && apt-get install -y --no-install-recommends libarchive-tools squashfs-tools-ng; } </dev/null >&2 \
    || { echo "The tools for reading this image could not be downloaded. Check the internet connection." >&2; exit 1; }
fi
T=$(mktemp -d /var/tmp/vm-import.XXXXXX) || exit 1
trap 'rm -rf "$T"' EXIT
# Every tool must read from the start, so open the file by its own path. Without one, keep a copy.
IN=$(readlink /proc/self/fd/0)
[ -f "$IN" ] && [ -r "$IN" ] || { IN=$T/image; cat > "$IN" || exit 1; }
if [ "$(head -c4 "$IN" | tr -d '\0')" = hsqs ]; then
  sqfs2tar -X "$IN"; exit
fi
bsdtar -tf "$IN" 2>/dev/null | grep -E '^(\./)?(casper|live)/[^/]+\.squashfs$' > "$T/list"
# Images are stacked: "a.squashfs" is the base and "a.b.squashfs" adds to it. Leave out the installer and language layers.
pick() { grep -E "(^|/)(casper|live)/$1\.squashfs$" "$T/list" | head -1; }
for base in filesystem minimal ubuntu-server-minimal; do [ -n "$(pick $base)" ] && break; base=; done
[ -n "$base" ] || { echo "There is no ready-made system in this image. Use a live or server image." >&2; exit 1; }
for l in "$base" "$base\.standard" "$base\.ubuntu-server"; do
  f=$(pick "$l"); [ -n "$f" ] || continue
  echo "Reading $f" >&2
  bsdtar -xOf "$IN" "$f" > "$T/layer" && sqfs2tar -X "$T/layer" || exit 1
done
