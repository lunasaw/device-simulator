#!/usr/bin/env bash
set -euo pipefail

REPO="/Users/weidian/project/luna/voglander-workstation/device-simulator"
BASE="${DS_RELEASES_DIR:-$HOME/tmp/device-simulator-releases}"
STATE_18090="${DS_STATE_DIR:-$HOME/tmp/device-simulator/state}"
SCENES_DIR="${DS_SCENES_DIR:-$HOME/tmp/device-simulator/scenes}"
REL="$("$REPO/scripts/build-local.sh")"
JAVA="/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home/bin/java"
MAIN_CLASS="io.github.lunasaw.devicesimulator.web.Main"

CP="$REL/build/target/classes:$REL/build/target/lib/*"
if [[ ! -d "$REL/build/target/classes" || ! -d "$REL/build/target/lib" ]]; then
  echo "Artifact directory not found: $REL/build/target/{classes,lib}" >&2
  exit 1
fi

kill_ds_port() {
  local port="$1"
  local pid cmd
  for pid in $(lsof -tiTCP:"$port" -sTCP:LISTEN 2>/dev/null || true); do
    cmd="$(ps -ww -o command= -p "$pid" 2>/dev/null || true)"
    if [[ "$cmd" == *"$MAIN_CLASS"* ]]; then
      echo "Killing $MAIN_CLASS on port $port (PID $pid)..."
      kill -9 "$pid"
    else
      echo "Skipping non-Device-Simulator PID $pid on port $port" >&2
    fi
  done
}

# 1. Stop existing Device Simulator process on 18090
kill_ds_port 18090

# 2. Restart 18090 (lower)
mkdir -p "$BASE/integration-logs"
SDK_CP="$(find "$REL/build/target/lib" -maxdepth 1 -name '*.jar' | sort | paste -sd: -)"
(
  cd "$REPO"
  env \
    DS_HTTP_PORT=18090 \
    DS_STATE_DIR="$STATE_18090" \
    DS_SCENES_DIR="$SCENES_DIR" \
    DS_V2_ENABLED=1 \
    DS_SINGLE_DEMO=1 \
    DS_NATIVE_ENABLED=1 \
    DS_NATIVE_ALLOW_NON_LINUX=1 \
    DS_NATIVE_RELEASE_ONLY=1 \
    DS_NATIVE_JAVA_HOME="/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home" \
    DS_NATIVE_RUNNER="$REPO/loadtest/native-sip/run-native-tcp.sh" \
    DS_NATIVE_SDK_CLASSPATH="$SDK_CP" \
    nohup "$JAVA" -XX:MaxRAMPercentage=35.0 \
    -cp "$CP" \
    "$MAIN_CLASS" \
    >> "$BASE/integration-logs/18090.out.log" \
    2>> "$BASE/integration-logs/18090.err.log" &
  echo "Started 18090 (PID $!)"
)

echo "Restarted with artifact: $REL"
