#!/usr/bin/env python3
"""Patch the bundled termux-glibc runtime libs so their hardwired
/data/data/com.termux/files/usr[/glibc] absolute paths become paths
inside OUR app sandbox — of the SAME byte length, so ELF offsets stay
valid.

current rules (absolute, no cwd dependency — processes work from any
directory):
  /data/data/com.termux/files/usr/glibc (37) -> /data/data/com.antigravity.client/env
      CoreService creates the symlink  <dataDir>/env -> files/usr/glibc
      (our dataDir is owned by the app, so this is legal). Every glibc
      config/lookup path (nsswitch, resolv.conf, hosts, ld.so.cache,
      gconv, PT_INTERP of pkg-installed binaries) resolves through it.
  /data/data/com.termux/files/home      (32) -> /proc/self/cwd/././././././././.
      Fallback $HOME compiled into bash; the engine always sets HOME
      explicitly, so this only matters for stray cases. cwd-relative
      is acceptable there.
  /data/data/com.termux/files/usr       (31) -> /proc/self/cwd/././././././././
      Generic prefix fallback (PATH default inside some binaries).
      Runs LAST so the more specific rules above take their bytes
      first.

Idempotent: safe to re-run on already-patched trees.
Usage: patch_glibc_paths.py [runtime-lib-dir]
"""
import os
import sys

LIBDIR = sys.argv[1] if len(sys.argv) > 1 else \
    'app/src/main/assets/runtime/lib'

# NB: order matters — most specific first; bytes.replace on the shorter
# generic rule would corrupt longer matches otherwise.
RULES = [
    (b"/data/data/com.termux/files/usr/glibc",
     b"/data/data/com.antigravity.client/env"),
    (b"/data/data/com.termux/files/home",
     b"/proc/self/cwd/././././././././."),
    (b"/data/data/com.termux/files/usr",
     b"/proc/self/cwd/././././././././"),
]

EXPECT_MIN = {
    # sanity anchors: these known files must receive (or already
    # contain) patches — guards against a runtime layout change
    "libc.so.6": 54,
    "ld-linux-aarch64.so.1": 10,
}


def patch_data(data: bytes) -> tuple:
    total = 0
    for old, new in RULES:
        assert len(old) == len(new), f"rule length bug: {old!r}"
        n = data.count(old)
        if n:
            data = data.replace(old, new)
            total += n
    return data, total


def already_patched(data: bytes) -> bool:
    return (RULES[0][1] in data) or (RULES[2][1] in data)


def main():
    if not os.path.isdir(LIBDIR):
        print(f"FATAL: {LIBDIR} not found", file=sys.stderr)
        return 1
    grand = 0
    for f in sorted(os.listdir(LIBDIR)):
        p = os.path.join(LIBDIR, f)
        if not os.path.isfile(p):
            continue
        data = open(p, "rb").read()
        if data[:4] != b"\x7fELF":
            continue
        new_data, n = patch_data(data)
        if n:
            open(p, "wb").write(new_data)
            print(f"  {f}: {n} replacement(s)")
            grand += n
        elif f in EXPECT_MIN:
            if not already_patched(data):
                print(f"FATAL: {f} has no termux paths and no current "
                      f"patches — unexpected runtime layout",
                      file=sys.stderr)
                return 1
            print(f"  {f}: already patched")
    print(f"OK: patched {grand} path occurrence(s) across {LIBDIR}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
