#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.11"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
SOURCE="$TMP/sing-box"

git clone --quiet --depth 1 --branch "v$VERSION" https://github.com/SagerNet/sing-box.git "$SOURCE"
bash "$ROOT/scripts/patch-sing-box-skip-idle.sh" "$SOURCE"

cd "$SOURCE"
go test ./common/networkquality

go install -v ./cmd/internal/build
export CC="aarch64-linux-android23-clang"
export CXX="${CC}++"
export BUILD_TAGS="$(cat release/DEFAULT_BUILD_TAGS_OTHERS)"
export LDFLAGS_SHARED="$(cat release/LDFLAGS)"
export BUILD_GOOS="android"
export BUILD_GOARCH="arm64"

mkdir -p "$ROOT/app/src/main/assets"
GOOS="$BUILD_GOOS" GOARCH="$BUILD_GOARCH" build go build -v -trimpath \
  -o "$ROOT/app/src/main/assets/sing-box-android-arm64" \
  -tags "$BUILD_TAGS" \
  -ldflags "-X 'github.com/sagernet/sing-box/constant.Version=1.14.11-autosubhub-skip-idle' $LDFLAGS_SHARED -s -w -buildid=" \
  ./cmd/sing-box

test -s "$ROOT/app/src/main/assets/sing-box-android-arm64"
file "$ROOT/app/src/main/assets/sing-box-android-arm64"
readelf -h "$ROOT/app/src/main/assets/sing-box-android-arm64" | grep -E "Machine:.*AArch64"
sha256sum "$ROOT/app/src/main/assets/sing-box-android-arm64"
echo "Built patched sing-box $VERSION Android ARM64 core with standalone Idle Latency probes disabled."
