# Test-only dual-architecture image candidate

The release-candidate CI is **not** a publish workflow. It starts from the
integrated paired-protocol image (`Dockerfile.onvif-paired`, target `runtime`);
the stock SIP image is not silently substituted. The isolated
`test/release-candidate-dual-arch` branch selects two native hosted runners
(amd64 and arm64), with no registry login, package writes, or release/tag.

Each job builds with an empty builder cache, exports a single-platform OCI
archive, verifies its SHA-256 descriptors, and loads it locally. The Docker
config ID and uncompressed layer digests must match the archived image.
Fresh paired Compose must start with no rebuild/pull, in its network-none
test topology, as non-root, and return IDLE from the real control API.
The project must clean up. This is minimum startup only, not protocol,
multicast, real-camera, throughput, or long-run acceptance.

Evidence includes the source SHA and tool versions, archive checksum, OCI
manifest/config/layers, Compose cold-start status and cleanup, CycloneDX SBOM,
license scan, simulator license and embedded ONVIF license/source notice, and
Trivy vulnerability results. Both scanner executions must complete; critical
findings fail the gate and remain downloadable for triage. Other severities
and license findings still need human review. A valid SBOM does not by itself
establish redistribution compliance. The per-architecture OCI archives are
Actions test artifacts, not published images; expiry means rerunning the
candidate test if exact originals were not retained.

## After explicit release authorization

1. Review the capability/evidence matrix against design §5, including pinned
   Proxy/Voglander/media digests, paired streams and teardown, real Linux
   network advertisement and separate WS-Discovery multicast proof, security
   and license disposition. Do not promote a blocked or unverified candidate.
2. Use the passing OCI archives from the **same** source SHA, upload without
   rebuilding to an approved staging registry, and create the multi-platform
   index from their exact child manifests. Verify the remote descriptors equal
   the tested child digests and retain the returned parent index digest.
3. On fresh Linux amd64 and arm64 runners, pull by the immutable **parent**
   digest (anonymous when public); use empty Compose volumes, no build, and
   the same pinned dependency stack. Confirm the selected child digest before
   cold start and paired protocol/media/cancellation/cleanup regression.
4. Promote the **same parent digest**, never a rebuild, to version/stable
   tags only after these gates. Record the previous stable digest as rollback
   target and rerun pull and startup after retagging. No current job performs
   any of these registry writes.
