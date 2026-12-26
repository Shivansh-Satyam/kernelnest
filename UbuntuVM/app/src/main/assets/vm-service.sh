#!/bin/bash
# Starts and stops services in a machine without systemd. Installed as systemctl and service by the Virtual Machine app, which rewrites this file.
# Everything started in a terminal ends with that terminal. So services run in a session of their own, "Services", which the app opens when one is
# asked for, or together with the machine when one is enabled. The session ends by itself when no service is left.
RUN=/run/vm-services ON=/etc/vm-services LOGS=/var/log/vm-services UNITS="/etc/systemd/system /run/systemd/system /usr/lib/systemd/system /lib/systemd/system"
# In the full virtual machine a real systemd does all this.
[ -d /run/systemd/system ] && case "${0##*/}" in systemctl) exec /usr/bin/systemctl "$@" ;; service) exec /usr/sbin/service "$@" ;; esac
mkdir -p $RUN $LOGS

unit() { # the unit file of a service, also under another name it goes by
  local d f; for d in $UNITS; do for f in "$d/$1.service" "$d/${1%%@*}@.service"; do [ -s "$f" ] && [ "$(readlink "$f")" != /dev/null ] && { echo "$f"; return; }; [[ $1 = *@* ]] || break; done; done
  grep -lsE "^Alias=(.* )?$1\.service( |\$)" /usr/lib/systemd/system/*.service /lib/systemd/system/*.service | head -1
}
real() { # the name it is run under
  local n=${1%.service} u
  case "$n" in sshd) n=ssh ;; mysql|mysqld|mariadbd) [ -e /etc/init.d/mariadb ] && n=mariadb ;; redis) [ -e /etc/init.d/redis-server ] && n=redis-server ;; httpd) n=apache2 ;; esac
  [ -x "/etc/init.d/$n" ] || { u=$(unit "$n"); [ -z "$u" ] || [[ $n = *@* ]] || { u=${u##*/}; n=${u%.service}; }; }
  echo "$n"
}
known() { [ -x "/etc/init.d/$1" ] || [ -n "$(unit "$1")" ]; }
key() { sed -e ':a;/\\$/N;s/\\\n/ /;ta' "$1" | sed -nE '/^\[Service\]/,/^\[Install\]/s/^'"$2"'=//p' | sed "s/%[iI]/$3/g"; }
alive() { local p; p=$(cat "$RUN/$1.pid" 2>/dev/null) && [ -n "$p" ] && kill -0 "$p" 2>/dev/null; }

# ---- What happens inside the session of the services ----

