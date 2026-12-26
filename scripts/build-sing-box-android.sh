#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SING_BOX_ROOT="${1:?usage: build-sing-box-android.sh <sing-box-v1.14.11-source-dir>}"
VERSION="1.14.11"
EXPECTED_VERSION_REF="v${VERSION}"

test -d "$SING_BOX_ROOT/.git"
ACTUAL_REF="$(git -C "$SING_BOX_ROOT" describe --tags --exact-match HEAD 2>/dev/null || true)"
test "$ACTUAL_REF" = "$EXPECTED_VERSION_REF"

python3 "$ROOT/scripts/patch-sing-box-networkquality.py" "$SING_BOX_ROOT"

GO_BIN="$(command -v go)"
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_HOME:-}/ndk/27.2.12479018}"
TOOLCHAIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/aarch64-linux-android24-clang"
test -x "$CC"

TAGS="$(tr -d '\n' < "$SING_BOX_ROOT/release/DEFAULT_BUILD_TAGS_OTHERS")"
mkdir -p "$ROOT/app/src/main/assets"

(
  cd "$SING_BOX_ROOT"
  gofmt -w common/networkquality/bandwidth_limiter.go common/networkquality/bandwidth_limiter_test.go
  go test ./common/networkquality
  CGO_ENABLED=1 GOOS=android GOARCH=arm64 CC="$CC" "$GO_BIN" build \
    -trimpath \
    -tags "$TAGS" \
    -ldflags "-X github.com/sagernet/sing-box/constant.Version=1.14.11 -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=" \
    -o "$ROOT/app/src/main/assets/sing-box-android-arm64" \
    ./cmd/sing-box
)

chmod 0755 "$ROOT/app/src/main/assets/sing-box-android-arm64"
test -s "$ROOT/app/src/main/assets/sing-box-android-arm64"
file "$ROOT/app/src/main/assets/sing-box-android-arm64"
sha256sum "$ROOT/app/src/main/assets/sing-box-android-arm64"
"$ROOT/app/src/main/assets/sing-box-android-arm64" tools networkquality --help | grep -- '--download-limit-bps'
"$ROOT/app/src/main/assets/sing-box-android-arm64" tools networkquality --help | grep -- '--upload-limit-bps'
echo "Built patched sing-box $VERSION Android ARM64 CLI."
