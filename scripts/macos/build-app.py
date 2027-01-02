#!/usr/bin/env python3
"""Assembles standalone macOS .app bundles for TNTmux (release) or TNTmux Dev (dev).

Produces side-by-side bundles with distinct bundle identifiers, icons, and Info.plist metadata:
  - --dev (default): TNTmux Dev.app (com.tntmux.dev, emerald icon, ad-hoc signed)
  - --release:       TNTmux.app (com.tntmux, indigo icon)
"""

import argparse
import os
from pathlib import Path
import plistlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib

ROOT = Path(__file__).resolve().parents[2]
BRAND_ICON = ROOT / "docs/brand/tntmux-icon-512.png"
NOTICES_FILE = ROOT / "THIRD_PARTY_NOTICES"
LICENSE_FILE = ROOT / "LICENSE"
VERSION_PROPS = ROOT / "version.properties"

PNG_SIG = b"\x89PNG\r\n\x1a\n"
ICON_SIZES = (16, 32, 128, 256, 512)


def run(command, cwd=ROOT, capture=False):
    print("+", " ".join(str(part) for part in command), flush=True)
    proc = subprocess.run(
        [str(part) for part in command],
        cwd=cwd,
        check=False,
        text=True,
        capture_output=capture,
    )
    if proc.returncode != 0:
        if capture:
            if proc.stdout:
                sys.stderr.write(proc.stdout)
            if proc.stderr:
                sys.stderr.write(proc.stderr)
        raise SystemExit(proc.returncode)
    return proc.stdout if capture else ""


def read_version_properties():
    props = {}
    for line in VERSION_PROPS.read_text("utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        key, val = stripped.split("=", 1)
        props[key.strip()] = val.strip()
    return props


def resolve_versions(release: bool):
    props = read_version_properties()
    if not release:
        return (
            props.get("developmentVersionName", "0.0.1"),
            props.get("developmentVersionCode", "1"),
        )
    short_version = props.get("versionName", "")
    if not re.fullmatch(r"\d+\.\d+\.\d+", short_version):
        raise SystemExit(
            f"build-app.py: invalid or missing versionName in {VERSION_PROPS}:"
            f" {short_version!r}"
        )
    proc = subprocess.run(
        ["git", "rev-list", "--count", "HEAD"],
        cwd=ROOT,
        text=True,
        capture_output=True,
        check=False,
    )
    count_text = proc.stdout.strip()
    if proc.returncode != 0 or not count_text.isdigit() or int(count_text) <= 0:
        raise SystemExit(
            "build-app.py: git rev-list --count HEAD failed:"
            f" {proc.stderr.strip() or count_text!r}"
        )
    return short_version, str(int(count_text) + 1000)


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def _png_chunk(tag: bytes, payload: bytes) -> bytes:
    crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
    return (
        struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)
    )


