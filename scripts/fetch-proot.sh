#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
TMP_DIR="$ROOT_DIR/scripts/.tmp"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"

REPO_BASE="https://packages-cf.termux.dev/apt/termux-main"
PROOT_DEB="pool/main/p/proot/proot_5.1.107.102_aarch64.deb"
PROOT_SHA="10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030"
TALLOC_DEB="pool/main/libt/libtalloc/libtalloc_2.5.0_aarch64.deb"
TALLOC_SHA="556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"
SHMEM_DEB="pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb"
SHMEM_SHA="0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"

if ! command -v patchelf >/dev/null 2>&1; then
    echo "ERROR: patchelf not found. Run: brew install patchelf" >&2
    exit 1
fi

rm -rf "$TMP_DIR"
mkdir -p "$TMP_DIR/proot" "$TMP_DIR/talloc" "$TMP_DIR/shmem" "$OUT_DIR"

download_and_verify() {
    local url="$1"
    local expected_sha="$2"
    local dest="$3"
    echo "== Downloading $url"
    curl -fsSL "$url" -o "$dest"
    local actual_sha
    actual_sha="$(shasum -a 256 "$dest" | awk '{print $1}')"
    if [ "$actual_sha" != "$expected_sha" ]; then
        echo "SHA256 mismatch for $dest: expected $expected_sha got $actual_sha" >&2
        exit 1
    fi
}

extract_deb() {
    local deb="$1"
    local work="$2"
    python3 - "$deb" "$work" <<'PYEOF'
import os, sys
deb, out = sys.argv[1], sys.argv[2]
with open(deb, "rb") as f:
    magic = f.read(8)
    assert magic == b"!<arch>\n", f"Not an ar archive: {magic!r}"
    while True:
        hdr = f.read(60)
        if not hdr or len(hdr) < 60:
            break
        name = hdr[:16].decode("ascii").strip().rstrip("/")
        size = int(hdr[48:58].decode("ascii").strip())
        data = f.read(size)
        if size % 2 == 1:
            f.read(1)
        if name.startswith("data.tar"):
            with open(os.path.join(out, name), "wb") as o:
                o.write(data)
PYEOF
    local data_tar
    data_tar="$(ls "$work"/data.tar.* | head -n 1)"
    mkdir -p "$work/root"
    case "$data_tar" in
        *.xz) xz -dc "$data_tar" | tar -xf - -C "$work/root" ;;
        *.gz) tar -xzf "$data_tar" -C "$work/root" ;;
        *.zst) zstd -dc "$data_tar" | tar -xf - -C "$work/root" ;;
        *) tar -xf "$data_tar" -C "$work/root" ;;
    esac
}

download_and_verify "$REPO_BASE/$PROOT_DEB" "$PROOT_SHA" "$TMP_DIR/proot.deb"
download_and_verify "$REPO_BASE/$TALLOC_DEB" "$TALLOC_SHA" "$TMP_DIR/talloc.deb"
download_and_verify "$REPO_BASE/$SHMEM_DEB" "$SHMEM_SHA" "$TMP_DIR/shmem.deb"

extract_deb "$TMP_DIR/proot.deb" "$TMP_DIR/proot"
extract_deb "$TMP_DIR/talloc.deb" "$TMP_DIR/talloc"
extract_deb "$TMP_DIR/shmem.deb" "$TMP_DIR/shmem"

echo "== Extracted proot files:"
find "$TMP_DIR/proot/root" -type f
echo "== Extracted libtalloc files:"
find "$TMP_DIR/talloc/root" -type f
echo "== Extracted libandroid-shmem files:"
find "$TMP_DIR/shmem/root" -type f

PROOT_BIN="$(find "$TMP_DIR/proot/root" -name 'proot' -type f | head -n 1)"
LOADER_BIN="$(find "$TMP_DIR/proot/root" -name 'loader' -type f | head -n 1)"
TALLOC_LIB="$(find "$TMP_DIR/talloc/root" -name 'libtalloc.so.*' -type f | head -n 1)"
SHMEM_LIB="$(find "$TMP_DIR/shmem/root" -name 'libandroid-shmem.so*' -type f | head -n 1)"

cp "$PROOT_BIN" "$OUT_DIR/libproot.so"
cp "$TALLOC_LIB" "$OUT_DIR/libtalloc.so"
cp "$SHMEM_LIB" "$OUT_DIR/libandroid-shmem.so"
if [ -n "${LOADER_BIN:-}" ] && [ -f "$LOADER_BIN" ]; then
    cp "$LOADER_BIN" "$OUT_DIR/libproot-loader.so"
fi

echo "== Patching ELF dependencies and RUNPATH"
patchelf --set-soname libtalloc.so "$OUT_DIR/libtalloc.so"
patchelf --remove-rpath "$OUT_DIR/libtalloc.so" || true
patchelf --set-soname libandroid-shmem.so "$OUT_DIR/libandroid-shmem.so"
patchelf --remove-rpath "$OUT_DIR/libandroid-shmem.so" || true
patchelf --replace-needed libtalloc.so.2 libtalloc.so "$OUT_DIR/libproot.so"
patchelf --remove-rpath "$OUT_DIR/libproot.so" || true

chmod 755 "$OUT_DIR"/libproot*.so "$OUT_DIR/libtalloc.so" "$OUT_DIR/libandroid-shmem.so"

echo "== Verifying NEEDED entries:"
for f in "$OUT_DIR/libproot.so" "$OUT_DIR/libtalloc.so" "$OUT_DIR/libandroid-shmem.so"; do
    echo "--- $(basename "$f") ---"
    patchelf --print-needed "$f"
done

echo "== Checking 16KB ELF PT_LOAD alignment (if llvm-readelf available):"
READELF="$(ls "$HOME"/Library/Android/sdk/ndk/*/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf 2>/dev/null | tail -n 1 || true)"
if [ -n "$READELF" ]; then
    for f in "$OUT_DIR"/libproot*.so "$OUT_DIR/libtalloc.so" "$OUT_DIR/libandroid-shmem.so"; do
        echo "--- $(basename "$f") ---"
        "$READELF" -lW "$f" | grep -E 'LOAD|Align' || true
    done
fi

rm -rf "$TMP_DIR"
echo "== Done! Output in $OUT_DIR:"
ls -lh "$OUT_DIR"
