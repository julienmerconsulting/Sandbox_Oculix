#!/usr/bin/env bash
# The container is a test fixture. No host session, credentials or Docker socket.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
if [[ $1 == init ]]; then
  for tool in gnome-shell kwin_wayland cosmic-comp; do
    if command -v "$tool"; then echo "Unexpected desktop: $tool"; exit 1; fi
  done
  if command -v apt-get >/dev/null; then
    apt-get update
    apt-get install -y --no-install-recommends openjdk-21-jre-headless dbus dbus-daemon procps passwd util-linux
  else
    dnf -y install --allowerasing java-21-openjdk-headless dbus-daemon procps-ng shadow-utils util-linux-core util-linux
  fi
  java -version
  useradd -m -U tester
  if [[ -n ${PROBE_UINPUT:-} ]]; then
    [[ $PROBE_UINPUT =~ ^[0-9]+:[0-9]+$ ]]
    mknod -m 600 /dev/uinput c "${PROBE_UINPUT%:*}" "${PROBE_UINPUT#*:}"
  fi
  install -d -m 700 -o tester -g tester /run/probe
  install -d -m 755 -o tester -g tester /out/session
  install -d -m 1777 /tmp/.X11-unix
  mkdir -p /var/lib/dbus
  if [[ ! -s /etc/machine-id ]]; then
    dbus-uuidgen > /etc/machine-id
  fi
  dbus-uuidgen --ensure=/etc/machine-id
  dbus-uuidgen --ensure
  mkdir -p /run/dbus
  if command -v apt-get >/dev/null; then
    # Match the working GNOME fixture: private bus, no activation of systemd-logind.
    as_user_bus=unix:path=/run/probe/system-bus
    runuser -u tester -- dbus-daemon --session --address="$as_user_bus" --fork --nopidfile
  else
    dbus-daemon --system --fork --nopidfile
  fi
  exit
fi

export XDG_RUNTIME_DIR=/run/probe XDG_CACHE_HOME=/home/tester/.cache
export XDG_DATA_HOME=/home/tester/.local/share XDG_CONFIG_HOME=/home/tester/.config
export DBUS_SESSION_BUS_ADDRESS=unix:path=/run/probe/bus
if [[ -S /run/probe/system-bus ]]; then
  export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/run/probe/system-bus
fi
export LIBGL_ALWAYS_SOFTWARE=1 GITHUB_ACTIONS=true
as_user() { runuser -u tester -- env HOME=/home/tester "$@"; }
setup() { as_user timeout 40s java -cp /opt/ide.jar org.oculix.wayland.robot.Setup "$@"; }

packages() {
  case "$1" in
    gnome)
      apt-get install -y --no-install-recommends openjdk-21-jre gnome-shell xwayland x11-utils \
        dbus-user-session dconf-service dconf-gsettings-backend libglib2.0-bin libegl-mesa0 \
        libgl1-mesa-dri libglx-mesa0 fonts-dejavu-core pipewire pipewire-bin wireplumber \
        gstreamer1.0-pipewire gstreamer1.0-plugins-base wayland-utils python3-gi gir1.2-gtk-4.0
      ;;
    kde|cosmic)
      local extras=(/usr/bin/kwin_wayland)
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
  as_user dbus-daemon --session --address="$DBUS_SESSION_BUS_ADDRESS" --fork --nopidfile
}

prerequisites() {
  case "$1" in
    gnome)
      if [[ $2 == fresh ]]; then
        setup prepare-gnome
      else
        local rc=0
        setup install || rc=$?
        if (( rc != 0 && rc != 2 )); then return "$rc"; fi
        # A pending login is never a pass. Check the actual service below.
      fi
      ;;
    kde)
      if ! command -v kwin-input >/dev/null; then
        local base=META-INF/wayland-robot-java/kwin-input
        local rpm=kwin-input-1.0.0-1.fc43.x86_64.rpm
        unzip -p /opt/ide.jar "$base/$rpm" > "/tmp/$rpm"
        dnf -y install "/tmp/$rpm"
      fi
      command -v kwin-input
      ;;
    cosmic)
      [[ -c /dev/uinput ]] || { echo 'No uinput device'; exit 1; }
      # This device node belongs to the container's private /dev.
      chown tester /dev/uinput
      as_user test -w /dev/uinput
      ;;
  esac
}

