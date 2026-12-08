# GB28181 media reference half (isolated test only)

[Design PR #1 at c7e3756](https://github.com/lunasaw/device-simulator/blob/c7e3756de0488aab9ee7e702122190fc7b8c2b5e/docs/superpowers/specs/2026-12-08-sip-load-machine-design.md)
defines the separate media reference case as **16 GB + 16 ONVIF** at
**1080p/25fps/~2 Mbit/s**, at least **300 seconds of continuous decode**,
plus playback and cleanup. The 20,000-device phase-one gate is a distinct
control-plane test. A standalone GB pass cannot certify the mixed media gate.

## Explicit standalone run

Use an isolated Linux test host with Java 17, Maven, the repository's published
dependencies and fixed `/usr/bin/ffmpeg` with libx264 and the VOB MPEG-2 PS mux.
The ordinary Main remains default-off and keeps its one-port-pair, 4-second
fixture. Neither Main nor Compose exposes this scale test configuration.

```sh
bash scripts/run-gb-media-scale.sh --pilot
bash scripts/run-gb-media-scale.sh --formal
```

Pilot is two routes for ten seconds and is not acceptance. Formal binds 16
independent loopback SIP and RTP routes with unique SIP/channel IDs, credentials,
port pairs and SSRCs. Pre-encoding a fixed 320-second 1080p25 AVC video once
typically takes one to two minutes; shared bytes isolate decoder/transport
capacity from encoder cost. Each route performs real DIGEST REGISTER and
Keepalive, then Playback INVITE → 200 → ACK. It transmits MPEG-2 PS with AVC PSM
as RTP/PT96, not TS or direct local decodes.

The verifier runs a separate FFmpeg decoder for every independently received
RTP stream. It requires the intersection of all decoder-progress windows
to exceed the requested wall-clock duration, true H.264 1920×1080/25fps and
the frame-count floor, decoder progress gaps at most three seconds, zero RTP
sequence discontinuities, and 1.65–2.60 Mbit/s PS payload bitrate per stream.
The summary emits common epoch bounds for alignment with a later ONVIF run.
BYE must return OK, RTP must go quiet, all sender ports must be bindable again,
decoder processes must exit cleanly, and all Digest Expires:0 events must be
independently observed.

An optional second argument is a shared UTC epoch start in seconds; allow
time for both fixtures to prepare, as an already-past start is rejected.
Standalones serialize using a shared local lock. An explicitly approved
combined launch must run both compiled testers under one coordinating lock
and independently calculate a 300-second overlap from their decoder windows.
No arbitrary peer address, input file, production credential, Mac, or
external camera is involved.

## Evidence boundaries and operation coverage

- Pilot (cloud Linux, FFmpeg 7.1.5): 2 routes, 10.003 seconds common decode,
  400 frames each, 2.104 Mbit/s per stream, zero sequence gaps, BYE and
  deregistration passed. This does **not** stand in for the 16-route result.
- This test proves the GB UDP **Playback** media session and fixture release,
  not proprietary device behavior, a browser, a mixed/Compose reference
  result, live `s=Play`, or device-recording discovery, seek/speed, and download.
- Existing GB Catalog/DeviceStatus and signaling Digest/keepalive/renewal
  capabilities are separate. Design §5/C still requires independent evidence
  for DeviceInfo, configurable/reportable uplink and downlink fields, PTZ,
  config writes and read-back, alarm subscriptions and RecordInfo.
- Report the exact tested commit, host/decoder, counts, timing and any failed
  route. Do not label sending count as decoded capacity.

## Combined harness coordinator (explicit isolated run only)

`scripts/combined-media-reference.py verify` checks already captured GB log and
ONVIF JSON with both exact exit codes. The checker requires 16 expected route
IDs per protocol, valid decode, bitrate and stalling metrics independently,
and on both sides full teardown. It computes the **actual epoch-window
intersection**, not the difference between planned start and stop. Shorter than
300 seconds, incomplete metrics, bad exits, or either protocol cleanup failure
all fail the combined result.

`run --approved-isolated-loopback` additionally takes the two prior completed
formal standalone reports, the compiled classpaths, the fixed ONVIF harness
checkout, the pinned MediaMTX archive, and a fresh output directory. The outer
lock covers preflight and both direct child commands; do not run the
standalone wrapper scripts inside the outer lock. Linux CPU affinity, idle
counters, available memory, file limits, the pinned archive hash and exact
source revisions are checked before sending. The GB fixture is prepared before
the ONVIF decoder window opens. GB's negotiated cap is 320 seconds; ONVIF holds
480 seconds to absorb startup skew. Both children must exit 0, and the
independently observed epoch windows must overlap at least 300 seconds. The
coordinator writes `combined.json` plus both logs on each isolated run.

This still does not substitute for a combined smoke launched from the final
product image and user entrypoint. Keep those result scopes separate.
