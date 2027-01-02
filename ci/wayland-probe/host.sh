#!/usr/bin/env bash
# Common assertions only. No desktop selection or setup.
set -euo pipefail

identity() {
  local pid=${PROBE_COMPOSITOR_PID:?Missing compositor PID}
  [[ $pid =~ ^[0-9]+$ && -r /proc/$pid/stat ]]
  local start socket identity
  start=$(awk '{print $22}' "/proc/$pid/stat")
  socket=$(stat -c %i "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY")
  identity="$XDG_CURRENT_DESKTOP $pid $start $socket $DISPLAY"
  echo "Session $identity"
  if [[ -s out/identity ]]; then
    [[ $(cat out/identity) == "$identity" ]] || { echo 'Session replaced'; exit 1; }
  else
    echo "$identity" > out/identity
  fi
}

check_pass() {
  local dir=out/session/$1
  [[ -f $dir/started && ! -f $dir/duplicate && -f $dir/passed && -s $dir/desktop.png ]]
  [[ $(cat "$dir/exit") == 37 && $(cat "$dir/mapped") == "$WAYLAND_DISPLAY" ]]
}

stop_scene() {
  if [[ -s out/scene.pid ]]; then
    local pid
    read -r pid < out/scene.pid
    if [[ $pid =~ ^[0-9]+$ ]]; then kill -TERM "$pid" 2>/dev/null || true; fi
    : > out/scene.pid
  fi
}

case "$1" in
  identity) identity ;;
  next) identity; check_pass 1; stop_scene ;;
  verify)
    identity
    [[ ${XDG_CURRENT_DESKTOP,,} == "$2" ]]
    check_pass 1
    check_pass 2
    echo "Two verified captures on $XDG_CURRENT_DESKTOP" >> "$GITHUB_STEP_SUMMARY"
    ;;
  finish)
    stop_scene
    mkdir -p out
    ps -eo pid,ppid,user,comm > out/processes.txt || true
    for name in supervisor bus system; do
      if [[ -s /run/probe/$name.pid ]]; then
        read -r pid < "/run/probe/$name.pid"
        if [[ $pid =~ ^[0-9]+$ ]]; then kill -TERM "$pid" 2>/dev/null || true; fi
      fi
    done ;;
  *) exit 64 ;;
esac