def tint_png_emerald(src_path: Path, dst_path: Path) -> None:
    """Recolors TNTmux's indigo 8-bit RGBA PNG into the emerald development palette."""
    raw = src_path.read_bytes()
    if raw[:8] != PNG_SIG:
        raise ValueError(f"{src_path} is not a PNG file")

    pos = 8
    width = height = 0
    saw_ihdr = False
    idat_chunks = []
    while pos + 8 <= len(raw):
        length, tag = struct.unpack(">I4s", raw[pos : pos + 8])
        if pos + 12 + length > len(raw):
            raise ValueError(f"{src_path} has truncated PNG chunk {tag!r}")
        payload = raw[pos + 8 : pos + 8 + length]
        stored_crc = struct.unpack(
            ">I", raw[pos + 8 + length : pos + 12 + length]
        )[0]
        computed_crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
        if stored_crc != computed_crc:
            raise ValueError(f"{src_path} has invalid CRC for chunk {tag!r}")
        pos += 12 + length
        if tag == b"IHDR":
            if len(payload) != 13:
                raise ValueError(
                    f"{src_path} has malformed IHDR chunk length {len(payload)}"
                )
            width, height, bit_depth, color_type, comp, flt, inter = (
                struct.unpack(">IIBBBBB", payload)
            )
            if width <= 0 or height <= 0:
                raise ValueError(
                    f"{src_path} has invalid PNG dimensions {width}x{height}"
                )
            if (bit_depth, color_type, comp, flt, inter) != (8, 6, 0, 0, 0):
                raise ValueError(
                    "tint_png_emerald expects 8-bit non-interlaced RGBA PNG"
                )
            saw_ihdr = True
        elif tag == b"IDAT":
            idat_chunks.append(payload)
        elif tag == b"IEND":
            break

    if not saw_ihdr:
        raise ValueError(f"{src_path} is missing IHDR chunk")
    if not idat_chunks:
        raise ValueError(f"{src_path} is missing IDAT image data")

    decompressed = zlib.decompress(b"".join(idat_chunks))
    stride = width * 4
    expected_bytes = height * (1 + stride)
    if len(decompressed) != expected_bytes:
        raise ValueError(
            f"{src_path} decompressed size {len(decompressed)} !="
            f" expected {expected_bytes}"
        )
    rows = []
    prev = bytearray(stride)
    offset = 0
    for _ in range(height):
        flt_type = decompressed[offset]
        offset += 1
        row = bytearray(decompressed[offset : offset + stride])
        offset += stride
        if flt_type == 1:
            for i in range(4, stride):
                row[i] = (row[i] + row[i - 4]) & 0xFF
        elif flt_type == 2:
            for i in range(stride):
                row[i] = (row[i] + prev[i]) & 0xFF
        elif flt_type == 3:
            for i in range(stride):
                left = row[i - 4] if i >= 4 else 0
                row[i] = (row[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif flt_type == 4:
            for i in range(stride):
                left = row[i - 4] if i >= 4 else 0
                up = prev[i]
                up_left = prev[i - 4] if i >= 4 else 0
                row[i] = (row[i] + _paeth(left, up, up_left)) & 0xFF
        elif flt_type != 0:
            raise ValueError(f"unsupported PNG filter type {flt_type}")
        prev = row
        rows.append(row)

    # Shift indigo/violet hues toward the emerald dev gradient (#1B5E3A -> #0B2918)
    # while keeping neutral light foreground strokes crisp.
    out_raw = bytearray()
    for row in rows:
        out_raw.append(0)
        for i in range(0, stride, 4):
            r, g, b, a = row[i], row[i + 1], row[i + 2], row[i + 3]
            if a == 0:
                out_raw.extend((0, 0, 0, 0))
                continue
            hi = max(r, g, b)
            lo = min(r, g, b)
            if hi < 72 and b >= g:
                # Map dark indigo background to emerald (#0B2918..#1B5E3A).
                t = hi / 72.0
                nr = int(11 + t * (27 - 11))
                ng = int(41 + t * (94 - 41))
                nb = int(24 + t * (58 - 24))
                out_raw.extend((nr, ng, nb, a))
            elif (hi - lo) >= 18 and b > g and r >= g:
                # Shift saturated indigo/violet accents into emerald-teal.
                nr = int(g * 0.85)
                ng = min(255, int(b * 1.12))
                nb = min(255, int(r * 0.92))
                out_raw.extend((nr, ng, nb, a))
            else:
                out_raw.extend((r, g, b, a))

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    idat = zlib.compress(bytes(out_raw), level=6)
    dst_path.write_bytes(
        PNG_SIG
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", idat)
        + _png_chunk(b"IEND", b"")
    )


def build_icns(source_png: Path, out_icns: Path) -> None:
    """Generates a macOS AppIcon.icns from a 512x512 RGBA PNG using sips and iconutil."""
    with tempfile.TemporaryDirectory(prefix="tntmux-icon-") as tmp:
        iconset = Path(tmp) / "AppIcon.iconset"
        iconset.mkdir()
        for size in ICON_SIZES:
            one_x = iconset / f"icon_{size}x{size}.png"
            run(
                [
                    "sips",
                    "-z",
                    str(size),
                    str(size),
                    source_png,
                    "--out",
                    one_x,
                ],
                capture=True,
            )
            two_x_size = size * 2
            if two_x_size <= 512:
                two_x = iconset / f"icon_{size}x{size}@2x.png"
                run(
                    [
                        "sips",
                        "-z",
                        str(two_x_size),
                        str(two_x_size),
                        source_png,
                        "--out",
                        two_x,
                    ],
                    capture=True,
                )
        run(["iconutil", "-c", "icns", iconset, "-o", out_icns])


def build_info_plist(
    *,
    release: bool,
    short_version: str,
    build_number: str,
    sentry_dsn: str,
) -> dict:
    bundle_id = "com.tntmux" if release else "com.tntmux.dev"
    display_name = "TNTmux" if release else "TNTmux Dev"
    plist = {
        "CFBundleDevelopmentRegion": "en",
        "CFBundleDisplayName": display_name,
        "CFBundleExecutable": "TNTmux",
        "CFBundleIconFile": "AppIcon",
        "CFBundleIdentifier": bundle_id,
        "CFBundleInfoDictionaryVersion": "6.0",
        "CFBundleName": display_name,
        "CFBundlePackageType": "APPL",
        "CFBundleShortVersionString": short_version,
        "CFBundleVersion": build_number,
        "LSApplicationCategoryType": "public.app-category.developer-tools",
        "LSMinimumSystemVersion": "15.0",
        "NSHighResolutionCapable": True,
        "NSPrincipalClass": "NSApplication",
        "NSSupportsAutomaticGraphicsSwitching": True,
        "TntmuxAlphaBuild": True,
    }
    if sentry_dsn:
        plist["TntmuxSentryDSN"] = sentry_dsn
    return plist


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--dev",
        action="store_true",
        help="Build TNTmux Dev.app (com.tntmux.dev, emerald icon, default).",
    )
    mode.add_argument(
        "--release",
        action="store_true",
        help="Build TNTmux.app (com.tntmux, indigo icon, release optimization).",
    )
    parser.add_argument(
        "--skip-rust",
        action="store_true",
        help="Reuse existing macos/Generated bindings instead of running gen-bindings.sh.",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=ROOT / "target/macos",
        help="Directory where the .app bundle is written (default: target/macos).",
    )
    parser.add_argument(
        "--sign",
        default="-",
        help="codesign identity (default '-' for ad-hoc signing, or 'none' to skip signing).",
    )
    parser.add_argument(
        "--sentry-dsn",
        default=os.environ.get("TNTMUX_SENTRY_DSN", ""),
        help="Optional Sentry DSN injected into Info.plist (default: TNTMUX_SENTRY_DSN).",
    )
    return parser.parse_args()


def main():
    if sys.platform != "darwin":
        print(
            "build-app.py: macOS .app packaging requires macOS", file=sys.stderr
        )
        raise SystemExit(1)

    args = parse_args()
    release = bool(args.release)
    swift_config = "release" if release else "debug"

    if not args.skip_rust:
        gen_cmd = ["bash", "scripts/macos/gen-bindings.sh"]
        if release:
            gen_cmd.append("--release")
        run(gen_cmd)
    else:
        generated_lib = ROOT / "macos/Generated/lib/libtntmux_ffi.a"
        if not generated_lib.is_file():
            raise SystemExit(
                f"build-app.py: --skip-rust requires {generated_lib};"
                " run scripts/macos/gen-bindings.sh first"
            )

    build_swift_cmd = [
        "swift",
        "build",
        "--package-path",
        "macos",
        "-c",
        swift_config,
        "--product",
        "TNTmux",
    ]
    if release:
        # Preserve DWARF line tables so dsymutil produces complete Swift + Rust .dSYM bundles.
        build_swift_cmd.extend(["-Xswiftc", "-g"])
    run(build_swift_cmd)
    bin_dir = Path(
        run(
            [
                "swift",
                "build",
                "--package-path",
                "macos",
                "-c",
                swift_config,
                "--show-bin-path",
            ],
            capture=True,
        ).strip()
    )
    binary = bin_dir / "TNTmux"
    if not binary.is_file():
        print(
            f"build-app.py: missing built executable {binary}", file=sys.stderr
        )
        raise SystemExit(1)

    app_name = "TNTmux.app" if release else "TNTmux Dev.app"
    out_dir = args.output_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    app_bundle = out_dir / app_name
    if app_bundle.exists():
        shutil.rmtree(app_bundle)

    macos_dir = app_bundle / "Contents/MacOS"
    resources_dir = app_bundle / "Contents/Resources"
    macos_dir.mkdir(parents=True)
    resources_dir.mkdir(parents=True)

    dst_binary = macos_dir / "TNTmux"
    shutil.copy2(binary, dst_binary)
    dst_binary.chmod(0o755)

    short_version, build_number = resolve_versions(release)
    plist = build_info_plist(
        release=release,
        short_version=short_version,
        build_number=build_number,
        sentry_dsn=args.sentry_dsn.strip(),
    )
    with open(app_bundle / "Contents/Info.plist", "wb") as handle:
        plistlib.dump(plist, handle, sort_keys=True)

    with tempfile.TemporaryDirectory(prefix="tntmux-brand-") as tmp:
        if release:
            icon_png = BRAND_ICON
        else:
            icon_png = Path(tmp) / "tntmux-dev-icon-512.png"
            tint_png_emerald(BRAND_ICON, icon_png)
        build_icns(icon_png, resources_dir / "AppIcon.icns")

    shutil.copy2(NOTICES_FILE, resources_dir / "THIRD_PARTY_NOTICES.txt")
    shutil.copy2(LICENSE_FILE, resources_dir / "LICENSE.txt")

    if args.sign != "none":
        sign_cmd = ["codesign", "--force", "--sign", args.sign]
        if args.sign != "-":
            sign_cmd.extend(["--options", "runtime", "--timestamp"])
        sign_cmd.append(app_bundle)
        run(sign_cmd)
        run(["codesign", "--verify", "--strict", app_bundle])

    print(
        f"build-app.py: packaged {app_bundle} ({plist['CFBundleIdentifier']})"
    )


if __name__ == "__main__":
    main()
