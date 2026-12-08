# GB28181 fixed synthetic playback smoke

This is a one-device, IPv4 loopback fixture transport proof, not a product UI,
Docker Compose, Voglander, ZLMediaKit, ICE/NAT, or conformance acceptance result.
The simulator runs without a provider unless the private lab option below is explicitly enabled; it does not expose an HTTP playback action.

## Run it explicitly

On a Linux lab with Java 17, the project Maven dependencies, and executable
`/usr/bin/ffmpeg` / `/usr/bin/ffprobe` (FFmpeg must include lavfi, testsrc2,
libx264, and the VOB MPEG-2 PS muxer):

```sh
env -u DEVICE_SIMULATOR_SIP_PASSWORD_FILE -u DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE \
  mvn -B -Dtest=LocalGbPlaybackDecodeIT test
```

No media files or configured credentials are read. The test generates a fixed
4-second synthetic fixture in a bounded anonymous pipe. Control and capture
use dynamically assigned loopback ports, with every peer port pinned before
negotiation.

Verified with Java 17, published Sip-Proxy 1.8.10 and FFmpeg/ffprobe 7.1.5:
one real REGISTER, INVITE/200 with `PS/90000`, no RTP before ACK, 36 contiguous
RTP payload packets at PT 96 and the negotiated SSRC, 36,884 bytes of reconstructed
MPEG-2 PS with AVC program mapping, 18 decoded changing H.264 frames at 160×90.
SIP BYE returned 200 while the fixture still had media remaining, the sender
UDP port rebound immediately, 550 ms of post-drain media silence survived a
duplicate ACK, and Expires: 0 unregistration returned 200. The separate
seven in-memory negotiation/dispatcher tests also passed.

## Integrating a final image

Cherry-pick the negotiation, dispatcher, and fixture commits in order if they
are not already integrated. Keep media disabled by default. An opt-in lab
entrypoint must pin SIP source/control and the two RTP ports to loopback,
prepare `LocalPsFixtureProvider` before passing it to the existing
`GbEngine(..., LabPlaybackDispatcher.Configuration)` overload, and close the
engine then the provider. Do not route arbitrary requested source paths or
addresses into the provider.

For the canonical image smoke, use a dedicated test image or build target with
the same compiled simulator classes and pinned codec, and run the explicit
integration test. For Compose product acceptance, start the actual opt-in
media entrypoint from the final image and run an independently controlled SIP
peer/RTP receiver in the same isolated loopback namespace. Demand those same
observations, then separately verify real product playback UI and any planned
ZLMediaKit-based path. A generic RTP/TS or direct-file decoder would not satisfy
this PS control and teardown smoke.

## Ordinary Main opt-in and image verifier

Main starts without a media provider by default. On a private single-peer
loopback lab, opt in with `DS_GB_PLAYBACK_ENABLED=true`, `DS_GB_LAB_PORT`,
`DS_GB_PLAYBACK_RTP_RECEIVER_PORT`, and `DS_GB_PLAYBACK_RTP_SOURCE_PORT`.
The ports must be distinct and unprivileged; sharded SIP is not eligible.
The codec tool is started only when that feature is explicitly enabled.
This adds no HTTP playback endpoint: an authorized local SIP peer initiates
playback on the registered synthetic channel.

The standalone `GbPlaybackMainSmoke` starts the real Main process with an
isolated state directory and an ephemeral lab secret, then drives the ordinary
HTTP INIT/START/STOP API. Its independent peer checks Digest REGISTER, real
Keepalive, Playback INVITE/ACK/BYE, PS decode, and Digest Expires: 0. The run
passes only when Main reports DESTROYED with no allocated or remote-uncertain
devices and the actual media sender's port has been released.

On isolated Linux with Docker, build the **candidate** image first, then run:

```sh
docker build -t gb-playback-candidate .
bash scripts/run-gb-playback-image-smoke.sh gb-playback-candidate EXACT_FFMPEG_DEB_VERSION
```

Use the exact package version available from that image base's apt archive.
The derived image adds only the pinned codec and compiled verifier, using
the candidate image's simulator classes and runtime libraries unchanged.
It executes with Docker external networking disabled and does not publish
any image. The candidate workflow logs the resolved package version before
running the smoke. This is separate from paired ONVIF/Docker Compose.
