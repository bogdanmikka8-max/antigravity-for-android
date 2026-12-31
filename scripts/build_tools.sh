#!/usr/bin/env bash
# Cross-builds the exe-toolchain helpers (exeinfo, fetchpack) and the
# v32 base-CLI utilities (curl, awk) as static linux/arm64 binaries into
# assets/runtime/bin/. Committed alongside bash/busybox — same policy as
# the rest of the runtime toolbox.
#
# curl: dependency-free Go HTTPS client (Android 16 seccomp kills static
# glibc binaries with SIGSYS, and toybox has no curl). TLS verifies
# against SSL_CERT_FILE/CURL_CA_BUNDLE so github.com works on-device.
# awk: thin CLI over the pure-Go goawk interpreter (MIT) — toybox has no
# awk and busybox awk dies with SIGSYS like the rest of busybox.
#
# Requires a Go toolchain on PATH (>= 1.21). Locally and in CI alike:
#   scripts/build_tools.sh
set -euo pipefail

cd "$(dirname "$0")/.."
GO=${GO:-go}
command -v "$GO" >/dev/null || {
  echo "FATAL: no Go toolchain on PATH (install Go or set GO=/path/to/go)" >&2
  exit 1
}

BIN=app/src/main/assets/runtime/bin
mkdir -p "$BIN"

for tool in exeinfo fetchpack pkg webdesk dev curl awk agutil; do
  echo "building $tool (linux/arm64, static)…"
  (cd "tools/$tool" && \
    GOOS=linux GOARCH=arm64 CGO_ENABLED=0 "$GO" build \
    -trimpath -ldflags="-s -w" -o "$OLDPWD/$BIN/$tool" .)
done

if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
  echo "building libseccomp_compat.so (linux/arm64)…"
  mkdir -p app/src/main/assets/runtime/lib
  aarch64-linux-gnu-gcc -shared -fPIC -O2 -Wall -Wextra \
    -o app/src/main/assets/runtime/lib/libseccomp_compat.so \
    tools/seccomp_compat/seccomp_compat.c -ldl
fi

chmod 755 "$BIN/exeinfo" "$BIN/fetchpack" "$BIN/pkg" "$BIN/webdesk" \
  "$BIN/dev" "$BIN/curl" "$BIN/awk" "$BIN/agutil"
# sanity: our own inspector must recognize our own downloader
file_out="$("$BIN/exeinfo" "$BIN/fetchpack" 2>/dev/null || true)"
case "$file_out" in
  *"elf"*"EM_AARCH64"*"static"*|*"elf"*"arm"*"static"*)
    echo "OK: $BIN/exeinfo + $BIN/fetchpack + $BIN/pkg"
    ;;
  *)
    # exeinfo is arm64 — on an amd64 host we cannot run it; fall back
    # to a size check (the CI battery re-verifies on-device).
    [ -s "$BIN/exeinfo" ] && [ -s "$BIN/fetchpack" ] && [ -s "$BIN/pkg" ] \
      && echo "OK (sizes): $(stat -c%s "$BIN/exeinfo") + $(stat -c%s "$BIN/fetchpack") + $(stat -c%s "$BIN/pkg") bytes" \
      || { echo "FATAL: tool build produced empty files" >&2; exit 1; }
    ;;
esac
