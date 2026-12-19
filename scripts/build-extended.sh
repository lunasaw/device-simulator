#!/usr/bin/env bash
# Assemble a separate candidate without installing either SDK into the user's Maven repository.
set -euo pipefail
cd "$(dirname "$0")/.."
onvif="${1:?path to Onvif-Proxy source}"
sip="${2:?path to Sip-Proxy source}"
out=target/extended
mkdir -p "$out"
stage=$(mktemp -d "$out/.stage-XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/classes" "$stage/lib"
for dependency in target/lib/*.jar; do
    case "${dependency##*/}" in onvif-client-*|onvif-server-*) continue;; esac
    cp "$dependency" "$stage/lib/"
done
cp -R target/classes/. "$stage/classes/"
cp -R src/extended/resources/. "$stage/classes/"
javac --release 17 -proc:none -d "$stage/classes" \
    "$onvif"/onvif-{server,client}/src/main/java/io/github/lunasaw/onvif/*/*.java \
    "$sip"/sip-gb28181/gb28181-common/src/main/java/io/github/lunasaw/gb28181/common/history/*.java
javac --release 17 -proc:none -cp "$stage/classes:$stage/lib/*" -d "$stage/classes" \
    src/extended/java/io/github/lunasaw/devicesimulator/onvif/*.java
(
    cd "$stage"
    printf 'Manifest-Version: 1.0\nMain-Class: io.github.lunasaw.devicesimulator.gb.SingleGbMain\nClass-Path: ' > manifest
    printf '\n  %s' lib/*.jar >> manifest
    printf '\n' >> manifest
    jar --create --file device-simulator.jar --manifest manifest -C classes .
)
mkdir -p "$out/lib"
cp "$stage/lib/"*.jar "$out/lib/"
mv "$stage/device-simulator.jar" "$out/"
shasum -a 256 "$out/device-simulator.jar"
