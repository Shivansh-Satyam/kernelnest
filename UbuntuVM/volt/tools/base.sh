# Runs in the PC emulator (called by build.sh): turns the unpacked packages, the drivers and our files into the read-only base.
umask 022; D=$1; cd "$D" || exit 1
bb=$D/t/bin/busybox.static
# tool NAME ...: a program of Alpine with its own C library, which Android does not have
printf '#!/system/bin/sh\nt=$1; shift; exec %s/t/lib/ld-musl-x86_64.so.1 --library-path %s/t/usr/lib %s/t/usr/bin/$t "$@"\n' $D $D $D > tool; chmod 755 tool
# Gently: the emulator has other work to do.
renice -n 19 $$ >/dev/null 2>&1
[ Image.zst -nt Image ] || ./tool zstd -q -f --ultra -22 --long=27 -T2 Image || exit 1
for a in aarch64 x86_64; do
  r=$D/root-$a; rm -rf $r; cp -a base-$a $r && chmod 755 $r || exit 1
  $bb tar -C $r -xf drivers-$a.tar && $bb tar -C $r -xf files-$a.tar || exit 1
  $bb depmod -b $r "$(ls $r/lib/modules)" || exit 1
  # What busybox does when it is installed for real: a link for every command that has no program of its own.
  $bb cat $r/etc/busybox-paths.d/* | while read -r p; do p=$r/${p#/}; [ -e "$p" ] || [ -L "$p" ] || { mkdir -p "${p%/*}"; ln -s /bin/busybox "$p"; }; done
  cp world $r/etc/apk/world; echo $a > $r/etc/apk/arch
  $bb sed -i 's#^root:\(.*\):/bin/[a-z]*$#root:\1:/bin/bash#' $r/etc/passwd
  cat $r/etc/os-release | $bb sed -n 's/^VERSION_ID=//p' > $r/etc/volt/release
  mkdir -p $r/disk $r/home $r/media $r/usr/share/nano $r/var/log/volt; rm -rf $r/var/log/apk.log $r/var/cache/apk/* $r/usr/lib/engines-3 $r/usr/lib/bash $r/usr/lib/e2initrd_helper $r/etc/motd $r/etc/issue $r/etc/inittab
  chmod 700 $r/root; chmod 1777 $r/tmp; [ -L $r/var/run ] || { rm -rf $r/var/run; ln -s /run $r/var/run; }
  # Big blocks pack better, small ones are read faster: 256 KB is where both are good.
  rm -f $a.sqfs; ./tool mksquashfs $r $a.sqfs -no-xattrs -no-progress -quiet -no-exports -comp zstd -Xcompression-level 22 -b 256K -processors 2 >$a.log 2>&1 || { cat $a.log; exit 1; }
done
