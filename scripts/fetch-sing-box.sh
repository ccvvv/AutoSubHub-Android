#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.11"
ARCHIVE="sing-box-${VERSION}-android-arm64.tar.gz"
URL="https://github.com/SagerNet/sing-box/releases/download/v${VERSION}/${ARCHIVE}"
EXPECTED_SHA256="04aa5868820357d39117ae30ac895651338947fa8d4b1c200206ece192258406"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

mkdir -p "$ROOT/app/src/main/assets"
curl --fail --location --retry 3 --retry-delay 2 "$URL" -o "$TMP/$ARCHIVE"
ACTUAL_SHA256="$(sha256sum "$TMP/$ARCHIVE" | awk '{print $1}')"
echo "Expected sing-box SHA-256: $EXPECTED_SHA256"
echo "Actual sing-box SHA-256:   $ACTUAL_SHA256"
test "$ACTUAL_SHA256" = "$EXPECTED_SHA256"

tar -tzf "$TMP/$ARCHIVE" > "$TMP/archive.list"
BINARY_PATH="$(grep -E '(^|/)sing-box$' "$TMP/archive.list" | head -n 1)"
test -n "$BINARY_PATH"
tar -xzf "$TMP/$ARCHIVE" -C "$TMP" "$BINARY_PATH"
install -m 0755 "$TMP/$BINARY_PATH" "$ROOT/app/src/main/assets/sing-box-android-arm64"
test -s "$ROOT/app/src/main/assets/sing-box-android-arm64"
echo "Installed verified sing-box $VERSION Android ARM64 binary."
