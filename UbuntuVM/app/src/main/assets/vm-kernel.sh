#!/bin/sh
# Gets this machine a Linux kernel of its own from its own distribution, for "Start with its own kernel" in the Virtual Machine app.
# Managed by the Virtual Machine app, which rewrites this file at every start.
say() { printf '\n\033[1;33m== %s\033[0m\n' "$1"; }
fail() { printf '\n\033[1;31m%s\033[0m\n' "$1"; exit 1; }
retry() { for n in 1 2 3; do "$@" && return 0; echo "That did not finish. Trying again..."; sleep 4; done; return 1; }
# The app makes the small memory disk that a kernel starts from itself, so the distribution's big one is not needed.
export DEBIAN_FRONTEND=noninteractive INITRD=No
APT="apt-get -y -o Acquire::Retries=3 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
. /etc/os-release 2>/dev/null
online="Check the internet connection and the free storage, and try again."

need() { command -v apt-get >/dev/null || command -v apk >/dev/null || fail "The app can get a kernel for Kali, Debian, Ubuntu and Alpine only."; }

# Kernel packages insist on a tool that makes memory disks. This empty package stands in for it where none is installed.
stand_in() {
  dpkg-query -W -f '${Provides} ${Package} ${Status}\n' 2>/dev/null | grep ' installed$' | grep -qE 'linux-initramfs-tool|initramfs-tools |dracut ' && return
  d=$(mktemp -d) && mkdir "$d/DEBIAN" && printf 'Package: vm-memory-disk\nVersion: 1\nArchitecture: all\nMaintainer: Virtual Machine app <none@localhost>\nProvides: linux-initramfs-tool\nDescription: Stands in for a memory disk tool\n The Virtual Machine app makes the memory disk for this kernel itself.\n' > "$d/DEBIAN/control" \
    && chmod 755 "$d" "$d/DEBIAN" && dpkg-deb -b "$d" "$d.deb" >/dev/null && dpkg -i "$d.deb" >/dev/null; rm -rf "$d" "$d.deb"
}

# Packages that not every distribution has, or only in a section that is switched off.
extra() { for p in "$@"; do apt-cache show "$p" >/dev/null 2>&1 && $APT install --no-install-recommends "$p"; done; return 0; }

case "$1" in
install)
  need
  say "Getting the kernel of ${NAME:-this system}"
  if command -v apk >/dev/null; then retry apk update && retry apk add linux-virt iproute2 || fail "The kernel could not be installed. $online"
  else
    retry apt-get update || fail "The list of packages could not be loaded. $online"
    stand_in
    case "$ID" in ubuntu) k=linux-image-virtual ;; *) k=linux-image-$(dpkg --print-architecture) ;; esac
    retry $APT install --no-install-recommends "$k" udev kmod iproute2 iputils-ping || fail "The kernel could not be installed. $online"
    extra iw usbutils wireless-regdb firmware-ath9k-htc firmware-realtek
    apt-get clean
  fi
  say "The kernel is ready"
  ;;
wifi)   # firmware and drivers for more USB Wi-Fi adapters
  need
  command -v apk >/dev/null && { apk add linux-firmware-ath9k_htc linux-firmware-rtlwifi linux-firmware-mediatek iw; exit; }
  apt-get update || fail "The list of packages could not be loaded. $online"
  [ "$ID" = ubuntu ] && extra "linux-modules-extra-$(ls /usr/lib/modules | sort -V | tail -1)" linux-firmware
  extra firmware-ath9k-htc firmware-realtek firmware-misc-nonfree firmware-mediatek iw usbutils wireless-regdb
  say "Unplug the adapter and plug it in again"
  ;;
remove)
  need
  say "Removing the kernel. The machine and its files stay"
  if command -v apk >/dev/null; then apk del linux-virt; else
    apt-get -y purge $(dpkg-query -W -f '${Package} ${Status}\n' 'linux-image*' 'linux-modules*' 'linux-binary*' 'linux-base-*' vm-memory-disk 2>/dev/null | sed -n 's/ install ok installed$//p') && apt-get clean
  fi
  ;;
status)
  echo "Running now: $(uname -r)"
  for d in /usr/lib/modules/* /lib/modules/*; do [ -e "$d/modules.dep" ] && echo "Installed:   ${d##*/}"; done | sort -u
  ;;
*) printf 'vm-kernel install   gets this machine a Linux kernel of its own (about 120 MB)\nvm-kernel wifi      adds firmware for more USB Wi-Fi adapters\nvm-kernel remove    removes the kernel again\nvm-kernel status    shows which kernels are there\nTo use it, open the menu of this machine in the app and choose "Start with its own kernel".\n' ;;
esac
