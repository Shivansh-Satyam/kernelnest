#!/bin/bash
# Packs the engine of the real virtual machine: QEMU with the libraries it loads (from Termux's packages) as app/src/<flavor>/assets/engine.bin.
# engine.sh FOLDER   The folder holds a64/ and x64/, each with qemu-system-... and lib/, and bios/ with the two files a PC needs to start.
set -e
P="$(cd "$(dirname "$0")/.." && pwd)"; I="$(cd "$1" && pwd)"
B="${NDK:-$P/../toolchain/sdk/ndk/28.2.13676358}/toolchains/llvm/prebuilt/windows-x86_64/bin"
# Remote screens, sound, disks on web servers and the like. The app never uses these parts of QEMU, but it does not start without their libraries.
# Empty ones with the same names take their place. That saves 45 files and 25 MB, and one of them (Berkeley DB, AGPL) may not be shipped with QEMU.
UNUSED="libspice-server.so libcurl.so libssh.so libasound.so libpulse.so libjack.so.0 libjpeg.so.8 libpng16.so libncursesw.so.6 libusbredirparser.so libdw.so.1"

names(){ "$B/llvm-readelf.exe" --dyn-syms "$(cygpath -m "$1")" | awk -v u="$2" 'NF >= 8 && ($7 == "UND") == u { print $8, $4 }'; }
needs(){ "$B/llvm-readelf.exe" -d "$(cygpath -m "$1")" | sed -n 's/.*(NEEDED).*\[\(.*\)\].*/\1/p'; }

empty(){ # library program target: a library in place of this one with the names that the program wants from it
  names "$1" 0 | sed 's/@[^ ]*//' | sort -u > "$1.has"; names "$2" 1 | sed 's/ .*//' | sort -u > "$1.wants"
  awk 'NR == FNR { type[$1] = $2; next } { split($1, n, "@"); if (n[1] in type) print n[1], type[n[1]], n[2] }' "$1.has" "$1.wants" > "$1.use"
  awk '{ print $2 == "OBJECT" ? "long " $1 "[64];" : "long " $1 "(void) { return 0; }" }' "$1.use" > "$1.c"
  awk '$3 { v[$3] = v[$3] $1 "; " } END { for (n in v) print n " { global: " v[n] "};" }' "$1.use" > "$1.map"
  M=; [ -s "$1.map" ] && M="-Wl,--version-script=$(cygpath -m "$1.map")"
  "$B/clang.exe" --target=$3-linux-android30 -O2 -s -w -ffreestanding -fno-builtin -shared -fPIC -nostdlib -Wl,-z,max-page-size=16384 -Wl,-soname,"$(basename "$1")" $M -o "$(cygpath -m "$1")" "$(cygpath -m "$1.c")"
  rm "$1".{has,wants,use,c,map}; }

one(){ # flavor folder program target filter files...
  T="$(mktemp -d)"; cp "$I/$2/$3" "$T/qemu"; mkdir "$T/lib" "$T/all"; cp "$I/$2/lib/"* "$T/all/"; O="$P/app/src/$1/assets/engine.bin"; C=$4; F=$5; shift 5; [ $# = 0 ] || cp "$@" "$T/"
  for l in $UNUSED; do empty "$T/all/$l" "$T/qemu" $C; done
  todo=$(needs "$T/qemu")   # and what those need in turn
  while [ -n "$todo" ]; do next=; for l in $todo; do [ -e "$T/all/$l" ] || continue; mv "$T/all/$l" "$T/lib/"; next="$next $(needs "$T/lib/$l")"; done; todo=$(echo $next); done
  rm -r "$T/all"
  tar -C "$T" --format=ustar --sort=name --owner=0 --group=0 --mode=0755 --mtime=2026-01-01 -cf - . | xz -T1 --check=crc32 $F --lzma2=preset=9e,dict=8MiB > "$O"
  echo "$O $(stat -c %s "$O"), $(ls "$T/lib" | wc -l) libraries, $(du -sm "$T" | cut -f1) MB unpacked"; rm -r "$T"; }
one arm64 a64 qemu-system-aarch64 aarch64 --arm64 & a=$!
one x64 x64 qemu-system-x86_64 x86_64 --x86 "$I/bios/bios-256k.bin" "$I/bios/linuxboot_dma.bin" & b=$!; wait $a; wait $b
