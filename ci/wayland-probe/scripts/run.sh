#!/usr/bin/env bash
# Start a native witness in its own step. The next step calls the jar directly.
set -euo pipefail
case "$1" in
  1) bash host.sh identity ;;
  2) bash host.sh next ;;
  *) exit 64 ;;
esac
export PROBE_PASS="$1" PROBE_DIR="$PWD/out/session/$1"
mkdir -p visual.sikuli "$PROBE_DIR"
cp scripts/visual.py visual.sikuli/visual.py
printf 'PROBE_PASS=%s\nPROBE_DIR=%s\n' "$PROBE_PASS" "$PROBE_DIR" >> "$GITHUB_ENV"
GSK_RENDERER=cairo GDK_BACKEND=wayland nohup /usr/bin/python3 scripts/scene.py \
  </dev/null > "$PROBE_DIR/scene.log" 2>&1 &
scene=$!
echo "$scene" > out/scene.pid
for i in {1..60}; do
  if ! kill -0 "$scene" 2>/dev/null; then break; fi
  if [[ -s $PROBE_DIR/mapped ]]; then exit 0; fi
  sleep .25
done
cat "$PROBE_DIR/scene.log" >&2
exit 1
