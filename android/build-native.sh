#!/bin/sh
set -eu
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME}/ndk/27.1.12297006}"
case "$(uname -s)" in
  Darwin) HOST=darwin-x86_64 ;;
  Linux) HOST=linux-x86_64 ;;
  *) echo 'Unsupported Android NDK host' >&2; exit 1 ;;
esac
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android26-clang"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
cargo build --manifest-path native/Cargo.toml --target aarch64-linux-android --release --locked
mkdir -p app/build/generated/joltJniLibs/arm64-v8a
cp native/target/aarch64-linux-android/release/libjolt_core.so app/build/generated/joltJniLibs/arm64-v8a/
