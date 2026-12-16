# SPDX-License-Identifier: Apache-2.0
"""Nettoyage : conversion, rejets comptés, texte répété, doublons sous la règle des ACL égales."""

from __future__ import annotations

import os
import stat
import time
from pathlib import Path
from typing import Any

import pytest

from graal_corpus.clean import run_clean
from graal_corpus.manifest import Manifest
from graal_corpus.storage import Store
from tests.conftest import Env
from tests.helpers import blank_pdf, minimal_docx, seed
from tests.scenarios import LOREM, prose


def clean(
    env: Env, converter: Any = None, **extra: str
) -> tuple[dict[str, Any], dict[str, Any]]:
    rt = env.runtime("confluence", "ENG", **extra)
    summary = run_clean(rt, converter)
    return summary, Manifest.load(rt.store, "confluence", "ENG").entries


def doc(ident: str, text: str | bytes, **kw: Any) -> dict[str, Any]:
    data = text if isinstance(text, bytes) else text.encode()
    return {
        "path": f"confluence/h/ENG/{ident}",
        "data": data,
        "name": f"{ident}.md",
        **kw,
    }


def p(name: str) -> str:
    return f"confluence/h/ENG/{name}"


def test_formats_become_markdown(env: Env) -> None:
    rt = env.runtime("confluence", "ENG")
    seed(
        rt,
        [
            doc(
                "html",
                f"<h1>Titre</h1><p>{prose('Corps')}</p><ul><li>un</li></ul>".encode(),
                mime="text/html",
                name="p.html",
            ),
            doc("md", "# Titre\n\n" + prose("Markdown")),
            doc(
                "docx",
                minimal_docx(prose("Word")),
                name="x.docx",
                mime="application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            ),
        ],
    )
    summary, entries = clean(env)
    assert summary["ok"] == 3, summary
    store = rt.store
    assert store.read("clean/confluence/h/ENG/html.md").decode().startswith("# Titre")
    assert "Corps" in store.read("clean/confluence/h/ENG/html.md").decode()
    assert "Word" in store.read("clean/confluence/h/ENG/docx.md").decode()
    assert entries[p("md")]["clean"]["markdown_sha256"]
    assert entries[p("md")]["clean"]["status"] == "ok"


def test_language_is_detected(env: Env) -> None:
    rt = env.runtime("confluence", "ENG")
    english = (
        "The quick procedure of the team is that we will deploy the application when all of the checks are green. "
        * 3
    )
    seed(rt, [doc("fr", prose("Français")), doc("en", english)])
    _, entries = clean(env)
    assert entries[p("fr")]["clean"]["lang"] == "fr"
    assert entries[p("en")]["clean"]["lang"] == "en"


def test_too_short_is_rejected_with_a_reason(env: Env) -> None:
    seed(
        env.runtime("confluence", "ENG"), [doc("tiny", "ok"), doc("good", prose("Bon"))]
    )
    summary, entries = clean(env)
    assert entries[p("tiny")]["clean"]["reason"] == "too_short"
    assert summary["rejections"] == {"too_short": 1}
    assert not env.runtime("confluence", "ENG").store.exists(
        "clean/confluence/h/ENG/tiny.md"
    )


def test_too_large_raw_and_too_large_markdown(env: Env) -> None:
    rt = env.runtime(
        "confluence", "ENG", CORPUS_MAX_RAW_MB="0.001", CORPUS_MAX_MARKDOWN_CHARS="500"
    )
    seed(rt, [doc("raw", "x" * 5000), doc("md", prose("Petit"))])
    entry_no_raw = doc("noraw", "z")
    manifest = seed(rt, [entry_no_raw])
    manifest.entries[p("noraw")]["raw_sha256"] = (
        None  # fichier non téléchargé car trop gros
    )
    manifest.entries[p("noraw")]["raw_size"] = 10**9
    manifest.save(rt.store)
    _, entries = clean(env, CORPUS_MAX_RAW_MB="0.001", CORPUS_MAX_MARKDOWN_CHARS="500")
    assert entries[p("raw")]["clean"]["reason"] == "too_large"
    assert entries[p("noraw")]["clean"]["reason"] == "too_large"
    big = doc("big", prose("Long", 40))
    seed(rt, [big])
    _, entries = clean(env, CORPUS_MAX_MARKDOWN_CHARS="500", CORPUS_MAX_RAW_MB="1")
    assert entries[p("big")]["clean"]["reason"] == "too_large"


def test_unsupported_type(env: Env) -> None:
    seed(
        env.runtime("confluence", "ENG"),
        [doc("zip", b"PK\x03\x04", name="a.zip", mime="application/zip")],
    )
    summary, entries = clean(env)
    assert entries[p("zip")]["clean"]["reason"] == "unsupported_type"
    assert summary["rejections"] == {"unsupported_type": 1}


def test_a_converter_that_raises_does_not_stop_the_run(env: Env) -> None:
    seed(
        env.runtime("confluence", "ENG"),
        [doc("bad", "BOOM " + prose("A")), doc("fine", prose("B"))],
    )

    def converter(data: bytes, kind: str) -> str:
        if data.startswith(b"BOOM"):
            raise RuntimeError("bibliothèque cassée")
        return data.decode()

    summary, entries = clean(env, converter)
    assert entries[p("bad")]["clean"]["reason"] == "convert_error"
    assert entries[p("fine")]["clean"]["status"] == "ok"
    assert summary["rejections"] == {"convert_error": 1}


def test_a_converter_that_hangs_is_killed_at_the_timeout(env: Env) -> None:
    seed(
        env.runtime("confluence", "ENG"),
        [doc("hang", "HANG " + prose("A")), doc("fine", prose("B"))],
    )

    def converter(data: bytes, kind: str) -> str:
        if data.startswith(b"HANG"):
            time.sleep(120)
        return data.decode()

    started = time.monotonic()
    summary, entries = clean(env, converter, CORPUS_CONVERT_TIMEOUT_S="1")
    assert time.monotonic() - started < 20
    assert entries[p("hang")]["clean"]["reason"] == "convert_timeout"
    assert entries[p("fine")]["clean"]["status"] == "ok"
    assert summary["rejections"] == {"convert_timeout": 1}


def test_a_converter_that_crashes_the_process_is_contained(env: Env) -> None:
    seed(
        env.runtime("confluence", "ENG"),
        [doc("die", "DIE " + prose("A")), doc("fine", prose("B"))],
    )

    def converter(data: bytes, kind: str) -> str:
        if data.startswith(b"DIE"):
            os._exit(137)  # comme un OOM-kill
        return data.decode()

    _, entries = clean(env, converter)
    assert entries[p("die")]["clean"]["reason"] == "convert_error"
    assert entries[p("fine")]["clean"]["status"] == "ok"


def test_scanned_pdf_without_tesseract_needs_ocr(
    env: Env, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("PATH", "/nonexistent")
    seed(
        env.runtime("confluence", "ENG"),
        [doc("scan", blank_pdf(), name="scan.pdf", mime="application/pdf")],
    )
    summary, entries = clean(env)
    assert entries[p("scan")]["clean"]["reason"] == "needs_ocr"
    assert summary["ocr_available"] is False


def test_scanned_pdf_and_image_are_read_when_tesseract_is_present(
    env: Env, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = tmp_path / "bin"
    fake.mkdir()
    script = fake / "tesseract"
    script.write_text(
        '#!/bin/sh\ncase "$1" in *p0.png) echo \'' + prose("Page scannée") + "';; "
        "*) echo '" + prose("Photographie") + "';; esac\n"
    )
    script.chmod(script.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("PATH", f"{fake}:{os.environ['PATH']}")
    seed(
        env.runtime("confluence", "ENG"),
        [
            doc("scan", blank_pdf(), name="scan.pdf", mime="application/pdf"),
            doc("photo", b"\x89PNG fake", name="photo.png", mime="image/png"),
        ],
    )
    summary, entries = clean(env)
    assert summary["ocr_available"] is True
    assert entries[p("scan")]["clean"]["status"] == "ok", entries[p("scan")]["clean"]
    assert entries[p("photo")]["clean"]["status"] == "ok"


def test_ocr_rejection_is_retried_once_tesseract_appears(
    env: Env, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("PATH", "/nonexistent")
    seed(
        env.runtime("confluence", "ENG"),
        [doc("photo", b"\x89PNG", name="p.png", mime="image/png")],
    )
    _, entries = clean(env)
    assert entries[p("photo")]["clean"]["reason"] == "needs_ocr"
    fake = tmp_path / "bin"
    fake.mkdir()
    script = fake / "tesseract"
    script.write_text("#!/bin/sh\necho '" + prose("OCR") + "'\n")
    script.chmod(script.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("PATH", f"{fake}:/usr/bin:/bin")
    _, entries = clean(env)
    assert entries[p("photo")]["clean"]["status"] == "ok"


def test_boilerplate_repeated_across_most_documents_is_removed(env: Env) -> None:
    rt = env.runtime("confluence", "ENG", CORPUS_BOILERPLATE_MIN_DOCS="5")
    footer = "Retour à l'accueil | Plan du site | Mentions légales"
    docs = [
        doc(
            f"d{i}",
            f"{footer}\n\n# Sujet {i}\n\n{prose(f'Contenu unique numéro {i}')}\n\n{footer}\n\nPropriété de ACME",
        )
        for i in range(8)
    ]
    docs.append(doc("code", f"# Code\n\n{prose('Avec code')}\n\n```\n{footer}\n```"))
    seed(rt, docs)
    summary, _ = clean(env, CORPUS_BOILERPLATE_MIN_DOCS="5")
    text = rt.store.read("clean/confluence/h/ENG/d3.md").decode()
    assert footer not in text and "Propriété de ACME" not in text
    assert "Contenu unique numéro 3" in text
    assert summary["boilerplate_lines"] >= 2
    # Un bloc de code n'est jamais touché, même si la ligne est répétée ailleurs.
    assert footer in rt.store.read("clean/confluence/h/ENG/code.md").decode()


def test_document_made_only_of_boilerplate_is_rejected(env: Env) -> None:
    rt = env.runtime("confluence", "ENG", CORPUS_BOILERPLATE_MIN_DOCS="5")
    footer = (
        "Retour à l'accueil | Plan du site | Mentions légales et conditions générales"
    )
    docs = [
        doc(f"d{i}", f"{footer}\n\n{prose(f'Contenu unique {i}')}") for i in range(8)
    ]
    docs.append(doc("empty", f"{footer}\n"))
    seed(rt, docs)
    _, entries = clean(env, CORPUS_BOILERPLATE_MIN_DOCS="5")
    assert entries[p("empty")]["clean"]["reason"] == "boilerplate_only"


def test_exact_duplicates_keep_the_most_recent_when_acls_are_equal(env: Env) -> None:
    text = prose("Identique")
    seed(
        env.runtime("confluence", "ENG"),
        [
            doc("old", text, modified_at="2026-01-01T00:00:00Z", acl=["user:a@x.fr"]),
            doc("new", text, modified_at="2026-06-01T00:00:00Z", acl=["user:a@x.fr"]),
        ],
    )
    summary, entries = clean(env)
    assert entries[p("new")]["clean"]["status"] == "ok"
    old = entries[p("old")]["clean"]
    assert (old["status"], old["reason"], old["duplicate_of"]) == (
        "rejected",
        "duplicate",
        p("new"),
    )
    assert summary["rejections"] == {"duplicate": 1}


def test_identical_content_with_different_acls_is_never_deduplicated(env: Env) -> None:
    text = prose("Identique")
    seed(
        env.runtime("confluence", "ENG"),
        [
            doc("hr", text, modified_at="2026-01-01T00:00:00Z", acl=["user:hr@x.fr"]),
            doc("it", text, modified_at="2026-06-01T00:00:00Z", acl=["user:it@x.fr"]),
        ],
    )
    summary, entries = clean(env)
    assert entries[p("hr")]["clean"]["status"] == "ok"
    assert entries[p("it")]["clean"]["status"] == "ok"
    assert summary["rejected"] == 0


def test_near_duplicates_need_equal_acls_too(env: Env) -> None:
    base = " ".join(f"mot{i % 40} phrase{i}" for i in range(120)) + ". " + LOREM * 3
    variant = base.replace("phrase7 ", "phrase7bis ", 1)
    seed(
        env.runtime("confluence", "ENG"),
        [
            doc("a", base, modified_at="2026-01-01T00:00:00Z", acl=["user:a@x.fr"]),
            doc("b", variant, modified_at="2026-06-01T00:00:00Z", acl=["user:a@x.fr"]),
            doc(
                "c",
                variant + " ",
                modified_at="2026-06-02T00:00:00Z",
                acl=["user:other@x.fr"],
            ),
        ],
    )
    _, entries = clean(env)
    assert entries[p("a")]["clean"]["reason"] == "near_duplicate"
    assert entries[p("a")]["clean"]["duplicate_of"] == p("b")
    assert entries[p("b")]["clean"]["status"] == "ok"
    assert (
        entries[p("c")]["clean"]["status"] == "ok"
    )  # autre ACL : jamais un doublon de b


def test_clearly_different_documents_are_not_near_duplicates(env: Env) -> None:
    a = " ".join(f"alpha{i} beta{i * 3} gamma{i * 7}" for i in range(80))
    b = " ".join(f"delta{i} epsilon{i * 5} zeta{i * 11}" for i in range(80))
    seed(env.runtime("confluence", "ENG"), [doc("a", a), doc("b", b)])
    summary, _ = clean(env)
    assert summary["rejected"] == 0


def test_second_run_converts_nothing_and_leaves_the_manifest_untouched(
    env: Env,
) -> None:
    rt = env.runtime("confluence", "ENG")
    seed(rt, [doc("a", prose("A")), doc("b", prose("B")), doc("tiny", "x")])
    clean(env)
    before = rt.store.read(Store.manifest_key("confluence", "ENG"))
    summary, _ = clean(env)
    assert summary["converted"] == 0 and summary["cache_hits"] >= 2
    assert rt.store.read(Store.manifest_key("confluence", "ENG")) == before


def test_changed_bytes_are_converted_again(env: Env) -> None:
    rt = env.runtime("confluence", "ENG")
    seed(rt, [doc("a", prose("Version un"))])
    clean(env)
    seed(rt, [doc("a", prose("Version deux"))])
    summary, entries = clean(env)
    assert summary["converted"] == 1
    assert "Version deux" in rt.store.read("clean/confluence/h/ENG/a.md").decode()
    assert entries[p("a")]["clean"]["status"] == "ok"


def test_deleted_documents_are_ignored(env: Env) -> None:
    rt = env.runtime("confluence", "ENG")
    manifest = seed(rt, [doc("a", prose("A")), doc("gone", prose("Gone"))])
    manifest.entries[p("gone")]["deleted_at"] = "2026-12-01T00:00:00Z"
    manifest.save(rt.store)
    summary, entries = clean(env)
    assert summary["documents"] == 1 and entries[p("gone")]["clean"] is None


def test_time_box_stops_new_conversions_and_the_next_run_continues(env: Env) -> None:
    from tests.conftest import T0

    rt = env.runtime("confluence", "ENG")
    seed(rt, [doc(f"d{i}", prose(f"Sujet {i}")) for i in range(6)])

    class Clock:
        def __call__(self) -> float:
            return T0 + (3600 if len(rt.store.list("converted")) >= 2 else 0)

    first = run_clean(
        env.runtime("confluence", "ENG", clock=Clock(), CORPUS_CLEAN_WORKERS="1"), None
    )
    assert first["complete"] is False and first["stopped"] == "time_box"
    assert 2 <= first["converted"] < 6 and first["pending"] == 6 - first["ok"]
    second, entries = clean(env)
    assert second["complete"] is True and second["pending"] == 0 and second["ok"] == 6
    assert (
        second["converted"] + first["converted"] == 6
    )  # rien n'est converti deux fois


def test_raw_bytes_are_read_one_conversion_at_a_time(
    env: Env, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Chaque fichier brut est lu juste avant sa conversion, jamais tous d'avance.

    Lire d'avance tenait en mémoire jusqu'à 50 Mo par document : 476 documents ont fait tomber un pod de 2 Go.
    """
    import graal_corpus.clean as clean_module

    rt = env.runtime("confluence", "ENG")
    seed(rt, [doc(f"d{i}", prose(f"Sujet {i}")) for i in range(5)])
    raw_reads: list[str] = []
    real_read = Store.read

    def read(self: Store, key: str) -> bytes:
        if key.startswith("raw/"):
            raw_reads.append(key)
        return real_read(self, key)

    reads_when_pulled: list[int] = []
    real_run = clean_module.run_isolated

    def run(tasks: Any, **kw: Any) -> Any:
        def watched() -> Any:
            for task in tasks:
                reads_when_pulled.append(len(raw_reads))
                yield task

        return real_run(watched(), **kw)

    monkeypatch.setattr(Store, "read", read)
    monkeypatch.setattr(clean_module, "run_isolated", run)
    summary, _ = clean(env, CORPUS_CLEAN_WORKERS="1")
    assert summary["ok"] == 5, summary
    assert reads_when_pulled == [1, 2, 3, 4, 5]
