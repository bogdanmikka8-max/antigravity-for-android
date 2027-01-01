#!/usr/bin/env python3
"""Patch exebox.userNamespacesBlocked in arm64 language_server for Android.

Android kernels are typically compiled with CONFIG_USER_NS=n, so
/proc/sys/user/max_user_namespaces does not exist (ENOENT). Upstream Go code
in google3/devtools/ai/sandbox/exebox.userNamespacesBlocked checks whether the
file equals "0" and treats ENOENT as "available", causing clone(CLONE_NEWUSER)
to fail with EINVAL on Android.

This script locates exebox.userNamespacesBlocked dynamically via the Go pclntab
and redirects the ENOENT branch directly to the disabled return block. It is
idempotent and supports --verify.
"""
import argparse
import os
import struct
import sys

ELF_MAGIC = b"\x7fELF"
EM_AARCH64 = 183
PCLN_MAGICS = (b"\xf1\xff\xff\xff", b"\xf2\xff\xff\xff", b"\xf0\xff\xff\xff")
R_AARCH64_RELATIVE = 1027

KNOWN_FUNC = "runtime.memmove"
TARGET_FUNC = "google3/devtools/ai/sandbox/exebox.userNamespacesBlocked"
MAX_USERNS_PATH_LEN = 34  # len("/proc/sys/user/max_user_namespaces")

BLR_MASK = 0xFFFFFC1F
BLR_OP = 0xD63F0000
CBZ_X3_PLUS_16 = 0xB4000083
MOV_X1_XZR = 0xAA1F03E1
MOV_X0_XZR = 0xAA1F03E0
CMP_X1_IMM1 = 0xF100043F
B_COND_MASK = 0xFF00001F
B_NE_COND = 0x54000001
LDRB_W2_X0 = 0x39400002
CMP_W2_CHAR_0 = 0x7100C05F
B_UNCOND_OP = 0x14000000


def movz_reg(reg: int, imm: int) -> bytes:
    return struct.pack("<I", 0xD2800000 | ((imm & 0xFFFF) << 5) | (reg & 31))


