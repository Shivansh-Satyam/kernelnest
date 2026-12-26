#!/bin/bash
# Builds Volt, our own small Linux: kernel + initrd for both processor types, into app/src/{arm64,x64}/assets/volt.
#
#   volt/build.sh            build everything
#   volt/build.sh update     first take the current versions of Alpine's packages (rewrites packages.lock), then build
#   volt/build.sh quick      only our own programs and files have changed: keep the unpacked packages of the last build
#
# On the PC: Python 3 and the clang of Android's NDK (it compiles our C programs against Alpine's C library, musl).
# In the PC emulator, over adb as root, in /data/local/tmp/volt-build: the three Linux tools Windows does not have, taken from
# Alpine as well: apk (puts the packages together), mksquashfs and zstd. Nothing is installed anywhere, the folder is removed at the end.
#
# What comes out:  kernel  Alpine's linux-virt (arm64: packed again with zstd, QEMU unpacks that at full speed; x64: as it is)
#                  initrd  1. packed: init and the few drivers needed first   2. as it is: base.sqfs, the read-only system (squashfs, zstd)
set -e
V="$(cd "$(dirname "$0")" && pwd)"; P="$(dirname "$V")"; W="$(cygpath -m "$V" 2>/dev/null || echo "$V")"; APP="$(cygpath -m "$P" 2>/dev/null || echo "$P")/app/src"
BRANCH=3.25; VERSION="$(cat "$V/version")"
CACHE="${VOLT_CACHE:-$P/../toolchain/dl/volt}"; mkdir -p "$CACHE"; CACHE="$(cygpath -m "$CACHE" 2>/dev/null || echo "$CACHE")"
NDK="${NDK:-$P/../toolchain/sdk/ndk/28.2.13676358}"; LLVM="$(echo "$NDK"/toolchains/llvm/prebuilt/*)"; LLVM="$(cygpath -m "$LLVM" 2>/dev/null || echo "$LLVM")"
ADB="${ADB:-$P/../toolchain/sdk/platform-tools/adb.exe}"; DEVICE="${DEVICE:-emulator-5580}"; D=/data/local/tmp/volt-build
PY="${PYTHON:-python}"; export MSYS_NO_PATHCONV=1 PYTHONUTF8=1
pack(){ "$PY" -I "$W/tools/pack.py" "$@"; }
dev(){ "$ADB" -s "$DEVICE" shell "$@"; }
push(){ "$ADB" -s "$DEVICE" push "$@" > "$O/push.log" 2>&1 || { cat "$O/push.log"; return 1; }; }   # adb is talkative
pull(){ # FILE OUT: in pieces, because one long transfer out of the emulator can break the connection for everybody
  local n i=0 t=0; n="$(dev "stat -c %s $1" | tr -d '\r')"; : > "$2"
  while [ "$(stat -c %s "$2")" -lt "$n" ]; do
    "$ADB" -s "$DEVICE" exec-out "dd if=$1 bs=1048576 skip=$i count=1 2>/dev/null" > "$2.part"
    if [ "$(stat -c %s "$2.part")" = $((n - i * 1048576 > 1048576 ? 1048576 : n - i * 1048576)) ]; then cat "$2.part" >> "$2"; i=$((i + 1)); t=0; else t=$((t + 1)); [ $t -lt 10 ] || { echo "$1 did not arrive"; return 1; }; sleep 1; fi
  done; rm -f "$2.part"
  [ "$(dev "sha256sum $1" | cut -c1-64)" = "$(sha256sum "$2" | cut -d' ' -f1 | tail -c 65)" ] || { echo "$1 arrived damaged"; return 1; }; }
O="$CACHE/out"; mkdir -p "$O"

BASE=alpine-baselayout,alpine-baselayout-data,alpine-keys,apk-tools,bash,busybox,busybox-binsh,ca-certificates-bundle,e2fsprogs,e2fsprogs-libs,libapk,libblkid,libcom_err,libcrypto3,libeconf,libncursesw,libssl3,libuuid,musl,nano,nano-syntax,ncurses-terminfo-base,readline,ssl_client,zlib
# The packages the user "has" from the start; the rest came along with them and may go when nothing needs it any more.
WORLD="alpine-baselayout alpine-keys apk-tools bash busybox busybox-binsh ca-certificates-bundle e2fsprogs musl nano nano-syntax ssl_client"
if [ "$1" = update ]; then
  pack lock "$W/packages.lock" $BRANCH kernel:all:linux-virt base:all:$BASE dev:all:musl,musl-dev,linux-headers zones:x86_64:tzdata \
    tool:x86_64:apk-tools-static,busybox-static,squashfs-tools,zstd,zstd-libs,musl,lz4-libs,xz-libs,lzo,zlib
fi
pack fetch "$W/packages.lock" "$CACHE"
of(){ awk -v g=$1 -v a=$2 -v c="$CACHE" '$1==g && $2==a {n=split($3,p,"/"); print c "/" a "/" p[n]}' "$V/packages.lock"; }

