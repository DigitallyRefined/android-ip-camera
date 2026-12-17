#!/usr/bin/env python3
"""Generate the README screenshot collage from the Fastlane phone screenshots.

The generated image reproduces the layout of the existing ``screenshot.webp``:

* ``1.png`` is the left phone preview, scaled to 519x1039.
* ``2.png`` is the middle phone settings screen, scaled to 487x1083 and
  positioned 15 px above the canvas, with its right edge tucked underneath the
  desktop capture.
* ``3.png`` is the desktop browser capture, placed at its native 1074x1039.

Requires Pillow:

    python3 -m pip install Pillow

Usage:

    python3 scripts/generate_screenshot.py [--output PATH]
"""

from __future__ import annotations

import argparse
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
SOURCE_DIR = ROOT / "fastlane/metadata/android/en-US/images/phoneScreenshots"
DEFAULT_OUTPUT = ROOT / "screenshot.webp"

CANVAS_SIZE = (2075, 1039)
WEBP_QUALITY = 89
WEBP_METHOD = 6

# (source file, top-left position on canvas, scaled size; None keeps native size)
LAYOUT = (
    ("1.png", (0, 0), (519, 1039)),
    ("2.png", (519, -15), (487, 1083)),
    ("3.png", (1001, 0), None),
)

RESAMPLE = Image.Resampling.BILINEAR


def paste_clipped(canvas: Image.Image, image: Image.Image, position: tuple[int, int]) -> None:
    """Paste an image onto the canvas, clipping anything outside the canvas."""
    x, y = position
    left = max(0, -x)
    top = max(0, -y)
    right = min(image.width, canvas.width - x)
    bottom = min(image.height, canvas.height - y)
    if right <= left or bottom <= top:
        return
    canvas.paste(
        image.crop((left, top, right, bottom)),
        (max(0, x), max(0, y)),
    )


def build_screenshot(source_dir: Path) -> Image.Image:
    canvas = Image.new("RGB", CANVAS_SIZE, (0, 0, 0))

    for filename, position, target_size in LAYOUT:
        path = source_dir / filename
        with Image.open(path) as source:
            panel = source.convert("RGB")
        if target_size is not None:
            panel = panel.resize(target_size, RESAMPLE)
        paste_clipped(canvas, panel, position)

    return canvas


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--output",
        type=Path,
        default=DEFAULT_OUTPUT,
        help=f"output path (default: {DEFAULT_OUTPUT.relative_to(ROOT)})",
    )
    args = parser.parse_args()

    image = build_screenshot(SOURCE_DIR)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    image.save(
        args.output,
        format="WEBP",
        quality=WEBP_QUALITY,
        method=WEBP_METHOD,
    )
    print(f"wrote {args.output} ({image.width}x{image.height})")


if __name__ == "__main__":
    main()
