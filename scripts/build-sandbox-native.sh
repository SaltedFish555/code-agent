#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
JNI_OUT="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
ASSET_OUT="$ROOT_DIR/app/src/main/assets/sandbox"

CLANG="$(ls "$HOME"/Library/Android/sdk/ndk/*/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang 2>/dev/null | tail -n 1 || true)"
READELF="$(ls "$HOME"/Library/Android/sdk/ndk/*/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf 2>/dev/null | tail -n 1 || true)"

if [ -z "$CLANG" ]; then
    echo "ERROR: Android NDK clang not found under ~/Library/Android/sdk/ndk" >&2
    exit 1
fi

mkdir -p "$JNI_OUT" "$ASSET_OUT"

echo "== Building 16KB-aligned host Landlock wrapper (liblandlock_wrap.so)"
"$CLANG" -fPIE -pie -O2 -Wall -Wextra \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    "$ROOT_DIR/scripts/native/landlock_wrap.c" \
    -o "$JNI_OUT/liblandlock_wrap.so"

echo "== Building zero-dependency 16KB-aligned guest LD_PRELOAD guard (libca_sandbox.so)"
"$CLANG" -shared -fPIC -nostdlib -fno-builtin -mno-outline-atomics -O2 -Wall -Wextra \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -Wl,--allow-shlib-undefined \
    "$ROOT_DIR/scripts/native/ca_sandbox.c" \
    -o "$ASSET_OUT/libca_sandbox.so"

if [ -n "$READELF" ]; then
    echo "== Verifying liblandlock_wrap.so alignment:"
    "$READELF" -lW "$JNI_OUT/liblandlock_wrap.so" | grep -E 'LOAD|Align'
    echo "== Verifying libca_sandbox.so alignment & zero NEEDED deps:"
    "$READELF" -lW "$ASSET_OUT/libca_sandbox.so" | grep -E 'LOAD|Align'
    "$READELF" -dW "$ASSET_OUT/libca_sandbox.so" | grep NEEDED || echo "(OK: zero DT_NEEDED dependencies)"
    UNEXPECTED_UND="$("$READELF" --dyn-syms -W "$ASSET_OUT/libca_sandbox.so" | awk '$7=="UND" && $8!="" && $8!="__errno_location" {print $8}')"
    if [ -n "$UNEXPECTED_UND" ]; then
        echo "ERROR: Unexpected undefined symbols in libca_sandbox.so: $UNEXPECTED_UND" >&2
        exit 1
    fi
    echo "(OK: only optional weak __errno_location is UND)"
fi

ls -lh "$JNI_OUT/liblandlock_wrap.so" "$ASSET_OUT/libca_sandbox.so"
