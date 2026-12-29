#!/usr/bin/env bash
set -euo pipefail

RELEASE=0
BINDINGS_ONLY=0
OFFLINE=0
TARGETS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --release) RELEASE=1; shift ;;
    --bindings-only) BINDINGS_ONLY=1; shift ;;
    --offline) OFFLINE=1; shift ;;
    --target|-t) TARGETS+=("$2"); shift 2 ;;
    *) echo "Unknown arg: $1" >&2; exit 1 ;;
  esac
done

if [[ ${#TARGETS[@]} -eq 0 ]]; then
  TARGETS=("arm64-v8a" "x86_64")
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR="$REPO_ROOT/core"
JNI_LIBS_DIR="$REPO_ROOT/android/app/src/main/jniLibs"
KOTLIN_OUT_DIR="$REPO_ROOT/android/app/src/main/java"

mkdir -p "$JNI_LIBS_DIR" "$KOTLIN_OUT_DIR"

EXTRA_CARGO=()
[[ $OFFLINE -eq 1 ]] && EXTRA_CARGO+=(--offline)
[[ $RELEASE -eq 1 ]] && EXTRA_CARGO+=(--release)

cd "$CORE_DIR"

if [[ $BINDINGS_ONLY -eq 1 ]]; then
  echo "Building host library for UniFFI Kotlin bindings..."
  cargo build --lib "${EXTRA_CARGO[@]}"
  PROFILE_DIR=$([[ $RELEASE -eq 1 ]] && echo "release" || echo "debug")
  LIB_EXT="so"
  [[ "$(uname -s)" == "Darwin" ]] && LIB_EXT="dylib"
  FIRST_LIB="$CORE_DIR/target/$PROFILE_DIR/libtoothpick_core.$LIB_EXT"
else
  NDK_ARGS=(ndk --platform 26 -o "$JNI_LIBS_DIR")
  for t in "${TARGETS[@]}"; do
    NDK_ARGS+=(-t "$t")
  done
  NDK_ARGS+=(build "${EXTRA_CARGO[@]}")
  echo "Building Rust native libraries for: ${TARGETS[*]}"
  cargo "${NDK_ARGS[@]}"
  FIRST_LIB="$JNI_LIBS_DIR/${TARGETS[0]}/libtoothpick_core.so"
fi

echo "Generating UniFFI Kotlin bindings from $FIRST_LIB"
BINDGEN_CARGO=()
[[ $OFFLINE -eq 1 ]] && BINDGEN_CARGO+=(--offline)
cargo run "${BINDGEN_CARGO[@]}" --bin uniffi-bindgen -- generate \
  --library "$FIRST_LIB" \
  --language kotlin \
  --out-dir "$KOTLIN_OUT_DIR"

echo "Rust build + UniFFI bindings complete."
