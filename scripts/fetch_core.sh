#!/usr/bin/env bash
# Downloads the official Google Antigravity language_server (arm64) into
# assets/runtime/bin/, applies Android compatibility patches (resolv.conf,
# CONFIG_USER_NS=n exebox patch, OAuth deep-link, patchelf PT_INTERP/RPATH),
# and stores it gzipped as assets/runtime/bin/engine.gzip.
set -euo pipefail

cd "$(dirname "$0")/.."

VERSION="2.43.1"
EXEC_ID="4643048328658944"
URL="https://storage.googleapis.com/antigravity-public/antigravity-hub/$VERSION-$EXEC_ID/unsigned/language_server-linux-arm64"
OUT="app/src/main/assets/runtime/bin/liblanguage_server.so"
GZ="app/src/main/assets/runtime/bin/engine.gzip"

mkdir -p "$(dirname "$OUT")"

if [ -f "$GZ" ]; then
  echo "gzipped language_server already present ($GZ) — skipping"
  exit 0
fi

echo "Downloading language_server $VERSION (arm64, ~268 MB)…"
curl -L --fail --retry 3 -o "$OUT.part" "$URL"
mv "$OUT.part" "$OUT"
chmod +x "$OUT"

# 1) Fallback DNS fix for pure-Go subpaths: /etc/resolv.conf -> etc//resolv.conf.
python3 scripts/patch_resolv.py "$OUT"

# 2) Android CONFIG_USER_NS=n fix in exebox.userNamespacesBlocked.
python3 scripts/patch_userns.py "$OUT"
python3 scripts/patch_userns.py --verify "$OUT"

# 3) OAuth return deep link: https://antigravity.google/auth-success -> antigravity://auth-success.
python3 scripts/patch_auth.py "$OUT"

# 4) Set PT_INTERP, RPATH, and DT_NEEDED compatibility shims so CoreService can
# exec liblanguage_server.so directly (/proc/self/exe -> liblanguage_server.so).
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
rm -f "$OUT"
echo "OK: $GZ ($ZIPPED bytes, $((ZIPPED * 100 / ORIG))% of original $ORIG)"