# 1. Our own programs. init stands alone (it runs before there is a C library), volt uses the system's.
compile(){ # processor
  local a=$1 y="$CACHE/dev-$1" rt; rt="$(echo "$LLVM"/lib/clang/*/lib/linux/libclang_rt.builtins-$a-android.a)"
  [ -e "$y/usr/lib/libc.a" ] || pack unpack "$y" $(of dev $a)
  local f="--target=$a-linux-musl --sysroot=$y -Os -Wall -Wextra -Werror -s -fuse-ld=lld -nostdlib -ffunction-sections -fdata-sections -fno-asynchronous-unwind-tables -Wl,--gc-sections -Wl,--build-id=none -Wl,-z,max-page-size=4096"
  "$LLVM/bin/clang" $f -static -o "$O/init-$a" "$y/usr/lib/crt1.o" "$y/usr/lib/crti.o" "$W/src/init.c" -L"$y/usr/lib" -lc "$rt" "$y/usr/lib/crtn.o"
  "$LLVM/bin/clang" $f -pie -fPIE -Wl,-dynamic-linker,/lib/ld-musl-$a.so.1 -Wl,-z,relro,-z,now -Wl,--hash-style=gnu -o "$O/volt-$a" "$y/usr/lib/Scrt1.o" "$y/usr/lib/crti.o" "$W"/src/volt*.c "$y/lib/ld-musl-$a.so.1" "$rt" "$y/usr/lib/crtn.o"; }
compile aarch64 & a=$!; compile x86_64 & b=$!; wait $a; wait $b
pack zones $(of zones x86_64) "$O/zones"

# 2. Drivers, our files, and everything the emulator needs.
prepare(){ # processor
  local a=$1
  if [ ! -e "$O/drivers-$a.tar" ] || [ "$V/modules.txt" -nt "$O/drivers-$a.tar" ] || [ "$V/packages.lock" -nt "$O/drivers-$a.tar" ]; then
    rm -rf "$CACHE/kernel-$a" "$O/early-$a"; pack unpack "$CACHE/kernel-$a" $(of kernel $a); pack drivers "$CACHE/kernel-$a" "$LLVM/bin/llvm-objcopy" "$W/modules.txt" "$O/early-$a" "$O/drivers-$a.tar"; fi
  pack overlay "$O/files-$a.tar" "$VERSION" $BRANCH "$W/root" "$O/volt-$a=usr/bin/volt:755" "$O/zones=usr/lib/volt/zones:644"
  echo "$WORLD" | tr ' ' '\n' > "$O/world"; }
prepare aarch64 & a=$!; prepare x86_64 & b=$!; wait $a; wait $b
[ -e "$O/Image" ] && [ "$O/Image" -nt "$V/packages.lock" ] || pack image "$CACHE/kernel-aarch64/boot/vmlinuz-virt" "$O/Image"

# 3. Put together in the emulator. $D/t holds the tools with their libraries under the names they are looked up by.
if [ "$1" != quick ] || ! dev "[ -d $D/base-x86_64 ]"; then
  dev "rm -rf $D; mkdir -p $D/t $D/aarch64 $D/x86_64 $D/keys"
  rm -rf "$O/tools"; pack unpack "$O/tools" $(of tool x86_64); pack unpack "$O/keys" $(of base x86_64 | grep alpine-keys)
  push "$O/tools/." $D/t/; push "$O/keys/usr/share/apk/keys/." $D/keys/
  for a in aarch64 x86_64; do push $(of base $a) $D/$a/; done
  dev "set -e; umask 022; cd $D; chmod -R 755 t; ln -s t/bin/busybox.static bb; cd t/usr/lib; for f in *.so.*.*; do ln -s \$f \${f%.*}; ln -s \$f \$(echo \$f | cut -d. -f1-3) 2>/dev/null || true; done; cd $D
    for a in aarch64 x86_64; do mkdir base-\$a; t/sbin/apk.static --root $D/base-\$a --arch \$a --initdb --no-scripts --no-network --no-cache --keys-dir $D/keys --repositories-file /dev/null add \$a/*.apk > \$a.log 2>&1 || { cat \$a.log; exit 1; }; tail -1 \$a.log; done"
fi
push "$O/drivers-aarch64.tar" "$O/drivers-x86_64.tar" "$O/files-aarch64.tar" "$O/files-x86_64.tar" "$O/world" "$W/tools/base.sh" $D/
dev "[ -e $D/Image ]" || push "$O/Image" $D/
dev "sh $D/base.sh $D" || { echo "The emulator could not put the base together."; exit 1; }

# 4. The two files for the app.
for a in aarch64:arm64 x86_64:x64; do f=${a#*:} a=${a%:*}; A="$APP/$f/assets/volt"; mkdir -p "$A"
  pull $D/$a.sqfs "$O/$a.sqfs"
  e=(); for m in "$O/early-$a"/*.ko; do e+=("$m=m/${m##*/}:644"); done
  pack cpio "$O/$a.plain" "$O/$a.early" dev/ console proc/ sys/ run/ base/ disk/ new/ m/ "${e[@]}" "$O/init-$a=init:755" -- "$O/$a.sqfs=base.sqfs:644"
  push "$O/$a.early" $D/; dev "cd $D && nice -n 19 ./tool zstd -q -f --ultra -22 $a.early"; pull $D/$a.early.zst "$O/$a.early.zst"
  # The packed part is filled up with zeros so that the next one starts where the kernel looks for it.
  "$PY" -I -c "import sys; a,b,o=sys.argv[1:]; a=open(a,'rb').read(); open(o,'wb').write(a+bytes(-len(a)%512)+open(b,'rb').read())" "$O/$a.early.zst" "$O/$a.plain" "$A/initrd"
done
pull $D/Image.zst "$O/Image.zst"; pack zboot "$O/Image.zst" "$APP/arm64/assets/volt/kernel"
cp "$CACHE/kernel-x86_64/boot/vmlinuz-virt" "$APP/x64/assets/volt/kernel"; chmod 644 "$APP"/*/assets/volt/*
[ -n "$VOLT_KEEP" ] || dev "rm -rf $D"
ls -l "$APP"/*/assets/volt/* | awk '{print $5, $NF}'
