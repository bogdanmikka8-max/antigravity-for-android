#!/usr/bin/env python3
"""Patch /etc/resolv.conf -> etc//resolv.conf in the arm64 language_server.

Go's runtime opens /etc/resolv.conf with a raw openat syscall, so LD_PRELOAD
cannot intercept it. Replacing the absolute path with a same-length RELATIVE
one (etc//resolv.conf — the kernel collapses the double slash) makes Go open
<cwd>/etc/resolv.conf instead. The app launches LS with cwd = filesDir and
writes a real resolv.conf there (see CoreService.writeResolvConf).

This reproduces the reference engine binary exactly (sha256 7bfa738dfd21a75d…):
one occurrence at 0x5850f13, 4 bytes differ, size unchanged.

Usage: patch_resolv.py [path-to-language_server]
"""
import hashlib
import sys

PATH = sys.argv[1] if len(sys.argv) > 1 else \
    'app/src/main/assets/runtime/bin/liblanguage_server.so'
OLD = b"/etc/resolv.conf"     # 16 bytes
NEW = b"etc//resolv.conf"     # 16 bytes; kernel collapses the double slash
EXPECT = "7bfa738dfd21a75dc0d6d822ea016672f39657b176a6654fedc96934c7abd283"


def main():
    data = bytearray(open(PATH, "rb").read())
    n = 0
    pos = data.find(OLD)
    while pos != -1:
        data[pos:pos + len(OLD)] = NEW
        n += 1
        pos = data.find(OLD, pos + len(OLD))
    if n == 0:
        print("NO MATCHES — binary layout changed?", file=sys.stderr)
        return 1
    open(PATH, "wb").write(bytes(data))
    got = hashlib.sha256(bytes(data)).hexdigest()
    print(f"patched {n} occurrence(s): {OLD.decode()} -> {NEW.decode()} ({len(data)} bytes)")
    print(f"sha256: {got}")
    if got == EXPECT:
        print("OK: совпадает с эталонным бинарником (7bfa738d…)")
    else:
        print(f"WARN: отличается от эталона ({EXPECT[:16]}…)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
