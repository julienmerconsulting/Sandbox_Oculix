#!/usr/bin/env bash
set -euo pipefail
export XDG_SESSION_TYPE=wayland
export XDG_CURRENT_DESKTOP=${1^^}
export QT_QPA_PLATFORM=wayland
case "$1" in
  gnome)
    export GNOME_SHELL_SESSION_MODE=user
    if gsettings get org.gnome.shell welcome-dialog-last-shown-version >/dev/null 2>&1; then
      version=$(gnome-shell --version)
      gsettings set org.gnome.shell welcome-dialog-last-shown-version "${version##* }"
    fi
    ;;
  kde|cosmic)
    Xvfb :99 -screen 0 1600x1000x24 -nolisten tcp &
    for i in {1..50}; do xdpyinfo -display :99 >/dev/null 2>&1 && break; sleep .2; done
    xdpyinfo -display :99 >/dev/null
    ;;
esac
children=()
if [[ $1 != gnome ]]; then children+=("$!"); fi
cleanup() {
  for pid in "${children[@]}"; do kill -TERM "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
trap 'exit 143' TERM
pipewire &
children+=("$!")
for i in {1..50}; do [[ -S $XDG_RUNTIME_DIR/pipewire-0 ]] && break; sleep .2; done
wireplumber &
children+=("$!")
case "$1" in
  gnome) gnome-shell --wayland --headless --virtual-monitor 1280x720 --wayland-display=wayland-0 & ;;
  kde) KWIN_COMPOSE=O2 kwin_wayland --x11-display :99 --width 1280 --height 720 --no-lockscreen --xwayland & ;;
  cosmic) DISPLAY=:99 COSMIC_BACKEND=winit cosmic-comp & ;;
  *) exit 64 ;;
esac
compositor=$!
children+=("$compositor")
# Discover the compositor's Xwayland display. :99 is only the outer surface.
for i in {1..150}; do
  kill -0 "$compositor"
  for way in "$XDG_RUNTIME_DIR"/wayland-*; do
    [[ -S $way ]] || continue
    export WAYLAND_DISPLAY=${way##*/}
    for x in /tmp/.X11-unix/X*; do
      [[ -S $x && $x != /tmp/.X11-unix/X99 ]] || continue
      export DISPLAY=:${x##*/X}
      if [[ $1 == gnome ]]; then
        [[ $DISPLAY == :0 ]] || continue
        auth=("$XDG_RUNTIME_DIR"/.mutter-Xwaylandauth.*)
        [[ ${#auth[@]} == 1 && -f ${auth[0]} ]] || continue
        export XAUTHORITY="${auth[0]}"
      fi
      timeout 3s xdpyinfo >/dev/null 2>&1 || continue
      timeout 3s wayland-info >/dev/null 2>&1 || continue
      printf '%s\n' "DISPLAY=$DISPLAY" "WAYLAND_DISPLAY=$WAYLAND_DISPLAY" \
        "XDG_SESSION_TYPE=wayland" > "$XDG_RUNTIME_DIR/env.tmp"
      if [[ -n ${XAUTHORITY:-} ]]; then
        printf 'XAUTHORITY=%s\n' "$XAUTHORITY" >> "$XDG_RUNTIME_DIR/env.tmp"
      fi
      mv "$XDG_RUNTIME_DIR/env.tmp" "$XDG_RUNTIME_DIR/display.env"
      echo "Ready $XDG_CURRENT_DESKTOP $WAYLAND_DISPLAY $DISPLAY"
      wait "$compositor"
      exit $?
    done
  done
  sleep .4
done
echo 'No usable Wayland/Xwayland pair'
exit 1
