#!/usr/bin/env bash
# Runs once, as guest administrator, before the product is present.
set -Eeuo pipefail
trap 'echo "Provision failed at line $LINENO" >&2' ERR
cd /home/fedora
[[ $EUID == 0 && ! -e /home/pilot ]]
if systemctl is-active --quiet display-manager || compgen -G '/usr/share/wayland-sessions/*.desktop' >/dev/null; then
  echo 'Image already has a desktop'
  exit 1
fi
case "$1" in
  gnome) group=workstation-product-environment; manager=gdm; session=gnome ;;
  kde) group=kde-desktop-environment; manager=sddm; session=plasma ;;
  cosmic) group=cosmic-desktop-environment; manager=sddm; session=cosmic ;;
  *) exit 64 ;;
esac
echo "Installing Fedora environment $group"
dnf -y --setopt=max_parallel_downloads=10 install "@$group" "$manager" \
  java-25-openjdk gtk4 python3-gobject wayland-utils /usr/bin/xdpyinfo \
  /usr/bin/gdbus acl unzip mesa-dri-drivers libglvnd-gles
test -s "/usr/share/wayland-sessions/$session.desktop"
cat "/usr/share/wayland-sessions/$session.desktop"
# The cloud image must have a real KMS device for the local seat.
modprobe virtio_gpu
udevadm settle
ls -l /dev/dri
compgen -G '/dev/dri/card*' >/dev/null
useradd --create-home --shell /bin/bash pilot
# Unlock local PAM auto-login without exposing a password or enabling SSH passwords.
printf 'pilot:%s\n' "$(cat /proc/sys/kernel/random/uuid)" | chpasswd
install -d -o pilot -g pilot -m 700 /home/pilot/{evidence,.config,.config/autostart}
# A normal desktop autostart entry records the environment actually inherited.
install -m 755 record-session.sh /usr/local/bin/record-session
cat > /home/pilot/.config/autostart/desktop-evidence.desktop <<'ENTRY'
[Desktop Entry]
Type=Application
Name=Desktop session evidence
Exec=/usr/local/bin/record-session
Terminal=false
ENTRY
if [[ $manager == gdm ]]; then
  install -d /etc/gdm
  cat > /etc/gdm/custom.conf <<'GDM'
[daemon]
AutomaticLoginEnable=True
AutomaticLogin=pilot
DefaultSession=gnome.desktop
GDM
  runuser -u pilot -- touch /home/pilot/.config/gnome-initial-setup-done
else
  install -d /etc/sddm.conf.d
  printf '[Autologin]\nUser=pilot\nSession=%s.desktop\nRelogin=false\n' "$session" > /etc/sddm.conf.d/99-probe.conf
fi
install -m 644 scene.py /home/pilot/scene.py
install -d -o pilot -g pilot /home/pilot/visual.sikuli
install -m 644 visual.py /home/pilot/visual.sikuli/visual.py
restorecon -RF /home/pilot /usr/local/bin/record-session
systemctl daemon-reload
systemctl enable --force "$manager.service"
systemctl start graphical.target
systemctl start "$manager.service"
for i in {1..120}; do
  if [[ -s /home/pilot/.desktop-env ]]; then exit 0; fi
  sleep 1
done
loginctl list-sessions
journalctl -b -u "$manager" -n 40 --no-pager
echo "Desktop did not start its autostart applications"
exit 1
