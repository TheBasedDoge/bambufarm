#!/usr/bin/env bash
# Builds BambuFarm-Setup-<version>.exe on Linux.
# FAST=1 skips the slow compression, for test builds.
# usage: build-installer.sh <version> <bambu-web.jar> <folder with jre/, mediamtx.exe, ffmpeg.exe> <out dir>
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
version="$1"; jar="$(realpath "$2")"; parts="$(realpath "$3")"; out="$(realpath "$4")"
stage="$(mktemp -d)"; trap 'rm -rf "$stage"' EXIT
(cd "$here/launcher" && GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -H windowsgui -X main.Version=$version" -o "$stage/BambuFarm.exe" .)
cp "$here/launcher/icon.ico" "$stage/"
mkdir -p "$stage/app" "$stage/camera"
cp "$jar" "$stage/app/bambu-web.jar"
mkdir "$stage/tmp"; javac --release 21 -d "$stage/tmp" "$here/stopper/Stopper.java"
jar cfm "$stage/app/stopper.jar" "$here/stopper/manifest.txt" -C "$stage/tmp" .; rm -rf "$stage/tmp"
cp "$parts/mediamtx.exe" "$parts/ffmpeg.exe" "$stage/camera/"
cp -r "$parts/jre" "$here/licenses" "$stage/"
cp "$here/../LICENSE.txt" "$stage/licenses/BambuFarm-Apache-2.0.txt"
cp "$here/../THIRD-PARTY-NOTICES.md" "$stage/licenses/"
"$here/check-private.sh" "$stage"
v4="$(printf '%s.0.0.0' "${version%%-*}" | cut -d. -f1-4)"
makensis -V2 ${FAST:+-DFAST} -DVERSION="$version" -DVERSION4="$v4" -DSTAGE="$stage" -DOUTFILE="$out/BambuFarm-Setup-$version.exe" "$here/nsis/installer.nsi"
ls -la "$out/BambuFarm-Setup-$version.exe"
