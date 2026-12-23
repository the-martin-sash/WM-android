#!/usr/bin/env bash
# Build the AmneziaWG helper (awg-helper/, amneziawg-go v3 + netstack +
# SOCKS5) as a static Linux executable per ABI and place it into jniLibs as
# libawg.so, next to usque and opera-proxy.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
cd "$ROOT/awg-helper"
if [ ! -f go.sum ]; then
  go mod tidy
fi
go mod download
go mod verify
go vet .
go test . >/dev/null
build() { # abi goarch [goarm]
  mkdir -p "$JNI/$1"
  CGO_ENABLED=0 GOOS=linux GOARCH="$2" GOARM="${3:-}" \
    go build -trimpath -ldflags "-s -w -buildid=" -o "$JNI/$1/libawg.so" .
  echo "built $1: $(stat -c %s "$JNI/$1/libawg.so") bytes"
}
build arm64-v8a arm64
build armeabi-v7a arm 7
build x86_64 amd64
