# SPDX-License-Identifier: Apache-2.0
"""OCR réel : une page écrite par Pillow, lue par le tesseract de l'image avec l'appel du pipeline (fra+eng)."""

import subprocess
import tempfile

from PIL import Image, ImageDraw, ImageFont

# Sans accent : la police embarquée de Pillow (Aileron) ne les dessine pas, et l'image n'en porte pas d'autre.
TEXT = "Demande de mutation interne"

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
        assert read == TEXT, f"{suffix} : lu {read!r}, attendu {TEXT!r}"
print("ocr ok")
