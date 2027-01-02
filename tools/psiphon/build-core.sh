#!/usr/bin/env bash
# Build Psiphon's tunnel core (GPL-3.0, github.com/Psiphon-Labs/psiphon-tunnel-core)
# from a pinned commit and place it into jniLibs as libpsiphon.so.
# wm.patch: the local SOCKS proxy asks for a login (WM_PROXY_AUTH).
# For Android itself and not for Linux as the other cores: it looks up names
# through the phone, and knows where Android keeps its certificates.
# A second one, for the live test on the build machine, goes to tools/psiphon/host.
set -euo pipefail
COMMIT="515c9365b86dda204e0759e870f2ba6690e043f4"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
NDK="${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:?the Android NDK is needed}}"
CC_DIR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
git init -q "$WORK/src"
cd "$WORK/src"
git fetch -q --depth 1 https://github.com/Psiphon-Labs/psiphon-tunnel-core.git "$COMMIT"
git -c advice.detachedHead=false checkout -q FETCH_HEAD
test "$(git rev-parse HEAD)" = "$COMMIT"
git apply --check "$ROOT/tools/psiphon/wm.patch"
git apply "$ROOT/tools/psiphon/wm.patch"
gofmt -l psiphon/wm.go psiphon/socksProxy.go | (! grep .)
# the very Go they test it with: parts of it reach into Go's own TLS
GOTOOLCHAIN="$(sed -n 's/^toolchain //p' go.mod)"
export GOTOOLCHAIN GOFLAGS=-mod=vendor
TAGS=PSIPHON_DISABLE_INPROXY # no Conduit: it needs settings we do not have, and is large
build() { # abi goarch clang [goarm]
  mkdir -p "$JNI/$1"
  CGO_ENABLED=1 GOOS=android GOARCH="$2" GOARM="${4:-}" CC="$CC_DIR/$3-clang" \
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
    go build -buildmode=pie -trimpath -tags "$TAGS" -ldflags "-s -w -buildid= -checklinkname=0" -o "$JNI/$1/libpsiphon.so" ./ConsoleClient
  echo "built psiphon $1: $(stat -c %s "$JNI/$1/libpsiphon.so") bytes, $(gzip -9c "$JNI/$1/libpsiphon.so" | wc -c) packed"
}
build arm64-v8a arm64 aarch64-linux-android24
build armeabi-v7a arm armv7a-linux-androideabi24 7
build x86_64 amd64 x86_64-linux-android24
mkdir -p "$ROOT/tools/psiphon/host"
CGO_ENABLED=0 go build -trimpath -tags "$TAGS" -ldflags "-s -w -buildid=" -o "$ROOT/tools/psiphon/host/libpsiphon.so" ./ConsoleClient
