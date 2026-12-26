#!/bin/sh
# Managed by the Virtual Machine app. Some programs, such as the image loader of newer desktops, start helpers inside a bubblewrap
# sandbox. That needs kernel features Android does not give to apps, so this runs the helper without the extra sandbox.
while [ $# -gt 0 ]; do
  case "$1" in
    --version) echo "bubblewrap 0.11.0"; exit 0 ;;
    --setenv) case "$3" in /tmp-*) ;; *) export "$2=$3" ;; esac; shift 3 ;;
    --unsetenv) unset "$2"; shift 2 ;;
    --chdir) cd "$2" || exit 1; shift 2 ;;
    --bind*|--dev-bind*|--ro-bind*|--symlink|--file|--chmod|--overlay) shift 3 ;;
    --unshare-*|--share-net|--die-with-parent|--new-session|--as-pid-1|--clearenv|--disable-userns|--assert-userns-disabled) shift ;;
    --) shift; break ;;
    --*) shift 2 ;;
    *) break ;;
  esac
done
exec "$@"
