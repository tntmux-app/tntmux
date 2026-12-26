"""The brand files and the app's icon resources are scripts/brand/generate.py's output: a hand edit to one
of them, or a script change without regenerating, fails here (the PNGs by the hash of the SVG each was
rendered from). The Android vectors use no clip paths,
which Android 8 to 12 draw without anti-aliasing, and the store PNGs keep the formats the stores ask for. The
launcher icon's outer corners share one circle around the icon's center."""

import importlib.util
import math
from pathlib import Path
import re
import struct
import unittest

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "brand_generate", ROOT / "scripts/brand/generate.py"
)
GENERATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GENERATE)


class BrandFilesTest(unittest.TestCase):
    def test_generated_files_match_the_script(self):
        for path, text in {
            **GENERATE.android_files(),
            **GENERATE.brand_files(),
        }.items():
            with self.subTest(path=str(path.relative_to(ROOT))):
                self.assertEqual(
                    text,
                    path.read_text(),
                    "run scripts/brand/generate.py and commit its output",
                )

    def test_android_vectors_have_no_clip_paths(self):
        for path, text in GENERATE.android_files().items():
            with self.subTest(path=str(path.relative_to(ROOT))):
                self.assertNotIn("<clip-path", text)

    def test_outer_corners_share_one_circle_around_the_centre(self):
        # every tile corner's arc, placed as the launcher draws it (and the themed layer), reaches at most REACH
        # from the center of the 108 dp canvas, and the four outer corners reach exactly that far
        for name, placed, reach in (
            ("launcher", GENERATE.LAUNCHER, GENERATE.REACH),
            ("themed", GENERATE.THEMED, GENERATE.THEMED_REACH),
        ):
            k, r, ox, oy = placed["k"], placed["r"], placed["ox"], placed["oy"]
            reaches = []
            for x0, y0, x1, y1 in GENERATE.TILES:
                for cx, cy in (
                    (x0 + r, y0 + r),
                    (x1 - r, y0 + r),
                    (x1 - r, y1 - r),
                    (x0 + r, y1 - r),
                ):
                    reaches.append(
                        math.hypot(cx * k + ox - 54, cy * k + oy - 54) + r * k
                    )
            with self.subTest(layer=name):
                self.assertLessEqual(max(reaches), reach + 0.01)
                self.assertEqual(
                    4,
                    sum(abs(d - reach) < 0.01 for d in reaches),
                    sorted(reaches),
                )

    def test_the_drawn_layers_use_that_circle(self):
        # the files as drawn: no point of the launcher's foreground or monochrome layer lies past its reach, and
        # the back tiles' corners, which are drawn as polygons along their arcs, come within 0.02 dp of it
        for name, reach in (
            ("ic_launcher_foreground.xml", GENERATE.REACH),
            ("ic_launcher_monochrome.xml", GENERATE.THEMED_REACH),
        ):
            points = []
            for d in re.findall(
                r'pathData="([^"]*)"',
                (GENERATE.RES / "drawable" / name).read_text(),
            ):
                d = re.sub(
                    r"A-?[\d.]+,-?[\d.]+ ", "A", d
                )  # an arc's radii are not a point
                points += [
                    (float(x), float(y))
                    for x, y in re.findall(r"(-?[\d.]+),(-?[\d.]+)", d)
                ]
            farthest = max(math.hypot(x - 54, y - 54) for x, y in points)
            with self.subTest(layer=name):
                self.assertLessEqual(farthest, reach + 0.01)
                self.assertGreaterEqual(farthest, reach - 0.02)

    def test_pngs_were_rendered_from_the_current_svgs(self):
        # each PNG records the SHA-256 of the SVG it was rendered from; a script change that alters one
        # needs `scripts/brand/generate.py --png`
        for name, (make, *_size) in GENERATE.PNGS.items():
            with self.subTest(name=name):
                stored = GENERATE.png_text(
                    (GENERATE.BRAND / name).read_bytes()
                ).get(GENERATE.SOURCE_KEY)
                self.assertEqual(
                    GENERATE.source_hash(make()),
                    stored,
                    "run scripts/brand/generate.py --png",
                )

    def test_store_pngs_keep_their_formats(self):
        # name: width, height, color type (6 = RGBA, for Play's 32-bit icon; 2 = RGB, for its 24-bit feature graphic)
        for name, (w, h, ctype) in {
            "tntmux-icon-512.png": (512, 512, 6),
            "tntmux-feature-graphic.png": (1024, 500, 2),
            "tntmux-social-preview.png": (1280, 640, 2),
        }.items():
            with self.subTest(name=name):
                head = (GENERATE.BRAND / name).read_bytes()[:29]
                self.assertEqual(b"IHDR", head[12:16])
                self.assertEqual(
                    (w, h, 8, ctype), struct.unpack(">IIBB", head[16:26])
                )


if __name__ == "__main__":
    unittest.main()
