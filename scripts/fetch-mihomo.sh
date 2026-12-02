#!/usr/bin/env bash
set -euo pipefail

MIHOMO_VERSION="1.19.34"
UPSTREAM_ASSET_NAME="mihomo-android-arm64-v8-v${MIHOMO_VERSION}.gz"
ASSET_NAME="mihomo-android-arm64-v8-v${MIHOMO_VERSION}.bin"
ASSET_SHA256="48a71fc6a68e2909587176e0ab7185d8f2fac298fa96ccdacf30ea86ab2359b5"
ASSET_DIR="app/src/main/assets"
mkdir -p "$ASSET_DIR"

curl --fail --location --connect-timeout 20 --max-time 180 --retry 3 --retry-all-errors \
  "https://github.com/MetaCubeX/mihomo/releases/download/v${MIHOMO_VERSION}/${UPSTREAM_ASSET_NAME}" \
  --output "${ASSET_DIR}/${ASSET_NAME}"
printf '%s  %s\n' "$ASSET_SHA256" "${ASSET_DIR}/${ASSET_NAME}" | sha256sum --check -

curl --fail --location --connect-timeout 20 --max-time 180 --retry 3 --retry-all-errors \
  "https://raw.githubusercontent.com/MetaCubeX/mihomo/v${MIHOMO_VERSION}/LICENSE" \
  --output "${ASSET_DIR}/Mihomo-GPL-3.0.txt"
test -s "${ASSET_DIR}/Mihomo-GPL-3.0.txt"
echo "Bundled official Mihomo v${MIHOMO_VERSION} Android ARM64 core; SHA-256 verified."
