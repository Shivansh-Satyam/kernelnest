#!/bin/bash
# Fills in app/src/<abi> (PRoot, its libraries, the PTY bridge, the Ubuntu image) from ../toolchain.
set -e
P="$(cd "$(dirname "$0")/.." && pwd)"; T="$P/../toolchain"; I="$1"   # $1: folder with the unpacked Termux packages
CC="$T/sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
one(){ # flavor abi termuxArch target ubuntuArch
  J="$P/app/src/$1/jniLibs/$2"; mkdir -p "$J" "$P/app/src/$1/assets"
  cp "$I/proot_5.1.107.105_$3/proot" "$J/libproot.so"; cp "$I/proot_5.1.107.105_$3/loader" "$J/libproot_loader.so"
  cp "$I/libtalloc_2.6.0_$3/libtalloc.so.2.6.0" "$J/libtalloc.so"; cp "$I/libandroid-shmem_0.7_$3/libandroid-shmem.so" "$J/"
  "$CC" --target=$4-linux-android30 -shared -fPIC -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 -Wl,-soname,libtermux.so -s \
     -o "$(cygpath -m "$J")/libtermux.so" "$(cygpath -m "$P")/native/termux.c"
  cp "$T/dl/ubuntu-base-24.04.5-base-$5.tar.gz" "$P/app/src/$1/assets/rootfs.bin"; echo "$1 ready"; }
one arm64 arm64-v8a aarch64 aarch64 arm64 & a=$!; one x64 x86_64 x86_64 x86_64 amd64 & b=$!; wait $a; wait $b
cp "$I/terminal-emulator-0.118.0.jar" "$T/dl/terminal-view-0.118.0.aar" "$P/app/libs/"
