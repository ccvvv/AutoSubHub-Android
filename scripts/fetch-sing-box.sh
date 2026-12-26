#!/usr/bin/env bash
set -euo pipefail

VERSION="1.14.11"
TAG="v${VERSION}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

: "${ANDROID_HOME:?ANDROID_HOME must point to the installed Android SDK}"
: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to Android NDK r28}"
command -v go >/dev/null
command -v git >/dev/null
command -v python3 >/dev/null
test -s "$ANDROID_HOME/licenses/android-sdk-license"
test -s "$ANDROID_NDK_HOME/source.properties"

echo "Building patched sing-box $TAG for Android ARM64"
PYTHONPYCACHEPREFIX="$TMP/pycache" python3 -m py_compile "$ROOT/scripts/patch-sing-box-networkquality.py"
git clone --filter=blob:none --depth 1 --branch "$TAG" https://github.com/SagerNet/sing-box.git "$TMP/sing-box"
UPSTREAM_COMMIT="$(git -C "$TMP/sing-box" rev-parse HEAD)"
python3 "$ROOT/scripts/patch-sing-box-networkquality.py" "$TMP/sing-box"

cd "$TMP/sing-box"
echo "Go toolchain: $(go version)"
echo "Upstream commit: $UPSTREAM_COMMIT"
echo "Build tags: $(cat release/DEFAULT_BUILD_TAGS_OTHERS)"

# Compile the patched Network Quality packages on the CI host before cross-compiling.
go test ./common/networkquality ./cmd/sing-box

go install -v ./cmd/internal/build
export CC="aarch64-linux-android23-clang"
export CXX="${CC}++"
export BUILD_GOOS="android"
export BUILD_GOARCH="arm64"
export BUILD_TAGS="$(cat release/DEFAULT_BUILD_TAGS_OTHERS)"
export LDFLAGS_SHARED="$(cat release/LDFLAGS)"
export CGO_ENABLED="1"
export PATH="$(go env GOPATH)/bin:$PATH"

mkdir -p "$TMP/dist"
GOOS="$BUILD_GOOS" GOARCH="$BUILD_GOARCH" build go build -v -trimpath \
  -o "$TMP/dist/sing-box" -tags "$BUILD_TAGS" \
  -ldflags "-X 'github.com/sagernet/sing-box/constant.Version=${VERSION}' ${LDFLAGS_SHARED} -s -w -buildid=" \
  ./cmd/sing-box

test -s "$TMP/dist/sing-box"
file "$TMP/dist/sing-box" | tee "$TMP/binary-file.txt"
grep -Eqi 'ELF 64-bit.*(ARM aarch64|ARM64)' "$TMP/binary-file.txt"

mkdir -p "$ROOT/app/src/main/assets"
install -m 0755 "$TMP/dist/sing-box" "$ROOT/app/src/main/assets/sing-box-android-arm64"
BINARY_SHA256="$(sha256sum "$ROOT/app/src/main/assets/sing-box-android-arm64" | awk '{print $1}')"
PATCH_SHA256="$(sha256sum "$ROOT/patches/sing-box-v1.14.11/bandwidth_limiter.go" | awk '{print $1}')"
cat > "$ROOT/app/src/main/assets/SING-BOX-BUILD-INFO.txt" <<EOF
version=$VERSION
upstream_tag=$TAG
upstream_commit=$UPSTREAM_COMMIT
patch_sha256=$PATCH_SHA256
binary_sha256=$BINARY_SHA256
target=android/arm64
http3_measurement=false
EOF

echo "Patched sing-box Android ARM64 binary SHA-256: $BINARY_SHA256"
echo "Installed source-built sing-box $VERSION Android ARM64 binary."
