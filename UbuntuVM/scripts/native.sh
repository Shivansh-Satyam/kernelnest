#!/bin/bash
# Builds the small programs that run inside the machines, for both processor types, into app/src/<flavor>/assets.
set -e
P="$(cd "$(dirname "$0")/.." && pwd)"; CC="${NDK:-$P/../toolchain/sdk/ndk/28.2.13676358}/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
W="$(cygpath -m "$P")"
one(){ # flavor target abi
  A="$W/app/src/$1/assets"; F="--target=$2-linux-android30 -O2 -Wall -Wextra -s"
  J="$W/app/src/$1/jniLibs/$3"
  "$CC" $F -static -o "$A/vm-hw" "$W/native/vm-hw.c"
  # Parts of the app itself. The C library that Android has is right for them.
  part(){ local n=$1; shift; "$CC" $F -shared -fPIC -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,-soname,lib$n.so -o "$J/lib$n.so" "$@"; }
  part vmcamera -O3 "$W/native/pixels.c"     # the camera's pictures in the formats of Linux
  part vmserial "$W/native/serial.c"
  part vmpty "$W/native/pty.c"
  part capture "$W/native/capture.c"         # records network traffic, see Capture.java
  # For the real virtual machine: the guest's first program, a library for QEMU, and the relay behind its extra terminals. The last two run in Android.
  "$CC" $F -static -o "$A/vm-init" "$W/native/vm-init.c"
  part engine -fno-builtin -U_FORTIFY_SOURCE -D_GNU_SOURCE "$W/native/engine.c"
  "$CC" $F -fPIE -pie -Wl,-z,max-page-size=16384 -o "$J/libconsole.so" "$W/native/console.c"
  # What programs of the machine load has no C library of its own: it uses the program's. That rules out what only Android's library offers.
  X="-shared -fPIC -nostdlib -fvisibility=hidden -fno-stack-protector -fno-builtin -U_FORTIFY_SOURCE -D_GNU_SOURCE -Wl,-z,max-page-size=16384 -Wl,--hash-style=gnu -Wl,--build-id=none"
  [ $2 = aarch64 ] && X="$X -mno-outline-atomics"
  "$CC" $F $X -Wl,-soname,vm-shim.so -o "$A/vm-shim.so" "$W/native/shim.c" "$W"/native/shim_{camera,serial,net,tty,usb,screen}.c
  # vm-alsa.so also needs ALSA's own library, which every program that loads it has. An empty one with that name stands in for it here.
  D="$(mktemp -d)"; T="$(cygpath -m "$D")"
  grep -oE 'snd_[a-z_]+\((io|ctl|const void|void) \*' "$W/native/alsa.c" | sed 's/(.*/(void) {}/; s/^/void /' | sort -u | grep -v 'vm_open' > "$D/asound.c"
  "$CC" $F $X -fvisibility=default -Wl,-soname,libasound.so.2 -o "$T/libasound.so" "$T/asound.c"
  "$CC" $F $X -Wl,-soname,vm-alsa.so -o "$A/vm-alsa.so" "$W/native/alsa.c" "$T/libasound.so"
  rm "$D/asound.c" "$D/libasound.so"; rmdir "$D"
  echo "$1: $(stat -c '%n %s' "$P/app/src/$1/assets/vm-hw" "$P/app/src/$1/assets/vm-shim.so" "$P/app/src/$1/assets/vm-alsa.so" | sed 's#.*/##' | tr '\n' ' ')"; }
one arm64 aarch64 arm64-v8a & a=$!; one x64 x86_64 x86_64 & b=$!; wait $a; wait $b
