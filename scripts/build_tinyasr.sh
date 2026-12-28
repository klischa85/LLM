#!/usr/bin/env bash
# Кросс-компиляция tinyasr (Rust) под Android arm64-v8a.
# Результат: android/app/src/main/cpp/third_party/tinyasr/{include,lib/arm64-v8a/libtinyasr.a}
set -euo pipefail

ABI="${1:-arm64-v8a}"
case "$ABI" in
  arm64-v8a) TARGET="aarch64-linux-android" ;;
  armeabi-v7a) TARGET="armv7-linux-androideabi" ;;
  x86_64) TARGET="x86_64-linux-android" ;;
  *) echo "Неизвестный ABI: $ABI" >&2; exit 1 ;;
esac

TINYASR_REPO="${TINYASR_REPO:-https://github.com/klischa85/tinyasr.git}"
TINYASR_REF="${TINYASR_REF:-main}"
DEST="$(cd "$(dirname "$0")/.." && pwd)/android/app/src/main/cpp/third_party/tinyasr"
WORK="${RUNNER_TEMP:-/tmp}/tinyasr-build"

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME не задан}"

echo "== tinyasr: $TINYASR_REF -> $TARGET (ABI $ABI) =="
rm -rf "$WORK" && mkdir -p "$WORK" && cd "$WORK"
git clone --depth 1 --branch "$TINYASR_REF" "$TINYASR_REPO" src
cd src

rustup target add "$TARGET"

# NDK 26+: линкер в toolchains/llvm/prebuilt/<host>/bin
TOOLCHAIN="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/* | head -n 1)"
BIN="$TOOLCHAIN/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$BIN/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$BIN/x86_64-linux-android26-clang"
export CC_aarch64_linux_android="$BIN/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$BIN/llvm-ar"
export RUSTFLAGS="-C link-arg=-Wl,--gc-sections"

cargo build --release --features c-api --target "$TARGET"

mkdir -p "$DEST/include" "$DEST/lib/$ABI"
cp include/tinyasr.h include/tinylid.h "$DEST/include/"
cp "target/$TARGET/release/libtinyasr.a" "$DEST/lib/$ABI/libtinyasr.a"
echo "== готово: $DEST/lib/$ABI/libtinyasr.a =="
ls -lh "$DEST/lib/$ABI/libtinyasr.a"