def encode_b(delta_bytes: int) -> bytes:
    return struct.pack("<I", B_UNCOND_OP | ((delta_bytes // 4) & 0x3FFFFFF))


def parse_sections(data: bytes, base: int = 0) -> dict:
    if base + 64 > len(data):
        return {}
    if data[base:base + 4] != ELF_MAGIC or data[base + 4] != 2 or data[base + 5] != 1:
        return {}
    e_machine = struct.unpack_from("<H", data, base + 18)[0]
    if e_machine != EM_AARCH64:
        return {}
    e_shoff = struct.unpack_from("<Q", data, base + 40)[0]
    e_shentsize = struct.unpack_from("<H", data, base + 58)[0]
    e_shnum = struct.unpack_from("<H", data, base + 60)[0]
    e_shstrndx = struct.unpack_from("<H", data, base + 62)[0]
    if e_shoff == 0 or e_shentsize != 64 or e_shnum == 0 or e_shstrndx >= e_shnum:
        return {}
    if base + e_shoff + e_shnum * e_shentsize > len(data):
        return {}

    def sh_at(idx: int) -> int:
        return base + e_shoff + idx * e_shentsize

    sh = data[sh_at(e_shstrndx):sh_at(e_shstrndx + 1)]
    shstr_off, shstr_size = struct.unpack_from("<QQ", sh, 24)
    shstr = data[base + shstr_off:base + shstr_off + shstr_size]
    out = {}
    for i in range(e_shnum):
        s = data[sh_at(i):sh_at(i + 1)]
        sh_name = struct.unpack_from("<I", s, 0)[0]
        sh_addr, sh_offset, sh_size = struct.unpack_from("<QQQ", s, 16)
        end = shstr.find(b"\x00", sh_name)
        if end == -1:
            continue
        name = shstr[sh_name:end].decode("latin1", "ignore")
        out[name] = (sh_addr, base + sh_offset, sh_size)
    return out


def find_pclntab(data: bytes, base: int, region_end: int):
    for magic in PCLN_MAGICS:
        pos = base
        while True:
            pos = data.find(magic, pos, region_end)
            if pos < 0:
                break
            if pos + 72 <= len(data):
                try:
                    f = struct.unpack_from("<IBBBBQQQQQQQQ", data, pos)
                except struct.error:
                    f = None
                if f is not None:
                    min_lc, ptr_size, nfunc = f[3], f[4], f[5]
                    funcname_off, pcln_off = f[8], f[12]
                    ft = pos + funcname_off
                    pt = pos + pcln_off
                    if (
                        min_lc == 4
                        and ptr_size == 8
                        and 1 <= nfunc <= 1_000_000
                        and base <= ft < region_end
                        and base <= pt < region_end
                        and pt + nfunc * 8 <= len(data)
                    ):
                        return {
                            "pcln_base": pos,
                            "funcname_off": funcname_off,
                            "pcln_off": pcln_off,
                            "nfunc": nfunc,
                        }
            pos += 4
    return None


def resolve_text_base(data: bytes, secs: dict, text_off: int, pcln: dict) -> int:
    text_va, text_fo, text_sz = secs[".text"]
    pcln_base = pcln["pcln_base"]

    if pcln_base + 32 <= len(data):
        text_start = struct.unpack_from("<Q", data, pcln_base + 24)[0]
        if text_va <= text_start < text_va + text_sz:
            return text_fo + (text_start - text_va)

    if ".rela.dyn" in secs:
        pcln_va = None
        for _sname, (sva, sfo, ssz) in secs.items():
            if sva and sfo <= pcln_base < sfo + ssz:
                pcln_va = sva + (pcln_base - sfo)
                break
        if pcln_va is not None:
            _rva, rfo, rsz = secs[".rela.dyn"]
            mod_off = None
            for pos in range(rfo, rfo + rsz, 24):
                r_offset, r_info, r_addend = struct.unpack_from("<QQq", data, pos)
                if (r_info & 0xFFFFFFFF) == R_AARCH64_RELATIVE and r_addend == pcln_va:
                    mod_off = r_offset
                    break
            if mod_off is not None:
                best = None
                for pos in range(rfo, rfo + rsz, 24):
                    r_offset, r_info, r_addend = struct.unpack_from("<QQq", data, pos)
                    if (
                        (r_info & 0xFFFFFFFF) == R_AARCH64_RELATIVE
                        and mod_off < r_offset <= mod_off + 0x100
                        and text_va <= r_addend < text_va + text_sz
                    ):
                        if best is None or r_offset < best[0]:
                            best = (r_offset, r_addend)
                if best is not None:
                    return text_fo + (best[1] - text_va)

    return text_off


def find_function(data: bytes, pcln: dict, name: str):
    ft = pcln["pcln_base"] + pcln["funcname_off"]
    pt = pcln["pcln_base"] + pcln["pcln_off"]
    nfunc = pcln["nfunc"]
    for i in range(nfunc):
        entry_off, func_off = struct.unpack_from("<II", data, pt + i * 8)
        try:
            _entry, name_off = struct.unpack_from("<Ii", data, pt + func_off)
        except struct.error:
            continue
        if name_off < 0:
            continue
        start = ft + name_off
        if start >= len(data):
            continue
        end = data.find(b"\x00", start)
        if end == -1:
            continue
        if data[start:end].decode("latin1", "ignore") != name:
            continue
        if i + 1 < nfunc:
            next_entry = struct.unpack_from("<II", data, pt + (i + 1) * 8)[0]
            size = next_entry - entry_off
        else:
            size = 0
        return entry_off, size
    return None


def analyze(data: bytes) -> dict:
    secs = parse_sections(data, 0)
    if ".text" not in secs:
        return {"error": "missing .text section"}
    _, text_off, _ = secs[".text"]
    pcln = find_pclntab(data, 0, len(data))
    if pcln is None:
        return {"error": "missing Go pclntab"}
    if find_function(data, pcln, KNOWN_FUNC) is None:
        return {"error": f"pclntab validation failed on {KNOWN_FUNC}"}

    text_base = resolve_text_base(data, secs, text_off, pcln)
    found = find_function(data, pcln, TARGET_FUNC)
    if found is None:
        return {"error": f"missing {TARGET_FUNC}", "missing": True}

    entry_off, size = found
    if size <= 0 or text_base + entry_off + size > len(data):
        return {"error": f"invalid bounds for {TARGET_FUNC}"}

    fn_start = text_base + entry_off
    body = bytes(data[fn_start:fn_start + size])
    mov_len = movz_reg(1, MAX_USERNS_PATH_LEN)

    raw_sites = []
    pat_sites = []
    for off in range(16, len(body) - 48, 4):
        w_blr, w_cbz, w_m1, w_m0, w_b = struct.unpack_from("<5I", body, off)
        if not (
            mov_len in body[off - 16:off]
            and (w_blr & BLR_MASK) == BLR_OP
            and w_cbz == CBZ_X3_PLUS_16
            and w_m1 == MOV_X1_XZR
            and w_m0 == MOV_X0_XZR
        ):
            continue
        b_off = off + 16
        cmp_off = b_off + 0x18
        if cmp_off + 24 > len(body):
            continue
        c0, c1, c2, c3, c4 = struct.unpack_from("<5I", body, cmp_off)
        if not (
            c0 == CMP_X1_IMM1
            and (c1 & B_COND_MASK) == B_NE_COND
            and c2 == LDRB_W2_X0
            and c3 == CMP_W2_CHAR_0
            and (c4 & B_COND_MASK) == B_NE_COND
        ):
            continue
        ret_block_off = cmp_off + 20
        raw_bytes = encode_b(cmp_off - b_off)
        pat_bytes = encode_b(ret_block_off - b_off)
        cur_bytes = struct.pack("<I", w_b)
        file_off = fn_start + b_off
        if cur_bytes == raw_bytes:
            raw_sites.append((file_off, pat_bytes))
        elif cur_bytes == pat_bytes:
            pat_sites.append((file_off, pat_bytes))

    return {
        "fn_entry": fn_start,
        "fn_size": size,
        "raw": raw_sites,
        "patched": pat_sites,
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="Patch exebox.userNamespacesBlocked for Android")
    ap.add_argument("target", nargs="?", default="app/src/main/assets/runtime/bin/liblanguage_server.so")
    ap.add_argument("--verify", action="store_true", help="verify patch is present without modifying")
    ap.add_argument("--allow-missing", action="store_true", help="succeed if TARGET_FUNC is absent")
    args = ap.parse_args()

    if not os.path.isfile(args.target):
        print(f"[patch_userns] ERROR: file not found: {args.target}", file=sys.stderr)
        return 1

    with open(args.target, "rb") as f:
        data = bytearray(f.read())

    res = analyze(data)
    if "error" in res:
        if res.get("missing") and args.allow_missing:
            print(f"[patch_userns] SKIP: {res['error']}")
            return 0
        print(f"[patch_userns] ERROR: {res['error']}", file=sys.stderr)
        return 1

    raw_sites = res["raw"]
    pat_sites = res["patched"]

    if args.verify:
        if len(raw_sites) == 0 and len(pat_sites) == 1:
            print(f"[patch_userns] VERIFIED: {TARGET_FUNC} @{hex(pat_sites[0][0])}")
            return 0
        print(
            f"[patch_userns] VERIFY FAILED: raw={len(raw_sites)} patched={len(pat_sites)}",
            file=sys.stderr,
        )
        return 1

    total = len(raw_sites) + len(pat_sites)
    if total != 1:
        print(
            f"[patch_userns] ERROR: expected 1 site in {TARGET_FUNC}, got raw={len(raw_sites)} patched={len(pat_sites)}",
            file=sys.stderr,
        )
        return 1

    if len(pat_sites) == 1:
        print(f"[patch_userns] already patched: {TARGET_FUNC} @{hex(pat_sites[0][0])}")
        return 0

    file_off, pat_bytes = raw_sites[0]
    data[file_off:file_off + 4] = pat_bytes
    tmp_path = args.target + ".userns.tmp"
    with open(tmp_path, "wb") as f:
        f.write(data)
    os.replace(tmp_path, args.target)
    print(f"[patch_userns] OK: patched {TARGET_FUNC} @{hex(file_off)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
