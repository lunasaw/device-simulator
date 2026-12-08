# ONVIF device simulation scope

The simulator hosts the genuine `io.github.lunasaw:onvif-server:0.1.2` engine and checks it with `onvif-client:0.1.2` over UDP and HTTP. Each logical camera binds its own ephemeral UDP/HTTP listener, on literal loopback only; there is no multicast, subnet scan, external egress, or production network support. HTTP is unauthenticated and intended only for the local lab. The separately configured main and sub RTSP URIs are advertised, not produced or decoded by this adapter.

| Capability | Evidence |
| --- | --- |
| WS-Discovery | Real UDP unicast Probe/ProbeMatch, unique EPR for each concurrently running camera, matching HTTP XAddr |
| Device SOAP | Actual GetDeviceInformation (model and serial) and GetSystemDateAndTime |
| Media1 | Actual GetProfiles (main/sub) and GetStreamUri for each profile; does not prove video |
| Lifecycle | Start handshake, periodic SOAP polling, UDP/HTTP stop, stopped peer isolation and restart |
| Multicast / LAN discovery | Not enabled or verified |
| RTSP / PTZ / Events / Profile G / Voglander ingestion | Not verified by this simulator check |

ONVIF has no SIP-style registration, unregistration or heartbeat. Here, the online state is driven by confirmed responses to a client poll. Stopping closes listeners; it does not advertise a network departure. The application ID is stable, but the ONVIF endpoint reference and serial are only stable until the SDK server stops. They change after a stop and restart.

## Upstream changes needed for long-lived or large-device simulations

1. In Onvif-Proxy, add a backward-compatible overload accepting a validated UUID plus a unique stable serial, and use both in WS-Discovery/GetDeviceInformation instead of initializing `cameraId` via `UUID.randomUUID()` and deriving a 12-digit serial suffix from it. Keep the original random-identity factory for existing callers. Derive configurable identities from a versioned persistent lab namespace and logical camera IDs, not listener ports. Verify the same EPR/serial after rebind and different identities across cameras and lab namespaces.
2. The SDK currently creates one HTTP dispatch loop, one UDP listener thread, an eight-worker pool, individual sockets and bounded per-camera queues per server. A tick after startup avoids Discovery wait, but a newly started camera performs the SDK's bounded discovery and SOAP verification. The adapter restricts devices to 1–32 per instance and probe concurrency to four. Reaching 1,000 needs a shared bounded HTTP/UDP transport and per-camera isolated routing/state, or deliberate sharding with a resource budget and platform-level acceptance. Merely raising the adapter limit does not prove 1,000 devices, steady-state polling, or 1,000 decoded video feeds.

## Local smoke figures

The opt-in `OnvifScaleCheck` performs 30 one-second sweeps of 32 devices. It passed **960/960** SOAP clock polls in about 34.5 seconds including startup and detected no remaining named listener/worker threads after close. One run observed 377 live Java threads and a sampled JVM peak RSS of 280,428 KiB. This helps explain why the current engine topology is not a 1,000-device solution; it does not measure Voglander ingestion or decoding.

After `mvn test-compile dependency:copy-dependencies`, rerun the opt-in check on Linux or macOS:

```sh
java -cp 'target/classes:target/test-classes:target/dependency/*' io.github.lunasaw.devicesimulator.onvif.OnvifScaleCheck
```
