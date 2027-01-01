#!/usr/bin/env bash
# Cross-builds the runtime Go helpers as static linux/arm64 binaries into
# assets/runtime/bin/, plus libseccomp_compat.so into assets/runtime/lib/.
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

echo "building ag-autotunnel (linux/arm64, static)…"
(cd "tools/autotunnel" && \
  GOOS=linux GOARCH=arm64 CGO_ENABLED=0 "$GO" build \
  -trimpath -ldflags="-s -w" -o "$OLDPWD/$BIN/ag-autotunnel" .)

if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
  echo "building libseccomp_compat.so (linux/arm64)…"
  mkdir -p app/src/main/assets/runtime/lib
  aarch64-linux-gnu-gcc -shared -fPIC -O2 -Wall -Wextra \
    -o app/src/main/assets/runtime/lib/libseccomp_compat.so \
    tools/seccomp_compat/seccomp_compat.c -ldl
fi

chmod 755 "$BIN/exeinfo" "$BIN/fetchpack" "$BIN/pkg" "$BIN/webdesk" \
  "$BIN/dev" "$BIN/curl" "$BIN/awk" "$BIN/agutil" "$BIN/ag-autotunnel"

file_out="$("$BIN/exeinfo" "$BIN/fetchpack" 2>/dev/null || true)"
case "$file_out" in
  *"elf"*"EM_AARCH64"*"static"*|*"elf"*"arm"*"static"*)
    echo "OK: $BIN/exeinfo + $BIN/fetchpack + $BIN/pkg + $BIN/ag-autotunnel"
    ;;
  *)
    [ -s "$BIN/exeinfo" ] && [ -s "$BIN/fetchpack" ] && [ -s "$BIN/pkg" ] && [ -s "$BIN/ag-autotunnel" ] \
      && echo "OK (sizes): $(stat -c%s "$BIN/exeinfo") + $(stat -c%s "$BIN/fetchpack") + $(stat -c%s "$BIN/pkg") + $(stat -c%s "$BIN/ag-autotunnel") bytes" \
      || { echo "FATAL: tool build produced empty files" >&2; exit 1; }
    ;;
esac
