#!/usr/bin/env bash
set -euo pipefail
ref=b204db920407cbc37d19b6e90b53a1bb442e4821
version=0.1.2-pr4-b204db9
archive_sha=f2cea74ec1e71264a691046bcfaff0a041e25fddd1b4c53b13a28f9f768e5c95
if [[ $# -eq 3 && $1 == --archive ]]; then
  archive=$2
  destination=$3
elif [[ $# -eq 2 ]]; then
  upstream=$1
  destination=$2
else
  echo "Usage: $0 <checkout containing $ref> <private Maven repository>" >&2
  echo "   or: $0 --archive <exact GitHub commit archive> <private Maven repository>" >&2
  exit 2
fi
mkdir -p "$destination"
repository=$(cd "$destination" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
if [[ -n ${archive:-} ]]; then
  actual=$(sha256sum -- "$archive")
  if [[ ${actual%% *} != "$archive_sha" ]]; then
    echo "Pinned Onvif-Proxy source archive SHA-256 mismatch" >&2
    exit 3
  fi
  tar -xzf "$archive" --strip-components=1 --no-same-owner --no-same-permissions -C "$tmp"
else
  git -C "$upstream" cat-file -e "$ref^{commit}"
  git -C "$upstream" archive "$ref" | tar -xf - -C "$tmp"
fi
if [[ -n ${JAVA_HOME:-} ]]; then
  javac=$JAVA_HOME/bin/javac
  jar=$JAVA_HOME/bin/jar
else
  javac=javac
  jar=jar
fi
for module in client server; do
  artifact=onvif-$module
  classes=$tmp/classes-$module
  dest=$repository/io/github/lunasaw/$artifact/$version
  mkdir -p "$classes" "$dest"
  find "$tmp/$artifact/src/main/java" -name '*.java' -print | LC_ALL=C sort >"$tmp/sources"
  "$javac" --release 17 -encoding UTF-8 -d "$classes" @"$tmp/sources"
  (
    cd "$classes"
    find . -type f -name '*.class' -print | LC_ALL=C sort >"$tmp/class-files"
    "$jar" --create --file "$tmp/$artifact-$version.jar" --date=2026-12-08T00:00:00Z @"$tmp/class-files"
  )
  install -m 0644 "$tmp/$artifact-$version.jar" "$dest/$artifact-$version.jar"
  cat >"$dest/$artifact-$version.pom" <<POM
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>io.github.lunasaw</groupId>
  <artifactId>$artifact</artifactId>
  <version>$version</version>
  <description>Unpublished local pair from Onvif-Proxy commit $ref</description>
</project>
POM
  sha256sum "$dest/$artifact-$version.jar"
done
