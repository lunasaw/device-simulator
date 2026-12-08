# Test candidate: same-image paired ONVIF and GB playback

This test-only branch uses cold paired Docker/Compose base
992af5b55090ad2bd2c0a6df8aaf5586c18fff80. Mixed verifier source
308e1f2ff59c2ef42d3400cc3ae9ea7a2f4641a1 was integrated by cherry-picking
ca3a8e5, a6fc309, and 308e1f2; its paired-capacity engine/test changes
(8ece866 and 97ada71) were already byte-identical on the cold base.
Original GB commits applied in order: 495a1d01376ffa6693a4741f30de8575cc334621,
54c21f8ce1b77a2aa7f149b483e2472a2af0ec8a,
a0373c08af7d0e9e8d1bd31dcef0f9fbe515ec5f, and
6c51903a2d61a7606a8dc805ee82b95cc0270717. Changes remain test-only.

The CI runner cold-builds the [pinned paired runtime](../onvif-paired-compose.md)
and records its immutable image ID. Two proofs use that same application:

1. An actual PairedMain Compose container with network-mode none, confirmed
   by image ID and network inspection, supplies two distinct camera endpoints.
   A network-namespace sidecar verifies exact WS-Discovery EPR and SOAP serial,
   clock, both advertised stream URIs, and release. This step does not decode
   ONVIF video.
2. A proof-only image derives from that exact runtime and adds FFmpeg/ffprobe
   at the exact package version reported by the distro index plus test probe
   classes in a separate directory. CI checks layer-prefix equality and a
   byte-level class/dependency file manifest before launching the actual
   PairedMain entrypoint with GB playback explicitly enabled in a fresh
   network-mode-none container. The test confirms authenticated registration,
   heartbeat, INVITE/ACK, real RTP/PS/H.264 decode, BYE media cleanup and
   acknowledged unregistration.

These are sequential tests of the same immutable application image, not
simultaneous mixed load. The separate mixed verifier remains available but is
not run by this CI job. No Mac/live service, real camera, publication,
production, platform ingestion or GB interoperability claim is implied.
The repository's existing stock image/SIP and browser regression workflow
also runs for pushes to this branch.

Run from the repo on Linux with Docker Compose/Buildx:

    bash scripts/run-paired-final-compose-proof.sh
