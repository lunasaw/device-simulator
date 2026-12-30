#!/usr/bin/env bash
# Apple Silicon, JDK 17, FFmpeg/libx264. See docs/media/person-assets.md.
set -euo pipefail
umask 077
ROOT=$(cd "$(dirname "$0")/.." && pwd)
JAR=${JAR:-"$ROOT/target/device-simulator-0.1.0-SNAPSHOT.jar"}

fail() { echo "$*" >&2; exit 2; }
mode=${1:-smoke}
case "$mode" in
  smoke|long-smoke) run=$(mktemp -d "${TMPDIR:-/tmp}/vision-device.XXXXXXXX") ;;
  desktop|serve|switch|stop) run=${2:?supply a fresh private run directory} ;;
  *) fail "usage: $0 [smoke | long-smoke | serve DIR | desktop DIR | switch DIR present|absent | stop DIR]" ;;
esac
[[ -d "$run" && ! -L "$run" && $(stat -f '%u:%Lp' "$run") == "$(id -u):700" ]] ||
  fail "use an owner-only directory created with mktemp -d"
run=$(cd "$run" && pwd -P)

if [[ "$mode" == desktop ]]; then
  root=$(cd "$HOME/.voglander/vision-mac" && pwd -P)
  [[ $(dirname "$run") == "$root" && $(stat -f '%u:%Lp' "$root") == "$(id -u):700" ]] ||
    fail "use scripts/vision-mac.sh for the private desktop session"
fi

if [[ "$mode" == switch || "$mode" == stop ]]; then
  [[ -f "$run/ready.json" ]] || fail "no ready publisher in $run"
  if [[ "$mode" == stop ]]; then
    touch "$run/stop"
  else
    [[ ${3:-} == present || ${3:-} == absent ]] || fail "expected present or absent"
    request=$(mktemp "$run/request.XXXXXXXX")
    echo "$3" > "$request"
    if ! ln "$request" "$run/switch"; then
      rm "$request"
      fail "switch already pending"
    fi
    rm "$request"
  fi
  for ((i=0; i<300; i++)); do
    if [[ "$mode" == stop && -f "$run/stopped" ]]; then exit 0; fi
    if [[ "$mode" == switch && ! -e "$run/switch" ]]; then
      cat "$run/ready.json"
      exit 0
    fi
    [[ ! -f "$run/failed" ]] || fail "publisher failed, check the private service log"
    sleep .1
  done
  fail "timed out waiting for $mode in $run"
fi

for output in instance secret ready.json pending.json ffmpeg.log present.jpg absent.jpg switch stop stopped failed; do
  [[ ! -e "$run/$output" && ! -L "$run/$output" ]] || fail "run directory already used: $run"
done
[[ -f "$JAR" ]] || fail "build the simulator first: mvn -DskipTests package"
command -v java >/dev/null || fail "JDK 17 is required"
ffmpeg=$(command -v ffmpeg) || fail "ffmpeg with libx264 is required"
for photo in "${PERSON_JPEG:-}" "${ABSENT_JPEG:-}"; do
  [[ -z "$photo" || -f "$photo" ]] || fail "missing JPEG override"
done
echo "vision-zlm-smoke run=$run"
exec java -Djava.awt.headless=true -cp "$JAR:$(dirname "$JAR")/lib/*" "$ROOT/scripts/VisionZlmSmoke.java" \
  "$mode" "$run" "$ffmpeg" "${PERSON_JPEG:-}" "${ABSENT_JPEG:-}"
