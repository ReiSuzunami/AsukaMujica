#!/usr/bin/env python3
"""Split a signed universal Android APK into per-ABI signed, aligned release APKs.

Preserves Android 15/16 16 KB page-size alignment (`zipalign -P 16 4`) for
uncompressed native libraries (`extractNativeLibs=false`), or DEFLATE-compresses
`.so` entries when `--compress-native` is passed (verified against manifest
`android:extractNativeLibs=true`).
"""

from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

FIXED_ZIP_TIME = (2026, 1, 1, 0, 0, 0)


def manifest_extract_native_libs(aapt2: str, apk_path: Path) -> bool | None:
    out = subprocess.check_output(
        [aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", str(apk_path)],
        text=True,
    )
    for line in out.splitlines():
        if "extractNativeLibs" in line:
            if "=true" in line or "=0xffffffff" in line or "=-1" in line:
                return True
            if "=false" in line or "=0x0" in line or "=0" in line:
                return False
    return None


def repack_apk(
    src_apk: Path,
    dst_apk: Path,
    keep_abis: set[str] | None,
    compress_native: bool,
) -> None:
    packaged_abis: set[str] = set()
    with zipfile.ZipFile(src_apk, "r") as zin, zipfile.ZipFile(dst_apk, "w") as zout:
        for info in zin.infolist():
            name = info.filename
            if name.startswith("META-INF/"):
                continue
            if name.startswith("lib/"):
                parts = name.split("/")
                if len(parts) < 3:
                    continue
                if keep_abis is not None and parts[1] not in keep_abis:
                    continue
                packaged_abis.add(parts[1])
            data = zin.read(name)
            if name.startswith("lib/") and name.endswith(".so"):
                ctype = zipfile.ZIP_DEFLATED if compress_native else zipfile.ZIP_STORED
            elif name == "resources.arsc":
                ctype = zipfile.ZIP_STORED
            else:
                ctype = info.compress_type
            zi = zipfile.ZipInfo(name, date_time=FIXED_ZIP_TIME)
            zi.compress_type = ctype
            level = 9 if ctype == zipfile.ZIP_DEFLATED else None
            zout.writestr(zi, data, compress_type=ctype, compresslevel=level)
    if keep_abis is not None and packaged_abis != keep_abis:
        raise RuntimeError(f"ABI mismatch for {dst_apk.name}: expected {sorted(keep_abis)}, got {sorted(packaged_abis)}")


def align_and_sign(
    raw_apk: Path,
    final_apk: Path,
    build_tools: Path,
    keystore: str,
    key_alias: str,
    compress_native: bool,
) -> None:
    zipalign = str(build_tools / "zipalign")
    apksigner = str(build_tools / "apksigner")
    aligned = raw_apk.with_suffix(".aligned.apk")

    align_cmd = [zipalign, "-f"]
    if not compress_native:
        align_cmd += ["-P", "16"]
    align_cmd += ["4", str(raw_apk), str(aligned)]
    subprocess.check_call(align_cmd)

    sign_cmd = [
        apksigner,
        "sign",
        "--ks",
        keystore,
        "--ks-key-alias",
        key_alias,
        "--ks-pass",
        "env:ASUKA_KEYSTORE_PASSWORD",
        "--key-pass",
        "env:ASUKA_KEY_PASSWORD",
        "--v1-signing-enabled",
        "true",
        "--v2-signing-enabled",
        "true",
        "--v3-signing-enabled",
        "true",
        "--v4-signing-enabled",
        "false",
        "--out",
        str(final_apk),
        str(aligned),
    ]
    subprocess.check_call(sign_cmd)

    verify_align = [zipalign, "-c"]
    if not compress_native:
        verify_align += ["-P", "16"]
    verify_align += ["4", str(final_apk)]
    subprocess.check_call(verify_align)
    subprocess.check_call([apksigner, "verify", "--print-certs", str(final_apk)])


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, type=Path, help="Input universal APK")
    parser.add_argument("--out-dir", required=True, type=Path, help="Output directory for release APKs")
    parser.add_argument("--version", required=True, help="Release version without leading v (e.g. 0.1.3)")
    parser.add_argument("--prefix", default="AsukaMujica", help="APK filename prefix")
    parser.add_argument("--abis", default="arm64-v8a,armeabi-v7a", help="Comma-separated split ABIs")
    parser.add_argument("--build-tools", required=True, type=Path, help="Android SDK build-tools dir")
    parser.add_argument("--keystore", required=True, help="Path to signing keystore")
    parser.add_argument("--key-alias", required=True, help="Signing key alias")
    parser.add_argument("--compress-native", action="store_true", help="DEFLATE-compress .so files")
    args = parser.parse_args()

    if not os.environ.get("ASUKA_KEYSTORE_PASSWORD"):
        print("error: ASUKA_KEYSTORE_PASSWORD must be set in environment", file=sys.stderr)
        return 1
    if not os.environ.get("ASUKA_KEY_PASSWORD"):
        os.environ["ASUKA_KEY_PASSWORD"] = os.environ["ASUKA_KEYSTORE_PASSWORD"]

    aapt2 = str(args.build_tools / "aapt2")
    extract_flag = manifest_extract_native_libs(aapt2, args.input)
    if args.compress_native and extract_flag is not True:
        print(
            f"error: --compress-native requires android:extractNativeLibs=true in manifest (got {extract_flag})",
            file=sys.stderr,
        )
        return 1

    args.out_dir.mkdir(parents=True, exist_ok=True)
    split_abis = [a.strip() for a in args.abis.split(",") if a.strip()]
    outputs: list[Path] = []

    with tempfile.TemporaryDirectory(prefix="asuka-split-") as tmp:
        tmp_dir = Path(tmp)
        # Universal APK
        uni_final = args.out_dir / f"{args.prefix}-v{args.version}-universal.apk"
        if args.compress_native:
            uni_raw = tmp_dir / "universal.raw.apk"
            repack_apk(args.input, uni_raw, keep_abis=None, compress_native=True)
            align_and_sign(uni_raw, uni_final, args.build_tools, args.keystore, args.key_alias, True)
        else:
            shutil.copy2(args.input, uni_final)
            subprocess.check_call([str(args.build_tools / "zipalign"), "-c", "-P", "16", "4", str(uni_final)])
            subprocess.check_call([str(args.build_tools / "apksigner"), "verify", "--print-certs", str(uni_final)])
        outputs.append(uni_final)

        # Per-ABI APKs
        for abi in split_abis:
            abi_raw = tmp_dir / f"{abi}.raw.apk"
            abi_final = args.out_dir / f"{args.prefix}-v{args.version}-{abi}.apk"
            repack_apk(args.input, abi_raw, keep_abis={abi}, compress_native=args.compress_native)
            align_and_sign(abi_raw, abi_final, args.build_tools, args.keystore, args.key_alias, args.compress_native)
            outputs.append(abi_final)

    sums_path = args.out_dir / "SHA256SUMS.txt"
    lines = [f"{sha256_file(p)}  {p.name}\n" for p in outputs]
    sums_path.write_text("".join(lines), encoding="utf-8")
    for p in outputs:
        print(f"built {p.name}: {p.stat().st_size:,} bytes ({p.stat().st_size / 1048576:.2f} MiB)")
    print(sums_path.read_text(encoding="utf-8"), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
