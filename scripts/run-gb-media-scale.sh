#!/usr/bin/env bash
set -euo pipefail
if [[ "$(uname -s)" != Linux || $# -lt 1 || $# -gt 2 || ! "$1" =~ ^--(pilot|formal)$ ]]; then
  echo "Usage in an isolated Linux lab: $0 --pilot|--formal [UTC_START_EPOCH_SECOND]" >&2
  exit 2
fi
cd -- "$(dirname -- "$0")/.."
test -x /usr/bin/ffmpeg
cp_file="$(mktemp)"
trap 'rm -f -- "$cp_file"' EXIT
mvn -B -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile="$cp_file"
flock -n /tmp/device-simulator-media-heavy.lock \
  java -Xmx512m -cp "target/test-classes:target/classes:$(cat -- "$cp_file")" \
  io.github.lunasaw.devicesimulator.gb.media.GbMediaScaleSmoke "$@"
