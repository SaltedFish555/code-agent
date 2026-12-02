#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
TMP_DIR="$ROOT_DIR/scripts/.tmp-termux"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
TERMUX_TAG="v0.118.3"
TERMUX_C_URL="https://raw.githubusercontent.com/termux/termux-app/${TERMUX_TAG}/terminal-emulator/src/main/jni/termux.c"
TERMUX_C_SHA256="af9485e2f170eb91b5c5594063190727fd5d4b7932a30e32349c6fdea0b7eee5"

CLANG="$(ls "$HOME"/Library/Android/sdk/ndk/*/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang 2>/dev/null | tail -n 1 || true)"
READELF="$(ls "$HOME"/Library/Android/sdk/ndk/*/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf 2>/dev/null | tail -n 1 || true)"

if [ -z "$CLANG" ]; then
    echo "ERROR: Android NDK clang not found under ~/Library/Android/sdk/ndk" >&2
    exit 1
fi

rm -rf "$TMP_DIR"
mkdir -p "$TMP_DIR" "$OUT_DIR"

echo "== Downloading termux.c ($TERMUX_TAG)"
curl -fsSL "$TERMUX_C_URL" -o "$TMP_DIR/termux.c"
ACTUAL_SHA256="$(shasum -a 256 "$TMP_DIR/termux.c" | awk '{print $1}')"
if [ "$ACTUAL_SHA256" != "$TERMUX_C_SHA256" ]; then
    echo "ERROR: SHA256 mismatch for termux.c: expected $TERMUX_C_SHA256 got $ACTUAL_SHA256" >&2
    rm -rf "$TMP_DIR"
    exit 1
fi

echo "== Compiling 16KB-aligned libtermux.so with $CLANG"
"$CLANG" -shared -fPIC -O2 -Wall -Wextra \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    "$TMP_DIR/termux.c" -o "$OUT_DIR/libtermux.so"

if [ -n "$READELF" ]; then
    echo "== Verifying PT_LOAD alignment:"
    "$READELF" -lW "$OUT_DIR/libtermux.so" | grep -E 'LOAD|Align'
fi

rm -rf "$TMP_DIR"
ls -lh "$OUT_DIR/libtermux.so"
