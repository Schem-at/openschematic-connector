#!/usr/bin/env bash
# Builds this platform's host library into dist/<platform>/, the layout fabric/build.gradle.kts packs into the jar as
# natives/<platform>/ (where panel-lib-gpui looks for the host named in fabric.mod.json). Run once per platform and
# copy the dist/ directories together before building the jar. Needs ../../../panel-lib-gpui and ../../../FlowNodes.
set -euo pipefail
cd "$(dirname "$0")"
os=$(uname -s); arch=$(uname -m)
case "$os" in
  Linux) plat=linux; lib=libopenschematic_host.so ;;
  Darwin) plat=macos; lib=libopenschematic_host.dylib ;;
  MINGW*|MSYS*|CYGWIN*) plat=windows; lib=openschematic_host.dll ;;
  *) echo "unsupported OS $os" >&2; exit 1 ;;
esac
case "$arch" in arm64|aarch64) arch=aarch64 ;; x86_64|amd64) arch=x86_64 ;; esac
cargo build --release
mkdir -p "dist/$plat-$arch"
cp "target/release/$lib" "dist/$plat-$arch/$lib"
case "$plat" in
  linux) strip --strip-debug "dist/$plat-$arch/$lib" ;;
  macos) strip -x "dist/$plat-$arch/$lib" ;;
esac
ls -la "dist/$plat-$arch/$lib"
