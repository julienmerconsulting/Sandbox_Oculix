#!/usr/bin/env bash
# Bridge from the transport to the actual desktop login. Never source user data as root.
set -Eeuo pipefail
trap 'echo "Session step failed on line $LINENO" >&2' ERR
cd /home/pilot
uid=$(id -u pilot)
if [[ $1 == diagnostics ]]; then
  loginctl list-sessions
  systemctl status display-manager --no-pager || true
  journalctl -b -u display-manager -n 30 --no-pager || true
  journalctl -b "_UID=$uid" -p warning -n 70 --no-pager || true
  ps -u pilot -o pid,ppid,comm
  exit
fi
mapfile -d '' -t inherited < .desktop-env
gui() { runuser -u pilot -- /usr/bin/env -i "${inherited[@]}" "$@"; }
setup() { gui timeout 40s java -cp ide.jar org.oculix.wayland.robot.Setup "$@"; }

session_id() {
  local sid runtime socket compositor_pid inode
  sid=$(loginctl show-seat seat0 -p ActiveSession --value)
  [[ -n $sid && $(loginctl show-session "$sid" -p User --value) == "$uid" ]]
  [[ $(loginctl show-session "$sid" -p Type --value) == wayland ]]
  [[ $(loginctl show-session "$sid" -p Remote --value) == no ]]
  runtime=$(gui printenv XDG_RUNTIME_DIR)
  socket=$(gui printenv WAYLAND_DISPLAY)
  [[ -S $runtime/$socket ]]
  inode=$(stat -c %i "$runtime/$socket")
  compositor_pid=$(pgrep -u "$uid" -xo "$compositor")
  printf '%s %s %s %s %s\n' "$sid" "$uid" "$desktop" "$inode" "$compositor_pid"
}

check_session() {
  local identity
  identity=$(session_id)
  [[ $identity == "$(cat /run/desktop-baseline)" ]] || { echo "Session changed: $identity"; exit 1; }
  echo "Session $identity"
}

[[ $(gui printenv XDG_SESSION_TYPE) == wayland ]]
desktop=$(gui printenv XDG_CURRENT_DESKTOP)
case ":${desktop,,}:" in
  *:gnome:*) actual=gnome; compositor=gnome-shell; shell=gnome-shell ;;
  *:kde:*) actual=kde; compositor=kwin_wayland; shell=plasmashell ;;
  *:cosmic:*) actual=cosmic; compositor=cosmic-comp; shell=cosmic-panel ;;
  *) echo "Unsupported desktop $desktop"; exit 1 ;;
esac
if [[ $1 == baseline ]]; then
  [[ ! -e ide.jar ]]
  for i in {1..60}; do
    if pgrep -u "$uid" -x "$shell" >/dev/null && gui timeout 5s wayland-info > evidence/wayland.txt &&
       gui timeout 5s xdpyinfo > evidence/xwayland.txt; then break; fi
    sleep 1
  done
  pgrep -u "$uid" -x "$shell"
  gui timeout 8s wayland-info > evidence/wayland.txt
  gui timeout 8s xdpyinfo > evidence/xwayland.txt
  session_id > /run/desktop-baseline
  cat /run/desktop-baseline
  loginctl show-session "$(cut -d' ' -f1 /run/desktop-baseline)" -p User -p Service -p Type -p State -p Class -p Desktop -p Remote
  gui printenv DISPLAY WAYLAND_DISPLAY XDG_CURRENT_DESKTOP XDG_SESSION_TYPE XDG_RUNTIME_DIR
  rpm -q gnome-shell mutter kwin plasma-workspace cosmic-session cosmic-comp xorg-x11-server-Xwayland || true
  if [[ $actual == kde ]]; then
    gui gdbus call --session --dest org.kde.KWin --object-path /KWin --method org.kde.KWin.supportInformation > evidence/kwin.txt
    if command -v kwin-input; then echo 'Preinstalled kwin-input'; exit 1; fi
  elif [[ $actual == gnome ]]; then
    gui gnome-extensions list > evidence/before.txt
    if grep -Fxq oculix-window-control@oculix.org evidence/before.txt; then exit 1; fi
  fi
  exit 0
fi
check_session
case "$1" in
  prepare)
    if [[ -n ${2:-} && $2 != "$actual" ]]; then echo "Requested $2, active $actual"; exit 1; fi
    selected=${2:-$actual}
    echo "Requested ${2:-auto}, selected $selected"
    printf '%s\n' "$selected" > /run/desktop-selected
    case "$selected" in
      gnome)
        rc=0
        setup install || rc=$?
        echo "Setup install returned $rc"
        gui gnome-extensions list > evidence/after.txt
        gui gnome-extensions info oculix-window-control@oculix.org 2>&1 | tee evidence/extension.txt || true
        gui gsettings get org.gnome.shell enabled-extensions
        [[ $rc == 0 || $rc == 2 ]] ;;
      kde)
        rpm=$(unzip -Z1 ide.jar | grep -E '^META-INF/wayland-robot-java/kwin-input/kwin-input-[^/]+\.x86_64\.rpm$')
        [[ -n $rpm && $rpm != *$'\n'* ]]
        unzip -p ide.jar "$rpm" > /run/kwin-input.rpm
        dnf -y install /run/kwin-input.rpm
        command -v kwin-input ;;
      cosmic)
        modprobe uinput
        udevadm settle
        test -c /dev/uinput
        if ! gui test -w /dev/uinput; then setfacl -m "u:$uid:rw" /dev/uinput; fi
        gui test -w /dev/uinput
        getfacl /dev/uinput ;;
    esac
    check_session
    for i in {1..8}; do
      if setup check; then check_session; exit 0; fi
      sleep 1
    done
    echo 'Prerequisite not operational in the same login'
    exit 1 ;;
  verify)
    [[ $2 == "$actual" && $(cat /run/desktop-selected) == "$2" ]] ;;
  scene)
    [[ $2 == 1 || $2 == 2 ]]
    gui mkdir "evidence/$2"
    gui systemd-run --user --unit="witness-$2" --collect --property=RuntimeMaxSec=240 \
      /usr/bin/env -i "${inherited[@]}" /usr/bin/python3 /home/pilot/scene.py "$2"
    for i in {1..50}; do
      [[ ! -f evidence/$2/painted ]] || exit 0
      sleep .3
    done
    journalctl -b --user-unit="witness-$2" --no-pager -n 30
    exit 1 ;;
  run)
    [[ $2 == 1 || $2 == 2 ]]
    shift
    pass=$1
    shift
    rc=0
    gui env "PROBE_PASS=$pass" timeout -k 10s 180s "$@" || rc=$?
    echo "$rc" > "evidence/$pass/exit"
    gui systemctl --user stop "witness-$pass" || true
    check_session
    echo "Run $pass exit $rc (expected 37)"
    [[ $rc == 37 && -f evidence/$pass/passed && -s evidence/$pass/desktop.png && ! -e evidence/$pass/duplicate ]] ;;
  *) exit 64 ;;
esac
