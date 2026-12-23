#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.11"
ARCHIVE="sing-box-${VERSION}-linux-amd64.tar.gz"
URL="https://github.com/SagerNet/sing-box/releases/download/v${VERSION}/${ARCHIVE}"
EXPECTED_SHA256="4ee312005becc6cdb9315508f42238d2908eac62cde895d2000aa278ec7feeec"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONFIG="$ROOT/app/build/singbox-batch-smoke.json"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

test -s "$CONFIG"
curl --fail --location --retry 3 --retry-delay 2 "$URL" -o "$TMP/$ARCHIVE"
ACTUAL_SHA256="$(sha256sum "$TMP/$ARCHIVE" | awk '{print $1}')"
echo "Expected sing-box Linux SHA-256: $EXPECTED_SHA256"
echo "Actual sing-box Linux SHA-256:   $ACTUAL_SHA256"
test "$ACTUAL_SHA256" = "$EXPECTED_SHA256"

tar -tzf "$TMP/$ARCHIVE" > "$TMP/archive.list"
BINARY_PATH="$(grep -E '(^|/)sing-box$' "$TMP/archive.list" | head -n 1)"
test -n "$BINARY_PATH"
tar -xzf "$TMP/$ARCHIVE" -C "$TMP" "$BINARY_PATH"
chmod +x "$TMP/$BINARY_PATH"
"$TMP/$BINARY_PATH" check -c "$CONFIG"
echo "Generated sing-box batch configuration passed sing-box $VERSION native validation."

# Ensure the pinned official CLI exposes the Network Quality command used by the phone app.
"$TMP/$BINARY_PATH" tools networkquality --help >/dev/null
echo "Official sing-box Network Quality CLI command is available."
