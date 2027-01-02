#!/usr/bin/env bash
# A passive observer, started by the desktop under the graphical user.
set -eu
umask 077
file="$HOME/.desktop-env"
tmp=$(mktemp "$HOME/.desktop-env.XXXXXX")
for key in HOME USER LOGNAME PATH LANG DISPLAY WAYLAND_DISPLAY XAUTHORITY DBUS_SESSION_BUS_ADDRESS \
    XDG_RUNTIME_DIR XDG_SESSION_TYPE XDG_SESSION_DESKTOP XDG_CURRENT_DESKTOP XDG_SESSION_ID \
    XDG_CONFIG_HOME XDG_CONFIG_DIRS XDG_DATA_HOME XDG_DATA_DIRS XDG_CACHE_HOME \
    DESKTOP_SESSION KDE_FULL_SESSION KDE_SESSION_VERSION GNOME_SHELL_SESSION_MODE; do
  [[ -n ${!key:-} ]] || continue
  printf '%s=%s\0' "$key" "${!key}" >> "$tmp"
done
mv "$tmp" "$file"
