#!/usr/bin/env bash
set -euo pipefail
: "${ARCH:?ARCH must be amd64 or arm64}"
: "${EVIDENCE_DIR:?set EVIDENCE_DIR to an empty evidence directory}"
case "$ARCH:$(uname -m)" in
  amd64:x86_64) trivy_arch=64bit; trivy_sha=1816b632dfe529869c740c0913e36bd1629cb7688bd5634f4a858c1d57c88b75 ;;
  arm64:aarch64) trivy_arch=ARM64; trivy_sha=7e3924a974e912e57b4a99f65ece7931f8079584dae12eb7845024f97087bdfd ;;
  *) echo 'This workflow requires matching native Linux runners' >&2; exit 1 ;;
esac
mkdir -p "$EVIDENCE_DIR"
artifacts="$(realpath "$EVIDENCE_DIR")"
tmp="$(mktemp -d)"
builder="ds-image-$ARCH-$$"
compose=(docker compose -p "ds-image-$ARCH-$$" -f compose.onvif-paired.yaml)
cleanup() {
  rc=$?
  set +e
  if ((rc)); then "${compose[@]}" logs --no-color > "$artifacts/compose-failure.log" 2>&1; fi
  "${compose[@]}" down -v --remove-orphans >> "$artifacts/cleanup.log" 2>&1
  docker buildx rm "$builder" >> "$artifacts/cleanup.log" 2>&1
  rm -rf -- "$tmp"
}
trap cleanup EXIT
{
  git rev-parse HEAD
  docker version
  docker buildx version
  docker compose version
} > "$artifacts/toolchain.txt"
sudo apt-get update -qq
sudo apt-get install -y skopeo
skopeo --version >> "$artifacts/toolchain.txt"
docker buildx create --name "$builder" --driver docker-container
docker buildx build --builder "$builder" --platform "linux/$ARCH" --pull --no-cache \
  --target runtime --provenance=false --sbom=false \
  --label "org.opencontainers.image.revision=$(git rev-parse HEAD)" \
  --output "type=oci,oci-mediatypes=true,dest=$artifacts/candidate.oci.tar" \
  -f Dockerfile.onvif-paired . 2>&1 | tee "$artifacts/build.log"
(
  cd "$artifacts"
  sha256sum candidate.oci.tar > archive.sha256
)
python3 .github/scripts/verify-release-oci.py "$artifacts/candidate.oci.tar" "$ARCH" \
  > "$artifacts/oci.json"
image=device-simulator-onvif-paired:local
skopeo copy "oci-archive:$artifacts/candidate.oci.tar" "docker-daemon:$image"
docker image inspect "$image" > "$artifacts/docker-image.json"
image_id="$(jq -er '.imageConfigDigest' "$artifacts/oci.json")"
test "$(jq -er '.[0].Id' "$artifacts/docker-image.json")" = "$image_id"
jq -e --slurpfile oci "$artifacts/oci.json" \
  '.[0].RootFS.Layers == $oci[0].uncompressedLayerDigests' "$artifacts/docker-image.json"

"${compose[@]}" up -d --no-build --pull never simulator
container="$("${compose[@]}" ps -q simulator)"
docker inspect "$container" > "$artifacts/container.json"
jq -e --arg id "$image_id" '.[0] | .Image == $id and .HostConfig.NetworkMode == "none" and .Config.User == "10001:10001"' \
  "$artifacts/container.json"
pid="$(jq -er '.[0].State.Pid | select(. > 0)' "$artifacts/container.json")"
for attempt in $(seq 1 45); do
  if sudo nsenter -t "$pid" -n curl -fsS --max-time 2 http://127.0.0.1:18090/api/status > "$artifacts/status.json" \
    && jq -e '.state == "IDLE"' "$artifacts/status.json"; then break; fi
  sleep 1
done
jq -e '.state == "IDLE"' "$artifacts/status.json"
"${compose[@]}" logs --no-color simulator > "$artifacts/compose.log"
for file in Onvif-Proxy-LICENSE Onvif-Proxy-SOURCE; do
  docker cp "$container:/app/licenses/$file" "$artifacts/$file"
  test -s "$artifacts/$file"
done
cp LICENSE "$artifacts/device-simulator-LICENSE"
grep -Fx 'b204db920407cbc37d19b6e90b53a1bb442e4821' "$artifacts/Onvif-Proxy-SOURCE"
"${compose[@]}" down -v --remove-orphans |& tee "$artifacts/cleanup.log"
test -z "$("${compose[@]}" ps -a -q)"
test -z "$(docker volume ls -q --filter "label=com.docker.compose.project=ds-image-$ARCH-$$")"
printf '%s %s %s\n' "linux/$ARCH" "$image_id" 'IDLE, cleaned up' > "$artifacts/startup-result.txt"

trivy_version=0.69.3
curl --retry 3 --retry-connrefused --max-time 120 -fsSL \
  "https://github.com/aquasecurity/trivy/releases/download/v$trivy_version/trivy_${trivy_version}_Linux-$trivy_arch.tar.gz" \
  -o "$tmp/trivy.tgz"
echo "$trivy_sha  $tmp/trivy.tgz" | sha256sum -c -
tar -xzf "$tmp/trivy.tgz" -C "$tmp" trivy
trivy=("$tmp/trivy" --cache-dir "$tmp/trivy-cache")
"${trivy[@]}" version >> "$artifacts/toolchain.txt"
"${trivy[@]}" image --image-src docker --format cyclonedx --output "$artifacts/sbom.cdx.json" "$image_id"
jq -e '.bomFormat == "CycloneDX" and (.components | length > 0)' "$artifacts/sbom.cdx.json"
"${trivy[@]}" image --image-src docker --scanners license --license-full \
  --format json --output "$artifacts/licenses.json" "$image_id"
"${trivy[@]}" image --image-src docker --scanners vuln --format json \
  --output "$artifacts/vulnerabilities.json" --timeout 10m "$image_id"
jq -e '(.Results | length > 0)' "$artifacts/vulnerabilities.json"
"${trivy[@]}" version >> "$artifacts/toolchain.txt"
jq -e '[.Results[]?.Vulnerabilities[]? | select(.Severity == "CRITICAL")] | length == 0' \
  "$artifacts/vulnerabilities.json"
