#!/usr/bin/env python3
"""vc343 产物硬核查：sha256 / 字节 / 条目 / 签名 / badging / zipalign / dex 正负断言 / native 指纹。

基线 = vc342 APK（同口径对照，dex 增量与整包减量都以它为基准）。
vc343 的整包减量来自删除 res/raw/audio_preview.mp3（约 2.28MB），属预期。
用法：python scripts/verify_vc343_artifact.py <apk 路径>
只读。退出码 0 = ALL PASS。
"""
from __future__ import annotations

import hashlib
import re
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SDK = Path("C:/Users/87878/AppData/Local/Android/Sdk/build-tools/36.0.0")
BASE = ROOT / "apks/DiPlay-1.7.6-vc342-cluster1-vc342.apk"

NATIVE_EXPECT = {
    "lib/armeabi-v7a/liblwip_ncm_relay.so": ("2d10c004157499a3", 113408),
    "lib/arm64-v8a/liblwip_ncm_relay.so": ("c2222041dcb890cb", 154176),
    "lib/armeabi-v7a/libusb_host_compat.so": ("f41f28c8ab7a0d9a", 5344),
    "lib/arm64-v8a/libusb_host_compat.so": ("c736bc1e596b8418", 7104),
    "lib/armeabi-v7a/libxcertplay_opus.so": ("49998a2b86cb8c82", 303964),
    "lib/arm64-v8a/libxcertplay_opus.so": ("1dc8432dff5a64e1", 373720),
}

DEX_POSITIVE = [
    # 既有回归锚点（vc340/vc341/vc342）
    "surface stage=",
    "session-active-but-ap-off",
    "decoderSrc=",
    "Wi-Fi P2P 5 GHz skipped: API<21 cannot report band support; 2.4 GHz first",
    "Wi-Fi P2P existingGroup=",
    "Wi-Fi P2P foreign group reset begin name=",
    "Wi-Fi P2P foreign group reset rejected code=",
    "Wi-Fi P2P foreign group reset failed: existing group still present",
    "Wi-Fi P2P foreign group reset done; continuing to create group",
    "Wi-Fi Direct reset rejected: ",
    # vc343 新增锚点（P2P-342-01）
    "Wi-Fi P2P bssid source=",
    "02:00:00:00:00:00",
    "00:00:00:00:00:00",
    # vc343 音频短音锚点（内置短音而非资源名；仅确认无 audio_preview 引用）
]
DEX_NEGATIVE = ["1.7.6-vc342", "audio_preview", "staSsid="]

results: list[tuple[bool, str, str]] = []


def check(ok: bool, name: str, detail: str = "") -> None:
    results.append((bool(ok), name, detail))


def main(apk_path: str) -> int:
    apk = Path(apk_path)
    if not apk.is_file():
        print(f"[artifact] APK 不存在: {apk}")
        return 2
    data = apk.read_bytes()
    check(data[:2] == b"PK", "zip 魔数")
    print(f"[artifact] file={apk}")
    print(f"[artifact] bytes={len(data):,}  sha256={hashlib.sha256(data).hexdigest()}")

    z = zipfile.ZipFile(apk)
    names = z.namelist()
    check(len(names) == 227, "条目数 == 227（vc342 228 - 音频资源 1）", f"{len(names)}")
    check(not any(n.lower().endswith(".mp3") for n in names), "无 mp3 条目（音频资源已删）")
    check(not any(i.filename.startswith("res/") and i.file_size == 2280429 for i in z.infolist()),
          "无 2,280,429B 音频资源残留")

    dex = z.read("classes.dex")
    base_zip = zipfile.ZipFile(BASE) if BASE.is_file() else None
    base_dex = base_zip.read("classes.dex") if base_zip else b""
    delta = len(dex) - len(base_dex)
    check(True, "classes.dex 尺寸",
          f"{len(dex):,} B（vc342 {len(base_dex):,} B，增量 {delta:+,} B）")
    check(-8192 <= delta < 20480, "dex 增量 -8KB~+20KB（短音精简 + 取址小改）",
          f"{delta:+,} B")
    pkg_delta = len(data) - BASE.stat().st_size
    check(-2_600_000 <= pkg_delta <= -2_000_000,
          "整包较 vc342 减 2.0~2.6MB（audio_preview.mp3 2.28MB 移除）",
          f"{pkg_delta:+,} B")

    for s in DEX_POSITIVE:
        check(s.encode("utf-8") in dex, f"dex 正: {s}")
    for s in DEX_NEGATIVE:
        check(s.encode("utf-8") not in dex, f"dex 负: {s} == 0")

    for entry, (fp, size) in NATIVE_EXPECT.items():
        try:
            blob = z.read(entry)
        except KeyError:
            check(False, f"native 缺条目 {entry}")
            continue
        got = hashlib.sha256(blob).hexdigest()[:16]
        check(got == fp and len(blob) == size, f"native {entry}", f"{got} {len(blob)}")

    apksigner = SDK / "apksigner.bat"
    if apksigner.is_file():
        out = subprocess.run(
            [str(apksigner), "verify", "--print-certs", str(apk)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        m = re.search(r"SHA-256 digest: ([0-9a-f]+)", out.stdout)
        digest = m.group(1) if m else "?"
        check(out.returncode == 0, "apksigner verify", f"exit={out.returncode}")
        check(digest.startswith("21703b44"), "debug key 21703b44…", digest[:16])
    else:
        check(False, "apksigner 缺失")

    aapt = SDK / "aapt2.exe"
    if not aapt.is_file():
        aapt = SDK / "aapt.exe"
    if aapt.is_file():
        out = subprocess.run(
            [str(aapt), "dump", "badging", str(apk)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        ).stdout
        ok_vc = "versionCode='343'" in out
        ok_vn = "versionName='1.7.6-vc343'" in out
        ok_min = ("minSdkVersion:'16'" in out) or ("sdkVersion:'16'" in out)
        ok_tgt = "targetSdkVersion:'34'" in out
        pkg = re.search(r"package: name='([^']+)'", out)
        check(ok_vc and ok_vn and ok_min and ok_tgt, "badging 343/1.7.6-vc343/16/34",
              f"vc={ok_vc} vn={ok_vn} min={ok_min} tgt={ok_tgt}")
        print(f"[artifact] package={pkg.group(1) if pkg else '?'}")
    else:
        check(False, "aapt2/aapt 缺失")

    za = SDK / "zipalign.exe"
    if za.is_file():
        r = subprocess.run([str(za), "-c", "-v", "4", str(apk)],
                           capture_output=True, text=True, encoding="utf-8", errors="replace")
        check(r.returncode == 0, "zipalign -c 4", f"exit={r.returncode}")
    else:
        check(False, "zipalign 缺失")

    fails = [r for r in results if not r[0]]
    print(f"\n{'结果':<6}{'项':<46}明细")
    for ok, name, detail in results:
        print(f"{'PASS' if ok else 'FAIL':<6}{name:<46}{detail}")
    print(f"\n合计 {len(results)} 项，FAIL {len(fails)}")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else
                  "apks/DiPlay-1.7.6-vc343-cluster1-vc343.apk"))
