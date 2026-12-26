#!/bin/sh
# Installs programming languages: vm-lang list [--fast] | size [ID...] | get ID... | remove ID | lib ID NAME. Lines that start with @@ are for the app.
# Installed by the Virtual Machine app, which rewrites this file at every start.
share=/usr/local/share/virtual-machine table=/usr/local/share/virtual-machine/languages.tsv
state=/var/lib/vm-lang cache=/var/cache/vm-lang log=/tmp/vm-lang.log
export LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l PIP_BREAK_SYSTEM_PACKAGES=1 PIP_ROOT_USER_ACTION=ignore PIP_DISABLE_PIP_VERSION_CHECK=1
[ -d /var/lib/vm-lang ] && [ -d /var/cache/vm-lang ] || mkdir -p /var/lib/vm-lang /var/cache/vm-lang
TAB='	'

# The only way in which this script deletes folders: what it unpacked itself, and its own test folders.
wipe() { case $1 in *..*) ;; /opt/[a-z]*|/tmp/vm-lang-[A-Za-z0-9]*) rm -rf -- "$1";; esac; }

ID= VERSION_CODENAME= PRETTY_NAME=; . /etc/os-release 2>/dev/null
id=$ID code=$VERSION_CODENAME; [ "$id" = kali ] && code=kali
family=; case " $ID ${ID_LIKE:-} " in *" ubuntu "*) family=ubuntu;; *" debian "*) family=debian;; esac
case $(uname -m) in aarch64|arm64) arch=arm64;; x86_64) arch=amd64;; *) arch=other;; esac
mgr=; for m in apt-get:apt apk:apk pacman:pacman dnf:dnf zypper:zypper; do command -v "${m%:*}" >/dev/null 2>&1 && { mgr=${m#*:}; break; }; done
glibc=; ls /lib/ld-musl-* >/dev/null 2>&1 || glibc=1

# Reads one line of the table into variables. Fields are never empty there, because the shell would skip an empty one.
load() {
  row=$(awk -F '\t' -v id="$1" '$1 == id { gsub(/\t/, "\n"); print }' $table); [ -n "$row" ] || return 1
  { read -r id_; read -r label; read -r check; read -r mb_load; read -r mb_size; read -r packages; read -r libget; read -r needs; read -r a_version; read -r a_dir; read -r a_links; read -r a_libc; read -r a_url; read -r a_sum; read -r a_bytes; read -r s_name; read -r s_input; read -r special; } <<END
$row
END
  pkgs=$(choose "$packages")
}
# The packages for this system out of "apt=a b;apt:trixie=c;". The most exact entry counts. A dash means that there are none for it.
choose() {
  for k in "$mgr:$code" "$mgr:$id" "$mgr:$family" "$mgr"; do
    case ";$1" in *";$k="*) r=";$1"; r=${r#*";$k="}; r=${r%%;*}; echo "${r:--}"; return;; esac
  done; echo -
}
# Programs, files and patterns, all of them needed. a|b: one of them.
ready() {
  for want in $1; do
    ok=; old=$IFS; IFS='|'; for one in $want; do case $one in /*) for f in $one; do [ -e "$f" ] && ok=1; done;; *) command -v "$one" >/dev/null 2>&1 && ok=1;; esac; done; IFS=$old
    [ -n "$ok" ] || return 1
  done
}

indexed() { case $mgr in apt) ls /var/lib/apt/lists/*Packages* >/dev/null 2>&1;; apk) ls /var/cache/apk/APKINDEX* /etc/apk/cache/APKINDEX* 2>/dev/null | grep -q .;; pacman) ls /var/lib/pacman/sync/*.db >/dev/null 2>&1;; *) true;; esac; }
index_file() { case $mgr in apt) echo /var/lib/apt/lists;; apk) echo /var/cache/apk;; pacman) echo /var/lib/pacman/sync;; dnf) echo /etc/dnf;; zypper) echo /etc/zypp;; esac; }
all_packages() { awk -F '\t' -v m="$mgr" '{ n = split($6, e, ";"); for (i = 1; i < n; i++) if (index(e[i], m "=") == 1 || index(e[i], m ":") == 1) { k = split(substr(e[i], index(e[i], "=") + 1), w, " "); for (j = 1; j <= k; j++) if (!(w[j] in seen)) { seen[w[j]] = 1; print w[j] } } }' $table; }
# What this system offers, with versions. Asked once for all languages and kept until the package index or our table changes.
known() {
  k=$cache/known.$mgr
  [ -s "$k" ] && [ "$k" -nt $table ] && [ ! "$(index_file)" -nt "$k" ] && return
  all=$(all_packages)
  case $mgr in
    apt) apt-cache policy $all | awk '/^[^ ]/ { p = $1; sub(/:$/, "", p) } /^  Candidate:/ && $2 != "(none)" { print p, $2 }';;
    apk) apk policy $all | awk '/^[^ ]/ { p = $1 } /^  [^ ].*:$/ { sub(/:$/, "", $1); if (p) print p, $1; p = "" }';;
    pacman) pacman -Si $all 2>/dev/null | awk '/^Name / { p = $3 } /^Version / { print p, $3 }';;
    dnf) dnf -q repoquery --latest-limit 1 --qf '%{name} %{version}\n' $all 2>/dev/null | grep . | sort -u;;
    zypper) zypper -q search -s --match-exact $all 2>/dev/null | awk -F ' *[|] *' '$3 == "package" { print $2, $4 }' | sort -u;;
  esac > "$k.new" 2>/dev/null
  [ -s "$k.new" ] && mv "$k.new" "$k"
}
have() { # names and versions of installed packages
  case $mgr in
    apt) dpkg-query -W -f='${db:Status-Status} ${Package} ${Version}\n' "$@" 2>/dev/null | sed -n 's/^installed //p';;
    apk) awk -F: '/^P:/ { p = $2 } /^V:/ { print p, $2 }' /lib/apk/db/installed;;
    pacman) pacman -Q;;
    *) rpm -qa --qf '%{NAME} %{VERSION}\n';;
  esac | sort
}

list() {
  [ "$1" = --fast ] || { indexed && known; }
  k=$cache/known.$mgr; [ -s "$k" ] && indexed || k=/dev/null
  t=$cache/list.$$
  # Every program costs time here, so what is installed is only asked again when that changed.
  h=$cache/have.$mgr; case $mgr in apt) b=/var/lib/dpkg/status;; apk) b=/lib/apk/db/installed;; pacman) b=/var/lib/pacman/local;; *) b=;; esac
  [ -n "$b" ] && [ -s "$h" ] && [ "$h" -nt "$b" ] && [ "$h" -nt $table ] || have $(all_packages) > "$h"
  # Which are ready is a question for the shell, everything else is done in one go.
  while IFS=$TAB read -r i n check rest; do [ "$check" != - ] && ready "$check" && echo "$i"; done < $table > "$t.ready"
  cat $state/*.size > "$t.taken" 2>/dev/null
  awk -F '\t' -v OFS='\t' -v K="$k" -v H="$h" -v R="$t.ready" -v S=$cache/sizes -v T="$t.taken" -v keys="$mgr:$code,$mgr:$id,$mgr:$family,$mgr" -v glibc="$glibc" -v here="${PRETTY_NAME:-This system}" -v fast="$1" '
    function clean(v) { sub(/^[0-9]+:/, "", v); sub(/[-+~].*/, "", v); return v }
    BEGIN {
      while ((getline l < K) > 0) { split(l, w, " "); offer[w[1]] = w[2]; some = 1 }
      while ((getline l < H) > 0) { split(l, w, " "); have[w[1]] = w[2] }
      while ((getline l < R) > 0) ready[l] = 1
      while ((getline l < S) > 0) { split(l, w, " "); down[w[1]] = w[2]; disk[w[1]] = w[3] }
      while ((getline l < T) > 0) { split(l, w, " "); taken[w[1]] = w[2] }
      split(keys, key, ",")
    }
    {
      if ($18 == "preview") { print $1, "ready", "built in", "", ""; next }
      p = "-"; n = split($6, e, ";"); found = 0
      for (i = 1; i <= 4 && !found; i++) for (j = 1; j < n && !found; j++) { q = index(e[j], "="); if (substr(e[j], 1, q - 1) == key[i]) { p = substr(e[j], q + 1); found = 1 } }
      m = split(p, w, " "); v = $9 != "-" ? $9 : clean(($1 in ready) && (w[1] in have) ? have[w[1]] : offer[w[1]])
      if ($1 == "java") sub(/^1\./, "", v)
      if ($1 in ready) { print $1, "ready", v, fast ? "" : 0, fast ? "" : ($1 in taken ? taken[$1] : $5 * 1000000); next }
      why = ""
      if (!found || p == "") { if ($13 == "-") why = here " has no package for it." }
      else if (some) for (i = 1; i <= m; i++) if (!(w[i] in offer) && !(w[i] in have)) why = here " has no package for it."
      if ($9 != "-" && $13 == "-") why = "There is no version for this processor."
      if ($12 == "glibc" && !glibc) why = "It needs a machine with Ubuntu, Debian or Kali."
      if (why) print $1, "none", why, "", ""
      else print $1, "get", v, fast ? "" : ($1 in down ? down[$1] : $4 * 1000000), fast ? "" : ($1 in disk ? disk[$1] : $5 * 1000000)
    }' $table
  rm -f "/var/cache/vm-lang/list.$$.ready" "/var/cache/vm-lang/list.$$.taken"
}

