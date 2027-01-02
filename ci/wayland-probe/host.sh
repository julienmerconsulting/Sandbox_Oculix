#!/usr/bin/env bash
# Host adapter for disposable GitHub-hosted runners only.
set -euo pipefail
[[ $BOX =~ ^probe-[0-9]+-[0-9]+-(existing|fresh)-(gnome|kde|cosmic)$ ]] || exit 64
mkdir -p out
jar=oculixide-5.0.0-complete-lux.jar
inside() {
  docker exec "$BOX" bash /lab/inside.sh "$@"
}
case "$1" in
  fetch)
    [[ $RELEASE_TAG =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]*$ && $IDE_SHA256 =~ ^[a-fA-F0-9]{64}$ ]] || exit 64
    mkdir input
    gh release download "$RELEASE_TAG" --repo "$GITHUB_REPOSITORY" --pattern "$jar" --dir input
    printf '%s  %s\n' "$IDE_SHA256" "input/$jar" | sha256sum --check
    sha256sum "input/$jar" > out/sha256.txt
    chmod 644 "input/$jar"
    ;;
  create)
    case "$2" in
      gnome) image=ubuntu:24.04 ;;
      kde|cosmic) image=fedora:43 ;;
      *) exit 64 ;;
    esac
    devices=()
    if [[ $2 == cosmic ]]; then
      if [[ ! -c /dev/uinput ]]; then
        sudo -n modprobe uinput 2>&1 | tee out/uinput.log || true
      fi
      if [[ ! -c /dev/uinput ]]; then
        echo 'COSMIC needs /dev/uinput on this runner' | tee -a out/uinput.log
        exit 1
      fi
      # Grant access only to this minor. Create a private device node inside the box.
      major=$(stat -c %t /dev/uinput)
      minor=$(stat -c %T /dev/uinput)
      devices+=(--device-cgroup-rule "c $((16#$major)):$((16#$minor)) rwm"
        --env "PROBE_UINPUT=$((16#$major)):$((16#$minor))")
    fi
    docker run -d --init --name "$BOX" --shm-size=1g "${devices[@]}" \
      --mount "type=bind,src=$PWD/input/$jar,dst=/opt/ide.jar,readonly" \
      --mount "type=bind,src=$PWD/scripts,dst=/lab,readonly" \
      --mount "type=bind,src=$PWD/out,dst=/out" \
      "$image" sleep infinity
    docker inspect --format '{{.Image}}' "$BOX" > out/image.txt
    inside init 2>&1 | tee out/init.log
    ;;
  existing|prepare|probe)
    stage=$1
    [[ $1 != probe ]] || stage=probe-$2
    inside "$@" 2>&1 | tee "out/$stage.log"
    ;;
  finish)
    if docker inspect "$BOX" >/dev/null 2>&1; then
      docker top "$BOX" -eo pid,ppid,user,comm > out/processes.txt || true
      docker logs "$BOX" > out/container.log 2>&1 || true
      docker rm -f "$BOX" >/dev/null
    fi
    printf '### %s\n\n' "$BOX" >> "$GITHUB_STEP_SUMMARY"
    for pass in 1 2; do
      state='not validated'
      [[ ! -s out/pass-$pass.ok ]] || state='passed'
      printf -- '- Run %s — %s\n' "$pass" "$state" >> "$GITHUB_STEP_SUMMARY"
    done
    ;;
  *) exit 64 ;;
esac
