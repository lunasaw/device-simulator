#!/usr/bin/env bash
# Isolated simulator for the Apple Silicon P0 demo.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
root="$HOME/.voglander/vision-mac"
mkdir -p "$root"
[[ ! -L "$root" && $(stat -f '%u:%Lp' "$root") == "$(id -u):700" ]] || {
  echo "演示目录必须为本人私有目录 $root (0700)" >&2; exit 1;
}
ds=./scripts/vision-zlm-smoke.sh
case "${1:-}" in
  present|absent)
    name=$(cat "$root/current")
    [[ $name =~ ^device\.[a-zA-Z0-9]{8}$ ]]
    exec "$ds" switch "$root/$name" "$1" >/dev/null ;;
  '') ;;
  *) echo "用法  $0 [present|absent]" >&2; exit 2 ;;
esac
[[ $(uname -sm) == "Darwin arm64" ]] || { echo "请用 Apple 芯片 Mac 原生终端"; exit 1; }
for tool in mvn corepack ffmpeg node; do command -v "$tool" >/dev/null || { echo "缺少 $tool"; exit 1; }; done
JAVA_HOME=$(/usr/libexec/java_home -v 17)
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
unset PERSON_JPEG ABSENT_JPEG JAR DS_CONTAINER_HTTP DS_SINGLE_DEMO DEVICE_SIMULATOR_SIP_CONFIG_FILE DS_V2_START_SCENES
if /usr/sbin/lsof -nP -iTCP:19090 -sTCP:LISTEN >/dev/null; then
  echo "19090 已有控制台，请先确认占用进程" >&2; exit 1
fi
ffmpeg -hide_banner -encoders 2>/dev/null | grep -w libx264 >/dev/null || { echo "FFmpeg 缺少 libx264"; exit 1; }
export COREPACK_ENABLE_DOWNLOAD_PROMPT=0
corepack pnpm@12.21.0 --dir web install --frozen-lockfile
corepack pnpm@12.21.0 --dir web build
mvn -B -ntp -Dmaven.compiler.release=17 -DskipTests package
test -s target/classes/web/index.html
exec "$ds" desktop "$(mktemp -d "$root/device.XXXXXXXX")"
