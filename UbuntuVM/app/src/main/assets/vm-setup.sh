#!/bin/sh
# Brings a machine up to date and adds what was chosen when it was created. Safe to run again.
# Managed by the Virtual Machine app, which rewrites this file at every start.
say() { printf '\n\033[1;33m== %s\033[0m\n' "$1"; }
fail() { printf '\n\033[1;31m%s\033[0m\n' "$1"; exit 1; }
retry() { for n in 1 2 3; do "$@" && return 0; echo "That did not finish. Trying again..."; sleep 4; done; return 1; }
export DEBIAN_FRONTEND=noninteractive
APT="apt-get -y -o Acquire::Retries=3 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"

say "Updating the system"
if command -v apt-get >/dev/null; then
  dpkg --configure -a; retry apt-get update && retry $APT full-upgrade
elif command -v dnf >/dev/null; then retry dnf -y upgrade
elif command -v pacman >/dev/null; then { [ -s /etc/pacman.d/gnupg/pubring.gpg ] || { pacman-key --init && pacman-key --populate; }; }; retry pacman -Syu --noconfirm
elif command -v apk >/dev/null; then retry apk update && retry apk upgrade
elif command -v zypper >/dev/null; then retry zypper -n dup
elif command -v xbps-install >/dev/null; then xbps-install -Syu xbps; retry xbps-install -Syu
fi || fail "The updates could not be installed. Check the internet connection and try again."

# What people reach for first and minimal images leave out. Not worth failing the setup for.
command -v apt-get >/dev/null && $APT install --no-install-recommends nano less net-tools iproute2 iputils-ping

# Kali's own shell, as on every Kali. Only once: a shell that was chosen later stays.
if grep -q '^ID=kali' /etc/os-release && [ ! -e /var/lib/vm-zsh ]; then
  $APT install --no-install-recommends zsh zsh-autosuggestions zsh-syntax-highlighting && {
    [ -e "$HOME/.zshrc" ] || cp /etc/skel/.zshrc "$HOME/.zshrc"
    grep -q '^root:.*:/bin/\(ba\)\?sh$' /etc/passwd && usermod -s /usr/bin/zsh root
    touch /var/lib/vm-zsh; }
fi
[ ! -x /usr/local/bin/vm-wrap ] || /usr/local/bin/vm-wrap

# Desktops from before the systems had their own look get it with the updates.
[ -e /var/lib/vm-desktop-ready ] && command -v apt-get >/dev/null && { say "Checking the desktop's look"; /usr/local/bin/vm-desktop look; }

for part in "$@"; do
  case "$part" in
  desktop) say "Installing the desktop"; /usr/local/bin/vm-desktop install || exit 1 ;;
  top10|default|large|everything) say "Installing Kali's tools"; /usr/local/bin/vm-tools set "$part" || exit 1 ;;   # goes on where it was after a break
  esac
done
command -v apt-get >/dev/null && apt-get clean
say "Everything is ready" 
