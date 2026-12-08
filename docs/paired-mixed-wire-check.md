# Opt-in mixed GB28181 + ONVIF wire verifier

This independent CLI verifier uses one real Coordinator with both ShardedGbEngine
and PairedOnvifEngine from the opt-in candidate. It does not run by default,
launch peers, bind outward-facing targets, use production systems, or decode
video. Run only in a dedicated loopback resource window.

Build the pinned paired profile using the [paired local build](onvif-paired-pr4.md),
then specify the Maven runtime/test classes:

    CP='target/classes:target/test-classes:target/dependency/*'
    java -cp "$CP" io.github.lunasaw.devicesimulator.onvif.PairedOnvifScaleCheck \
      --plan 19000 1000 120 500 15060,15061,15062,15063 18081,18082,18083,18084

Plan mode does not start devices, contact peers, or perform any benchmark.
It computes each shard's expected exact ID digest from the numeric suffix
modulo the peer count. Passing --mixed instead of --plan is the run step:

    DS_ALLOW_PAIRED_MIXED_LOAD=true \
      DEVICE_SIMULATOR_SIP_PASSWORD_FILE=/private/path/to/disposable-peer-password \
      java -cp "$CP" io.github.lunasaw.devicesimulator.onvif.PairedOnvifScaleCheck \
      --mixed 19000 1000 120 500 15060,15061,15062,15063 18081,18082,18083,18084

The example is 120 seconds of steady time and a configured 500 starts/second,
not an assertion of achieved throughput or completed acceptance. The four
pre-started SipLabPeer processes must be fresh (all counters and participant
sets empty), use the same disposable password and configured SIP platform ID,
and expose the indicated evidence endpoints. The test refuses nonempty peers;
it intentionally leaves peer processes alive after checking registration cleanup.
Set the usual SIP server ID as needed for the peer fixture.
Both SIP and evidence ports are restricted to literal 127.0.0.1. The explicit
paired ONVIF configuration requires file-descriptor headroom; 1,000 camera
sockets alone need 1,000 descriptors, with the adapter preflight requiring
1,160 free process descriptors. Allow additional host headroom for the separate
peers, protocol workers and evidence clients.

The verifier checks:

- One common coordinator run ID, both exact fleet counts, and no failed,
  retained, or unacknowledged endpoints after teardown.
- Each SIP shard has the exact expected registered and online ID hashes;
  active, live and unique heartbeat counts match the expected shard count.
  Independent observations continue at steady checkpoints (including runs of the
  ONVIF probe), and teardown verifies all exact-namespace registrations were
  removed by SIP unregister, not expiry, with zero online and active. A shard
  must receive at least one fleet-equivalent of fresh heartbeat responses after
  the initial steady sample.
- Every ONVIF device independently returns its exact WS-Discovery EPR/XAddr and
  SOAP model/serial, with no duplicate EPR, serial, UDP port, or SOAP path.
  Every device responds to four independent SOAP clock polls. After shutdown,
  every UDP port is actually reusable, every old SOAP route returns 404,
  and the shared SOAP listener closes.
- Only after these checks succeed does the runner emit PAIRED_MIXED_WIRE_PASS.
  The Coordinator's own verdict remains UNVERIFIED by design.

This does not substitute for the separate long SIP-only benchmark, real
Voglander ingestion, RTSP decoding, or hardware validation.
