#!/usr/bin/env bash
# Build Snowflake's client (BSD-3-Clause) from a pinned tag and place it into
# jniLibs as libsnowflake.so, one per ABI. Arti runs it as a managed pluggable
# transport; it is the only way Tor reaches the network here.
set -euo pipefail
TAG="v2.11.0"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
NDK="${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:?the Android NDK is needed}}"
CC_DIR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
git init -q "$WORK/src"
cd "$WORK/src"
git fetch -q --depth 1 https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake.git "refs/tags/$TAG"
git -c advice.detachedHead=false checkout -q FETCH_HEAD
# the very Go they test it with
GOTOOLCHAIN="$(sed -n 's/^toolchain //p' go.mod)"
[ -n "$GOTOOLCHAIN" ] && export GOTOOLCHAIN

# the bridges it comes with, to compare with those in wmtor
grep -h "^Bridge" client/torrc* || true
HOST="$ROOT/tools/tor/host"; mkdir -p "$HOST"
cp LICENSE "$HOST/snowflake-LICENSE.txt"

build() { # abi goarch clang [goarm]
  mkdir -p "$JNI/$1"
  CGO_ENABLED=1 GOOS=android GOARCH="$2" GOARM="${4:-}" CC="$CC_DIR/$3-clang" \
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
    go build -buildmode=pie -trimpath -ldflags "-s -w -buildid= -checklinkname=0" -o "$JNI/$1/libsnowflake.so" ./client
  echo "built snowflake $1: $(stat -c %s "$JNI/$1/libsnowflake.so") bytes, $(gzip -9c "$JNI/$1/libsnowflake.so" | wc -c) packed"
}

build arm64-v8a   arm64 aarch64-linux-android24
build armeabi-v7a arm   armv7a-linux-androideabi24 7
build x86_64      amd64 x86_64-linux-android24
# the same for the live test on the build machine
CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -buildid= -checklinkname=0" -o "$HOST/libsnowflake.so" ./client
