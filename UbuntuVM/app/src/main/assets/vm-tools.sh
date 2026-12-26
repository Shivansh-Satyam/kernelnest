#!/bin/sh
# Kali's tools from the command line, and behind the Tools page of the phone layout. Managed by the KernelNest app, which rewrites this file.
DATA=/usr/local/share/virtual-machine/tools.tsv DIR=/var/cache/vm-tools LISTS=/var/lib/apt/lists LOG=/var/log/vm-tools.log
LIST=$DIR/list
export LC_ALL=C.UTF-8
if [ -t 1 ]; then B='\033[1m' G='\033[1;32m' Y='\033[1;33m' R='\033[1;31m' D='\033[2m' N='\033[0m'; else B= G= Y= R= D= N=; fi
fail() { printf "$R%s$N\n" "$1" >&2; exit 1; }
command -v apt-get >/dev/null || fail "This works on Kali, Debian and Ubuntu. Use this system's own package program here."
kali() { grep -q '^ID=kali' /etc/os-release; }

help_() {
  cat <<END
vm-tools groups            the kinds of tools, and how many there are
vm-tools list [GROUP]      the tools of a group; add --installed for yours only
vm-tools search WORDS      looks in names, descriptions and programs
vm-tools info NAME         what a tool does and what it needs
vm-tools get NAME...       installs tools; --group GROUP installs a whole group
vm-tools remove NAME...    removes tools
vm-tools set NAME          Kali's own sets: top10, default, large, everything
vm-tools open NAME         opens a tool, or shows its help
END
}