init() { # service, action: with the service's own script
  local as=() v
  if [ "$1" = postgresql ]; then
    # Its tools insist on owning its files, and here only the user postgres looks like the owner. That also kept its installation from making the first database.
    as=(runuser -u postgres --); mkdir -p /run/postgresql; chmod 2775 /run/postgresql; chmod 600 /etc/ssl/private/ssl-cert-snakeoil.key 2>/dev/null
    if [ "$2" = start ]; then for v in /usr/lib/postgresql/*/bin/initdb; do
      v=${v#/usr/lib/postgresql/}; v=${v%%/*}; [ -s "/var/lib/postgresql/$v/main/global/pg_control" ] && continue
      for d in /etc/postgresql /var/lib/postgresql; do [ -e "$d/$v/main" ] && mv "$d/$v/main" "$d/$v/halfway-$(date +%s)"; done   # an installation that was cut off
      [ -n "$(ls "/etc/postgresql/$v" 2>/dev/null | grep -v halfway)" ] || { echo "Making the first database..."; "${as[@]}" pg_createcluster "$v" main >>"$LOGS/postgresql.log" 2>&1; }
    done; fi
  fi
  "${as[@]}" "/etc/init.d/$1" "$2" </dev/null
}
active() { if [ -x "/etc/init.d/$1" ]; then init "$1" status >/dev/null 2>&1; else alive "$1"; fi; }

run_() { # a service that only has a unit file
  local f u i=${1#*@} e d user group dir pre type; f=$(unit "$1"); [[ $1 = *@* ]] || i=
  user=$(key "$f" User "$i" | tail -1) group=$(key "$f" Group "$i" | tail -1) dir=$(key "$f" WorkingDirectory "$i" | tail -1) type=$(key "$f" Type "$i" | tail -1); dir=${dir#-}
  for u in "RuntimeDirectory /run" "StateDirectory /var/lib" "CacheDirectory /var/cache" "LogsDirectory /var/log"; do
    for d in $(key "$f" "${u% *}" "$i"); do mkdir -p "${u#* }/$d"; [ -z "$user" ] || chown "$user${group:+:$group}" "${u#* }/$d"; done
  done
  cat > "$RUN/$1.sh" <<END
#!/bin/bash
$(key "$f" EnvironmentFile "$i" | sed -E 's/^(-?)(.*)/[ -r "\2" ] \&\& { set -a; . "\2"; set +a; }/')
$(key "$f" Environment "$i" | sed -E 's/^/export /')
cd "${dir:-/}" || exit 1
$(key "$f" ExecStartPre "$i" | sed -E 's/^([-@+!:]*)(.*)/\2 || { case "\1" in *-*) ;; *) exit 1 ;; esac; }/')
$([ "$type" = oneshot ] && key "$f" ExecStart "$i" | sed -E 's/^[-@+!:]*//' || key "$f" ExecStart "$i" | tail -1 | sed -E 's/^[-@+!:]*/exec /')
END
  if [ -n "$user" ] && [ "$user" != root ]; then set -- "$1" runuser -u "$user" -- bash "$RUN/$1.sh"; else set -- "$1" bash "$RUN/$1.sh"; fi
  chmod 755 "$RUN/$1.sh"
  [ "$type" = oneshot ] && { "${@:2}" >>"$LOGS/$1.log" 2>&1 </dev/null; return; }
  setsid "${@:2}" >>"$LOGS/$1.log" 2>&1 </dev/null &
  local p=$!; echo $p > "$RUN/$1.pid"
  sleep 1; kill -0 $p 2>/dev/null && return
  # A program that puts itself in the background: its own note of its number counts.
  wait $p || return 1
  d=$(key "$f" PIDFile "$i" | tail -1); [ -n "$d" ] && [ -s "$d" ] && cat "$d" > "$RUN/$1.pid"; alive "$1"
}
end_() {
  local p; p=$(cat "$RUN/$1.pid" 2>/dev/null) || return 0
  kill -- "-$p" 2>/dev/null || kill "$p" 2>/dev/null
  for _ in {1..50}; do kill -0 "$p" 2>/dev/null || break; sleep 0.1; done
  kill -9 -- "-$p" 2>/dev/null; : > "$RUN/$1.pid"; return 0
}
now() { # action, service
  case "$1" in
  start) active "$2" && return; if [ -x "/etc/init.d/$2" ]; then init "$2" start || return; else run_ "$2" || { echo "$2 could not start. The end of $LOGS/$2.log says:"; tail -5 "$LOGS/$2.log"; return 1; }; fi; echo "$2" >> $RUN/started ;;
  stop) if [ -x "/etc/init.d/$2" ]; then init "$2" stop; else end_ "$2"; fi ;;
  restart) now stop "$2" >/dev/null; now start "$2" ;;
  reload) if [ -x "/etc/init.d/$2" ]; then init "$2" reload; else kill -HUP "$(cat "$RUN/$2.pid")"; fi ;;
  status) active "$2" ;;
  esac
}
any() { local n; for n in $(sort -u $RUN/started 2>/dev/null); do active "$n" && return; done; return 1; }

serve() {
  : > $RUN/started; [ -p $RUN/ask ] || mkfifo -m 600 $RUN/ask
  exec 7<>$RUN/ask 8>$RUN/lock; flock -n 8 || exit 0
  echo $$ > $RUN/session
  echo "Services run here. Closing this tab stops them."
  for n in $(ls $ON 2>/dev/null); do echo "Starting $n"; now start "$n" 7>&- 8>&-; done
  while :; do
    # It sleeps until someone asks for something. Without a running service it does not stay.
    if any; then read -r -u 7 what name who; else read -r -t 20 -u 7 what name who || break; fi
    [ "$what" = status ] || echo "$(date +%H:%M:%S) $what $name"
    now "$what" "$name" > "$RUN/$who.text" 2>&1 7>&- 8>&-; echo $? > "$RUN/$who.code"
  done
  : > $RUN/session
}
up() { local p; p=$(cat $RUN/session 2>/dev/null) && [ -n "$p" ] && grep -qa vm-service "/proc/$p/cmdline" 2>/dev/null; }

# ---- What the user and other programs call ----

