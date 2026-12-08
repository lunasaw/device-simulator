# 2026-12-08 · Single Sip-Proxy native TCP signal acceptance

Linux private loopback. One pinned native Sip-Proxy candidate using JAIN NIO; 10,000 distinct persistent TCP sockets, not multiplexed. Standard authentication and GB28181 signaling only. Fixed 600-second window, 120 five-second rounds, 10 point-play dialogs per round on already connected devices.

| Verified metric | Result |
| --- | ---: |
| Matched heartbeats | 1,200,000 / 1,200,000 |
| Heartbeat RT P50 / P95 / P99 / max | 0.503 / 3.713 / 24.525 / 414.898 ms |
| Worst all-sample P99 across 120 rounds | 124.696 ms |
| Actual send-to-schedule lag P99 | 56.328 ms |
| INVITE → 200 → ACK → BYE → 200 | 1,200 / 1,200 independently correlated |
| Native INVITE / BYE / entire dialog P99 | 61.154 / 63.047 / 136.011 ms |
| Digest register / renew / unregister | 10,000 / 40,000 / 10,000 successful |
| Session registry and dialogs after teardown | 0 / 0 |
| Native process file descriptors | 136 baseline → 10,136 peak → 136 final |
| Native process peak threads and RSS | 58 threads; 1.24 GiB RSS |
| GC observations | 2,049 collections, 11.621 s cumulative; no forced GC |

TCP signal capacity and latency pass for this tested candidate and window. The heap and RSS did not return to baseline in the short post-load window. This evidence cannot determine whether retained memory is transient, timer-bound, or a leak; a longer isolated cool-down with allocation and retention measurement is needed. UDP 20,000 cold-path acceptance, actual media, and production deployment are separate and are not claimed. The portable packaged runner itself was independently verified with its 128-device smoke profile, in addition to the accepted full run of the equivalent laboratory harness.
