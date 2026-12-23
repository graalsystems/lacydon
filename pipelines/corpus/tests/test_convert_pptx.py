# SPDX-License-Identifier: Apache-2.0
"""Presentations that python-pptx cannot read: the text is recovered from the XML."""

from __future__ import annotations

import io
import zipfile

import pytest
from lxml import etree
from pptx import Presentation
from pptx.util import Inches

from graal_corpus.convert import _pptx_plain, default_convert

# A `p:sp` shape with neither geometry nor `txBox`: python-pptx raises "Shape instance of unrecognized
# shape type" when typing it, and MarkItDown loses the whole presentation.
UNTYPED_SHAPE = (
    '<p:sp xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" '
    'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">'
    '<p:nvSpPr><p:cNvPr id="99" name="Forme"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/>'
    "<p:txBody><a:bodyPr/><a:p><a:r><a:t>Texte de la forme </a:t></a:r>"
    "<a:r><a:t>sans géométrie</a:t></a:r></a:p></p:txBody></p:sp>"
)


def _deck(*, untyped: bool, notes: str = "") -> bytes:
    prs = Presentation()
    for title in ("Première diapositive", "Seconde diapositive"):
        slide = prs.slides.add_slide(prs.slide_layouts[6])
        box = slide.shapes.add_textbox(Inches(1), Inches(1), Inches(4), Inches(1))
        box.text_frame.text = title
    if untyped:
        prs.slides[1].shapes._spTree.append(etree.fromstring(UNTYPED_SHAPE))
    if notes:
        prs.slides[0].notes_slide.notes_text_frame.text = notes
    buf = io.BytesIO()
    prs.save(buf)
    return buf.getvalue()


def test_an_untyped_shape_no_longer_loses_the_whole_presentation() -> None:
    text = default_convert(_deck(untyped=True), "pptx")

    assert "Première diapositive" in text
    assert "Texte de la forme sans géométrie" in text
    assert text.index("<!-- Slide number: 1 -->") < text.index("Première diapositive")
    assert text.index("<!-- Slide number: 2 -->") < text.index("Seconde diapositive")


def test_markitdown_still_converts_presentations_it_can_read() -> None:
    assert "Seconde diapositive" in default_convert(_deck(untyped=False), "pptx")


def test_plain_reading_keeps_presentation_order_and_notes() -> None:
    text = _pptx_plain(_deck(untyped=True, notes="Note de l'orateur"))

    assert text.index("Première diapositive") < text.index("Note de l'orateur")
    assert text.index("Note de l'orateur") < text.index("Seconde diapositive")
    assert "### Notes:" in text


def test_an_unreadable_file_keeps_the_original_error() -> None:
    with pytest.raises(zipfile.BadZipFile):
        default_convert(b"this is not a pptx", "pptx")


def test_a_failing_presentation_without_any_text_keeps_the_original_error(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from graal_corpus import convert

    def boom(data: bytes, extension: str) -> str:
        raise NotImplementedError("Shape instance of unrecognized shape type")

    monkeypatch.setattr(convert, "_markitdown", boom)
    prs = Presentation()
    prs.slides.add_slide(prs.slide_layouts[6])
    buf = io.BytesIO()
    prs.save(buf)

    with pytest.raises(NotImplementedError, match="unrecognized shape type"):
        default_convert(buf.getvalue(), "pptx")
