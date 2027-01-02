#!/usr/bin/env bash
set -euo pipefail
cd "$HOME"
pass="$PROBE_PASS"
dir="$PROBE_DIR/$pass"
mkdir "$dir"
mkdir -p visual.sikuli
cp /lab/visual.py visual.sikuli/visual.py
export PROBE_DIR="$dir" GDK_BACKEND=wayland
GSK_RENDERER=cairo python3 /lab/scene.py >"$dir/scene.log" 2>&1 &
scene=$!
trap 'kill "$scene" 2>/dev/null || true' EXIT
for i in {1..50}; do
  if ! kill -0 "$scene" 2>/dev/null; then
    cat "$dir/scene.log" >&2
    exit 1
  fi
  [[ -f $dir/mapped ]] && break
  sleep .2
done
test -f "$dir/mapped"
sleep 1
rc=0
java -jar /opt/ide.jar -r visual.sikuli || rc=$?
echo "Pass $pass, exit $rc (expected 37)"
[[ $rc == 37 && -f $dir/started && ! -f $dir/duplicate && -f $dir/passed && -s $dir/desktop.png ]]
