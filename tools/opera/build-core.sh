#!/usr/bin/env bash
# Build opera-proxy (MIT, github.com/Alexey71/opera-proxy, a fork of
# Snawoot/opera-proxy) from a pinned commit as a static Linux executable per
# ABI and place it into jniLibs as libopera.so, next to the other cores.
# trames.patch: a login for the local proxy, HTTP or SOCKS, a ready marker, and the start of
# a tunnelled stream is no longer lost when it comes with the CONNECT answer,
# the last list of servers is kept for the time when Opera refuses it (801).
set -euo pipefail
OPERA_COMMIT="a5cbe687c4aef91b412838186ff0b1770d87de99"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
git -c advice.detachedHead=false clone -q https://github.com/Alexey71/opera-proxy.git "$WORK/src"
cd "$WORK/src"
git checkout -q "$OPERA_COMMIT"
test "$(git rev-parse HEAD)" = "$OPERA_COMMIT"
git apply --check "$ROOT/tools/opera/trames.patch"
git apply "$ROOT/tools/opera/trames.patch"
gofmt -l . | (! grep .)
export GOTOOLCHAIN=auto GOFLAGS=-mod=readonly
go mod download
go mod verify
go vet .
# ./handler has a test that upstream itself no longer compiles
go test . ./dialer >/dev/null
build() { # abi goarch [goarm]
  mkdir -p "$JNI/$1"
  CGO_ENABLED=0 GOOS=linux GOARCH="$2" GOARM="${3:-}" \
    go build -trimpath -tags netgo -ldflags "-s -w -buildid=" -o "$JNI/$1/libopera.so" .
  echo "built opera-proxy $1: $(stat -c %s "$JNI/$1/libopera.so") bytes, $(gzip -9c "$JNI/$1/libopera.so" | wc -c) packed"
}
build arm64-v8a arm64
build armeabi-v7a arm 7
build x86_64 amd64
