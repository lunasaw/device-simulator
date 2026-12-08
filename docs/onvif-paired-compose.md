# Paired ONVIF source-pinned Docker build (opt-in)

The standard Dockerfile and Compose setup continue to use released
Onvif-Proxy 0.1.2. The separate Linux-only Compose fixture builds the paired
profile from a verified source archive during image build. It does not use a
host Maven cache, an unpublished remote artifact, or a host-provided JAR.

| Input | Pin |
| --- | --- |
| Onvif-Proxy source commit | [b204db920407cbc37d19b6e90b53a1bb442e4821](https://github.com/lunasaw/Onvif-Proxy/tree/b204db920407cbc37d19b6e90b53a1bb442e4821) |
| Official GitHub codeload archive SHA-256 | f2cea74ec1e71264a691046bcfaff0a041e25fddd1b4c53b13a28f9f768e5c95 |
| Maven/JDK builder OCI index digest | sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82 |
| Temurin JRE OCI index digest | sha256:d5ba8a33c5ed157816c148ec3010926438430d197cd435324c9ef17fd86df75f |

The Dockerfile checks the source digest as part of ADD; the local build helper
also verifies it before extracting. The helper compiles both ONVIF modules with
Java 17 and stores them under a distinct candidate version, only inside the
build-stage Maven cache. CI consumes normal Maven Central dependencies. The
final runtime contains the candidate JARs, the exact upstream Apache-2.0
LICENSE and source/digest metadata in /app/licenses, but neither the build
cache nor the proof test classes. This pins source and base images; it is not a
claim of a bit-for-bit Docker image across builders or architectures.

On a Linux Docker host with BuildKit and Compose v2:

    docker compose -p onvif-paired-proof -f compose.onvif-paired.yaml --profile proof config --quiet
    docker compose -p onvif-paired-proof -f compose.onvif-paired.yaml --profile proof build --pull --no-cache
    docker compose -p onvif-paired-proof -f compose.onvif-paired.yaml --profile proof up --no-build -d simulator
    docker compose -p onvif-paired-proof -f compose.onvif-paired.yaml --profile proof run --pull never -T --rm --no-deps probe
    docker compose -p onvif-paired-proof -f compose.onvif-paired.yaml --profile proof down -v --remove-orphans

In this fixture the actual PairedMain console and camera services bind only to
loopback in a network-mode-none container, without any published ports. The
disposable proof container joins only that isolated network namespace. It
drives the real console, finds the two actual camera UDP ports there, validates
independent WS-Discovery and SOAP identity/clock/Media1 URIs, and checks
registration and removal through the same console run. The runtime is
read-only outside transient state mounts, runs as non-root, and drops
capabilities.

This verifies the paired ONVIF image and two-device cold start only. It does
not test GB28181, mixed load, actual RTSP decoding, LAN/multicast, host access,
physical devices, production, or container image publishing. The advertised
RTSP URI strings in this fixture intentionally do not require a media relay.
