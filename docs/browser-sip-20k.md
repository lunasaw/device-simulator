# Signaling-only browser-owned GB28181 lifecycle acceptance

This workflow tests exact app tree `b71964cb9bc58d2128c2781297daa026e474cf21` plus three test-only files. It does not call perturbation, diagnostics/GC, ONVIF, or media endpoints.

Only six browser POSTs are permitted: Initialize, Start and Stop/Destroy for each of two full-size runs. The first uses quantity mode and maintains an independently verified 20,000 accepted fresh online identities for 1,800 measured seconds; the second uses ratio mode with a new run ID and repeats the full 20,000-ID register/stop/zero cycle with a 20-second hold. Both exercise page reload in steady and the first checks malformed configuration without a POST. No mocked response, fixture browser state, production endpoint or external SIP target.

Four independent loopback SIP peers each report all 5,000 expected fresh identities (ordered-set SHA-256) and matching active REGISTER set size every five seconds. The peer 15-second expiry window defines freshness. Every peer must supply acknowledgement counters for REGISTER, heartbeat and unregister without registration expiry as a substitute for cleanup, and independently report zero sessions afterwards; the simulator must clear allocated/in-flight/remote-pending resources. Native 1440×920 screenshots, JSONL, source SHA and Compose image metadata are retained.

Run the manual browser-sip-20k workflow on a dedicated hosted runner. Formal is 20,000 routes/30 minutes. Pilot is 8 routes/20 seconds per cycle and cannot close the formal gate. This is distinct from a CLI-created run; it does not prove media, ONVIF, physical equipment, or the separate 100-device disturbance gate. Use only its disposable environment.
