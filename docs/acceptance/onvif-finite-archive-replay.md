# Opt-in ONVIF finite recording replay fixture

This test adds actual archive media to the paired Profile G **read-only fixed
archive subset**. It uses synthetic, immutable H.264 MP4 recordings made before
the RTSP relay starts. No camera, live input, hardware, LAN, managed recording
worker, or production access is involved.

Two different cameras are necessary: pinned Onvif-Proxy provides one fixed
archive token and coverage window per camera.

| Camera archive | Advertised half-open UTC window | File payload |
| --- | --- | --- |
| red | 2026-01-01 00:00:00 to 00:00:03 | Red, 160×90 H.264, six frames/s |
| blue | 2026-01-01 00:00:10 to 00:00:13 | Blue, 160×90 H.264, six frames/s |
| gap | 00:00:03 to 00:00:10 | No match; no GetReplayUri or RTSP open |

The independent SDK client queries both actual camera Search services for each
interval and checks exact catalog coverage. The SDK applies UTC overlap
filtering on the returned recording bounds. A successful empty result is a
no-hit refusal at lookup, not a claimed ONVIF SOAP protocol fault. Only the
positive matches call GetReplayUri. Exact returned URIs are allowlisted and fed
to FFmpeg as actual RTSP/TCP reader input. Neither advertised live URI has a
publisher or a relay path.

MediaMTX opens each path on demand. Its FFmpeg child **file-reads and stream-copies**
the immutable, finite MP4 into RTSP; there is no live input, persistent capture,
codec invocation by the publisher, or reload/loop. For each path the decoder
must terminate without a client-side frame cap, produce no more frames than the
file contains, and match decoded frame hashes and expected color. The fixture
requires its finite publisher EOF marker, camera UDP/SOAP socket cleanup, and
relay listener cleanup.

## Run

Use Linux x86-64, JDK 17, Python 3.11+, locally trusted FFmpeg/ffprobe 7.1.5
with libx264, and the pinned paired SDK/profile described in
[the paired build](../onvif-paired-pr4.md).
Provide the official [MediaMTX v1.15.2 Linux/amd64 archive](https://github.com/bluenviron/mediamtx/releases/tag/v1.15.2)
with SHA-256 8143486d886cc2d5c76f98d687cfb2ee6daf947fd45989c9322c0618057dcf5b;
no other archive is accepted. No tools are downloaded by the checker. After
building classes with the paired profile, including test classes:

    flock -n /tmp/device-simulator-media-heavy.lock       python3 scripts/check-onvif-finite-archive.py       --mediamtx-archive /path/to/mediamtx_v1.15.2_linux_amd64.tar.gz       --classpath 'target/classes:target/test-classes:target/dependency/*'

For an ordinary isolated host the lock coordinates only with other local
simulator media tests; it is not a substitute for limiting resources. The
helper uses literal IPv4 loopback and the two known archive paths only.

## Not tested or implied

The two windows are **not** two recordings on the same camera. The curated UTC
metadata selects one whole file; it does not set a clock Range on RTSP. This
MediaMTX bridge does not implement ONVIF clock seek, intra-archive Range or
reverse playback. HTTP archive playback functionality in MediaMTX is not used.
Managed Profile G recording jobs, retention/indexing from captured streams,
device-side archive creation, timed seek/replay, production or ONVIF
certification/interoperability are not claimed. This is separate from live
RTSP capacity and other release gates.

## Observed isolated run

Exit 0 with the shared media lock held, one decoder at a time. Both recorded
files supplied all 18/18 decoded frames with matching source pixel hashes:

- Red archive MP4 SHA-256 c2a03493022bd04f9206a919b530397e2debd76d88b569ba50c970b89aff303c.
- Blue archive MP4 SHA-256 affb47d3e283ae5e897944aaf6932defc7bcaf9d4c8ac6b91d247282fd6d35cb.

The relay independently logged one H.264 publisher and one RTSP/TCP reader
per archive URI. Both publishers reached file EOF; there was no media opening
for the gap, and the SOAP/discovery sockets and relay closed.
