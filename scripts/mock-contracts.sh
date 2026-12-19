#!/usr/bin/env bash
# Build the default simulator with Maven. Arguments are Maven options, e.g. -o or -s settings.xml.
set -euo pipefail
cd "$(dirname "$0")/.."
out=target/ds-204
mkdir -p "$out"
export PYTHONDONTWRITEBYTECODE=1
classes=$(mktemp -d "$out/mock-XXXXXXXX")
trap 'rm -rf "$classes"' EXIT
maven=(mvn -B -ntp "$@")
"${maven[@]}" -DskipTests package org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath \
    -Dmdep.outputFile="$PWD/$classes/dependencies" >"$out/build.log" 2>&1 || { tail -40 "$out/build.log"; exit 1; }
candidate=$(python3 - <<'PY'
import xml.etree.ElementTree as ET
print("target/device-simulator-" + ET.parse("pom.xml").findtext("{*}version") + ".jar")
PY
)
deps=$(cat "$classes/dependencies")
cp="$classes:$candidate:$deps"
python3 scripts/contract-report.py --sdk "$candidate" "$classes/dependencies" >"$classes/artifacts"
agent=$(tr ':' '\n' <"$classes/dependencies" | grep '/byte-buddy-agent-[^/]*\.jar$')
[[ -f "$agent" ]] || { echo "Expected one Byte Buddy agent" >&2; exit 1; }
javac --release 17 -proc:none -cp "$cp" -d "$classes" \
    scripts/{CameraBridge,SharedControls,ReplayWindow,GbAlarmHistory}Mock.java \
    scripts/contracts/sdk/*.java scripts/contracts/*.java
previous=
for round in 1 2; do
    run=$(mktemp -d "$out/round-$round-XXXXXXXX")
    echo "Report $run/results.log"
    trap 'tail -25 "$run/results.log" >&2' ERR
    {
        echo "Mock contract round $round"
        date -u
        echo "device-simulator base=$(git rev-parse HEAD)"
        cat "$classes/artifacts"
        python3 scripts/ds-contracts.py
        for test in CameraContract SharedControlsContract RecordingProviderCheck; do
            java -cp "$cp" "io.github.lunasaw.onvif.server.$test"
        done
        for test in onvif.CameraBridgeMock core.SharedControlsMock media.ReplayWindowMock; do
            java -cp "$cp" "io.github.lunasaw.devicesimulator.$test"
        done
        for test in devicesimulator.core.CoreContracts devicesimulator.gb.GbRegistrationContracts \
            devicesimulator.gb.GbControlContracts devicesimulator.gb.GbDialogContracts \
            devicesimulator.gb.GbAlarmHistoryMock onvif.server.OnvifContracts devicesimulator.media.MediaContracts; do
            log="$run/${test##*.}.log"
            java -javaagent:"$agent" -cp "$cp" "io.github.lunasaw.$test" >"$log" 2>&1 \
                || { tail -25 "$log"; exit 1; }
        done
        # Exercise both SDK consumers from this project against the published libraries.
        touch "$run/start"
        "${maven[@]}" -Dtest=AlarmHistoryTest,AlarmHistoryRequestsTest,AlarmHistoryListenerTest \
            surefire:test >"$run/sip-maven.log" 2>&1 \
            || { tail -30 "$run/sip-maven.log"; exit 1; }
        python3 - "$run/start" <<'PY'
from xml.etree import ElementTree
from pathlib import Path
import sys
start = Path(sys.argv[1]).stat().st_mtime_ns
suites = [ElementTree.parse(p).getroot() for p in Path("target/surefire-reports").glob(
    'TEST-*.AlarmHistory*Test.xml') if p.stat().st_mtime_ns >= start]
counts = {key: sum(int(s.get(key, '0')) for s in suites) for key in ('tests','failures','errors','skipped')}
if len(suites) != 4 or counts != dict(tests=9,failures=0,errors=0,skipped=0):
    raise SystemExit(f'Unexpected fresh Sip-Proxy contract results {counts}')
print('Sip-Proxy Mock suites=4', *[f'{k}={v}' for k,v in counts.items()])
PY
        python3 scripts/contract-report.py --sdk "$candidate" "$classes/dependencies" | cmp "$classes/artifacts" -
        python3 scripts/contract-report.py "$run"
        shasum -a 256 "$run/devices.tsv" | cut -d' ' -f1
        if [[ -n "$previous" ]]; then cmp "$previous/devices.tsv" "$run/devices.tsv"; fi
        date -u
        echo "PASS"
    } >"$run/results.log"
    cat "$run/results.log"
    previous="$run"
done
