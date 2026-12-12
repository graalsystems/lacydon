# SPDX-License-Identifier: Apache-2.0
"""Outils de test : écrire directement des entrées de manifeste, fabriquer des fichiers minimaux."""

from __future__ import annotations

import io
import zipfile
from typing import Any

from graal_corpus.manifest import Manifest, new_entry
from graal_corpus.runtime import Runtime
from graal_corpus.storage import Store
from graal_corpus.util import sha256_hex


def seed(
    rt: Runtime,
    docs: list[dict[str, Any]],
    source: str = "confluence",
    container: str = "ENG",
) -> Manifest:
    """Écrit des octets bruts et des lignes de manifeste, comme l'aurait fait `extract`."""
    manifest = Manifest.load(rt.store, source, container)
    for doc in docs:
        data: bytes = doc["data"]
        entry = new_entry(doc["path"], source, container)
        sha = sha256_hex(data)
        rt.store.write(Store.raw_key(sha), data)
        entry.update(
            title=doc.get("title", doc["path"].rsplit("/", 1)[-1]),
            mime=doc.get("mime", "text/markdown"),
            modified_at=doc.get("modified_at", "2026-11-01T10:00:00Z"),
            version=doc.get("version", "1"),
            raw_sha256=sha,
            raw_size=len(data),
            acl=doc.get("acl", ["org:all"]),
            meta=doc.get("meta", {"name": doc.get("name", "doc.md")}),
        )
        manifest.entries[doc["path"]] = entry
    manifest.save(rt.store)
    return manifest


def minimal_docx(text: str) -> bytes:
    """Un .docx minimal valide (assez pour mammoth)."""
    body = "".join(
        f"<w:p><w:r><w:t>{line}</w:t></w:r></w:p>" for line in text.split("\n")
    )
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr(
            "[Content_Types].xml",
            '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
            '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
            '<Default Extension="xml" ContentType="application/xml"/>'
            '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
            "</Types>",
        )
        z.writestr(
            "_rels/.rels",
            '<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
            "</Relationships>",
        )
        z.writestr(
            "word/document.xml",
            '<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
            f"<w:body>{body}</w:body></w:document>",
        )
    return buf.getvalue()


def blank_pdf() -> bytes:
    """Un PDF d'une page blanche : valide, sans aucun texte (un « scan »)."""
    objs = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>",
    ]
    out = b"%PDF-1.4\n"
    offsets = []
    for i, obj in enumerate(objs, start=1):
        offsets.append(len(out))
        out += f"{i} 0 obj\n".encode() + obj + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode()
    for off in offsets:
        out += f"{off:010d} 00000 n \n".encode()
    out += f"trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    return out
