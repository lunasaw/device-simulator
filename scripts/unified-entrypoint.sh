#!/usr/bin/env bash
set -euo pipefail
umask 077
mkdir -p "$DS_STATE_DIR"
if [[ -z ${DS_NATIVE_FIXTURE_PASSWORD_FILE:-} ]]; then
    # Per-container synthetic credential. Keep it out of the persistent reports volume.
    export DS_NATIVE_FIXTURE_PASSWORD_FILE
    DS_NATIVE_FIXTURE_PASSWORD_FILE=$(mktemp /tmp/simulator-fixture.XXXXXX)
    python3 -c 'import secrets; print(secrets.token_hex(24))' >"$DS_NATIVE_FIXTURE_PASSWORD_FILE"
fi
if [[ -z ${DS_NATIVE_SDK_CLASSPATH:-} ]]; then
    jars=(/app/lib/*.jar)
    export DS_NATIVE_SDK_CLASSPATH DS_NATIVE_RELEASE_ONLY=1
    DS_NATIVE_SDK_CLASSPATH=$(IFS=:; echo "${jars[*]}")
fi
exec java -XX:MaxRAMPercentage=35.0 -cp '/app/classes:/app/lib/*' io.github.lunasaw.devicesimulator.web.Main
