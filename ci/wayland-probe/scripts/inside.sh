#!/usr/bin/env bash
# The only desktop-specific adapter. The caller stays in the same CI job.
set -Eeuo pipefail
trap 'echo "Desktop setup failed at line $LINENO" >&2' ERR
export DEBIAN_FRONTEND=noninteractive
mkdir -p out
state=$PWD/out
exec > >(tee -a "$state/setup.log") 2>&1
setup() { timeout 45s java -cp /opt/ide.jar org.oculix.wayland.robot.Setup "$@"; }

bootstrap() {
  case "$1" in
    gnome|kde|cosmic) ;;
    *) echo "Unsupported desktop $1"; exit 64 ;;
  esac
  for tool in gnome-shell kwin_wayland cosmic-comp; do
    if command -v "$tool"; then echo "Unexpected desktop installed: $tool"; exit 1; fi
  done
  export XDG_RUNTIME_DIR=/run/probe
  install -d -m 700 "$XDG_RUNTIME_DIR"
  install -d -m 1777 /tmp/.X11-unix
  export XDG_CACHE_HOME=$XDG_RUNTIME_DIR/cache XDG_DATA_HOME=$XDG_RUNTIME_DIR/data
  export XDG_CONFIG_HOME=$XDG_RUNTIME_DIR/config LIBGL_ALWAYS_SOFTWARE=1
  mkdir -p "$XDG_CACHE_HOME" "$XDG_DATA_HOME" "$XDG_CONFIG_HOME"
  export DBUS_SESSION_BUS_ADDRESS=unix:path=$XDG_RUNTIME_DIR/bus
  if [[ $1 == gnome ]]; then
    apt-get install -y --no-install-recommends dbus dbus-daemon procps
  else
    dnf -y install dbus-daemon procps-ng
  fi
  mkdir -p /var/lib/dbus /run/dbus
  if [[ ! -s /etc/machine-id ]]; then dbus-uuidgen > /etc/machine-id; fi
  dbus-uuidgen --ensure=/etc/machine-id
  dbus-uuidgen --ensure
  if [[ $1 == gnome ]]; then
    export DBUS_SYSTEM_BUS_ADDRESS=unix:path=$XDG_RUNTIME_DIR/system-bus
    dbus-daemon --session --address="$DBUS_SYSTEM_BUS_ADDRESS" --fork --nopidfile --print-pid=1 > "$XDG_RUNTIME_DIR/system.pid"
  else
    dbus-daemon --system --fork --nopidfile --print-pid=1 > "$XDG_RUNTIME_DIR/system.pid"
  fi
  packages "$1"
  java -version
}

packages() {
  case "$1" in
    gnome)
      apt-get install -y --no-install-recommends openjdk-21-jre gnome-shell xwayland x11-utils \
        dbus-user-session dconf-service dconf-gsettings-backend libglib2.0-bin libegl-mesa0 \
        libgl1-mesa-dri libglx-mesa0 fonts-dejavu-core pipewire pipewire-bin wireplumber \
        gstreamer1.0-pipewire gstreamer1.0-plugins-base wayland-utils python3-gi gir1.2-gtk-4.0
      ;;
    kde|cosmic)
      local extras=(/usr/bin/kwin_wayland /usr/bin/Xvfb mesa-libGL mesa-libEGL)
      if [[ $1 == cosmic ]]; then extras=(cosmic-comp /usr/bin/Xvfb mesa-libGL mesa-libEGL); fi
      dnf -y install java-21-openjdk /usr/bin/Xwayland /usr/bin/xdpyinfo /usr/bin/wayland-info \
        mesa-dri-drivers mesa-vulkan-drivers pipewire wireplumber dejavu-sans-fonts \
        python3-gobject gtk4 unzip libcap 'libGLESv2.so.2()(64bit)' "${extras[@]}"
      if [[ $1 == kde ]]; then
        # Virtual KWin needs no elevated scheduling privileges. Keep Docker's default bounds.
        kwin=$(readlink -f "$(command -v kwin_wayland)")
        caps=$(getcap "$kwin")
        echo "KWin before virtual session: $kwin ${caps:-no file capabilities}"
        if [[ -n $caps ]]; then setcap -r "$kwin"; fi
      fi
      ;;
    *) exit 64 ;;
  esac
  dbus-daemon --session --address="$DBUS_SESSION_BUS_ADDRESS" --fork --nopidfile --print-pid=1 > "$XDG_RUNTIME_DIR/bus.pid"
}

dependencies() {
  case "$1" in
    gnome)
      # GNOME discovers extensions at startup, even in the pre-equipped fixture.
      setup prepare-gnome ;;
    kde)
      if ! command -v kwin-input >/dev/null; then
        local rpm=kwin-input-1.0.0-1.fc43.x86_64.rpm
        unzip -p /opt/ide.jar "META-INF/wayland-robot-java/kwin-input/$rpm" > "$XDG_RUNTIME_DIR/$rpm"
        dnf -y install "$XDG_RUNTIME_DIR/$rpm"
      fi
      command -v kwin-input ;;
    cosmic)
      if [[ ! -e /dev/uinput ]]; then
        local minor
        minor=$(awk '$2 == "uinput" {print $1}' /proc/misc)
        [[ $minor == 223 ]] || { echo "Runner has no uinput device (10:223)"; exit 1; }
        mknod -m 600 /dev/uinput c 10 "$minor"
      fi
      [[ -c /dev/uinput && -w /dev/uinput ]] ;;
  esac
}

