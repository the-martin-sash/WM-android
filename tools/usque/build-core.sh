#!/usr/bin/env bash
# Build usque (Cloudflare WARP over MASQUE, MIT, github.com/Diniboy1123/usque)
# from a pinned commit as a static Linux executable per ABI and place it into
# jniLibs as libusque.so, next to the other cores. Dependencies are verified
# against usque's own go.sum.
set -euo pipefail
USQUE_VERSION="v5.0.0"
USQUE_COMMIT="671805cc9fd54748ace416710c886d556fb33bd0"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
git -c advice.detachedHead=false clone -q https://github.com/Diniboy1123/usque.git "$WORK/usque"
cd "$WORK/usque"
git checkout -q "$USQUE_COMMIT"
test "$(git rev-parse HEAD)" = "$USQUE_COMMIT"
# Patch: close the session cleanly on exit (see tools/usque/patch)
cp "$ROOT/tools/usque/patch/trames_shutdown.go.api" api/trames_shutdown.go
cp "$ROOT/tools/usque/patch/trames_signal.go.cmd" cmd/trames_signal.go
marker='		log.Println("Connected to MASQUE server")'
test "$(grep -cxF "$marker" api/tunnel.go)" = 1
perl -0pi -e 's/(\t\tlog\.Println\("Connected to MASQUE server"\)\n)/$1\t\tsetActiveClose(func() { _ = ipConn.Close(); closeConn() })\n/' api/tunnel.go
test "$(grep -c 'setActiveClose(func()' api/tunnel.go)" = 1
perl -0pi -e 's/(\n(\t+)TunNet:     tunNet,\n)/$1$2ListenUDP:  tramesListenUDP(tunNet, localAddresses),\n/' cmd/socks.go
test "$(grep -c 'tramesListenUDP(tunNet, localAddresses)' cmd/socks.go)" = 1
# WM: a session made through a gateway abroad (see patch/wm_via.go.api)
cp "$ROOT/tools/usque/patch/wm_via.go.api" api/wm_via.go
marker='	var lastErr error'
test "$(grep -cxF "$marker" api/masque.go)" = 1
perl -0pi -e 's/(\n\tvar lastErr error\n)/\n\tif via != nil {\n\t\treturn connectVia(ctx, tlsConfig, quicConfig, template, additionalHeaders, quicEndpoint)\n\t}\n$1/' api/masque.go
test "$(grep -c 'return connectVia(' api/masque.go)" = 1
gofmt -l api cmd | (! grep .)
export GOTOOLCHAIN=auto GOFLAGS=-mod=readonly
go mod download
go mod verify
build() { # abi goarch [goarm]
  mkdir -p "$JNI/$1"
  CGO_ENABLED=0 GOOS=linux GOARCH="$2" GOARM="${3:-}" \
    go build -trimpath -ldflags "-s -w -buildid= -X github.com/Diniboy1123/usque/cmd.version=$USQUE_VERSION" \
    -o "$JNI/$1/libusque.so" .
  echo "built usque $USQUE_VERSION $1: $(stat -c %s "$JNI/$1/libusque.so") bytes"
}
build arm64-v8a arm64
build armeabi-v7a arm 7
build x86_64 amd64
