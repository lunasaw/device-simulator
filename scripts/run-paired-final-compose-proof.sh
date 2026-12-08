#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
compose=(docker compose -p paired-final-ci -f compose.onvif-paired.yaml --profile proof)
candidate=device-simulator-onvif-paired:local
scratch="$(mktemp -d)"
cleanup() {
  rc=$?
  if ((rc)); then "${compose[@]}" logs --no-color >&2 || true; fi
  "${compose[@]}" down -v --remove-orphans
  rm -rf -- "$scratch"
}
trap cleanup EXIT
"${compose[@]}" config --quiet
"${compose[@]}" build --pull --no-cache
candidate_id="$(docker image inspect "$candidate" --format '{{.Id}}')"
expected_runtime='io.github.lunasaw.devicesimulator.web.PairedMain'
test "$(docker image inspect "$candidate_id" --format '{{index .Config.Cmd 0}}')" = "$expected_runtime"
echo "FINAL_PAIRED_RUNTIME_IMAGE=$candidate_id"

"${compose[@]}" up --no-build -d simulator
container=$("${compose[@]}" ps -q simulator)
test "$(docker inspect "$container" --format '{{.Image}}')" = "$candidate_id"
test "$(docker inspect "$container" --format '{{.HostConfig.NetworkMode}}')" = none
"${compose[@]}" run --pull never -T --rm --no-deps probe
"${compose[@]}" down -v --remove-orphans
test -z "$("${compose[@]}" ps -a -q)"

# Index query is against the candidate distribution. The exact reported package
# version is passed to the proof-only derivative and logged.
ffmpeg_version="$(docker run --rm --user 0 --entrypoint /bin/sh "$candidate_id" -ec   'apt-get update -qq; apt-cache policy ffmpeg | sed -n "s/^[[:space:]]*Candidate: //p"')"
[[ "$ffmpeg_version" =~ ^[0-9A-Za-z.+:~_-]+$ && "$ffmpeg_version" != "(none)" ]]
echo "FINAL_PAIRED_GB_FFMPEG_VERSION=$ffmpeg_version"

docker build --builder default --iidfile "$scratch/gb.image" \
  --build-arg "SIMULATOR_IMAGE=$candidate" --build-arg "FFMPEG_DEB_VERSION=$ffmpeg_version" \
  -f Dockerfile.gb-playback-smoke .
test "$(docker image inspect "$candidate" --format '{{.Id}}')" = "$candidate_id"
gb_image="$(cat "$scratch/gb.image")"
echo "FINAL_PAIRED_GB_SMOKE_IMAGE=$gb_image"

# Prove the derivative descends from the cold-built image, and no application
# class or dependency differs; only codec packages and /smoke are added.
docker image inspect "$candidate_id" --format '{{json .RootFS.Layers}}' > "$scratch/base.layers"
docker image inspect "$gb_image" --format '{{json .RootFS.Layers}}' > "$scratch/gb.layers"
python3 - "$scratch/base.layers" "$scratch/gb.layers" <<'PY'
import json, sys
with open(sys.argv[1]) as src, open(sys.argv[2]) as derived:
    base, proof = json.load(src), json.load(derived)
assert base and len(proof) > len(base) and proof[:len(base)] == base, (base, proof)
print(f"FINAL_PAIRED_SAME_BASE_LAYERS={len(base)}")
PY
for mode in base gb; do
  image="$candidate_id"
  if [[ "$mode" == gb ]]; then image="$gb_image"; fi
  docker run --rm --network none --read-only --cap-drop ALL --entrypoint /bin/sh "$image" -ec     "find /app/classes /app/lib -type f -exec sha256sum {} + | LC_ALL=C sort -k2" > "$scratch/$mode.files"
done
test -s "$scratch/base.files"
cmp "$scratch/base.files" "$scratch/gb.files"
echo "FINAL_PAIRED_IDENTICAL_APPLICATION_MANIFEST=$(sha256sum "$scratch/base.files" | awk '{print $1}')"

docker run --rm --network none --cap-drop ALL --security-opt no-new-privileges   --pids-limit 128 --memory 640m "$gb_image" --paired-main
echo "FINAL_PAIRED_COMPOSE_PASS runtime=$candidate_id onvifDevices=2 gbPlaybackDevices=1"
