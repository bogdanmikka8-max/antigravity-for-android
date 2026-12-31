#!/usr/bin/env python3
"""Rewrite upstream OAuth auth-success URL to antigravity:// deep link (46 -> 46 bytes).

Adapted from Yhoanes/antigravity-android (patches/groups/auth).
"""
import sys

TARGET = b"https://antigravity.google/auth-success?app=%s"
REPL   = b"antigravity://auth-success?app=%s#############"
assert len(TARGET) == len(REPL) == 46

def main():
    if len(sys.argv) != 2:
        print("usage: patch_auth.py <binary>", file=sys.stderr)
        sys.exit(2)
    path = sys.argv[1]
    with open(path, "rb") as f:
        data = bytearray(f.read())
    n_target = data.count(TARGET)
    n_repl = data.count(REPL)
    if n_target == 0 and n_repl >= 1:
        print("patch_auth: already patched")
        return
    if n_target == 0:
        print("patch_auth: target string not found (skipping)", file=sys.stderr)
        return
    idx = 0
    count = 0
    while True:
        pos = data.find(TARGET, idx)
        if pos < 0:
            break
        data[pos:pos + len(REPL)] = REPL
        count += 1
        idx = pos + len(REPL)
    with open(path, "wb") as f:
        f.write(data)
    print(f"patch_auth: patched {count} auth-success URL occurrence(s)")

if __name__ == "__main__":
    main()
