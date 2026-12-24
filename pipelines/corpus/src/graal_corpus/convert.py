# SPDX-License-Identifier: Apache-2.0
"""Conversion of the bytes of a document to Markdown, isolated from the rest of the run.

A pathological document (a looping PDF, a booby-trapped archive, a crashing library) must neither freeze nor
bring down the step: each conversion runs in a **child process** (`fork`) with a timeout; when it is
exceeded the child is killed (`kill`), an abnormal exit (signal, memory) is reported as a
countable rejection. The parent only reads the returned text.

OCR: only if a `tesseract` binary is present (`shutil.which`). Otherwise a PDF without text or an
image is rejected with the reason `needs_ocr`.
"""

from __future__ import annotations

import io
import multiprocessing as mp
import os
import posixpath
import shutil
import subprocess
import tempfile
import time
from collections.abc import Callable, Iterable, Iterator
from dataclasses import dataclass
from multiprocessing.connection import Connection, wait
from typing import Any, cast

TEXT_EXT = {"md", "markdown", "txt", "csv", "rst", "log", "json", "yaml", "yml"}
HTML_EXT = {"html", "htm"}
OFFICE_EXT = {"docx", "pptx", "xlsx"}
IMAGE_EXT = {"png", "jpg", "jpeg", "tif", "tiff", "bmp", "gif"}
MIME_KIND = {
    "text/html": "html",
    "application/xhtml+xml": "html",
    "text/markdown": "text",
    "text/plain": "text",
    "text/csv": "text",
    "application/pdf": "pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": "docx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": "pptx",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xlsx",
}


class NeedsOcr(Exception):
    """The document has no text and no OCR is available."""


class Unsupported(Exception):
    """Unsupported format."""


def detect_kind(mime: str, name: str) -> str | None:
    ext = posixpath.splitext(name or "")[1].lstrip(".").lower()
    if ext in HTML_EXT:
        return "html"
    if ext in TEXT_EXT:
        return "text"
    if ext in OFFICE_EXT:
        return ext
    if ext == "pdf":
        return "pdf"
    if ext in IMAGE_EXT:
        return "image"
    base = (mime or "").split(";")[0].strip().lower()
    if base in MIME_KIND:
        return MIME_KIND[base]
    if base.startswith("image/"):
        return "image"
    if base.startswith("text/"):
        return "text"
    return None


def have_tesseract() -> bool:
    return shutil.which("tesseract") is not None


@dataclass(frozen=True)
class ConvertOptions:
    ocr_languages: str = "fra+eng"
    ocr_max_pages: int = 30
    ocr_timeout: float = 120.0


_MIMES = {
    "html": "text/html",
    "docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "pdf": "application/pdf",
}


def preload() -> None:
    """Imports MarkItDown BEFORE the `fork`s: the children inherit the modules instead of rereading them.

    The compute libraries are limited to one thread: fewer native threads at the time of the `fork`.
    """
    for var in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
        os.environ.setdefault(var, "1")
    import markitdown  # noqa: F401
    from markitdown import converters  # noqa: F401


def _markitdown(data: bytes, extension: str) -> str:
    """Converts with MarkItDown's converter for the format, without going through detection.

    `MarkItDown.convert_stream` instantiates a type detector (Magika, an ONNX model) on each
    call; the format is already known, so the converter is called directly.
    """
    from markitdown import StreamInfo
    from markitdown.converters import (
        DocxConverter,
        HtmlConverter,
        PdfConverter,
        PptxConverter,
        XlsxConverter,
    )

    converter = {
        "html": HtmlConverter,
        "docx": DocxConverter,
        "pptx": PptxConverter,
        "xlsx": XlsxConverter,
        "pdf": PdfConverter,
    }[extension]()
    info = StreamInfo(
        extension=f".{extension}", mimetype=_MIMES[extension], charset="utf-8"
    )
    result = converter.convert(io.BytesIO(data), info)
    return str(result.text_content or "")