ask() { # action, service: has it done in the session of the services
  local code i
  if ! up; then
    case "$1" in status) return 3 ;; stop|reload) return 0 ;; esac
    : > $RUN/session
    if /usr/local/bin/vm-services >/dev/null 2>&1; then for i in {1..100}; do up && break; sleep 0.1; done; fi
    if ! up; then now "$1" "$2"; code=$?; [ $code = 0 ] && echo "$2 runs until this terminal is closed." >&2; return $code; fi
  fi
  mkfifo -m 600 "/run/vm-services/$$.code"
  echo "$1 $2 $$" > $RUN/ask
  read -r code < "/run/vm-services/$$.code"
  cat "/run/vm-services/$$.text"
  rm -f "/run/vm-services/$$.code" "/run/vm-services/$$.text"
  return "${code:-1}"
}
says_no() {
  case "$1" in docker|containerd|podman|snapd|lxd|libvirtd|virtualbox)
    echo "$1 cannot run here: it needs parts of the Linux kernel that Android keeps from apps. It can in the full virtual machine." >&2; return 0 ;; esac
  return 1
}
do_() { # action, service as the user wrote it
  local n; says_no "${2%.service}" && return 1
  case "$2" in *.target|*.timer|*.socket|*.mount|*.path) [ "$1" = status ] && return 3; echo "$2 is something only systemd has. Nothing was done." >&2; return 0 ;; esac
  n=$(real "$2"); known "$n" || { echo "There is no service named ${2%.service} in this machine." >&2; return 5; }
  case "$1" in
  start|stop|restart|reload) ask "$1" "$n" ;;
  try-restart|condrestart) ask status "$n" >/dev/null && ask restart "$n" || return 0 ;;
  reload-or-restart|force-reload) if ask status "$n" >/dev/null; then ask reload "$n" || ask restart "$n"; else ask start "$n"; fi ;;
  enable) mkdir -p $ON; : > "$ON/$n"; [ -n "$quiet" ] || echo "$n now starts together with the machine." >&2 ;;
  disable) rm -f "/etc/vm-services/$n"; [ -n "$quiet" ] || echo "$n no longer starts by itself." >&2 ;;
  is-enabled) [ -e "$ON/$n" ] && echo enabled || { echo disabled; return 1; } ;;
  is-active) if ask status "$n" >/dev/null; then [ -n "$quiet" ] || echo active; else [ -n "$quiet" ] || echo inactive; return 3; fi ;;
  is-failed) echo inactive; return 1 ;;
  status)
    if ask status "$n" >/dev/null; then echo "$n is running."; else echo "$n is stopped."; set -- off; fi
    [ -e "$ON/$n" ] && echo "It starts together with the machine."
    [ -s "$LOGS/$n.log" ] && { echo; tail -8 "$LOGS/$n.log"; }
    [ "$1" = off ] && return 3 || return 0 ;;
  esac
}
all() {
  { ls /etc/init.d; for d in $UNITS; do (cd "$d" 2>/dev/null && ls ./*.service | sed 's#^\./##; s/\.service$//'); done; } 2>/dev/null | sort -u | grep -E '^(ssh|postgresql|apache2|mariadb|redis-server|tor|nginx|snmpd|cron|gvmd|gsad|ospd-openvas|bluetooth|dnsmasq|smbd|nmbd|vsftpd|xrdp|freeradius|snort|neo4j|faraday|dradis|gophish|defectdojo|bloodhound|beef-xss|spiderfoot|juice-shop|dvwa|tailscaled|openvpn)$' | while read -r n; do
    printf '%-20s %-9s %s\n' "$n" "$(ask status "$n" >/dev/null && echo running || echo stopped)" "$([ -e "$ON/$n" ] && echo "starts with the machine")"; done | grep . || echo "No services are installed."
}

case "${0##*/}/$1" in
vm-service/serve) serve; exit ;;
service/--status-all) all; exit ;;
service/|service/-*) echo "Usage: service NAME start|stop|restart|status"; exit 1 ;;
service/*) # its words come the other way around
  action=${2:-status}; case "$action" in start|stop|restart|reload|status|force-reload|try-restart) do_ "$action" "$1"; exit ;; *) [ -x "/etc/init.d/$1" ] && exec "/etc/init.d/$1" "${@:2}"; echo "Usage: service NAME start|stop|restart|status" >&2; exit 1 ;; esac ;;
esac
# systemctl
quiet= now_= words=()
while [ $# -gt 0 ]; do
  case "$1" in
  -q|--quiet) quiet=1 ;; --now) now_=1 ;;
  --user) echo "Services of a single user need systemd, which this machine does not have." >&2; exit 1 ;;
  --version) echo "systemd 0 (stand-in of the Virtual Machine app)"; exit ;;
  -t|-n|-p|-o|-H|-M|-s|--type|--property|--lines|--output|--signal|--state) shift ;;
  -*) ;;
  *) words+=("$1") ;;
  esac; shift
done
set -- "${words[@]}"; action=$1; shift
case "$action" in
""|list-units|list-unit-files) all ;;
daemon-reload|daemon-reexec|reset-failed|mask|unmask|preset|set-default|isolate|kill|show|import-environment|set-environment) ;;
is-system-running) echo running ;;
poweroff|reboot|halt|shutdown|suspend|hibernate) echo "Turn the machine off or on again in the Virtual Machine app." >&2; exit 1 ;;
cat) for n; do cat "$(unit "${n%.service}")"; done ;;
start|stop|restart|reload|status|enable|disable|is-enabled|is-active|is-failed|try-restart|reload-or-restart|condrestart|force-reload)
  [ $# -gt 0 ] || { [ "$action" = status ] && { all; exit; }; echo "Which service?" >&2; exit 1; }
  code=0; for n; do do_ "$action" "$n" || code=$?; [ -n "$now_" ] && { [ "$action" = enable ] && { do_ start "$n" || code=$?; }; [ "$action" = disable ] && do_ stop "$n"; }; done; exit $code ;;
*) echo "systemctl $action is not possible here. These are: start, stop, restart, status, enable, disable, is-active." >&2; exit 1 ;;
esac
