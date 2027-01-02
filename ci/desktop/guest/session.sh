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
extension=oculix-window-control@oculix.org
extension_dir="$(gui printenv XDG_DATA_HOME || true)"
extension_dir="${extension_dir:-/home/pilot/.local/share}/gnome-shell/extensions/$extension"
extension_state() {
  local prefix=$1
  gui gnome-extensions list > "evidence/$prefix.txt"
  gui gnome-extensions info "$extension" > "evidence/$prefix-info.txt" 2>&1 || cat "evidence/$prefix-info.txt"
  gui gsettings get org.gnome.shell enabled-extensions | tee "evidence/$prefix-enabled.txt"
  gui gdbus call --session --dest org.gnome.Shell --object-path /org/oculix/WindowControl \
    --method org.oculix.WindowControl.Version > "evidence/$prefix-dbus.txt" 2>&1 || true
  cat "evidence/$prefix-dbus.txt"
}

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
  echo "$actual" > evidence/desktop
  session_id > /run/desktop-baseline
  cat /run/desktop-baseline
  loginctl show-session "$(cut -d' ' -f1 /run/desktop-baseline)" -p User -p Service -p Type -p State -p Class -p Desktop -p Remote
  gui printenv DISPLAY WAYLAND_DISPLAY XDG_CURRENT_DESKTOP XDG_SESSION_TYPE XDG_RUNTIME_DIR
  rpm -q gnome-shell mutter kwin plasma-workspace cosmic-session cosmic-comp xorg-x11-server-Xwayland || true
  if [[ $actual == kde ]]; then
    gui gdbus call --session --dest org.kde.KWin --object-path /KWin --method org.kde.KWin.supportInformation > evidence/kwin.txt
    if command -v kwin-input; then echo 'Preinstalled kwin-input'; exit 1; fi
  elif [[ $actual == gnome ]]; then
    [[ ! -e $extension_dir ]]
    extension_state before
    if grep -Fxq "$extension" evidence/before.txt; then exit 1; fi
    if gui gdbus call --session --dest org.gnome.Shell --object-path /org/oculix/WindowControl \
        --method org.oculix.WindowControl.Version >/dev/null 2>&1; then
      echo "Extension already active before deployment"; exit 1
    fi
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
        echo "$rc" > evidence/install.exit
        [[ $rc == 0 || $rc == 2 ]]
        gui test -s "$extension_dir/extension.js"
        gui cat "$extension_dir/metadata.json" | tee evidence/installed-metadata.json
        gui sha256sum "$extension_dir/extension.js" | tee evidence/installed.sha256
        extension_state installed
        if [[ $rc == 2 ]]; then
          enable_rc=0
          gui timeout 15s gnome-extensions enable "$extension" || enable_rc=$?
          echo "gnome-extensions enable returned $enable_rc"
          echo "$enable_rc" > evidence/enable.exit
          extension_state enabled
        fi ;;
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
    # Record readiness separately from the public entry point. A pending
    # GNOME login still gets a real -r; it cannot pass the postcondition.
    check_rc=0
    setup check || check_rc=$?
    echo "$check_rc" > evidence/check.exit
    check_session
    if (( check_rc != 0 )); then
      [[ $actual == gnome && $rc == 2 ]] || exit "$check_rc"
      echo '::warning::Pending GNOME activation. Checking the public script in this same login.'
    fi ;;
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
    pass=$2
    shift 2
    rc=0
    # Only authorize the public command, inside this disposable guest.
    echo "OCULIX_AUTO_INSTALL=1 $*"
    gui env OCULIX_AUTO_INSTALL=1 "PROBE_PASS=$pass" timeout -k 10s 180s "$@" || rc=$?
    echo "$rc" > "evidence/$pass/exit"
    gui systemctl --user stop "witness-$pass" || true
    check_session
    echo "Run $pass exit $rc (expected 37)"
    if [[ $actual == gnome ]]; then extension_state "after-run-$pass"; fi
    setup check
    check_session
    [[ $rc == 37 && -f evidence/$pass/passed && -s evidence/$pass/desktop.png && ! -e evidence/$pass/duplicate ]] ;;
  *) exit 64 ;;
esac
