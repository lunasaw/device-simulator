#!/usr/bin/env bash
# Isolated client verification. Uses only stock Sip-Proxy 1.8.12 and ordinary in-JVM peer JAIN server transactions.
set -euo pipefail
if (( $# != 1 )); then echo "Usage: $0 fresh-output-directory" >&2; exit 2; fi
root=$(cd "$(dirname "$0")/.." && pwd)
out=$1
mkdir -- "$out"
out=$(cd -- "$out" && pwd)
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
classes=${NATIVE_GB_CLASSES:-"$root/target/test-classes"}
if [[ -n ${NATIVE_GB_JARS:-} ]]; then
  jars=$NATIVE_GB_JARS
else
  cpfile="$out/.maven-classpath"
  (cd "$root"; mvn -B -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile="$cpfile")
  jars=$(cat "$cpfile")
fi
peer_cp="$classes:$root/src/main/resources:$jars"
client_jars=$(tr ':' '\n' <<<"$jars" | grep -Ev '/(gb28181-server|gateway-core|gateway-gb28181|sip-gateway-spring-boot-starter)/' | paste -sd: -)
client_cp="$classes:$root/src/main/resources:$client_jars"
class=io.github.lunasaw.devicesimulator.nativeprobe
peer_pid=''
cleanup() {
  if [[ -n "$peer_pid" ]]; then kill "$peer_pid" 2>/dev/null || true; wait "$peer_pid" 2>/dev/null || true; fi
}
trap cleanup EXIT
index=0
: >"$out/summary.log"
for case in 'public 1' 'public 2' 'stateful-first 1' 'stateful-first 2' 'public-zero 1' 'stateful-zero 1'; do
  read -r mode count <<<"$case"
  read -r local_port peer_port < <(python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as a, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as b:
    a.bind(('127.0.0.1',0)); b.bind(('127.0.0.1',0)); print(a.getsockname()[1],b.getsockname()[1])
PY
)
  label="$mode-$count"
  "$java" -cp "$peer_cp" "$class.OrdinaryJainRegistrar" "$peer_port" >"$out/$label.peer.log" 2>&1 &
  peer_pid=$!
  for i in $(seq 1 60); do
    if grep -q '^PEER_READY ' "$out/$label.peer.log"; then break; fi
    kill -0 "$peer_pid" 2>/dev/null || break
    sleep .05
  done
  grep -q '^PEER_READY ' "$out/$label.peer.log"
  set +e
  perl -e 'alarm shift; exec @ARGV' 13 "$java" -cp "$client_cp" "$class.NativeGbClientBaseline" "$mode" "$count" \
    "$local_port" "$peer_port" >"$out/$label.client.log" 2>&1
  rc=$?
  set -e
  cleanup
  peer_pid=''
  {
    printf 'CASE %s harnessExit=%s\n' "$label" "$rc"
    grep -E '^(SDK_|PEER_)' "$out/$label.client.log" "$out/$label.peer.log" || true
  } | tee -a "$out/summary.log"
  (( rc==0 )) || exit "$rc"
  [[ "$(grep -c '^SDK_REGISTER_401 ' "$out/$label.client.log" || true)" == "$count" ]]
  [[ "$(grep -c '^PEER_CHALLENGE ' "$out/$label.peer.log" || true)" == "$count" ]]
  [[ "$(grep -c '^PEER_RETRY ' "$out/$label.peer.log" || true)" == "$count" ]]
  index=$((index+1))
done
printf 'Finished %s bounded observations. Exit zero means the harness ran, not successful registrations.\n' "$index"