start() {
  bootstrap "$1"
  # Existing fixtures must start without any OculiX prerequisite.
  if [[ $2 == fresh ]]; then dependencies "$1"; fi
  nohup bash scripts/session.sh "$1" </dev/null > "$state/session.log" 2>&1 &
  local supervisor=$!
  echo "$supervisor" > "$XDG_RUNTIME_DIR/supervisor.pid"
  for i in {1..120}; do
    if [[ -s $XDG_RUNTIME_DIR/display.env ]]; then
      while IFS='=' read -r name value; do
        case "$name" in
          DISPLAY|WAYLAND_DISPLAY|XDG_SESSION_TYPE|XAUTHORITY) export "$name=$value" ;;
          *) echo "Unexpected session field: $name"; exit 1 ;;
        esac
      done < "$XDG_RUNTIME_DIR/display.env"
      return 0
    fi
    kill -0 "$supervisor" 2>/dev/null || break
    sleep 1
  done
  tail -80 "$state/session.log"
  exit 1
}

detect() {
  : "${XDG_RUNTIME_DIR:?No runtime directory}" "${DBUS_SESSION_BUS_ADDRESS:?No session bus}"
  : "${WAYLAND_DISPLAY:?No Wayland socket}" "${DISPLAY:?No Xwayland display}"
  [[ $XDG_SESSION_TYPE == wayland ]]
  local matches=() process
  for process in gnome-shell kwin_wayland cosmic-comp; do
    if pgrep -u "$UID" -x "$process" >/dev/null; then matches+=("$process"); fi
  done
  [[ ${#matches[@]} == 1 ]] || { echo "Ambiguous desktop: ${matches[*]}"; exit 1; }
  case "${matches[0]}" in
    gnome-shell) actual=gnome ;;
    kwin_wayland) actual=kde ;;
    cosmic-comp) actual=cosmic ;;
  esac
  export XDG_CURRENT_DESKTOP=${actual^^}
  PROBE_COMPOSITOR_PID=$(pgrep -u "$UID" -xo "${matches[0]}")
  export PROBE_COMPOSITOR_PID
  timeout 10s wayland-info > "$state/wayland.txt"
  timeout 10s xdpyinfo > "$state/xwayland.txt"
  bash host.sh identity
}

publish() {
  local key
  for key in DISPLAY WAYLAND_DISPLAY XAUTHORITY XDG_RUNTIME_DIR XDG_CONFIG_HOME XDG_DATA_HOME \
      XDG_CACHE_HOME XDG_CURRENT_DESKTOP XDG_SESSION_TYPE DBUS_SESSION_BUS_ADDRESS \
      DBUS_SYSTEM_BUS_ADDRESS LIBGL_ALWAYS_SOFTWARE PROBE_COMPOSITOR_PID; do
    [[ -n ${!key:-} ]] || continue
    [[ ${!key} != *$'\n'* && ${!key} != *$'\r'* ]]
    printf '%s=%s\n' "$key" "${!key}" >> "$GITHUB_ENV"
  done
}

case "$1" in
  reference)
    start "$2" existing
    detect
    [[ $actual == "$2" ]]
    publish
    exit 0 ;;
  prepare)
    if [[ $# == 2 ]]; then start "$2" fresh; fi
    detect
    if [[ $# == 2 ]]; then
      [[ $actual == "$2" ]]
    elif [[ $actual == gnome ]]; then
      uuid=oculix-window-control@oculix.org
      # Wait for the extension manager itself before establishing the baseline.
      for i in {1..30}; do
        if timeout 4s gnome-extensions list > "$state/extensions-before.txt"; then break; fi
        if (( i == 30 )); then echo 'GNOME extension manager unavailable'; exit 1; fi
        sleep 1
      done
      if [[ -e "$XDG_DATA_HOME/gnome-shell/extensions/$uuid" ]] ||
          grep -Fxq "$uuid" "$state/extensions-before.txt" || setup check; then
        echo 'Invalid baseline: OculiX extension already present or active'
        exit 1
      fi
      bash host.sh identity
      rc=0
      setup install || rc=$?
      echo "$rc" > "$state/gnome-install.exit"
      echo "Setup install returned $rc in the running GNOME session"
      bash host.sh identity
      case "$rc" in
        0|2) ;; # The first D-Bus check may race activation. Require a live service below.
        *) exit "$rc" ;;
      esac
    else
      dependencies "$actual"
    fi ;;
  *) exit 64 ;;
esac
for i in {1..10}; do
  if setup check; then
    bash host.sh identity
    publish
    exit 0
  fi
  sleep 1
done
if [[ $actual == gnome ]]; then
  gnome-extensions list > "$state/extensions-after.txt" || true
  gnome-extensions info oculix-window-control@oculix.org > "$state/extension-status.txt" 2>&1 || true
fi
echo "Desktop prerequisites not ready in the original session"
exit 1
