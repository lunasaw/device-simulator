#!/usr/bin/env bash
# Dedicated Linux lab only. Fixed loopback ports; no external network destinations.
set -euo pipefail
out=${1:?usage: run-sharded-lab.sh new-output-dir [count] [steady] [cycles]}
count=${2:-20000}
steady=${3:-1800}
cycles=${4:-3}
repo=$(cd "$(dirname "$0")/.." && pwd)
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
cp=${DS_CLASSPATH:-"$repo/target/classes:$repo/target/dependency/*"}
mkdir -- "$out"
cd -- "$out"
umask 077
secret=$PWD/lab.secret
openssl rand -hex 24 > "$secret"
pids=()
trap 'for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done; rm -f "$secret"' EXIT
export DS_HTTP_PORT=18090
# Treat any listener on our reserved range as a collision, even if its HTTP response is 404.
for p in 18090 18081 18082 18083 18084; do
    if curl -sS --max-time 1 -o /dev/null "http://127.0.0.1:$p/"; then
        printf 'Unexpected listener on reserved loopback port %s; stopped without changing anything.\n' "$p" >&2
        exit 2
    fi
done
args=()
for i in 0 1 2 3; do
    sip=$((15060+i)); evidence=$((18081+i))
    "$java" -Xmx256m -XX:NativeMemoryTracking=summary -cp "$cp" \
        io.github.lunasaw.devicesimulator.peer.SipLabPeer "$sip" "$evidence" 34020000002000000001 "$secret" 15 >"peer-$i.log" 2>&1 &
    pid=$!; pids+=("$pid"); args+=(--peer-port "$evidence" --peer-pid "$pid")
done
DS_GB_LAB_PORT= DS_GB_LAB_PORTS=15060,15061,15062,15063 DEVICE_SIMULATOR_SIP_PASSWORD_FILE="$secret" DS_STATE_DIR="$PWD/state" \
    "$java" -Xmx384m -XX:NativeMemoryTracking=summary -cp "$cp" io.github.lunasaw.devicesimulator.web.Main >simulator.log 2>&1 &
sim=$!; pids+=("$sim")
for port in 18081 18082 18083 18084 18090; do
    route=evidence; if [[ $port == 18090 ]]; then route=status; fi
    ok=0
    for n in $(seq 1 40); do
        if curl -fs --max-time 1 "http://127.0.0.1:$port/api/$route" >/dev/null; then ok=1; break; fi
        sleep .5
    done
    ((ok)) || exit 3
done
set +e
extra=()
if [[ -n ${DS_GC_DIAGNOSTICS:-} ]]; then extra+=( --gc-diagnostics "$DS_GC_DIAGNOSTICS" ); fi
python3 "$repo/scripts/accept-sip-lab.py" --count "$count" --steady "$steady" --cycles "$cycles" --sample 5 \
    --rate 500 --sim-pid "$sim" "${args[@]}" "${extra[@]}" --out "$PWD/run.jsonl" >probe.log 2>&1 &
test_pid=$!
while kill -0 "$test_pid" 2>/dev/null; do
    sleep 5
    curl -fs --max-time 3 http://127.0.0.1:18090/api/status | python3 -c 'import json,sys;x=json.load(sys.stdin);print({k:x[k] for k in ("state","registered","observed","failed","released")})' >> tick.log 2>/dev/null
done
wait "$test_pid"; rc=$?
printf '%s\n' "$rc" > exit.status
exit "$rc"