# Progress for the app. It never goes back.
now=0
at() { [ "$1" -gt "$now" ] && now=$1; echo "@@ $ID_ $now $2"; }
fail() { echo "@@ $ID_ failed $*"; }
why() { # what went wrong, in plain words, from what the package manager said
  t=$(tail -n 60 $log 2>/dev/null)
  case $t in
    *"o space left"*|*"enough free space"*|*"ot enough space"*|*"Disk quota"*) echo "The storage is full. Free some space on the phone and try again.";;
    *"403 "*|*" 403"*|*"orbidden"*|*"unexpected size"*|*"Hash Sum mismatch"*) echo "This network blocks the download. Try again with mobile data or another Wi-Fi.";;
    *"ould not get lock"*|*"nable to acquire"*|*"nable to lock"*|*"is locked by"*) echo "Another installation is still running. Try again when it is done.";;
    *"ould not resolve"*|*"emporary failure"*|*"etwork is unreachable"*|*"ould not connect"*|*"onnection timed out"*|*"onnection refused"*|*"onnection failed"*|*"temporary error"*|*"network error"*|*"ailed to connect"*|*"nable to connect"*|*"Curl error"*|*"ailed retrieving"*|*"onnection reset"*|*"ransfer closed"*|*"NewConnectionError"*|*"ENOTFOUND"*|*"EAI_AGAIN"*) echo "There is no internet connection. Connect the phone and try again.";;
    *"nable to locate"*|*"no installation candidate"*|*"target not found"*|*"no such package"*|*"o match for"*) echo "${1:-This system does not offer it any more. Update the machine and try again.}";;
    *"404 "*) echo "${1:-The list of packages is too old. Update the machine and try again.}";;
    *) echo "${1:-The installation did not work. Try again, and look at the last lines above if it fails once more.}";;
  esac
}