start_desktop() {
  as_user bash /lab/session.sh "$1" </dev/null > /out/session.log 2>&1 &
  for ((i=0;i<90;i++)); do
    [[ ! -s /run/probe/display.env ]] || return 0
    kill -0 "$!" 2>/dev/null || break
    sleep 1
  done
  tail -60 /out/session.log
  return 1
}

identify() {
  # Only import the display endpoints selected by the session, never shell code.
  while IFS='=' read -r name value; do
    case "$name" in
      DISPLAY|WAYLAND_DISPLAY|XDG_SESSION_TYPE) export "$name=$value" ;;
      *) exit 1 ;;
    esac
  done < /run/probe/display.env
  [[ $XDG_SESSION_TYPE == wayland && -S $XDG_RUNTIME_DIR/$WAYLAND_DISPLAY ]]
  local candidates=()
  for candidate in gnome-shell kwin_wayland cosmic-comp; do
    if pgrep -u tester -x "$candidate" >/dev/null; then candidates+=("$candidate"); fi
  done
  [[ ${#candidates[@]} == 1 ]] || { echo "Ambiguous desktop: ${candidates[*]}"; exit 1; }
  case "${candidates[0]}" in
    gnome-shell) actual=gnome; process=gnome-shell ;;
    kwin_wayland) actual=kde; process=kwin_wayland ;;
    cosmic-comp) actual=cosmic; process=cosmic-comp ;;
    *) echo "Unexpected compositor"; exit 1 ;;
  esac
  export XDG_CURRENT_DESKTOP=${actual^^}
  if [[ $actual == gnome ]]; then
    local auth=("$XDG_RUNTIME_DIR"/.mutter-Xwaylandauth.*)
    [[ ${#auth[@]} == 1 && -f ${auth[0]} ]] || { echo "Missing or ambiguous Mutter Xauthority"; exit 1; }
    export XAUTHORITY="${auth[0]}"
  fi
  pid=$(pgrep -u tester -xo "$process")
  identity="$actual $pid $(awk '{print $22}' "/proc/$pid/stat") $(stat -c %i "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY") $DISPLAY"
  echo "Session $identity"
  as_user timeout 10s wayland-info > /out/wayland.txt
  as_user timeout 10s xdpyinfo > /out/xwayland.txt
  if [[ -s /out/identity ]]; then
    [[ $(cat /out/identity) == "$identity" ]] || { echo 'Session replaced'; exit 1; }
  else
    echo "$identity" > /out/identity
  fi
}
case "$1" in
  existing)
    packages "$2"
    start_desktop "$2"
    identify
    [[ $actual == "$2" ]]
    ;;
  prepare)
    if [[ $# == 1 ]]; then
      identify
      prerequisites "$actual" existing
    else
      [[ ! -e /run/probe/display.env && ! -e /run/probe/bus ]]
      packages "$2"
      prerequisites "$2" fresh
      start_desktop "$2"
    fi
    identify
    for ((i=0;i<12;i++)); do
      if setup check; then echo "$actual" > /out/ready; exit 0; fi
      sleep 1
    done
    echo 'Setup failed in the original session. No logout or automatic restart.'
    exit 1
    ;;
  probe)
    identify
    [[ $actual == "$3" && $(cat /out/ready) == "$3" ]]
    as_user env OCULIX_AUTO_INSTALL=1 PROBE_PASS="$2" PROBE_DESKTOP="$3" PROBE_DIR=/out/session \
      timeout -k 10s 180s bash /lab/run.sh
    identify
    echo "$identity" > "/out/pass-$2.ok"
    ;;
  *) exit 64 ;;
esac
