# Combined 32-route reference media result

**PASS for the isolated same-host media harness gate only.** This is not a
release verdict, final-product-image/Compose acceptance, browser playback,
live-camera compatibility, or the whole protocol operation matrix.

- GB verifier/combiner: `9e1cbe2f3d51d59d2f2f4f3e236a0980493e2301`.
- ONVIF verifier: `f141ebbff45d2c9ae360af8f3a1cb63b572c8c26`.
- Same isolated Linux x86-64 host, Java 17, FFmpeg 7.1.5, published
  Sip-Proxy 1.8.10; pinned local MediaMTX relay. IPv4 loopback synthetic only.
- Top-level run passed CPU affinity/idle, available RAM, FD and artifact
  checks; both earlier standalone proofs were independently checked first.
- Both real child processes exited **0** after independently validating their
  routes and resolving their own teardown.

| Check | GB28181 | ONVIF |
|---|---|---|
| Concurrent independent video decoders | 16 | 16 |
| Actual transport and codec | RTP/PT96 MPEG-2 PS, H.264 1920×1080/25fps | RTSP/TCP, H.264 1920×1080/25fps |
| Measured input bitrate per route | 2.029 Mbit/s PS payload | 2.1645–2.1648 Mbit/s |
| Decoded frames per route in that verifier’s checked interval | 7,660 | 12,007–12,012 |
| Worst decoder frame-progress gap | 0.544 s | 0.618 s |
| Wire/decoder conditions | zero RTP sequence gaps; actual H.264 decoder | measured 24.9987–25.0011fps; one independent reader per route |
| Confirmed teardown | 16 BYE; UDP ports rebound; silence; decoders exit; 16 Digest Expires:0 | 16 SOAP/UDP release; RTSP 404 for all 16; relay closed |

The independently validated decoder intervals intersected for **300.237
seconds**, from **2026-12-08 05:59:59.138 UTC** to **06:04:59.375 UTC**. ONVIF
deliberately held a longer 480-second verified window to absorb preparation
skew; that longer ONVIF duration is not the mixed duration.

No stock Main default was changed for the scale verifier. Archived ONVIF
Profile G operations, GB DeviceInfo/PTZ/subscriptions/field read-back, and
real product UI/image acceptance are separate gates.
