#!/bin/sh
# Plays, records and speaks with the phone, and adds what other sound programs need.
# Managed by the Virtual Machine app, which rewrites this file at every start.
help() { cat <<'END'
Sound with the phone's speaker and microphone.

  vm-sound play FILE...            Plays WAV, MP3, M4A, OGG, FLAC and other files. A dash (-) plays what comes through a pipe.
  vm-sound record [-t SECONDS] FILE
                                   Records the microphone. The name of the file ends with .wav, .m4a or .ogg.
                                   Press Ctrl+C to stop. A dash (-) writes WAV into a pipe.
  vm-sound speak [-l LANGUAGE] TEXT
                                   Says the text. LANGUAGE is a short name such as en, de or pt-BR.
  vm-sound volume [0-100]          Shows or changes the phone's media volume. Also +10, -10, mute and unmute.
  vm-sound mixer                   Shows a volume control for every program.
  vm-sound setup                   Installs the usual tools for sound, such as aplay, paplay and alsamixer.

Other programs find the speaker and the microphone by themselves.
END
}
say() { echo "$*" >&2; }
wrong() { say "$1"; say "Type vm-sound to see how it works."; exit 64; }
hw() { /usr/local/bin/vm-hw sound "$@"; }
number() { case "$1" in ''|*[!0-9]*) return 1 ;; esac; }

setup() {
  [ "$(id -u)" = 0 ] || { say "Only root can install programs. Type: sudo vm-sound setup"; exit 1; }
  export DEBIAN_FRONTEND=noninteractive
  if command -v apt-get >/dev/null; then apt-get update; apt-get install -y --no-install-recommends alsa-utils pulseaudio-utils "$@"
  elif command -v apk >/dev/null; then apk add alsa-utils pulseaudio-utils "$@"
  elif command -v pacman >/dev/null; then pacman -Sy --needed --noconfirm alsa-utils libpulse "$@"
  elif command -v dnf >/dev/null; then dnf install -y alsa-utils pulseaudio-utils "$@"
  elif command -v zypper >/dev/null; then zypper -n install alsa-utils pulseaudio-utils "$@"
  elif command -v xbps-install >/dev/null; then xbps-install -Sy alsa-utils pulseaudio-utils "$@"
  else say "This system has no package manager that vm-sound knows. Install alsa-utils and pulseaudio-utils."; exit 1
  fi || { say "The tools could not be installed. Check the internet connection and try again."; exit 1; }
}

mixer() {
  if [ -n "$DISPLAY$WAYLAND_DISPLAY" ]; then
    for p in pavucontrol pavucontrol-qt; do command -v $p >/dev/null && exec $p; done
    [ -t 0 ] || exec x-terminal-emulator -e /usr/local/bin/vm-sound mixer   # the question below needs a terminal
    printf 'The volume control is a program of its own, pavucontrol. Install it now? [Y/n] '
    read -r a; case "$a" in [Nn]*) exit 0 ;; esac
    setup pavucontrol
    (pavucontrol >/dev/null 2>&1 &)
  else
    command -v alsamixer >/dev/null || { say "Type vm-sound setup first. It installs the volume control for the terminal."; exit 1; }
    exec alsamixer
  fi
}

do=$1; [ $# = 0 ] || shift
case "$do" in
play)
  [ $# -gt 0 ] || wrong "Which file should be played?"
  for f; do
    if [ "$f" = - ]; then hw play || exit
    elif [ -d "$f" ]; then say "$f is a folder."; exit 1
    elif [ -r "$f" ]; then hw play < "$f" || exit
    else say "There is no file $f."; exit 1
    fi
  done ;;
record)
  t=0
  if [ "$1" = -t ]; then number "$2" || wrong "How many seconds?"; t=$2; shift 2; fi
  [ $# = 1 ] || wrong "Which file should the recording go to?"
  case "$1" in
  -) exec /usr/local/bin/vm-hw sound record "$t" wav ;;
  *.[Ww][Aa][Vv]) k=wav ;;
  *.[Mm]4[Aa]) k=m4a ;;
  *.[Oo][Gg][Gg]|*.[Oo][Pp][Uu][Ss]) k=ogg ;;
  *) wrong "The name of the file has to end with .wav, .m4a or .ogg." ;;
  esac
  hw listen && : > "$1" || exit 1
  [ "$t" != 0 ] || say "Recording to $1. Press Ctrl+C to stop."
  exec /usr/local/bin/vm-hw sound record "$t" $k > "$1" ;;
speak)
  l=
  if [ "$1" = -l ]; then l=$2; shift 2; fi
  if [ $# = 0 ]; then [ -t 0 ] && wrong "What should it say?"; hw speak "$l" -; else hw speak "$l" "$*"; fi ;;
volume)
  v=${1%\%}
  case "$v" in ''|mute|unmute) ;; *) number "${v#[+-]}" || wrong "The volume is a number from 0 to 100." ;; esac
  hw volume "$v" ;;
mixer) mixer ;;
setup) setup; say "Sound is ready. Try: speaker-test -t sine -l 1" ;;
''|help|-h|--help) help ;;
*) wrong "vm-sound does not know $do." ;;
esac