busy() { # an installation in this machine. Those in another one have their files in the folder of that machine
  me=$(sed -n 's|.* /[^ ]*/files/\([^/ ]*\)/.*|/files/\1/|p' /proc/self/maps 2>/dev/null | head -n 1)
  for p in $(grep -lxE 'apt|apt-get|dpkg|aptitude|unattended-upgr|apk|pacman|dnf|dnf5|zypper' /proc/[0-9]*/comm 2>/dev/null); do grep -qF "${me:-/}" "${p%comm}maps" 2>/dev/null && return 0; done; return 1
}
unlock() { rm -f /var/lib/vm-lang/lock/pid; rmdir /var/lib/vm-lang/lock 2>/dev/null; }
lock() { # one at a time, and not together with an installation in a terminal
  n=0
  until mkdir /var/lib/vm-lang/lock 2>/dev/null; do
    kill -0 "$(cat /var/lib/vm-lang/lock/pid 2>/dev/null || echo 999999999)" 2>/dev/null || { [ $n = 0 ] && sleep 1; kill -0 "$(cat /var/lib/vm-lang/lock/pid 2>/dev/null || echo 999999999)" 2>/dev/null || { unlock; n=1; continue; }; }
    [ $((n % 15)) = 0 ] && at 0 "Waiting for another installation"; n=$((n + 1)); sleep 1
  done
  echo $$ > /var/lib/vm-lang/lock/pid; trap unlock EXIT; trap 'exit 130' INT TERM HUP
  n=0; while busy && [ $n -lt 1800 ]; do [ $((n % 15)) = 0 ] && at 0 "Waiting for another installation"; n=$((n + 1)); sleep 1; done
}
# Runs a command, shows and keeps what it says, and gives back its exit code. File descriptor 3 is for progress, which $1 turns into lines for the app.
watched() {
  filter=$1; shift; echo 1 > $state/code
  { { { "$@" 3>&4; echo $? > $state/code; } 2>&1 | tee -a $log >&5; } 4>&1 | awk -v id="$ID_" -v from="$from" -v to="$to" -v now="$now" -v last="$now" "$filter"'
    function show(part, text) { p = int(from + (to - from) * part / 100); if (p > to) p = to; if (p > now) now = p; if (now != last || text != said) { print "@@ " id " " now " " text; fflush(); last = now; said = text } }' >&5; } 5>&1
  [ "$now" -ge "$to" ] || now=$to
  return "$(cat $state/code)"
}
APT_LINES='/^dlstatus:/ { split($0, a, ":"); show(a[3] * 0.45, "Downloading") } /^pmstatus:/ { split($0, a, ":"); show(45 + a[3] * 0.55, "Installing") }'
APK_LINES='{ split($0, a, "/"); if (a[2] > 0) show(100 * a[1] / a[2], "Installing") }'
NONE='{ }'

refresh() { # the list of packages, if there is none or it is older than a week
  if [ "$1" != now ] && indexed; then case $mgr in apt) [ -n "$(find /var/lib/apt/lists -maxdepth 1 -name '*Release' -mtime -7 2>/dev/null | head -1)" ] && return;; apk) ;; *) return;; esac; fi
  at 1 "Looking for packages"; from=1 to=5
  case $mgr in
    apt) watched "$NONE" apt-get update -o DPkg::Lock::Timeout=600;;
    apk) watched "$NONE" apk update;;
    pacman) watched "$NONE" pacman -Sy --noconfirm;;
  esac
}
install() { # packages...  between $from and $to percent
  at "$from" "Preparing"
  case $mgr in
    apt) watched "$APT_LINES" apt-get install -y --no-install-recommends -o APT::Status-Fd=3 -o DPkg::Lock::Timeout=600 -o Dpkg::Options::=--force-confold -o Dpkg::Use-Pty=0 -o Acquire::Retries=3 "$@";;
    apk) watched "$APK_LINES" apk add --progress-fd 3 -t ".vm-lang-$ID_" "$@";;
    pacman) watched "$NONE" pacman -S --needed --noconfirm "$@";;
    dnf) watched "$NONE" dnf install -y --setopt=install_weak_deps=False "$@";;
    zypper) watched "$NONE" zypper --non-interactive install --no-recommends "$@";;
    *) echo "There is no package manager here." > $log; return 1;;
  esac
}
download() { # the maker's own archive, checked, into its folder. Goes on where it stopped.
  part=$cache/$a_sum.part start=$now
  if [ "$(sha256sum "$part" 2>/dev/null | cut -d' ' -f1)" != "$a_sum" ]; then
    curl -fsSL --retry 3 --connect-timeout 30 -C - -o "$part" "$a_url" 2>> $log & c=$!
    while kill -0 $c 2>/dev/null; do s=$(stat -c %s "$part" 2>/dev/null || echo 0); at $((start + (88 - start) * (s / 1000) / (a_bytes / 1000 + 1))) "Downloading"; sleep 1; done
    wait $c || { tail -n 2 $log; return 1; }
    [ "$(sha256sum "$part" | cut -d' ' -f1)" = "$a_sum" ] || { : > "$part"; reason="The download was damaged. Try again."; return 1; }
  fi
  at 88 "Unpacking"; new=$a_dir.new; wipe "$new"; mkdir -p "$new"
  case $a_url in *.zip) unzip -q "$part" -d "$new";; *) tar -xf "$part" -C "$new" --no-same-owner;; esac 2>> $log || { wipe "$new"; tail -n 2 $log; return 1; }
  # Archives have one folder with everything in it.
  set -- "$new"/*; wipe "$a_dir"; mv "$1" "$a_dir" && wipe "$new" && rm -f "/var/cache/vm-lang/$a_sum.part"
  [ "$a_links" = - ] || for l in $a_links; do ln -sf "$a_dir/$l" "/usr/local/bin/${l##*/}"; done
}
room() { free=$(df -Pm /usr 2>/dev/null | awk 'NR == 2 { print $4 }'); [ -z "$free" ] || [ "$free" -gt "$1" ]; }   # MB: false if the phone has less
weight() { # KB that the packages take whose names come in. Other apps write to the same storage, so its free space tells little
  case $mgr in
    apt) n=$(cat); [ -z "$n" ] || dpkg-query -W -f='${Installed-Size}\n' $n 2>/dev/null | awk '{ s += $1 } END { print s + 0 }';;
    apk) awk -F: 'NR == FNR { w[$1] = 1; next } /^P:/ { p = $2 } /^I:/ && (p in w) { s += $2 } END { print int(s / 1024) }' - /lib/apk/db/installed;;
    pacman) n=$(cat); [ -z "$n" ] || pacman -Qi $n 2>/dev/null | awk '/^Installed Size/ { s += $4 * ($5 == "MiB" ? 1024 : $5 == "GiB" ? 1048576 : $5 == "B" ? 0 : 1) } END { print int(s) }';;
    *) n=$(cat); [ -z "$n" ] || rpm -q --qf '%{SIZE}\n' $n 2>/dev/null | awk '{ s += $1 } END { print int(s / 1024) }';;
  esac
}
sample() { # runs the language's example, to be sure that everything works together
  d=$(mktemp -d /tmp/vm-lang-XXXXXX); cp "$share/samples/$ID_/$s_name" "$d/"
  printf "$s_input" > "$d/.input"; VM_PICTURES=$d timeout 400 vm-run --input "$d/.input" "$d/$s_name" > "$d/.out" 2>&1; r=$?
  [ $r = 0 ] || tail -n 20 "$d/.out" | tee -a $log
  wipe "$d"; return $r
}