# The list is made of the app's own file and the machine's package index, and made again when one of them has changed.
# The index has 80 MB. It is sorted by name, so the few hundred records that matter are found without reading the rest.
fresh() { [ -s $LIST ] && [ ! $DATA -nt $LIST ] && [ ! $LISTS -nt $LIST ]; }
refresh() {
  mkdir -p $DIR && exec 9>$DIR/lock && flock 9
  fresh && return   # someone else has just made it
  perl - $DATA $LISTS "$(kali && echo kali)" > $LIST.new <<'PERL' && mv $LIST.new $LIST
use strict; use warnings;
my ($data, $lists, $id) = @ARGV; my (@files, %map, %no, @lines, %known, %new);
sub after { my ($f, $at) = @_; my ($b, $x) = ("");   # the first record that begins after a place: its start and name
  sysseek $f->{h}, $at, 0;
  while (sysread $f->{h}, $x, 4096) { $b .= $x; return ($at + $-[1], $2) if $b =~ /\n(Package: (\S+)\n)/ }
  return }
sub record { my ($f, $name, $prefix) = @_; my ($lo, $hi, $b, $x, @r) = ($prefix ? 0 : $f->{lo} // 0, $f->{size}, "");
  # Names are looked up in order, so the search starts at the last one.
  while ($hi - $lo > 8000) { my $mid = int(($lo + $hi) / 2); my ($at, $n) = after($f, $mid); if (defined $at && $n lt $name) { $lo = $at } else { $hi = $mid } }
  $f->{lo} = $lo unless $prefix;
  sysseek $f->{h}, $lo, 0;
  while (sysread $f->{h}, $x, 16384) { $b .= $x;
    while ((my $end = index $b, "\n\n") >= 0) { my $one = substr $b, 0, $end + 1, ""; $b =~ s/^\n+//; my ($n) = $one =~ /^Package: (\S+)/ or next;
      if ($prefix ? index($n, $name) == 0 : $n eq $name) { push @r, $one; return @r unless $prefix } elsif ($n gt $name) { return @r } } }
  return @r }
for my $p (sort glob "$lists/*_Packages $lists/*_Packages.*") {
  my $f = {size => -s $p};
  if ($p !~ /Packages$/) { open $f->{h}, "-|", "/usr/lib/apt/apt-helper", "cat-file", $p or next; $f->{all} = 1 }
  else { open $f->{h}, "<:raw", $p or next; my $last = "";
    for my $i (1 .. 40) { my (undef, $n) = after($f, int($f->{size} * $i / 41)); next unless defined $n; $f->{all} = 1 if $n lt $last; $last = $n } }
  if ($f->{all}) { sysseek $f->{h}, 0, 0 if $p =~ /Packages$/; local $/ = ""; my $h = $f->{h}; while (<$h>) { $f->{r}{$1} //= $_ if /^Package: (\S+)/ } }
  push @files, $f }
sub look { my $n = shift; for my $f (@files) { my ($r) = $f->{all} ? $f->{r}{$n} // () : record($f, $n); return $r if $r } return }
open my $in, "<", $data or die; while (<$in>) { chomp; next if /^#/;
  if (/^=(\S+)\t(\S+)/) { $map{$1} = $2 } elsif (/^-\t(.*)/) { $no{$_} = 1 for split / /, $1 }
  elsif (/^!/) { my ($k, $text, $cmd, $better) = split /\t/; print "$k\t", $cmd && -x "/usr/local/bin/$cmd" ? $better : $text, "\n" }
  elsif (/^@/) { print "$_\n" } else { push @lines, [split /\t/, $_, -1]; $known{$lines[-1][0]} = 1 } }
# What Kali has added to its sets since this app was made.
if ($id) { for my $f (@files) { for my $set ($f->{all} ? map { $f->{r}{$_} } grep { /^kali-(tools|linux)-/ } keys %{$f->{r}} : (record($f, "kali-linux-", 1), record($f, "kali-tools-", 1))) {
  my ($s) = $set =~ /^Package: (\S+)/; next if $s =~ /^kali-linux-(?!headless|default|large|everything|labs)/; my ($d) = $set =~ /^Depends: (.*)/m or next;
  for (split /,/, $d) { my ($n) = map { s/\s*\(.*//r =~ s/^\s+|\s+$//gr } split /\|/; next if $known{$n} || $no{$n} || $n =~ /^(kali|firmware|lib)-?/; $new{$n}{$map{$s}} = 1 if $map{$s}; $new{$n} //= {} } } } }
for my $n (sort keys %new) { my $r = look($n) or next;
  push @lines, [$n, join(",", sort keys %{$new{$n}}) || "more", "", $r =~ /x11::application|libgtk-3-0|libqt6widgets|default-jre\b(?!-headless)/ ? "window" : "", "=", "", ""] }
$_->{lo} = 0 for @files;
for my $l (sort { $a->[0] cmp $b->[0] } @lines) {
  my $r = @files ? look($l->[0]) // "" : ""; my ($size, $kb) = ("", "");
  if ($r) { ($size) = $r =~ /^Size: (\d+)/m; ($kb) = $r =~ /^Installed-Size: (\d+)/m; my ($c) = $r =~ /^Commands: (.*)/m; my ($s) = $r =~ /^Description(?:-en)?: (.*)/m; my %p;
    $l->[5] = join " ", grep { !$p{$_}++ && $_ ne $l->[0] } split(/ /, $l->[5]), split(/,\s*/, $c // "");
    if ($s) { $s =~ s/\t/ /g; $s =~ s/\s*\xF0\x9F..//g; $s =~ s/ \((program|Python 3|metapackage)\)$//; $l->[6] = $s } }
  print join("\t", @$l, $size // "", $kb // "", @files ? ($r ? 1 : 0) : ""), "\n" }
PERL
}
list_() { fresh || refresh || fail "The list of tools could not be made."; }

installed() { dpkg-query -W -f '${db:Status-Status} ${Package}\n' 2>/dev/null | sed -n 's/^installed //p'; }
has() { dpkg-query -W -f '${db:Status-Status}\n' "$1" 2>/dev/null | grep -qx installed; }
field() { awk -F'\t' -v n="$1" -v f="$2" '$1 == n { print $f; exit }' $LIST; }
commands() { dpkg-query -L "$1" 2>/dev/null | sed -nE 's#^/(usr/)?(s?bin|games)/([^/]+)$#\3#p' | sort -u; }
size_() { awk -v b="$1" 'BEGIN { if (b >= 1e9) printf "%.1f GB", b / 1e9; else if (b >= 1e6) printf "%.0f MB", b / 1e6; else if (b >= 1000) printf "%.0f kB", b / 1000; else printf "%d B", b }'; }
# The tools of a group that can still be added.
missing() { installed | awk -F'\t' -v k="$1" 'FILENAME == "-" { have[$0] = 1; next } /^[@!]/ || $1 in have || $10 == "0" { next } index("," $2 ",", "," k ",") { print $1 }' - $LIST; }
group() { grep -q "^@$1	" $LIST || fail "There is no group named $1. See: vm-tools groups"; }

show() { # words, group, yours only
  installed | awk -F'\t' -v words="$1" -v group="$2" -v mine="$3" -v kali="$(kali && echo 1)" -v wide="$(stty size 2>/dev/null </dev/tty | cut -d' ' -f2)" -v g="$(printf "$G")" -v d="$(printf "$D")" -v o="$(printf "$N")" '
    function size(b) { return b == "" ? "" : b >= 1e9 ? sprintf("%.1f GB", b / 1e9) : b >= 1e6 ? sprintf("%.0f MB", b / 1e6) : sprintf("%.0f kB", b / 1000) }
    BEGIN { if (wide < 40) wide = 100; n = split(tolower(words), w, " ") }
    FILENAME == "-" { have[$0] = 1; next }
    /^[@!]/ || group != "" && !index("," $2 ",", "," group ",") || $10 == "0" && !($1 in have) && !kali || mine && !($1 in have) { next }
    { t = tolower($1 " " $6 " " $7); for (i = 1; i <= n; i++) if (!index(t, w[i])) next
      count++; room = wide - 34; text = $7; if (length(text) > room) text = substr(text, 1, room - 3) "..."
      printf "%s%-22s%s %s%9s%s  %s\n", $1 in have ? g : "", $1, o, d, $1 in have ? "yours" : $10 == "0" ? "not here" : size($8), o, text }
    END { if (!count) { print "Nothing found."; exit 1 } printf "%s%d %s%s\n", d, count, count == 1 ? "tool" : "tools", o }' - $LIST
}

# How much has to be downloaded, and how much room it takes, with everything it needs: "BYTES BYTES". Changes nothing.
need() {
  apt-get install -y --print-uris -o Debug::NoLocking=1 "$@" 2>/dev/null | awk '
    function bytes(n, u) { gsub(",", "", n); return n * (u ~ /^G/ ? 1e9 : u ~ /^M/ ? 1e6 : u ~ /^k/ ? 1000 : 1) }
    /^\047/ { get += $3 }
    /disk space will be used|Space needed/ { for (i = 1; i < NF; i++) if ($i ~ /^[0-9.,]+$/) { room = bytes($i, $(i + 1)); break } }
    /newly installed|Installing: [0-9]/ { ok = 1 }
    END { if (!ok) exit 1; printf "%.0f %.0f\n", get, room }'
}

why() { # the reason why it failed, for someone who cannot read what apt says. Kali's servers have no private address: whoever is sent to one meets the network's own page that says no
  if grep -qE '403 +Forbidden|451 +|Redirection .* is forbidden|(Could not connect to |Failed to fetch https?://)(10|192\.168|172\.(1[6-9]|2[0-9]|3[01]))\.' $LOG; then echo "This network blocks security tools, as many colleges and offices do. Use another one, such as mobile data, and try again."
  elif grep -qiE 'enough free space|No space left on device' $LOG; then echo "There is not enough free storage. Delete something and try again."
  elif grep -qE 'Temporary failure|Could not resolve|Network is unreachable|[Cc]onnection timed out|Unable to connect|Could not connect' $LOG; then echo "The server could not be reached. Check the internet connection and try again."
  elif grep -qE 'unexpected size|Hash Sum mismatch|NOSPLIT|404 +Not Found' $LOG; then echo "The server answered with something else than the tool. Try again later or on another network."
  elif grep -q 'Could not get lock' $LOG; then echo "Another installation is still running. Try again when it is finished."
  elif grep -q 'Unable to locate package' $LOG; then echo "There is no package named $(sed -n 's/.*Unable to locate package //p' $LOG | head -1)."
  elif grep -qE 'unmet dependencies|held broken|no installation candidate' $LOG; then echo "It does not fit the programs that are installed now. Install all updates and try again."
  elif grep -qE 'dpkg: error|Sub-process' $LOG; then echo "It was downloaded but could not be set up. The end of $LOG says why."
  else echo "It could not be installed. The end of $LOG says why."; fi
}

# Runs apt and turns its reports into "PERCENT<tab>TEXT" lines for the phone layout, or into one line that counts up in a terminal.
apt_() {
  { { DEBIAN_FRONTEND=noninteractive APT_LISTCHANGES_FRONTEND=none apt-get -y -o APT::Status-Fd=3 -o DPkg::Lock::Timeout=600 -o Acquire::Retries=3 -o APT::Keep-Downloaded-Packages=false \
        -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "$@" </dev/null; echo "end:$?" >&3; } 3>&1 >>$LOG 2>&1; } | perl -e '
    my ($plain, $from, $to, $tty) = @ARGV; my ($last, $text, $code) = (-1, "", 1); $| = 1;   # awk would hold the lines back
    while (<STDIN>) { chomp; my ($kind, undef, $p, $t) = split /:/, $_, 4;
      if ($kind eq "dlstatus") { $p *= .6; $t =~ s/^Retrieving file /Downloading /; $t =~ s/ \((.*) remaining\)/, $1 left/ }
      elsif ($kind eq "pmstatus") { $p = 60 + $p * .4; $t =~ s/ \([a-z0-9]+\)$//; $t = $t =~ /trigger/ ? "Finishing" : $text =~ /^Installing/ ? $text : "Installing" unless $t =~ s/^(Configuring|Preparing to configure|Preparing|Unpacking) /Installing / }
      else { $code = $1 if /^end:(\d+)/; next }
      next if int $p == $last && $t eq $text; ($last, $text) = (int $p, $t);
      if ($plain) { printf "%d\t%s\n", $from + $p * ($to - $from) / 100, $t } elsif ($tty) { printf "\r\033[K%3d%%  %s", $p, substr $t, 0, 44 } }
    print "\r\033[K" if $tty && !$plain; exit $code' "$PLAIN" "${FROM:-0}" "${TO:-100}" "$([ -t 1 ] && echo 1)"
}

update_() { [ -z "$PLAIN" ] || printf '%s\tLooking for the newest versions\n' "${FROM:-0}"; apt-get update -o Acquire::Retries=3 </dev/null >>$LOG 2>&1; }
index_() { ls $LISTS/*_Packages* >/dev/null 2>&1 || update_; }

# Installs names. When it fails, WHY says it in words.
install_() {
  : > $LOG
  index_
  if n=$(need "$@"); then
    room=${n#* } free=$(($(df -Pk / | awk 'END { print $4 }') * 1024))
    [ -n "$PLAIN" ] || printf "$D%s to download, %s on the phone$N\n" "$(size_ "${n% *}")" "$(size_ "$room")"
    # Android itself gets into trouble with less than this.
    [ $((${n% *} + room + 300000000)) -lt $free ] || { WHY="There is not enough free storage. It needs $(size_ $((${n% *} + room))), and the phone has only $(size_ $free) left."; return 1; }
  fi
  apt_ install "$@" && return
  # An index from last week names files that are gone by now, so it gets a new one and one more try.
  if grep -qE '404 +Not Found|unexpected size|Hash Sum mismatch|Unable to locate|no installation candidate|unmet dependencies' $LOG && ! grep -qE '403 +Forbidden' $LOG; then
    : > $LOG; update_; apt_ install "$@" && return
  fi
  WHY=$(why); return 1
}

members() { # what belongs to one of Kali's sets and to the sets inside it
  apt-cache show --no-all-versions "$1" 2>/dev/null | sed -n 's/^Depends: //p' | tr ',' '\n' | while read -r a; do
    for p in $(echo "$a" | sed 's/([^)]*)//g; s/|/ /g'); do
      apt-cache show --no-all-versions "$p" >/dev/null 2>&1 || continue
      case "$p" in kali-linux-*|kali-tools-*|kali-system-*) members "$p" ;; *) echo "$p" ;; esac; break
    done
  done
}

# Whether going on is pointless until the user has done something.
hopeless() { case "$WHY" in *network*|*storage*|*reached*|*running*) return 0 ;; esac; return 1; }

# When the network refuses some of the files, the tools that did arrive completely are still installed. This asks the network for nothing.
ready_() {
  got= not=
  for p; do
    n=$(need "$p") && [ "${n% *}" = 0 ] && apt_ --no-download install "$p" && got="$got $p" || not="$not $p"
  done
  [ -z "$got" ] || WHY="Installed:$got. Blocked by this network:$not. Use another network, such as mobile data, for the rest."
}

# Many tools can take hours. They go in steps, each of which frees its downloads, so this can be stopped at any time and later goes on where it was.
steps_() {
  total=$# bad=
  while [ $# -gt 0 ]; do
    FROM=$((100 * (total - $#) / total)) now=
    for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do [ $# -gt 0 ] && { now="$now $1"; shift; }; done
    TO=$((100 * (total - $#) / total))
    [ -n "$PLAIN" ] || printf "\n$B%s of %s$N %s\n" $((total - $#)) "$total" "$now"
    install_ $now && continue
    case "$WHY" in "This network blocks"*) ready_ $now; return 1 ;; esac
    hopeless && return 1
    # One bad tool must not keep the others away.
    a=$FROM b=$TO all=$(echo $now | wc -w) i=0   # not n: install_ uses that
    for p in $now; do FROM=$((a + (b - a) * i / all)); i=$((i + 1)); TO=$((a + (b - a) * i / all)); install_ $p || { hopeless && return 1; bad="$bad $p"; }; done
  done
}

set_() {
  case "$1" in top10) m=kali-tools-top10 ;; default|large|everything) m=kali-linux-$1 ;; *) fail "These sets exist: top10, default, large, everything" ;; esac
  : > $LOG; index_
  apt-cache show $m >/dev/null 2>&1 || end 1 "Only Kali has these sets."
  [ -n "$PLAIN" ] && printf '0\tLooking up what belongs to it\n' || echo "Looking up what belongs to it..."
  steps_ $({ installed | sed 's/^/+/'; members $m; } | awk '/^\+/ { have[substr($0, 2)] = 1; next } !($0 in have) && !seen[$0]++') || end 1 "$WHY"
  FROM=99 TO=100
  [ -n "$bad" ] || install_ $m || bad=" $m"
  end 0 "Installed${bad:+, without these, which failed:$bad}"
}

end() { # result, words
  if [ "$1" = 0 ]; then [ -n "$PLAIN" ] && printf '100\t%s\n' "$2" || printf "$G%s.$N\n" "$2"; exit 0; fi
  [ -n "$PLAIN" ] && { printf 'failed\t%s\n' "$2"; exit 1; }; fail "$2"
}

PLAIN=
[ "$1" = --plain ] && { PLAIN=1; shift; }
c=$1; [ $# -gt 0 ] && shift
case "$c" in
refresh) fresh || refresh ;;
groups)
  list_; installed | awk -F'\t' 'FILENAME == "-" { have[$0] = 1; next }
    /^@/ { k = substr($1, 2); key[++n] = k; title[k] = $2; next } /^!/ || $10 == "0" && !($1 in have) { next }
    { m = split($2, g, ","); for (i = 1; i <= m; i++) { all[g[i]]++; if ($1 in have) mine[g[i]]++ } }
    END { for (i = 1; i <= n; i++) if (all[key[i]]) printf "%-10s %4d  %s%s\n", key[i], all[key[i]], title[key[i]], mine[key[i]] ? " (" mine[key[i]] " installed)" : "" }' - $LIST ;;
list)
  mine= group=; for a in "$@"; do case "$a" in --installed) mine=1 ;; *) group=$a ;; esac; done
  list_; [ -z "$group" ] || group "$group"
  show "" "$group" "$mine" ;;
search) [ $# -gt 0 ] || fail "What should it look for? For example: vm-tools search dns"; list_; show "$*" ;;
info)
  [ $# = 1 ] || fail "Which tool? For example: vm-tools info whois"
  list_; [ -n "$(field "$1" 1)" ] || { echo "There is no tool with exactly this name. These come close:"; show "$1"; exit; }
  yes=; has "$1" && yes=1
  awk -F'\t' -v n="$1" -v has="$yes" -v b="$(printf "$B")" -v y="$(printf "$Y")" -v o="$(printf "$N")" '
    /^@/ { title[substr($1, 2)] = $2; next } /^!/ { limit[substr($1, 2)] = $2; next }
    $1 == n { printf "%s%s%s\n%s\n\n", b, $1, o, $7; m = split($2, g, ","); s = ""; for (i = 1; i <= m; i++) s = s (i > 1 ? ", " : "") title[g[i]]; print "Group:     " s
      if ($6 != "" && !has) print "Programs:  " $6
      print "Installed: " (has ? "yes" : "no")
      m = split($3, l, ","); for (i = 1; i <= m; i++) print y "Note:      " limit[l[i]] o
      if ($10 == "0" && !has) print y "Note:      There is no version of it for this machine." o }' $LIST
  if [ -n "$yes" ]; then
    p=$(commands "$1" | head -40 | tr '\n' ' '); [ -z "$p" ] || echo "Programs:  $p"
    printf '\n%s\n' "Open it:   vm-tools open $1"
  elif [ "$(field "$1" 10)" != 0 ] && n=$(need "$1"); then printf '\n%s\n' "Get it:    vm-tools get $1   ($(size_ "${n% *}") to download, $(size_ "${n#* }") on the phone)"; fi ;;
size) list_; [ "$1" = --group ] && set -- $(missing "$2"); [ $# -gt 0 ] && need "$@" ;;
get)
  [ $# -gt 0 ] || fail "Which tool? For example: vm-tools get whois"
  list_
  if [ "$1" = --group ]; then
    group "$2"; set -- $(missing "$2")
    [ $# -gt 0 ] || end 0 "Everything in it is already installed"
    steps_ "$@" || end 1 "$WHY"
    end 0 "Installed${bad:+, without these, which failed:$bad}"
  fi
  for p; do [ "$(field "$p" 10)" != 0 ] || end 1 "There is no version of $p for this machine."; done
  [ -n "$PLAIN" ] || echo "Getting $*"
  if install_ "$@"; then [ -n "$PLAIN" ] || [ $# -gt 1 ] || echo "Open it with: vm-tools open $1"; end 0 Installed; else end 1 "$WHY"; fi ;;
remove)
  [ $# -gt 0 ] || fail "Which tool? For example: vm-tools remove whois"
  : > $LOG
  gone=$(apt-get -s remove "$@" 2>/dev/null | sed -n 's/^Remv \([^ ]*\).*/\1/p')
  also=$(echo "$gone" | awk 'BEGIN { for (i = 1; i < ARGC; i++) mine[ARGV[i]] = 1; ARGC = 1 } $0 != "" && !($0 in mine)' "$@" | tr '\n' ' ')
  if [ -n "$also" ] && [ -z "$PLAIN" ] && [ -t 0 ]; then printf 'This also removes: %s\nGo on? [y/N] ' "$also"; read -r yes; case "$yes" in [yY]*) ;; *) exit 1 ;; esac; fi
  # One of Kali's sets goes with the first of its tools that is removed. The rest of it must not count as no longer needed.
  keep=$({ installed | sed 's/^/+/'; for m in $(echo "$gone" | grep -E '^kali-(linux|tools)-'); do dpkg-query -W -f '${Depends}\n' "$m"; done | tr ',|' '\n\n' | sed 's/^ *//; s/[ (:].*//'; } | awk '/^\+/ { have[substr($0, 2)] = 1; next } $0 in have && !seen[$0]++')
  [ -z "$keep" ] || apt-mark manual $keep >/dev/null
  if apt_ remove --autoremove "$@"; then end 0 Removed; else end 1 "$(why)"; fi ;;
set) set_ "$1" ;;
open)
  list_; [ -n "$(field "$1" 1)" ] || fail "There is no tool named $1. Look for it with: vm-tools search $1"
  has "$1" || fail "$1 is not installed yet. Get it with: vm-tools get $1"
  run=$(field "$1" 5) kind=$(field "$1" 4)
  if [ "$kind" = files ]; then
    echo "$1 has no program to start. Its files are here:"
    dpkg-query -L "$1" | grep -E '^/usr/(share|lib)/[^/]+' | grep -vE '^/usr/share/(doc|man|lintian|bash-completion|kali-menu|icons|applications)' | cut -d/ -f1-4 | sort -u; exit
  fi
  [ "$run" = = ] && run="$1 -h"
  command -v "${run%% *}" >/dev/null || { echo "These programs belong to $1:"; commands "$1"; exit; }
  [ "$kind" = window ] || echo "\$ $run"
  exec sh -c "$run" ;;
""|help|-h|--help) help_ ;;
*) help_; exit 1 ;;
esac
