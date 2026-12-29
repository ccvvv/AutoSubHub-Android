#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.11"
SOURCE_COMMIT="dd41fd809165ededc39f55d8017713cc7a223b30"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

SOURCE="$TMP/sing-box"
git clone --quiet --depth 1 --branch "v${VERSION}" https://github.com/SagerNet/sing-box.git "$SOURCE"
ACTUAL_COMMIT="$(git -C "$SOURCE" rev-parse HEAD)"
echo "Expected sing-box source commit: $SOURCE_COMMIT"
echo "Actual sing-box source commit:   $ACTUAL_COMMIT"
test "$ACTUAL_COMMIT" = "$SOURCE_COMMIT"

git -C "$SOURCE" apply "$ROOT/scripts/patches/sing-box-1.14.11-download-capacity.patch"
cd "$SOURCE"

export CGO_ENABLED=1
BUILD_TAGS="$(tr -d '\n' < release/DEFAULT_BUILD_TAGS_OTHERS)"
LDFLAGS_SHARED="$(tr -d '\n' < release/LDFLAGS)"

go install -v ./cmd/internal/build
export CC="aarch64-linux-android23-clang"
export CXX="${CC}++"
GOOS=android GOARCH=arm64 build go build -v -trimpath \
  -o "$TMP/sing-box-android-arm64" \
  -tags "$BUILD_TAGS" \
  -ldflags "-X 'github.com/sagernet/sing-box/constant.Version=${VERSION}' ${LDFLAGS_SHARED} -s -w -buildid=" \
  ./cmd/sing-box

install -m 0755 "$TMP/sing-box-android-arm64" "$ROOT/app/src/main/assets/sing-box-android-arm64"
test -s "$ROOT/app/src/main/assets/sing-box-android-arm64"
echo "Built patched sing-box ${VERSION} Android ARM64 core."
sha256sum "$ROOT/app/src/main/assets/sing-box-android-arm64"
