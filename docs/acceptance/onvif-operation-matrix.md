# Paired ONVIF operation / field evidence

The [reviewed design revision](https://github.com/lunasaw/device-simulator/blob/c7e3756de0488aab9ee7e702122190fc7b8c2b5e/docs/superpowers/specs/2026-12-08-sip-load-machine-design.md)
from [design PR #1](https://github.com/lunasaw/device-simulator/pull/1) separates
A+B (isolated 20k GB signal/console milestone) from the full C/D ONVIF, mixed,
media and release gates. This matrix is **C-scope synthetic wire evidence**,
not a claim that C or D as a whole is finished. It complements previously
separate two-camera Compose, paired lifecycle, standalone H.264 RTSP, and
mixed load runs.

The [machine-readable inventory](onvif-operation-matrix.json) distinguishes
deploy-time configurable fields, protocol reporting/query, mutation, and
verified write/read-back, with unavailable and implementation-only operations
explicit. The simulator reuses Onvif-Proxy
[b204db9](https://github.com/lunasaw/Onvif-Proxy/tree/b204db920407cbc37d19b6e90b53a1bb442e4821);
this test branch does not ship a separate SOAP implementation or modify the
default 0.1.2 application entrypoint.

## Small fixture configuration

- Both optional credentials fields are required together:
  DS_ONVIF_AUTH_USER and DS_ONVIF_AUTH_PASSWORD_FILE. The latter must be a local
  regular UTF-8 file containing one nonblank line, at most 1024 bytes. A final
  LF/CRLF is permitted. Do not put passwords in argv, logs, or CI artifacts.
  Valid WS-UsernameToken PasswordDigest requests succeed; missing or wrong
  credentials fail 401. GetSystemDateAndTime remains public for clock
  bootstrap. Startup and ongoing health confirm authenticated device identity
  when auth is on. The configured identity is shared by all cameras in this
  synthetic fixture, not a system for managing per-camera user accounts.
- Fixed archive support requires all of DS_ONVIF_ARCHIVE_RTSP,
  DS_ONVIF_ARCHIVE_START_UTC and DS_ONVIF_ARCHIVE_END_UTC together. Use a
  pre-supplied literal loopback RTSP URI distinct from both live URIs, and an
  increasing RFC3339 UTC interval. The simulator does not start a publisher
  from these options. Disabled archives do not advertise Recording, Search
  or Replay services.
- Use the pinned profile and test command:

      mvn -Ponvif-paired-pr4 -Dtest=PairedOnvifOperationMatrixTest,PairedOnvifEngineTest test

  The test constructs fresh random synthetic credentials locally and never
  calls a real device or media source. Verification is from a separate client
  to actual UDP and SOAP services hosted by the paired engine.

## Scope of passing checks

- Independent per-device IP loopback unicast discovery, stable identities,
  SOAP inventory, and main/sub URI advertisement under credentials.
- Simulated PTZ configuration, move and preset operations with read-back;
  movements and presets affect one camera only. Both main and sub belong to
  one PTZ head on a given camera.
- Isolated PullPoint queue, synthetic motion true→false, synchronization,
  renewal, expiry and unsubscribe; the other camera's subscription is not
  affected. Stopping a camera removes its UDP endpoint, PTZ and live
  PullPoint routes without interrupting the other camera.
- Read-only Profile G fixture subset: archive list, configuration/source
  fields, fixed UTC coverage, overlap search/empty boundary, and replay
  URI selection. The SDK applies UTC overlap filtering locally to the
  catalog result. Fixture coverage describes a supplied archive; neither
  recording creation, timed RTSP playback/seek nor actual replay bytes were
  tested in this matrix.

## Explicit no-claims

No live encoder settings/read-back, Imaging, Media2, Snapshot, remote device
administration, configurable event generation, push/persistent event delivery,
managed recording jobs, complete Profile G or Profile S/T certification.
No device-vendor interoperability, LAN multicast/manual platform onboarding,
physical PTZ validation, production/Voglander, or new capacity/media-load
acceptance is inferred. The separate source-proxy contract for grouped mode
limits transport to explicit local loopback in this simulator.