_NS_A = "{http://schemas.openxmlformats.org/drawingml/2006/main}"
_NS_P = "{http://schemas.openxmlformats.org/presentationml/2006/main}"
_NS_R = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}"
_NS_REL = "{http://schemas.openxmlformats.org/package/2006/relationships}"


def _pptx_plain(data: bytes) -> str:
    """Text of a .pptx read directly from the XML of the slides, without python-pptx.

    Fallback of `_markitdown`: python-pptx raises `NotImplementedError` on a shape without geometry
    that it cannot type, and MarkItDown then loses the whole presentation. Here each `a:p`
    paragraph is read as is, in presentation order, with the text of the SmartArt
    (`diagramData`) and of the notes attached to each slide. `xml.etree` resolves no external
    entity; the conversion runs in a child bounded in memory and time anyway.
    """
    import xml.etree.ElementTree as ET
    import zipfile

    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        names = set(archive.namelist())

        def rels(part: str) -> dict[str, tuple[str, str]]:
            folder, base = posixpath.split(part)
            path = posixpath.join(folder, "_rels", f"{base}.rels")
            if path not in names:
                return {}
            table: dict[str, tuple[str, str]] = {}
            for rel in ET.fromstring(archive.read(path)).iter(f"{_NS_REL}Relationship"):
                target = posixpath.normpath(
                    posixpath.join(folder, rel.get("Target", ""))
                )
                table[rel.get("Id", "")] = (
                    rel.get("Type", "").rsplit("/", 1)[-1],
                    target,
                )
            return table

        def paragraphs(part: str) -> list[str]:
            if part not in names:
                return []
            root = ET.fromstring(archive.read(part))
            lines = (
                "".join(t.text or "" for t in p.iter(f"{_NS_A}t"))
                for p in root.iter(f"{_NS_A}p")
            )
            return [line.strip() for line in lines if line.strip()]

        presentation = "ppt/presentation.xml"
        by_id = rels(presentation)
        slides = [
            by_id[sid.get(f"{_NS_R}id", "")][1]
            for sid in ET.fromstring(archive.read(presentation)).iter(f"{_NS_P}sldId")
            if sid.get(f"{_NS_R}id", "") in by_id
        ]
        out: list[str] = []
        found = False
        for number, slide in enumerate(slides, start=1):
            linked = rels(slide).values()
            body = paragraphs(slide)
            body += [
                line
                for kind, part in linked
                if kind == "diagramData"
                for line in paragraphs(part)
            ]
            notes = [
                line
                for kind, part in linked
                if kind == "notesSlide"
                for line in paragraphs(part)
            ]
            found = found or bool(body or notes)
            out.append(f"<!-- Slide number: {number} -->")
            out.extend(body)
            if notes:
                out.append("\n### Notes:")
                out.extend(notes)
            out.append("")
        return "\n".join(out) if found else ""


def _pptx(data: bytes) -> str:
    """MarkItDown first (tables, charts, headings); the raw XML if python-pptx fails."""
    try:
        return _markitdown(data, "pptx")
    except MemoryError:
        raise
    except Exception as err:
        try:
            text = _pptx_plain(data)
        except Exception:
            raise err from None
        if not text:
            raise err from None
        return text


def _ocr_image_file(path: str, opts: ConvertOptions) -> str:
    done = subprocess.run(
        ["tesseract", path, "stdout", "-l", opts.ocr_languages],
        capture_output=True,
        timeout=opts.ocr_timeout,
        check=True,
    )
    return done.stdout.decode("utf-8", errors="replace")


def _ocr_bytes(data: bytes, suffix: str, opts: ConvertOptions) -> str:
    with tempfile.TemporaryDirectory(prefix="graal-ocr-") as tmp:
        path = os.path.join(tmp, f"in{suffix}")
        with open(path, "wb") as handle:
            handle.write(data)
        return _ocr_image_file(path, opts)


