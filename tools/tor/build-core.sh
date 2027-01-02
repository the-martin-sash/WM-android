#!/usr/bin/env bash
# Build wmtor (tools/tor/wmtor, Arti-based Tor SOCKS front) for Android and
# place it into jniLibs as libtor.so, one per ABI. Rust with rustls/ring, no
# OpenSSL. snowflake-client (libsnowflake.so) is built separately by snowflake.sh.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JNI="$ROOT/app/src/main/jniLibs"
CRATE="$ROOT/tools/tor/wmtor"
NDK="${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:?the Android NDK is needed}}"
CC_DIR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

export CARGO_TERM_COLOR=never
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
# 16 KB pages: some Android 15 devices refuse a library aligned to 4 KB
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

build() { # abi rust-target clang-prefix
  local abi="$1" t="$2" cc="$3"
  local up cc_var
  up="$(echo "$t" | tr 'a-z-' 'A-Z_')"
  cc_var="$(echo "$t" | tr '-' '_')"
  export "CARGO_TARGET_${up}_LINKER=$CC_DIR/$cc-clang"
  export "CC_${cc_var}=$CC_DIR/$cc-clang"
  export "AR_${cc_var}=$CC_DIR/llvm-ar"
  ( cd "$CRATE" && cargo build --release --locked --target "$t" )
  mkdir -p "$JNI/$abi"
  cp "$CRATE/target/$t/release/wmtor" "$JNI/$abi/libtor.so"
  echo "built tor $abi: $(stat -c %s "$JNI/$abi/libtor.so") bytes, $(gzip -9c "$JNI/$abi/libtor.so" | wc -c) packed"
}

build arm64-v8a   aarch64-linux-android   aarch64-linux-android24
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi24
build x86_64      x86_64-linux-android    x86_64-linux-android24
# the same for the live test on the build machine
( cd "$CRATE" && RUSTFLAGS= cargo build --release --locked )
mkdir -p "$ROOT/tools/tor/host" && cp "$CRATE/target/release/wmtor" "$ROOT/tools/tor/host/libtor.so"
