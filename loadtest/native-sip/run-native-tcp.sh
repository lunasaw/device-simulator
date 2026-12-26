#!/usr/bin/env bash
# Fixed private local SIP test; not for any external server.
set +x
set -euo pipefail
src="$(cd "$(dirname "$0")" && pwd)"
mode=${1:-}
out_parent=${SIP_EVIDENCE_ROOT:-"$PWD"}
sdk_sha=3327ec381f01a7ad30d23e6866df399e0119f2ed52364bdb796ffb81be33cb2d
case "$mode" in
 single) port=25112; duration=70; dialogs=3; expected="sessions=0 register=2 challenge=3 online=2 offline=1 keepalive=3" ;;
 pair) port=25112; duration=70; dialogs=6; expected="sessions=0 register=4 challenge=6 online=4 offline=2 keepalive=6" ;;
 smoke) port=25112; duration=70; dialogs=6; expected='sessions=0 register=143 challenge=271 online=143 offline=128 keepalive=384' ;;
 acceptance) port=25060; duration=750; dialogs=1200; expected='sessions=0 register=50000 challenge=60000 online=50000 offline=10000 keepalive=1200000'; minimum_fd=11000
  [[ ${LOCAL_SIP_COMBINED_APPROVED:-} == 1 ]] || { echo 'Set LOCAL_SIP_COMBINED_APPROVED=1 for the local load profile'; exit 2; }
  exec 9>"${SIP_LAB_LOCK:-${TMPDIR:-/tmp}/sip-native-local.lock}"
  flock -w 60 9 || { echo 'Local lab lock busy'; exit 3; }
  fd="$(ulimit -n)"; [[ "$fd" == unlimited || "$fd" -ge "$minimum_fd" ]] || { echo "Open-file soft limit must be at least $minimum_fd per process"; exit 4; }
  ;;
 *) echo 'usage: run-native-tcp.sh single|pair|smoke|acceptance'; exit 2 ;;
esac
: "${JAVA_HOME:?Set JAVA_HOME to an existing Java 17 JDK}"
: "${SIP_SDK_CLASSPATH:?Provide the exact prebuilt native SDK candidate dependency classpath}"
[[ -x "$JAVA_HOME/bin/java" && -x "$JAVA_HOME/bin/javac" && "$JAVA_HOME" == /* ]] || { echo 'JAVA_HOME must be an absolute JDK directory'; exit 4; }
version=$("$JAVA_HOME/bin/java" -version 2>&1)
[[ "$version" == *'version "17.'* ]] || { echo 'Use Java 17'; exit 4; }
if [[ ${SIP_CONSOLE_PASSWORD_STDIN:-} == 1 ]]; then
 IFS= read -r -n 129 fixture_password || exit 4
 [[ "$fixture_password" =~ ^[A-Za-z0-9!@#%^*._+=-]{12,128}$ ]] || { echo 'Invalid synthetic console password'; exit 4; }
else
 : "${SIP_FIXTURE_PASSWORD_FILE:?Provide an absolute path to a private synthetic credential file}"
 [[ -f "$SIP_FIXTURE_PASSWORD_FILE" && "$SIP_FIXTURE_PASSWORD_FILE" == /* && -r "$SIP_FIXTURE_PASSWORD_FILE" ]] || { echo 'Provide an absolute readable fixture credential path'; exit 4; }
python3 - "$SIP_FIXTURE_PASSWORD_FILE" <<'PY'
from pathlib import Path
import os,sys
p=Path(sys.argv[1])
if p.stat().st_mode & 0o077:raise SystemExit('Fixture file must be private to the current user (chmod 600)')
if len(p.read_text().strip())<12:raise SystemExit('Fixture password must be 12+ characters')
PY
 fixture_password="$(cat "$SIP_FIXTURE_PASSWORD_FILE")"
fi
IFS=: read -r -a entries <<<"$SIP_SDK_CLASSPATH"
[[ ${#entries[@]} -gt 1 ]] || { echo 'SDK classpath must contain the runnable runtime dependency set'; exit 4; }
common=
for path in "${entries[@]}"; do
 [[ -f "$path" && "$path" == /* ]] || { echo "SDK entries must be readable absolute JAR paths"; exit 4; }
 case "${path##*/}" in
  sip-common-*.jar) [[ -z "$common" ]] || { echo 'Multiple SIP common files on classpath'; exit 4; }; common="$path";;
 esac
done
[[ "$common" ]] || { echo 'Required native sip-common jar not found'; exit 4; }
got="$(sha256sum "$common" | awk '{print $1}')"
# The two short development samples also support the pinned released SDKs (1.8.10 legacy pin,
# and 1.8.12 committed in docs/acceptance/contracts/full-1.txt & full-2.txt, commit e49da0f).
# Local debugging scope only; smoke/acceptance still strictly require sdk_sha (1.8.10 candidate).
released_sha=ebfd347162049dbcc1e26cf3fe13a2feccae7f74eb4161dd86672e61e020cd91
released_1812_sha=a74f8bc60a6d41a39058c6c311e6477977e6ebdb686727898c779fd5a498ca3f
if [[ "$mode" == single || "$mode" == pair ]]; then
 if [[ "$got" == "$released_sha" ]]; then sdk_sha=$released_sha
 elif [[ "$got" == "$released_1812_sha" ]]; then sdk_sha=$released_1812_sha
 fi
