# Opt-in paired ONVIF Media1 + RTSP decode smoke

This is a single-camera, two-stream loopback test. It uses no files from real
cameras, credentials, custom target URLs, published services, or multicast.
It is independent of default Compose/CI and does not launch from the normal
test suite.

## Prerequisites

- Linux x86-64, Python 3.11+, JDK 17.
- Paired profile compiled using the pinned upstream Onvif-Proxy source and the
  existing [paired build instructions](onvif-paired-pr4.md).
- Local FFmpeg and ffprobe **7.1.5**, built with libx264, RTSP, H.264 decoder,
  and lavfi. The default paths point to trusted Debian packages installed
  locally. The test checks both tool versions.
- [Official MediaMTX v1.15.2 Linux/amd64 archive](https://github.com/bluenviron/mediamtx/releases/tag/v1.15.2),
  named mediamtx_v1.15.2_linux_amd64.tar.gz. The script does not download
  tools. It requires the official archive SHA-256
  8143486d886cc2d5c76f98d687cfb2ee6daf947fd45989c9322c0618057dcf5b
  and extracts only the verified executable into a temporary directory.

After building the paired source/test classes and copying dependencies:

    python3 scripts/check-onvif-paired-rtsp.py \
      --mediamtx-archive /path/to/mediamtx_v1.15.2_linux_amd64.tar.gz \
      --classpath 'target/classes:target/test-classes:target/dependency/*'

Run in an isolated test window, not during formal load tests.

## Evidence and scope

1. Start MediaMTX on an ephemeral literal loopback TCP port with all other
   transports/services disabled. A fixed local config allows only the two test paths.
2. Publish two small synthetic H.264 streams with one encoder thread each.
   Main is red 160×96, sub is blue 128×80; both are 5 fps, video only.
3. Start one paired ONVIF camera. Independently discover it over UDP, list its
   actual Media1 profile tokens and call GetStreamUri for **both**.
   The test refuses any location that is not the exact known URI for that
   profile. ffprobe and FFmpeg then use the validated **wire return values**.
4. Check H.264 codec and actual dimensions, fully decode three frames per
   profile, and check RGB pixels for distinguishable profile content. These
   are fixture payload dimensions, not a claim about the upstream camera's
   advertised encoder configuration metadata.
5. Remove the camera and verify its SOAP route, UDP endpoint and shared
   HTTP listener are released. Stop both publishers and require RTSP DESCRIBE
   to report each removed stream, then stop the relay and verify no listener.
6. A successful run prints a compact JSON record. Temporary files, all child
   processes, and test streams are cleaned up even if a step fails.

This checks Profile Media1 integration and real RTSP/TCP H.264 decode for one
synthetic camera only. It does not prove RTSP/UDP, production hardware, platform
integration, concurrent media capacity, Profile G, or multicast behavior.

## Observed loopback run

On the isolated Linux Java 17/FFmpeg 7.1.5 fixture, the checker exited 0:

    {"main": {"codec": "h264", "decodedFrames": 3, "height": 96, "pixelEvidence": "red", "width": 160}, "released": {"bothPublishers": true, "cameraSoapAndDiscovery": true, "relay": true}, "sub": {"codec": "h264", "decodedFrames": 3, "height": 80, "pixelEvidence": "blue", "width": 128}}

MediaMTX independently reported TCP H.264 reading sessions on both
synthetic-main and synthetic-sub. The check performed the decoding from the
returned URIs, not just Media1 metadata validation.
