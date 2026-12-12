#!/usr/bin/env bash
# Run in the same isolated Linux job and PID namespace as the two owned Java lab processes.
# Do not use --force-diagnostic-gc during latency/throughput evidence collection.
set -euo pipefail
if [[ "$#" -lt 3 || "$#" -gt 4 ]]; then echo "usage: $0 simulator-pid peer-pid output-dir [--force-diagnostic-gc]" >&2; exit 2; fi
sim=$1 peer=$2 out=$3 diagnostic=${4:-}
[[ "$sim" =~ ^[1-9][0-9]*$ && "$peer" =~ ^[1-9][0-9]*$ && "$sim" != "$peer" ]] || exit 2
[[ -z "$diagnostic" || "$diagnostic" == "--force-diagnostic-gc" ]] || exit 2
umask 077
mkdir -p "$out"
jcmd=${JCMD:-jcmd}
for role in simulator peer; do
  pid=$sim; [[ "$role" != peer ]] || pid=$peer
  [[ "$(cat /proc/$pid/comm)" == java ]] || exit 3
  # Require the caller's lab process and expected entrypoint, without printing argv or secrets.
  expected=io.github.lunasaw.devicesimulator.web.Main
  [[ "$role" != peer ]] || expected=io.github.lunasaw.devicesimulator.peer.SipLabPeer
  [[ "$(stat -c %u /proc/$pid)" == "$(id -u)" ]] || exit 3
  tr '\0' '\n' <"/proc/$pid/cmdline" | grep -Fx "$expected" >/dev/null || exit 3
  { grep -E '^(Threads|VmRSS|VmHWM|VmSize):' "/proc/$pid/status"; printf 'FDs: %s\n' "$(find "/proc/$pid/fd" -mindepth 1 -maxdepth 1 | wc -l)"; } >"$out/$role.os.txt"
  if [[ -n "$diagnostic" ]]; then
    timeout 15 "$jcmd" "$pid" GC.run >"$out/$role.gc.txt"
    timeout 15 "$jcmd" "$pid" GC.class_histogram >"$out/$role.histogram.txt"
  fi
  timeout 15 "$jcmd" "$pid" GC.heap_info >"$out/$role.heap.txt"
  timeout 15 "$jcmd" "$pid" VM.native_memory summary >"$out/$role.native.txt"
done
