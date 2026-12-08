# Opt-in ONVIF shared-transport pair (unpublished upstream source)

The regular simulator build stays on Maven Central `onvif-client:0.1.2` and
`onvif-server:0.1.2`, with its original Main and lifecycle. This candidate pairs
the simulator with exactly [Onvif-Proxy PR #4 at b204db9](https://github.com/lunasaw/Onvif-Proxy/tree/b204db920407cbc37d19b6e90b53a1bb442e4821).
It is opt-in and not the stock Compose image. The paired entry point is
`io.github.lunasaw.devicesimulator.web.PairedMain`; there is no runtime
reflection, fallback to the released backend, or assumption that group symbols
are available in 0.1.2.

## Local build

With Java 17 and Maven, prepare the unpublished dependencies in a private Maven
repository. The script builds only source from the pinned Git tree (not changes
in the supplied checkout), sorts class entries and fixes archive timestamps.
The opt-in Maven profile sets a distinct candidate artifact version and includes
paired source and tests only.

```sh
git clone https://github.com/lunasaw/Onvif-Proxy.git /tmp/onvif-proxy-pr4
git -C /tmp/onvif-proxy-pr4 fetch origin refs/pull/4/head
scripts/build-onvif-pr4-local.sh /tmp/onvif-proxy-pr4 "$PWD/.local-m2"
mvn -Dmaven.repo.local="$PWD/.local-m2" -Ponvif-paired-pr4 clean verify dependency:copy-dependencies
DS_ONVIF_NAMESPACE=my-stable-unique-lab \
DS_ONVIF_PAIRED_CAP=2 \
DS_ONVIF_RTSP_MAIN=rtsp://127.0.0.1:8554/main \
DS_ONVIF_RTSP_SUB=rtsp://127.0.0.1:8554/sub \
java -cp 'target/classes:target/dependency/*' io.github.lunasaw.devicesimulator.web.PairedMain
```

For the default path, run `mvn clean verify` without the profile. Clean before
switching build profiles so classes from the previous build do not remain.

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
