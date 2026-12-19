# ONVIF shared transport with the released SDK

The normal Maven build uses Onvif-Proxy 0.1.4. Shared transport and stable identity from [PR #4](https://github.com/lunasaw/Onvif-Proxy/pull/4) are available through [PR #8](https://github.com/lunasaw/Onvif-Proxy/pull/8). No local SDK build or Maven profile is needed. For the main simulator see the [runtime configuration](roadmap/extended-build.md). The separate coordinator entry point remains available.

```sh
mvn -DskipTests package
DS_ONVIF_NAMESPACE=my-stable-unique-lab \
DS_ONVIF_PAIRED_CAP=2 \
DS_ONVIF_RTSP_MAIN=rtsp://127.0.0.1:8554/main \
DS_ONVIF_RTSP_SUB=rtsp://127.0.0.1:8554/sub \
java -cp 'target/classes:target/lib/*' io.github.lunasaw.devicesimulator.web.PairedMain
```

## Behavior and acceptance scope

- Each camera has a distinct unicast UDP endpoint and UUID-prefixed SOAP route
  on the group's shared HTTP port. All listeners are loopback-only.
- EPR and SOAP serial are derived from a versioned string containing the
  operator-supplied stable namespace and coordinator logical device ID. Keep
  that namespace unchanged across restarts and unique between independent labs.
- Device start requires independently received ProbeMatch plus
  GetDeviceInformation with the expected wire identity. Subsequent health is
  SOAP clock polling; ONVIF does not use SIP-style registration or heartbeats.
- Two cameras were tested over real sockets through the coordinator across two
  complete runs, including discovery, Media1 URI resolution, wire identity
  reuse, state progression and shutdown. A new engine using the same namespace
  recreated the exact identity; a different namespace produced a different
  identity. These checks do not decode RTSP or exercise production/Voglander.
- Adapter cap is 32 (default 16). The upstream's separate 1,000-device
  transport exercise is not a simulator or platform capacity claim.

The separate mixed console smoke is opt-in and runs only two GB plus two ONVIF
cameras on isolated loopback ports. It asserts the exact two GB IDs at the
Sip-Proxy peer, GB heartbeat/unregistration evidence, and all four coordinator
releases. The coordinator itself still reports `UNVERIFIED`; the independent
checker, not the app, awards a local smoke result.

```sh
python3 scripts/check-onvif-paired-mixed.py \
  --classpath 'target/classes:target/dependency/*'
```

Observed: 4/4 devices, 2 exact GB registrations, 4 GB heartbeat responses,
2 GB unregistrations, 4/4 releases and 0 GB devices online afterward. The
separate ONVIF coordinator check supplies independently probed wire identity and
per-camera SOAP/UDP shutdown evidence.
