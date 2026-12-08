# Standalone GB 16-route media evidence

Tested source: `029d828710eeca67edb738c95e92a53746cf37c2`.
Platform: isolated Linux x86-64 cloud, 9 visible CPUs (AMD EPYC), Java 17,
FFmpeg 7.1.5, published Sip-Proxy 1.8.10. Only IPv4 loopback synthetic devices
and fixtures. The standalone GB process ended exit 0.

| Check | Observed |
|---|---|
| Concurrent independent SIP/RTP routes | 16 |
| Actual decoded video | H.264 1920×1080/25 fps via RTP/PT96 MPEG-2 PS |
| Common decoder-progress interval | 300.141 seconds |
| Common observed UTC bounds | 2026-12-08T05:44:36.680+00:00 to 2026-12-08T05:49:36.821+00:00 |
| Frames decoded | 7,658 per route |
| RTP sequence gaps | 0 across the 16 routes |
| Measured PS payload bitrate | 2.029 Mbit/s per route |
| Worst decoder progress gap | 534 ms |
| Teardown | 16/16 BYE; sender port rebound; packet quiet; all independent decoder processes exited; Digest Expires:0 confirmed |

This is the **GB half only** of design PR #1 §4, not complete 16+16 media
acceptance. No evidence of simultaneous ONVIF overlap, final integrated image
or browser playback, live Play or archive seek/speed is asserted.

Per-route evidence (synthetic IDs):
```text
GB device=34020000001320000001 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=505 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000002 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=510 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000003 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=507 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000004 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=509 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000005 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=514 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000006 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=508 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000007 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=505 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000008 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=510 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000009 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=510 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000010 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=508 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000011 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=505 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000012 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=506 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000013 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=534 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000014 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=505 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000015 decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=506 bitrateMbps=2.029 teardown=PASS
GB device=34020000001320000016 decoded=7658 packets=75850 gaps=0 maxDecodeGapMs=506 bitrateMbps=2.029 teardown=PASS
```
