#!/usr/bin/env python3
"""Patch /etc/resolv.conf -> etc//resolv.conf in the arm64 language_server.

Fallback for pure-Go DNS lookups when running with cwd = filesDir. Primary DNS
resolution in CoreService uses GODEBUG=netdns=cgo with patched glibc reading
/data/data/com.antigravity.client/env/etc/resolv.conf from any cwd.

Usage: patch_resolv.py [path-to-language_server]
"""
import hashlib
import sys

PATH = sys.argv[1] if len(sys.argv) > 1 else \
    "app/src/main/assets/runtime/bin/liblanguage_server.so"
OLD = b"/etc/resolv.conf"     # 16 bytes
NEW = b"etc//resolv.conf"     # 16 bytes; kernel collapses the double slash


def main():
    data = bytearray(open(PATH, "rb").read())
    n = 0
    pos = data.find(OLD)
    while pos != -1:
        data[pos:pos + len(OLD)] = NEW
        n += 1
        pos = data.find(OLD, pos + len(OLD))
    if n == 0:
        if NEW in data:
            print(f"already patched: {NEW.decode()} present ({len(data)} bytes)")
            return 0
        print("NO MATCHES — binary layout changed?", file=sys.stderr)
        return 1
    open(PATH, "wb").write(bytes(data))
    got = hashlib.sha256(bytes(data)).hexdigest()
    print(f"patched {n} occurrence(s): {OLD.decode()} -> {NEW.decode()} ({len(data)} bytes)")
    print(f"sha256: {got}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
