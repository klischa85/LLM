#!/usr/bin/env bash
# Host-side smoke compilation of the tinyasr JNI bridge.
# Local LLM (llama.cpp/GGUF) code is no longer part of the project.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CPP_DIR="$ROOT/android/app/src/main/cpp"
TEST_DIR="$ROOT/android/app/src/test/cpp"
BUILD_DIR="${TMPDIR:-/tmp}/llm-native-tests"

if [ ! -f "$CPP_DIR/tinyasr_jni.cpp" ]; then
  echo "::error::tinyasr_jni.cpp not found at $CPP_DIR"
  exit 1
fi

mkdir -p "$BUILD_DIR"
CXX="${CXX:-g++}"

# Compiles the disabled-tinyasr fallback branch against lightweight host JNI/log
# headers. The Android build compiles the real branch with TINYASR_ENABLED=1.
"$CXX" \
  -std=c++17 \
  -O2 \
  -Wall \
  -Wextra \
  -I"$TEST_DIR/host_include" \
  -I"$CPP_DIR" \
  -c "$CPP_DIR/tinyasr_jni.cpp" \
  -o "$BUILD_DIR/tinyasr_jni.o"

test -s "$BUILD_DIR/tinyasr_jni.o"
echo "OK: tinyasr JNI bridge compiled for host ($BUILD_DIR/tinyasr_jni.o)"
