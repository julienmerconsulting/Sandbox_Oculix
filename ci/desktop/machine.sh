#!/usr/bin/env bash
# Disposable VM transport. Only the fixture receives the matrix target.
set -Eeuo pipefail
state="$RUNNER_TEMP/desktop"
mkdir -p out
trap 'echo "Host step failed on line $LINENO" >&2' ERR

ssh_opts=(-i "$state/key" -o BatchMode=yes -o IdentitiesOnly=yes -o ConnectTimeout=6
  -o ServerAliveInterval=20 -o ServerAliveCountMax=6 -o StrictHostKeyChecking=accept-new
  -o UserKnownHostsFile="$state/known_hosts")
guest() { ssh -p 2222 "${ssh_opts[@]}" fedora@127.0.0.1 "$@"; }
copy() { scp -P 2222 "${ssh_opts[@]}" "$@"; }
console() { python3 console.py "$state/qmp" "out/$1.png"; }

boot() {
  test -c /dev/kvm || { echo "No KVM on this runner"; exit 1; }
  sudo -n apt-get update -qq
  sudo -n apt-get install -y --no-install-recommends qemu-system-x86 qemu-utils cloud-image-utils genisoimage acl
  mkdir -m 700 "$state"
  cd "$state"
  # Fedora Project releases.json, Cloud Base Generic 44-1.7, x86_64.
  image=Fedora-Cloud-Base-Generic-44-1.7.x86_64.qcow2
  base=pub/fedora/linux/releases/44/Cloud/x86_64/images
  for mirror in download.fedoraproject.org dl.fedoraproject.org; do
    if curl --proto '=https' --proto-redir '=https' -fLsS --retry 2 --max-time 240 \
        "https://$mirror/$base/$image" -o disk.qcow2 &&
       echo '28680fe5b371a5a82ebf43a31926e086a168e59949d03969c5093e7071f90b7f  disk.qcow2' | sha256sum -c -; then
      verified=1
      break
    fi
  done
  [[ ${verified:-0} == 1 ]] || { echo 'No verified Fedora image'; exit 1; }
  qemu-img resize -f qcow2 disk.qcow2 32G
  ssh-keygen -q -t ed25519 -N '' -f key
  printf 'instance-id: desktop-%s\nlocal-hostname: desktop-test\n' "$GITHUB_RUN_ID" > meta-data
  printf '#cloud-config\nusers:\n  - name: fedora\n    groups: [wheel]\n    sudo: ["ALL=(ALL) NOPASSWD:ALL"]\n    shell: /bin/bash\n    ssh_authorized_keys:\n      - %s\n' "$(cat key.pub)" > user-data
  cloud-localds seed.iso user-data meta-data
  # The guest owns the virtual GPU, seat, input devices and session services.
  if [[ ! -w /dev/kvm ]]; then sudo -n setfacl -m "u:$(id -un):rw" /dev/kvm; fi
  qemu-system-x86_64 -daemonize -pidfile "$state/pid" -name desktop-ci \
    -machine q35,accel=kvm -cpu host -smp 4 -m 6144 -display none -vga virtio \
    -device qemu-xhci -device usb-tablet -device virtio-rng-pci \
    -drive file=disk.qcow2,if=virtio,format=qcow2,discard=unmap \
    -drive file=seed.iso,if=virtio,format=raw,readonly=on \
    -nic user,model=virtio-net-pci,hostfwd=tcp:127.0.0.1:2222-:22 \
    -serial "file:$state/serial.txt" -qmp "unix:$state/qmp,server=on,wait=off"
  cd - >/dev/null
  for i in {1..80}; do
    if guest true 2>/dev/null; then
      guest 'sudo -n cloud-init status --wait || test $? = 2'
      guest 'cat /etc/os-release; uname -r; sudo -n true'
      return
    fi
    sleep 3
  done
  echo 'SSH not available after boot'
  exit 1
}

case "$1" in
  boot) boot ;;
  provision)
    case "$2" in gnome|kde|cosmic) ;; *) exit 64 ;; esac
    copy guest/*.sh guest/*.py fedora@127.0.0.1:
    guest "sudo -n bash provision.sh $2" 2>&1 | tee out/provision.txt
    ;;
  baseline)
    guest 'sudo -n bash session.sh baseline' 2>&1 | tee out/baseline.txt
    console before
    # GNOME Shell's first-login dialog binds Skip to Escape. Use the actual
    # console on this disposable machine, without changing Shell settings.
    if [[ $(guest 'sudo -n cat /home/pilot/evidence/desktop') == gnome ]]; then
      python3 console.py "$state/qmp" skip-tour
      sleep 2
      console after-tour
    fi
    # Deliver the binary only after the desktop is live.
    copy oculixide-5.0.0-complete-lux.jar fedora@127.0.0.1:ide.jar
    guest 'sudo -n install -m 0644 ide.jar /home/pilot/ide.jar'
    [[ $(guest 'sudo -n -u pilot sha256sum /home/pilot/ide.jar' | cut -d' ' -f1) == "$(cut -d' ' -f1 out/release.sha256)" ]]
    ;;
  prepare)
    case "${2:-}" in gnome|kde|cosmic|'') ;; *) exit 64 ;; esac
    guest "sudo -n bash session.sh prepare ${2:-}" 2>&1 | tee out/prepare.txt
    ;;
  verify)
    case "$2" in gnome|kde|cosmic) ;; *) exit 64 ;; esac
    guest "sudo -n bash session.sh verify $2"
    ;;
  run)
    [[ $2 == 1 || $2 == 2 ]]
    guest "sudo -n bash session.sh scene $2"
    console "console-$2"
    [[ $* == "run $2 java -jar ide.jar -r visual.sikuli" ]]
    guest "sudo -n bash session.sh $*" 2>&1 | tee "out/run-$2.txt"
    ;;
  finish)
    if [[ -S $state/qmp ]]; then
      console final || true
      if guest true 2>/dev/null; then
        guest 'sudo -n bash session.sh diagnostics' > out/session.txt 2>&1 || true
        guest 'sudo -n tar -C /home/pilot/evidence -czf - .' > "$state/results.tgz" &&
          tar -xzf "$state/results.tgz" -C out --no-same-owner || echo 'No guest evidence available'
        guest 'sudo -n systemctl poweroff --no-block' || true
      fi
      for i in {1..15}; do [[ -S $state/qmp ]] || break; sleep 1; done
      if [[ -S $state/qmp ]]; then python3 console.py "$state/qmp" quit || true; fi
    fi
    {
      echo '### Desktop integration'
      for step in install enable check 1/exit 2/exit; do
        file=out/$step
        if [[ $step != */exit ]]; then file=$file.exit; fi
        if [[ -s $file ]]; then printf -- '- `%s` returned `%s`\n' "$step" "$(cat "$file")"; fi
      done
    } >> "$GITHUB_STEP_SUMMARY"
    if [[ ! -s out/baseline.txt && -f $state/serial.txt ]]; then tail -100 "$state/serial.txt" > out/boot.txt; fi
    ;;
  *) exit 64 ;;
esac
