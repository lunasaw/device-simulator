# Sip-Proxy native GB28181 signal-only acceptance

This Linux loopback fixture for device-simulator drives the real Sip-Proxy GB28181 server SDK, not a simulator acting as a substitute platform. It does not open a media socket or stream RTP. All destinations are fixed to 127.0.0.1. Use a private synthetic test credential, never a deployment secret.

## Reproduce

Requirements: Linux /proc, Python 3.11+, Bash, GNU coreutils, flock, unzip, Java 17 JDK, and a prebuilt complete native SDK runtime classpath (absolute, colon-separated JAR paths). No dependency downloads or kernel tuning. sdk-provenance.json pins the measured SDK; the runner refuses a mismatched sip-common JAR and logs the input artifact hashes by basename. The measured candidate is based on public Sip-Proxy `553ac85f27f09732d4cf8783f1251d40b4634bf7`. This directory includes the exact source diff, `sip-common-measured-candidate.patch`, and the changed bytecode hashes in `sip-common-measured-candidate.classes.sha256`. The patch uses zero-context diffs: apply it with `git apply --unidiff-zero` against the pinned original source. The assembled JAR is not bundled or released as stock. Supply the original pinned candidate JAR for an exact artifact replay. A Maven rebuild can produce different archive bytes (for example, timestamps); record its hash and classify a changed artifact as a separate run rather than relaxing the exact-artifact gate. Do not silently swap in the stock Maven release.

    umask 077
    FIXTURE_KEY=$(mktemp)
    python3 -c 'import secrets; print(secrets.token_hex(24))' >"$FIXTURE_KEY"
    export SIP_FIXTURE_PASSWORD_FILE="$FIXTURE_KEY"
    export JAVA_HOME=/absolute/path/to/jdk-17
    export SIP_SDK_CLASSPATH=/absolute/path/to/dependency1.jar:/absolute/path/to/dependency2.jar
    export SIP_EVIDENCE_ROOT="$PWD"
    python3 recovery-regression.py
    ./run-native-tcp.sh smoke
    # Run only with 127.0.0.1:25060 free on this isolated local host:
    LOCAL_SIP_COMBINED_APPROVED=1 ./run-native-tcp.sh acceptance

The runner compiles its fixture source into the evidence directory and gives this private lab JVM the JAIN NioMessageProcessorFactory via a copy of the SDK resource. It does not modify the supplied JAR, kernel, global limits, SIP configuration, or production services. Smoke uses port 25112 and three five-second rounds with 128 devices; acceptance uses 25060, one JVM, 10,000 distinct persistent TCP connections, 120 five-second rounds (10 minutes), and 10 point-play calls per round on selected connected identities (roughly 2/s). Each point-play transaction has a real INVITE response, native dialog ACK, native BYE and correlated final 200; media is out of scope. Digest renewals and shutdown are independently gated, exact sample clocks and correlation are verified, and native session/dialog registries must be zero after normal shutdown. Missed heartbeats are counted in the planned-window denominator; missed sends are reported separately from sent-but-no-ACK.

For the full profile the soft open-file limit must already be at least 11,000 per process; configure the isolated host before starting if needed. No connection multiplexing substitutes for 10,000 connections. SIP_LAB_LOCK optionally chooses an alternative local lock file. Keep the execution attached or correctly supervised until verification ends, and delete the temporary credential file afterward.

## Evidence and latency definitions

- wire.jsonl: registration, shared monotonic scheduling anchor and end, exact per-five-second planned/sent/ACK/missing counters, schedule delay, and all-attempts P99. raw-microseconds.bin stores each round's RTTs first, then each round's send delays, as unsigned 32-bit microseconds (missing sentinel 0xffffffff). A stale response to a timed-out request is never passed as the next reply: Call-ID, Via branch, and CSeq must match. More than one second late before send is counted unsent, not burst-replayed. recovery.jsonl records per-slot recoveries and terminal cases.
- lifecycle.jsonl: per-identity authenticated register/renew/unregister, monotonic start/end and individual challenge/authentication RT. Renewal is not a new socket.
- pointplay.jsonl records correlated wire events and sdk.log the SDK's matching INVITE and BYE events. verify-pointplay.py writes exact totals, unmatched/missing counts, p50/p95/p99/max INVITE/BYE/end-to-end latency, and row evidence.
- usage.jsonl and sdk.log resource lines measure observed native JVM CPU, RSS, open FDs, threads, heap used/committed/latest post-GC occupancy, GC counts/time, and native dialog count. These process observations are not full host attribution or proof of no retained-object leak.
- verified-combined-summary.json: independently recomputed round clocks, heartbeat stats, auth inventory, native cleanup and resources. client-exit, final.txt, final-resource.txt preserve terminal status. Do not mark accepted without validating all traces. Failed/aborted runs are diagnostic evidence, not interchangeable with the scheduled full profile.


## Charts and CSV

After native teardown and verifier output, generate the offline charts bundle:

    python3 report.py --run /absolute/path/to/acceptance-output \
        --output /absolute/path/to/report --acceptance \
        --label "TCP 10000 persistent connections · 10 minutes · concurrent point-play"

Open `index.html` in the output directory. Keep the CSV files beside it for audit.
Use a distinct output path. A smoke run must not be submitted as a passing formal acceptance.

## Local web console

Trusted operator configuration (not accepted from browser input):

- `DS_NATIVE_ENABLED=1`
- `DS_NATIVE_RUNNER`: absolute path to this directory's `run-native-tcp.sh`.
- `DS_NATIVE_JAVA_HOME`: absolute Java 17 JDK path.
- `DS_NATIVE_SDK_CLASSPATH`: absolute, colon-separated native SDK JAR paths as above.
- `DS_NATIVE_FIXTURE_PASSWORD_FILE`: readable local synthetic credential with mode 0600.
- `DS_STATE_DIR`: private service-state directory persisted across restarts.

The default remains the legacy simulator; the native section is not enabled automatically in Docker. Its buttons only invoke the two fixed loopback profiles. The controller and legacy jobs share the active-run fence; they are not allowed to run together. Stopping stops further scheduled work and authenticates logout; after a 75-second cooldown the service checks native device and dialog counters before releasing the fence. Unknown results (including interrupted/restarted backend) fail closed, preserving evidence and the fence. Reconcile the previous isolated job and its owned native engine offline before provisioning a new state directory; never treat removing a fence as cleanup. The report is offered only when both independent native signal verifiers pass. Memory and UDP are not certified by this TCP panel.

New-task settings are read from `GET /api/native/config`. The response publishes
the fixed loopback upstream, deployment-only password presence, profile ports,
and the fixture's identity and pacing rules. The default upstream port in this
response is the smoke port; use the selected profile's `port` for submissions.
Devices authenticate with their own generated SIP IDs, not one shared username.

`POST /api/native/start` accepts either the original `?profile=tcp-smoke`
(or `tcp-10k`) with no body, or an `application/json` object such as
`{"profile":"tcp-smoke","upstream":{"host":"127.0.0.1","port":25112}}`.
Optional `upstream` and `rules` fields are assertions against the selected
profile, never overrides, except for optional write-only `upstream.password`
on the enabled local fixture. The input is only for a disposable synthetic
credential of 12–128 characters (ASCII letters/digits and `!@#%^*._+-=`).
If omitted, the operator-managed private file is used unchanged. A submitted
credential travels through anonymous pipes to the owned fixture and is
not written to a file or returned by the API. It is present in process memory
and the owned fixture JVM environment while the run is active, so never enter
real credentials. The console does not accept a shared username, unlisted
endpoint addresses, or edits to fixture identity and pacing.
