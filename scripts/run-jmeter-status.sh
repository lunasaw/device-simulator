#!/usr/bin/env bash
set -euo pipefail
out=${1:?usage: run-jmeter-status.sh OUT_DIR [threads] [seconds] [port]}
threads=${2:-4} seconds=${3:-10} port=${4:-18090}
for x in "$threads" "$seconds" "$port"; do [[ "$x" =~ ^[1-9][0-9]{0,4}$ ]] || exit 2; done
(( threads <= 10 && seconds <= 60 && port <= 65535 )) || exit 2
base=$(cd -- "$(dirname -- "$0")/.." && pwd)
mkdir -- "$out"
jmeter=${JMETER:-jmeter}
"$jmeter" -n -t "$base/loadtest/status.jmx" -Jthreads="$threads" -Jseconds="$seconds" -JconsolePort="$port" \
    -l "$out/status.jtl" -j "$out/jmeter.log" -e -o "$out/html"
python3 - "$out/status.jtl" <<'PY'
import csv,sys
with open(sys.argv[1], newline="") as f:
    rows=list(csv.DictReader(f))
assert rows, "no samples"
failed=sum(r["success"]!="true" for r in rows)
print(f"HTTP status samples={len(rows)} failed={failed}; not a SIP capacity result")
assert not failed, "status assertions failed"
PY