get() {
  ID_=$1 now=0 reason=; : > $log
  load "$1" || { fail "There is no language with this name."; return 1; }
  [ "$special" = preview ] && { echo "@@ $1 done"; return 0; }
  [ "$a_version" != - ] && [ "$a_url" = - ] && { fail "There is no version for this processor."; return 1; }
  [ "$a_libc" = glibc ] && [ -z "$glibc" ] && { fail "It needs a machine with Ubuntu, Debian or Kali."; return 1; }
  [ "$pkgs$a_url" = -- ] && { fail "${PRETTY_NAME:-This system} has no package for it."; return 1; }
  # What is there may be broken or half of it, so its example decides.
  ready "$check" && at 1 "Trying it out" && sample > /dev/null && { echo "@@ $1 100 Ready"; echo "@@ $1 done"; return 0; }
  { : > $log
    room $((mb_size + mb_load + 100)) || { fail "The storage is full. It needs about $((mb_size + mb_load + 100)) MB, and $free MB are free."; return 1; }
    refresh || indexed || { fail "$(why)"; return 1; }
    [ "$pkgs" = - ] && pkgs=
    if [ "$a_url" != - ]; then
      command -v curl >/dev/null || pkgs="$pkgs curl"
      [ -n "$(ls /etc/ssl/certs 2>/dev/null | head -1)" ] || pkgs="$pkgs ca-certificates"
      case $a_url in *.xz) command -v xz >/dev/null || { [ $mgr = apt ] && pkgs="$pkgs xz-utils" || pkgs="$pkgs xz"; };; esac
    fi
    from=5 to=88; [ "$a_url" = - ] || to=$((5 + 83 * mb_load / (mb_load + a_bytes / 1000000 + 1) / 2))
    have > $state/before
    if [ -n "$pkgs" ]; then
      install $pkgs || { grep -qE '404 |nable to locate|target not found|failed retrieving' $log && refresh now && : > $log && install $pkgs; } || { note; fail "$(why)"; return 1; }
    fi
    note
    [ "$a_url" = - ] || { download || { fail "${reason:-$(why "The download did not work. Try again.")}"; return 1; }; echo "$a_dir" > "$state/$1.dir"; }
    hash -r 2>/dev/null
    ready "$check" || { fail "$(why "It was installed, but its main program is missing. Try again.")"; return 1; }
    [ "$a_url" = - ] || new_kb=$((${new_kb:-0} + $(du -sk "$a_dir" | cut -f1)))
    [ "${new_kb:-0}" = 0 ] || echo "$1 $((new_kb * 1024))" > "$state/$1.size"
  }
  at 92 "Trying it out"
  sample || { fail "It is installed, but its example did not run. Try again, or remove it and install it once more."; return 1; }
  now=100; echo "@@ $1 100 Ready"; echo "@@ $1 done"
}
note() { # remembers which packages were not there before, so that only these are ever removed
  have | cut -d' ' -f1 > $state/after; cut -d' ' -f1 $state/before | sort > $state/names
  sort $state/after | comm -13 $state/names - > $state/new; new_kb=$(weight < $state/new); cat $state/new >> $state/added; sort -u -o $state/added $state/added
  [ -z "$pkgs" ] || echo $pkgs | tr ' ' '\n' > "$state/$ID_.asked"
}

