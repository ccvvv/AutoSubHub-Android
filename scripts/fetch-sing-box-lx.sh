#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.7-lx.50"
TAG="v${VERSION}"
SOURCE_REPO="https://github.com/Leadaxe/sing-box-lx.git"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to Android NDK r28c}"
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
export CC="aarch64-linux-android23-clang"
export CXX="aarch64-linux-android23-clang++"
export CGO_ENABLED=1

git clone --depth 1 --branch "$TAG" --recurse-submodules "$SOURCE_REPO" "$TMP/source"
cd "$TMP/source"

TAGS="with_gvisor,with_quic,with_wireguard,with_utls,with_xhttp,badlinkname,tfogo_checklinkname0"
mkdir -p "$TMP/dist"
GOOS=android GOARCH=arm64 go build -v -trimpath -tags "$TAGS" \
  -ldflags "-X github.com/sagernet/sing-box/constant.Version=$VERSION -checklinkname=0 -s -w -buildid=" \
  -o "$TMP/dist/sing-box-android-arm64" ./cmd/sing-box

test -s "$TMP/dist/sing-box-android-arm64"
file "$TMP/dist/sing-box-android-arm64"
readelf -h "$TMP/dist/sing-box-android-arm64" | tee "$TMP/dist/elf-header.txt"
readelf -d "$TMP/dist/sing-box-android-arm64" | tee "$TMP/dist/dynamic-dependencies.txt" || true
grep -q 'AArch64' "$TMP/dist/elf-header.txt"
sha256sum "$TMP/dist/sing-box-android-arm64" | tee "$TMP/dist/SHA256SUMS"
install -D -m 0755 "$TMP/dist/sing-box-android-arm64" "$ROOT/app/src/main/assets/sing-box-android-arm64"
echo "Installed sing-box-lx $VERSION Android ARM64 with XHTTP."
