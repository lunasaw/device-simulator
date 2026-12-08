#!/usr/bin/env bash
set -euo pipefail
if [[ "$(uname -s)" != Linux || $# != 2 ]]; then
  echo "Usage (isolated Linux lab): $0 LOCAL_CANDIDATE_IMAGE EXACT_FFMPEG_DEB_VERSION" >&2
  exit 2
fi
candidate=$1
codec_version=$2
if [[ -z "$candidate" || ! "$codec_version" =~ ^[0-9A-Za-z.+:~_-]+$ ]]; then
  echo "Provide a local candidate image and a pinned ffmpeg package version for its base distribution." >&2
  exit 2
fi
cd -- "$(dirname -- "$0")/.."
docker image inspect "$candidate" --format '{{.Id}}' >/dev/null
iid="$(mktemp)"
trap 'rm -f -- "$iid"' EXIT
docker build --iidfile "$iid" --build-arg "SIMULATOR_IMAGE=$candidate" \
  --build-arg "FFMPEG_DEB_VERSION=$codec_version" -f Dockerfile.gb-playback-smoke .
docker run --rm --network none --cap-drop ALL --security-opt no-new-privileges \
  --pids-limit 128 --memory 640m "$(cat -- "$iid")"
