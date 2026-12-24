# SPDX-License-Identifier: Apache-2.0
"""Real OCR: a page written by Pillow, read by the image's tesseract with the pipeline's call (fra+eng)."""

import subprocess
import tempfile

from PIL import Image, ImageDraw, ImageFont

# Without accents: Pillow's embedded font (Aileron) does not draw them, and the image carries no other.
TEXT = "Internal transfer request"

with tempfile.TemporaryDirectory() as tmp:
    for suffix in ("png", "tiff"):
        path = f"{tmp}/page.{suffix}"
        page = Image.new("RGB", (1400, 200), "white")
        ImageDraw.Draw(page).text(
            (40, 60), TEXT, fill="black", font=ImageFont.load_default(size=64)
        )
        page.save(path, dpi=(300, 300))
        done = subprocess.run(
            ["tesseract", path, "stdout", "-l", "fra+eng"],
            capture_output=True,
            timeout=60,
            check=True,
        )
        read = " ".join(done.stdout.decode("utf-8").split())
        assert read == TEXT, f"{suffix}: read {read!r}, expected {TEXT!r}"
print("ocr ok")
