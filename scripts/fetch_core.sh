#!/usr/bin/env bash
# Downloads the official Google Antigravity language_server (arm64) into
# assets/runtime/bin/ and applies the resolv.conf patch so the binary
# matches the reference build exactly. Run before ./gradlew assembleRelease.
#
# The binary is ~251 MB, over GitHub's 100 MB file limit, so it is not
# committed; this script fetches it from Google's public artifact bucket
# (the same one the desktop client uses for WSL/remote-SSH installs).
#
# the engine is stored in assets GZIPPED (liblanguage_server.so.gz,
# ~98 MB) and unpacked on-device by CoreService at install time. This
# halves the APK (aapt2 would store the .so uncompressed anyway since
# "so" is in noCompress, so pre-compressing is a pure win). The .sha
# sidecar records the ORIGINAL binary's sha256; the patch below still
# verifies the uncompressed bytes byte-for-byte against the reference.
set -euo pipefail

cd "$(dirname "$0")/.."

VERSION="2.41.1"
EXEC_ID="6030960702128128"
URL="https://storage.googleapis.com/antigravity-public/antigravity-hub/$VERSION-$EXEC_ID/unsigned/language_server-linux-arm64"
OUT="app/src/main/assets/runtime/bin/liblanguage_server.so"
GZ="app/src/main/assets/runtime/bin/engine.gzip"
EXPECT_SHA="7bfa738dfd21a75dc0d6d822ea016672f39657b176a6654fedc96934c7abd283"

mkdir -p "$(dirname "$OUT")"

if [ -f "$GZ" ]; then
  echo "gzipped language_server already present ($GZ) — skipping"
  exit 0
fi

echo "Downloading language_server $VERSION (arm64, ~251 MB)…"
curl -L --fail --retry 3 -o "$OUT.part" "$URL"
mv "$OUT.part" "$OUT"
chmod +x "$OUT"

# DNS fix: patch /etc/resolv.conf -> etc//resolv.conf (see patch_resolv.py).
# Required for Google sign-in on Android; produces exactly the reference binary.
python3 scripts/patch_resolv.py "$OUT"

GOT_SHA=$(sha256sum "$OUT" | cut -d' ' -f1)
if [ "$GOT_SHA" != "$EXPECT_SHA" ]; then
  echo "FATAL: patched engine sha256 $GOT_SHA != expected $EXPECT_SHA" >&2
  exit 1
fi
echo "OK: $OUT (sha256 matches the reference: ${EXPECT_SHA:0:16}…)"

# OAuth return deep link: rewrite https://antigravity.google/auth-success -> antigravity://auth-success
python3 scripts/patch_auth.py "$OUT"

# v33: set PT_INTERP, RPATH, and DT_NEEDED liblse_compat.so so CoreService can
# exec liblanguage_server.so directly (/proc/self/exe -> liblanguage_server.so
# instead of libloader.so). Fixes Antigravity plugin-cli shims (gh, etc.).
if ! command -v patchelf >/dev/null 2>&1; then
  echo "FATAL: patchelf is required to patch language_server PT_INTERP/RPATH" >&2
  exit 1
fi
patchelf --page-size 65536 \
  --set-interpreter /data/data/com.antigravity.client/files/runtime/lib/ld-linux-aarch64.so.1 \
  --force-rpath --set-rpath '$ORIGIN/../lib' \
  --add-needed libseccomp_compat.so \
  --add-needed liblse_compat.so \
  "$OUT"
echo "OK: patchelf applied (interp=$(patchelf --print-interpreter "$OUT"), rpath=$(patchelf --print-rpath "$OUT")) — compressing for assets"
gzip -9 -c "$OUT" > "$GZ"
ORIG=$(stat -c%s "$OUT"); ZIPPED=$(stat -c%s "$GZ")
rm -f "$OUT" # only the .gz ships in the APK
echo "OK: $GZ ($ZIPPED bytes, $((ZIPPED * 100 / ORIG))% of original $ORIG)"