fi
[[ "$got" == "$sdk_sha" ]] || { printf 'Wrong Sip-Proxy candidate:\n expected %s\n got      %s\n' "$sdk_sha" "$got"; exit 4; }
[[ -d "$out_parent" ]] || { echo 'SIP_EVIDENCE_ROOT must be an existing writable directory'; exit 4; }
out_parent="$(cd "$out_parent" && pwd)"
umask 077
d=$(mktemp -d "$out_parent/sip-native-${mode}.XXXXXX"); cd "$d"
printf 'Evidence: %s\n' "$d"
[[ ${SIP_RUN_POINTER:-} == '' ]] || printf '%s\n' "$d" >"$SIP_RUN_POINTER"
printf '%s\n' "$version" >jdk-version.txt
sha256sum "${entries[@]}" | awk '{n=$0;sub(/^.*\//,"",n);print $1,n}' >sdk-artifacts.sha256
mkdir -p classes nio-overlay/sip
(cd nio-overlay && "$JAVA_HOME/bin/jar" xf "$common" sip/config.properties)
printf '\ngov.nist.javax.sip.MESSAGE_PROCESSOR_FACTORY=gov.nist.javax.sip.stack.NioMessageProcessorFactory\n' >>nio-overlay/sip/config.properties
"$JAVA_HOME/bin/javac" -cp "$SIP_SDK_CLASSPATH" -d classes "$src/CombinedPointplayServer.java"
mkfifo control.fifo
exec 8<>control.fifo
# JVM accepts the dummy password as an inherited fixture env var without printing it or placing it in argv.
STOCK_SIP_FIXTURE_PASSWORD="$fixture_password" POINTPLAY_PROFILE="$mode" \
 "$JAVA_HOME/bin/java" -Xmx1200m -cp "$d/nio-overlay:$d/classes:$SIP_SDK_CLASSPATH" lab.stocksip.CombinedPointplayServer <&8 >sdk.log 2>&1 & p=$!
watch=
trap '[[ -z "$watch" ]] || kill "$watch" 2>/dev/null || true; kill "$p" 2>/dev/null || true; wait "$p" 2>/dev/null || true; rm -f control.fifo' EXIT
for ((i=0;i<100;i++)); do
 grep -q "tcp://127.0.0.1:$port 启动成功" sdk.log && break
 kill -0 "$p"; sleep .1
done
grep -q "tcp://127.0.0.1:$port 启动成功" sdk.log
python3 -B "$src/watch_tcp.py" "$p" >usage.jsonl & watch=$!
# GNU timeout is a safety bound only; DS_NATIVE_TIMEOUT_BIN may point at it (e.g. gtimeout on macOS),
# otherwise fall back to a portable perl alarm (alarm survives exec).
timeout_bin=${DS_NATIVE_TIMEOUT_BIN:-}
if [[ -z "$timeout_bin" ]]; then
 if command -v timeout >/dev/null 2>&1; then timeout_bin=timeout
 elif command -v gtimeout >/dev/null 2>&1; then timeout_bin=gtimeout
 fi
fi
run_bounded() {
 if [[ -n "$timeout_bin" ]]; then "$timeout_bin" "$@"
 else perl -e '$s=shift; alarm $s; exec @ARGV or die "exec failed: $!\n"' "$@"
 fi
}
set +e
if [[ ${SIP_CONSOLE_PASSWORD_STDIN:-} == 1 ]]; then
 run_bounded "$duration" python3 -B "$src/stable_tcp_pointplay.py" "$mode" >wire.jsonl < <(printf '%s\n' "$fixture_password")
else
 run_bounded "$duration" python3 -B "$src/stable_tcp_pointplay.py" "$mode" >wire.jsonl
fi
rc=$?
unset fixture_password
set -e
echo "$rc" >client-exit
# Native dialog termination is asynchronous and post-runtime checks are outside the load interval.
printf '%s\n' '{"phase":"cooldown"}' >>wire.jsonl
cooldown=${SIP_CONSOLE_COOLDOWN_SECONDS:-11}
[[ "$cooldown" =~ ^[0-9]{1,3}$ && "$cooldown" -ge 11 && "$cooldown" -le 120 ]] || exit 4
sleep "$cooldown"
grep '^STOCK_SIP ' sdk.log | tail -1 | tee final.txt
grep '^POINTAPP resource ' sdk.log | tail -1 | tee final-resource.txt
if [[ "$rc" == 0 ]]; then
 python3 -B "$src/verify-pointplay.py" "$d" "$dialogs"
 python3 -B "$src/verify-combined-lifecycle.py" "$d" "$mode"
 grep -Fq "$expected" final.txt
 grep -q 'dialogs=0$' final-resource.txt
fi
cat wire.jsonl | grep -E '"registered"|"summary"'
exit "$rc"