def _ocr_pdf(data: bytes, opts: ConvertOptions) -> str:
    import pypdfium2 as pdfium

    pdf = pdfium.PdfDocument(data)
    texts: list[str] = []
    with tempfile.TemporaryDirectory(prefix="graal-ocr-") as tmp:
        for index in range(min(len(pdf), opts.ocr_max_pages)):
            image = pdf[index].render(scale=300 / 72).to_pil()
            path = os.path.join(tmp, f"p{index}.png")
            image.save(path)
            texts.append(_ocr_image_file(path, opts))
    return "\n\n".join(texts)


def default_convert(data: bytes, kind: str, opts: ConvertOptions | None = None) -> str:
    """Markdown of a document. Raises `NeedsOcr` or `Unsupported`, or the library's error."""
    opts = opts or ConvertOptions()
    if kind == "text":
        return data.decode("utf-8", errors="replace")
    if kind == "pptx":
        return _pptx(data)
    if kind in ("html", "docx", "xlsx"):
        return _markitdown(data, kind)
    if kind == "pdf":
        text = _markitdown(data, "pdf")
        if len(text.strip()) >= 20:
            return text
        if not have_tesseract():
            raise NeedsOcr("pdf without text")
        return _ocr_pdf(data, opts)
    if kind == "image":
        if not have_tesseract():
            raise NeedsOcr("image")
        return _ocr_bytes(data, ".img", opts)
    raise Unsupported(kind)


# Isolation ---------------------------------------------------------------------------------


@dataclass
class Outcome:
    key: str
    ok: bool
    value: str  # the Markdown if ok, otherwise `<reason>: <detail>`


def _child(conn: Connection, fn: Callable[[], str], memory_mb: int) -> None:
    try:
        if memory_mb > 0:
            import resource

            limit = memory_mb * 1024 * 1024
            resource.setrlimit(resource.RLIMIT_AS, (limit, limit))
        conn.send(("ok", fn()))
    except NeedsOcr as err:
        conn.send(("needs_ocr", str(err)))
    except Unsupported as err:
        conn.send(("unsupported_type", str(err)))
    except MemoryError:
        conn.send(("convert_error", "MemoryError"))
    except BaseException as err:  # noqa: BLE001 - everything is reported, nothing propagates
        conn.send(("convert_error", f"{type(err).__name__}: {err}"[:300]))
    finally:
        conn.close()


def run_isolated(
    tasks: Iterable[tuple[str, Callable[[], str]]],
    *,
    workers: int = 2,
    timeout: float = 120.0,
    memory_mb: int = 0,
) -> Iterator[Outcome]:
    """Runs each task in a child process, `workers` at a time, with a timeout per task.

    The failure reasons are those of the manifest: `convert_timeout`, `convert_error`,
    `needs_ocr`, `unsupported_type`. A child that dies without answering is `convert_error`.
    """
    ctx = mp.get_context("fork")
    pending = iter(tasks)
    running: dict[Connection, tuple[Any, str, float]] = {}
    exhausted = False
    while running or not exhausted:
        while not exhausted and len(running) < max(1, workers):
            try:
                key, fn = next(pending)
            except StopIteration:
                exhausted = True
                break
            parent, child = ctx.Pipe(duplex=False)
            proc = ctx.Process(target=_child, args=(child, fn, memory_mb), daemon=True)
            proc.start()
            child.close()
            running[parent] = (proc, key, time.monotonic())
        if not running:
            break
        for ready in wait(list(running), timeout=0.1):
            conn = cast("Connection", ready)
            proc, key, _ = running.pop(conn)
            try:
                status, value = conn.recv()
            except (EOFError, OSError):
                proc.join(2)
                yield Outcome(
                    key,
                    False,
                    f"convert_error: child process died (code {proc.exitcode})",
                )
                continue
            finally:
                conn.close()
            proc.join(5)
            if proc.is_alive():
                proc.kill()
            yield Outcome(
                key,
                status == "ok",
                str(value) if status == "ok" else f"{status}: {value}",
            )
        now = time.monotonic()
        for conn, (proc, key, started) in list(running.items()):
            if now - started > timeout:
                proc.kill()
                proc.join(5)
                conn.close()
                del running[conn]
                yield Outcome(key, False, f"convert_timeout: more than {timeout:g} s")