remove() {
  ID_=$1 now=0; : > $log
  load "$1" || { fail "There is no language with this name."; return 1; }
  ready "$check" || [ -e "$state/$1.asked" ] || [ -e "$state/$1.dir" ] || { echo "@@ $1 done"; return 0; }
  [ "$special" != preview ] && { [ -e "$state/$1.asked" ] || [ -e "$state/$1.dir" ]; } || { fail "It was in this machine before, so it stays."; return 1; }
  at 5 "Looking what can go"
  if [ -e "$state/$1.dir" ]; then
    wipe "$(cat "$state/$1.dir")"
    [ "$a_links" = - ] || for l in $a_links; do f=${l##*/}; [ -L "/usr/local/bin/$f" ] && [ ! -e "/usr/local/bin/$f" ] && rm -f "/usr/local/bin/$f"; done
    rm -f "/var/lib/vm-lang/$1.dir"
  fi
  touch $state/added "$state/$1.asked"; mv "$state/$1.asked" $state/going
  # What this language asked for, came only for a language, and no other language asked for.
  cat $state/*.asked 2>/dev/null | sort -u > $state/others
  sort -u $state/going | comm -12 - $state/added | comm -23 - $state/others > $state/free
  from=20 to=90 r=0
  case $mgr in
    apt) [ ! -s $state/free ] || apt-mark auto $(cat $state/free) >/dev/null 2>&1
      gone=$(apt-get -s autoremove -o APT::AutoRemove::RecommendsImportant=false -o APT::AutoRemove::SuggestsImportant=false 2>/dev/null | awk '/^(Remv|Purg) / { print $2 }' | sort -u | comm -12 - $state/added)
      [ -z "$gone" ] || watched "$APT_LINES" apt-get remove --purge -y -o APT::Status-Fd=3 -o DPkg::Lock::Timeout=600 -o Dpkg::Use-Pty=0 $gone || r=1;;
    apk) for v in ".vm-lang-$1" ".vm-lang-$1-libs"; do ! grep -q "^$v\b" /etc/apk/world || watched "$NONE" apk del "$v" || r=1; done;;
    pacman) [ ! -s $state/free ] || watched "$NONE" pacman -Rsu --noconfirm $(cat $state/free) || r=1;;
    *) # one by one, as rpm refuses what something else needs. Again and again, because that may go next.
      more=1; while [ -n "$more" ]; do more=; for p in $(comm -23 $state/added $state/others); do rpm -q "$p" >/dev/null 2>&1 && rpm -e "$p" 2>/dev/null && more=1; done; done;;
  esac
  [ $r = 0 ] || { mv $state/going "$state/$1.asked"; fail "$(why "It could not be removed. Try again.")"; return 1; }
  have | cut -d' ' -f1 | sort | comm -12 - $state/added > $state/after; mv $state/after $state/added
  rm -f "/var/lib/vm-lang/$1.size"; hash -r 2>/dev/null
  if ready "$check"; then echo "Another language or program needs $label, so its files stay for now."; fi
  echo "@@ $1 100 Removed"; echo "@@ $1 done"
}

lib() {
  ID_=$1 now=0; : > $log; load "$1" || { fail "There is no language with this name."; return 1; }
  shift; [ "$libget" != - ] || { fail "$label has no libraries to install here."; return 1; }
  [ $# -gt 0 ] || { fail "Type the name of a library."; return 1; }
  ready "$check" || { fail "Install $label first."; return 1; }
  for n; do case $n in -*|*[!A-Za-z0-9@._/:+~=\<\>\[\]-]*|"") fail "$n is not the name of a library."; return 1;; esac; done
  extra=$(choose "$needs")
  if [ "$needs" != - ] && [ "$extra" != - ]; then
    miss=$(have > $state/names; for p in $extra; do grep -q "^$p " $state/names || echo "$p"; done)
    if [ -n "$miss" ]; then
      refresh; have > $state/before; main=$ID_ from=5 to=50
      [ $mgr = apk ] && ID_=$main-libs; install $miss || { ID_=$main; fail "$(why)"; return 1; }; ID_=$main
      pkgs=$({ cat "$state/$ID_.asked" 2>/dev/null; echo "$miss"; } | sort -u); note
    fi
  fi
  at 50 "Installing"; from=50 to=99
  for n; do watched "$NONE" sh -c "$(case $libget in *\"%s\"*) printf %s "$libget" | sed "s|%s|$n|g";; *) printf %s "$libget" | sed 's|%s|"$1"|g';; esac)" sh "$n" || { fail "$(why "$n could not be installed. Check its name.")"; return 1; }; done
  echo "@@ $ID_ 100 Ready"; echo "@@ $ID_ done"
}

bytes() { awk '{ gsub(/,/, ""); u = $2; print int($1 * (u ~ /^[kK]/ ? 1000 : u ~ /^M/ ? 1000000 : u ~ /^G/ ? 1000000000 : 1)) }'; }
size() { # the exact numbers for this machine. list shows them from then on. Without a name it asks for all that can be installed, about a second each
  [ $# -gt 0 ] || set -- $(list --fast | awk -F '\t' '$2 == "get" { print $1 }')
  for i; do
    load "$i" && [ "$special" != preview ] || continue
    d=0 s=0
    if [ $mgr = apt ] && [ "$pkgs" != - ] && indexed; then
      t=$(/usr/bin/apt-get install --no-install-recommends --assume-no $pkgs 2>/dev/null)
      d=$(echo "$t" | sed -nE 's/^ *(Need to get|Download size:) ([0-9.,]+ [kMG]?B).*/\2/p' | head -1 | bytes); s=$(echo "$t" | sed -nE 's/^ *(After this operation,|Space needed:) ([0-9.,]+ [kMG]?B).*/\2/p' | head -1 | bytes)
    fi
    [ "$a_url" = - ] || { d=$((${d:-0} + a_bytes)); s=$((mb_size * 1000000)); }
    [ "${s:-0}" -gt 0 ] || continue
    { grep -v "^$i " $cache/sizes 2>/dev/null; echo "$i ${d:-0} $s"; } > $cache/sizes.new; mv $cache/sizes.new $cache/sizes
    printf '%s\t%s\t%s\n' "$i" "${d:-0}" "$s"
  done
}

[ -r $table ] || { echo "The list of languages is missing. Restart the app." >&2; exit 1; }
do=$1; [ $# -gt 0 ] && shift
case $do in
  list) list "$@";;
  size) size "$@";;
  get) [ $# -gt 0 ] || exit 2; ID_=$1; lock; r=0; for i; do get "$i" || r=1; done; exit $r;;
  remove) [ $# -gt 0 ] || exit 2; ID_=$1; lock; r=0; for i; do remove "$i" || r=1; done; exit $r;;
  lib) [ $# -gt 0 ] || exit 2; ID_=$1; lock; lib "$@";;
  *) echo "Use it like this: vm-lang list, vm-lang get python, vm-lang remove python, vm-lang lib python requests" >&2; exit 2;;
esac
