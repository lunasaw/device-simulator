#!/bin/bash
set -euo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${DS_RELEASES_DIR:-$HOME/tmp/device-simulator-releases}"
export JAVA_HOME="/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
[[ -d "$REPO/web/node_modules" ]] || { echo "Missing web/node_modules" >&2; exit 1; }
mkdir -p "$BASE"
REL="$(mktemp -d "$BASE/release-local-$(date +%Y%m%d-%H%M%S)-XXXXXX")"
mkdir -p "$REL/build/web"
cp "$REPO/pom.xml" "$REL/build/pom.xml"
cp -R "$REPO/src" "$REL/build/src"
rsync -a --exclude node_modules --exclude dist "$REPO/web/" "$REL/build/web/"
ln -s "$REPO/web/node_modules" "$REL/build/web/node_modules"
echo "Building frontend in $REL" >&2
(cd "$REL/build/web" && npm run build) >&2
rm "$REL/build/web/node_modules"
echo "Building backend (offline, tests skipped)" >&2
(cd "$REL/build" && mvn -o -s "$REPO/scripts/offline-settings.xml" -Dmaven.test.skip=true package) >&2
test -f "$REL/build/target/classes/io/github/lunasaw/devicesimulator/web/Main.class"
test -d "$REL/build/target/lib"
test -f "$REL/build/target/classes/web/index.html"
printf '%s\n' "$REL"
