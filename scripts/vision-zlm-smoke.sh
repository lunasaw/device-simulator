#!/usr/bin/env bash
set -euo pipefail

# macOS Apple Silicon smoke test for the built-in ZLM and synthetic device material.
# This validates the simulator/ZLM boundary. The local fixture intentionally has no
# GB target, so getMediaList may be empty until a SIP play/push is configured.

ROOT=$(cd "$(dirname "$0")/.." && pwd)
JAR=${JAR:-"$ROOT/target/device-simulator-0.1.0-SNAPSHOT.jar"}
WORK=$(mktemp -d "${TMPDIR:-/tmp}/voglander-vision-zlm-smoke.XXXXXX")
PID=""

cleanup() {
  if [[ -n "$PID" ]] && kill -0 "$PID" 2>/dev/null; then
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

[[ -x "$(command -v java)" ]] || { echo "java is required" >&2; exit 2; }
[[ -x "$(command -v curl)" ]] || { echo "curl is required" >&2; exit 2; }
[[ -f "$JAR" ]] || { echo "missing simulator jar: $JAR" >&2; exit 2; }

cp "$ROOT/examples/local.properties" "$WORK/device.properties"
java -jar "$JAR" run --config "$WORK/device.properties" --instance "$WORK/instance" \
  --web --zlm --decoder none >"$WORK/simulator.log" 2>&1 &
PID=$!

for _ in $(seq 1 40); do
  if curl -fsS http://127.0.0.1:19760/sim/v1/status >/dev/null 2>&1; then
    break
  fi
  sleep 0.25
done

STATUS=$(java -jar "$JAR" start --instance "$WORK/instance" --device D7 --json)
echo "$STATUS" | grep -q '"ok":true'

SNAPSHOT=$(java -jar "$JAR" snapshot --instance "$WORK/instance" --device D7 --channel C1 --role main --json)
echo "$SNAPSHOT" | grep -q '"ok":true'
echo "$SNAPSHOT" | grep -q '"imageJpeg"'

CONFIG=$(find "$WORK/instance.state" -name config.ini -print -quit)
SECRET=$(sed -n 's/^secret=//p' "$CONFIG" | head -1)
PORT=$(sed -n 's/^port=//p' "$CONFIG" | head -1)
MEDIA=$(curl -fsS "http://127.0.0.1:${PORT}/index/api/getMediaList?secret=${SECRET}")
echo "$MEDIA" | grep -q '"code"[[:space:]]*:[[:space:]]*0'

printf 'vision-zlm-smoke ok control=http://127.0.0.1:19760 zlm=http://127.0.0.1:%s media=%s\n' "$PORT" "$MEDIA"
