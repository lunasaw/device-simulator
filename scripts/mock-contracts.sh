#!/usr/bin/env bash
# Repeatable offline contracts for the simulator and its two SDK source trees.
set -euo pipefail
cd "$(dirname "$0")/.."
onvif=$(cd "${1:?Onvif-Proxy checkout}" && pwd)
sip=$(cd "${2:?Sip-Proxy checkout}" && pwd)
out=target/ds-204
mkdir -p "$out"
export PYTHONDONTWRITEBYTECODE=1
mvn -o -Dmaven.compiler.release=17 -DskipTests package >"$out/build.log" 2>&1 || { tail -40 "$out/build.log"; exit 1; }
scripts/build-extended.sh "$onvif" "$sip"
cp="target/extended/device-simulator.jar:target/extended/lib/*"
classes=$(mktemp -d "$out/mock-XXXXXXXX")
trap 'rm -rf "$classes"' EXIT
javac --release 17 -proc:none -cp "$cp" -d "$classes" \
    scripts/{CameraBridge,SharedControls,ReplayWindow,GbAlarmHistory}Mock.java \
    "$onvif"/scripts/{CameraContract,DigestClientFixture}.java scripts/contracts/*.java
agents=(target/extended/lib/byte-buddy-agent-*.jar)
[[ ${#agents[@]} == 1 && -f "${agents[0]}" ]] || { echo "Expected one Byte Buddy agent" >&2; exit 1; }
jar_hash=$(shasum -a 256 target/extended/device-simulator.jar)
previous=
for round in 1 2; do
    run=$(mktemp -d "$out/round-$round-XXXXXXXX")
    echo "Report $run/results.log"
    trap 'tail -25 "$run/results.log" >&2' ERR
    {
        echo "Mock contract round $round"
        date -u
        for repo in . "$onvif" "$sip"; do
            echo "$(basename "$repo") $(git -C "$repo" rev-parse HEAD)"
        done
        echo "$jar_hash"
        python3 scripts/ds-contracts.py
        "$onvif/scripts/mock-contracts.sh"
        for test in onvif.CameraBridgeMock core.SharedControlsMock media.ReplayWindowMock; do
            java -cp "$classes:$cp" "io.github.lunasaw.devicesimulator.$test"
        done
        for test in devicesimulator.core.CoreContracts devicesimulator.gb.GbRegistrationContracts \
            devicesimulator.gb.GbControlContracts devicesimulator.gb.GbDialogContracts \
            devicesimulator.gb.GbAlarmHistoryMock onvif.server.OnvifContracts devicesimulator.media.MediaContracts; do
            log="$run/${test##*.}.log"
            java -javaagent:"${agents[0]}" -cp "$classes:$cp" "io.github.lunasaw.$test" >"$log" 2>&1 \
                || { tail -25 "$log"; exit 1; }
        done
        java -cp "$classes:target/classes:target/lib/*" io.github.lunasaw.devicesimulator.gb.GbAlarmHistoryMock --no-sdk
        # Select the three modules and four classes explicitly. Check fresh Surefire counts.
        touch "$run/start"
        mvn -o -f "$sip/pom.xml" "${@:3}" -ntp -pl :gb28181-client,:gb28181-server -am \
            -Dtest=AlarmHistoryTest,AlarmHistoryRequestsTest,AlarmHistoryListenerTest \
            -Dsurefire.failIfNoSpecifiedTests=false test >"$run/sip-maven.log" 2>&1 || { tail -30 "$run/sip-maven.log"; exit 1; }
        python3 - "$sip" "$run/start" <<'PY'
from xml.etree import ElementTree
from pathlib import Path
import sys
start = Path(sys.argv[2]).stat().st_mtime_ns
suites = [ElementTree.parse(p).getroot() for p in Path(sys.argv[1]).glob(
    'sip-gb28181/gb28181-*/target/surefire-reports/TEST-*.AlarmHistory*Test.xml') if p.stat().st_mtime_ns >= start]
counts = {key: sum(int(s.get(key,'0')) for s in suites) for key in ('tests','failures','errors','skipped')}
if len(suites) != 4 or counts != dict(tests=9,failures=0,errors=0,skipped=0):
    raise SystemExit(f'Unexpected fresh Sip-Proxy contract results {counts}')
print('Sip-Proxy Mock suites=4', *[f'{k}={v}' for k,v in counts.items()])
PY
        [[ "$(shasum -a 256 target/extended/device-simulator.jar)" == "$jar_hash" ]]
        python3 scripts/contract-report.py "$run"
        shasum -a 256 "$run/devices.tsv" | cut -d' ' -f1
        if [[ -n "$previous" ]]; then cmp "$previous/devices.tsv" "$run/devices.tsv"; fi
        date -u
        echo "PASS"
    } >"$run/results.log"
    cat "$run/results.log"
    previous="$run"
done
