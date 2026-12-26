#!/usr/bin/env bash
# Called by Gradle. Cross-compile the same two hosts as the desktop example.
set -euo pipefail
cd "$(dirname "$0")/.."
ndk=${ANDROID_NDK_ROOT:?Set ANDROID_NDK_ROOT to the NDK installation}
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Use a macOS or Linux build host" >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
export CC_aarch64_linux_android="$bin/aarch64-linux-android31-clang"
export CXX_aarch64_linux_android="$bin/aarch64-linux-android31-clang++"
export AR_aarch64_linux_android="$bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
export CARGO_TARGET_DIR="$PWD/target"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
args=()
case "$1" in
  debug) args+=(--features offline-test) ;;
  release) args+=(--release) ;;
  *) echo "Expected debug or release" >&2; exit 1 ;;
esac
cargo build --locked -p ai-phone-android --target aarch64-linux-android "${args[@]}"
dest="$2/arm64-v8a"
mkdir -p "$dest"
"$bin/llvm-strip" --strip-debug -o "$dest/libai_phone_android.so" \
    "$CARGO_TARGET_DIR/aarch64-linux-android/$1/libai_phone_android.so"
