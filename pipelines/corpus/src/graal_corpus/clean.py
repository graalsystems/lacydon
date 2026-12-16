# SPDX-License-Identifier: Apache-2.0
"""Étape `clean` : octets bruts -> Markdown propre, avec rejets comptés et doublons retirés.

Pour chaque document vivant d'un conteneur :

1. **Conversion** (processus fils, délai, plafond de taille — `graal_corpus.convert`) ; le résultat brut
   est mis en cache par empreinte des octets (`converted/<sha256>.md`) : relancer ne reconvertit rien.
2. **Texte répété** : les lignes présentes dans au moins `CORPUS_BOILERPLATE_THRESHOLD` des documents du
   conteneur (navigation, pieds de page ; au moins `CORPUS_BOILERPLATE_MIN_DOCS` documents) sont retirées.
3. **Portes de qualité** : taille maximale, minimum de caractères utiles.
4. **Doublons exacts et quasi-doublons** (`graal_corpus.dedupe`), sous la règle des ACL égales.

Chaque rejet a une raison comptée : `too_large`, `unsupported_type`, `convert_error`, `convert_timeout`,
`needs_ocr`, `too_short`, `boilerplate_only`, `duplicate`, `near_duplicate`. Le Markdown des doublons reste
sous `clean/` : un changement d'ACL qui les rend distincts les rétablit sans reconversion.
"""

from __future__ import annotations

import re
import sys
from collections import Counter
from collections.abc import Callable, Iterator, Sequence
from functools import partial
from typing import Any

from graal_corpus.acl import acl_digest
from graal_corpus.cli import run_stage
from graal_corpus.convert import (
    ConvertOptions,
    default_convert,
    detect_kind,
    have_tesseract,
    preload,
    run_isolated,
)
from graal_corpus.dedupe import Fingerprint, find_duplicates, simhash
from graal_corpus.facts import Facts
from graal_corpus.lang import detect_language
from graal_corpus.manifest import Entry, Manifest
from graal_corpus.runtime import Runtime, log_event
from graal_corpus.settings import Settings
from graal_corpus.storage import Store
from graal_corpus.util import sha256_hex

Converter = Callable[[bytes, str], str]
TERMINAL = {"too_large", "unsupported_type", "convert_error", "convert_timeout"}
DUPLICATE_REASONS = {"duplicate", "near_duplicate"}
FENCE = re.compile(r"^\s*(```|~~~)")
BLANKS = re.compile(r"\n{3,}")
ALNUM = re.compile(r"[^\W_]", re.UNICODE)


def line_key(line: str) -> str | None:
    """Clé de comparaison d'une ligne répétable (None : trop courte, trop longue ou sans lettre)."""
    text = " ".join(line.split()).lower()
    if not 3 <= len(text) <= 200 or not ALNUM.search(text):
        return None
    return text


def iter_lines(text: str) -> Iterator[tuple[str, bool]]:
    """(ligne, hors_bloc_de_code) : un bloc de code n'est jamais touché."""
    in_fence = False
    for line in text.split("\n"):
        if FENCE.match(line):
            in_fence = not in_fence
            yield line, False
        else:
            yield line, not in_fence


def strip_boilerplate(text: str, repeated: set[int]) -> str:
    kept: list[str] = []
    for line, eligible in iter_lines(text):
        if eligible and repeated:
            key = line_key(line)
            if key is not None and hash(key) in repeated:
                continue
        kept.append(line.rstrip())
    return BLANKS.sub("\n\n", "\n".join(kept)).strip()


def useful_chars(text: str) -> int:
    return len(ALNUM.findall(text))


def _reject(entry: Entry, raw: str | None, reason: str, now: str) -> None:
    old = entry.get("clean") or {}
    if (
        old.get("status") == "rejected"
        and old.get("reason") == reason
        and old.get("raw_sha256") == raw
    ):
        now = (
            old.get("at") or now
        )  # un rejet déjà constaté ne fait pas bouger le manifeste
    entry["clean"] = {
        "status": "rejected",
        "reason": reason,
        "lang": None,
        "chars": None,
        "markdown_sha256": None,
        "duplicate_of": None,
        "simhash": None,
        "raw_sha256": raw,
        "at": now,
    }


def fingerprints(manifest: Manifest) -> list[Fingerprint]:
    out: list[Fingerprint] = []
    for entry in manifest.live().values():
        clean = entry.get("clean") or {}
        eligible = (
            clean.get("status") == "ok" or clean.get("reason") in DUPLICATE_REASONS
        )
        if eligible and clean.get("markdown_sha256") and clean.get("simhash"):
            out.append(
                Fingerprint(
                    path=entry["path"],
                    modified_at=entry.get("modified_at"),
                    markdown_sha256=clean["markdown_sha256"],
                    simhash=int(clean["simhash"], 16),
                    chars=int(clean.get("chars") or 0),
                    acl_sha256=acl_digest(entry.get("acl")),
                )
            )
    return out


def apply_dedupe(manifest: Manifest, settings: Settings, now: str) -> list[Entry]:
    """Recalcule les doublons du conteneur ; renvoie les entrées dont le statut a changé."""
    dups = find_duplicates(
        fingerprints(manifest),
        max_distance=settings.simhash_distance,
        min_chars=settings.near_dup_min_chars,
    )
    changed: list[Entry] = []
    for entry in manifest.live().values():
        clean = entry.get("clean")
        if not clean:
            continue
        eligible = (
            clean.get("status") == "ok" or clean.get("reason") in DUPLICATE_REASONS
        )
        if not eligible or not clean.get("markdown_sha256"):
            continue
        before = (clean["status"], clean.get("reason"), clean.get("duplicate_of"))
        if entry["path"] in dups:
            kept, kind = dups[entry["path"]]
            clean.update(status="rejected", reason=kind, duplicate_of=kept)
        else:
            clean.update(status="ok", reason=None, duplicate_of=None)
        if before != (clean["status"], clean.get("reason"), clean.get("duplicate_of")):
            clean["at"] = now
            changed.append(entry)
    return changed


def default_converter(settings: Settings) -> Converter:
    opts = ConvertOptions(settings.ocr_languages, settings.ocr_max_pages)
    return lambda data, kind: default_convert(data, kind, opts)


def run_clean(rt: Runtime, converter: Converter | None = None) -> dict[str, Any]:
    with rt.container_lock("clean"):
        return _clean(rt, converter or default_converter(rt.settings))


def _clean(rt: Runtime, converter: Converter) -> dict[str, Any]:
    s = rt.settings
    now = rt.now_iso()
    started = rt.clock()
    facts = Facts(rt, "clean")
    manifest = Manifest.load(rt.store, s.source, s.container)
    live = manifest.live()
    tess = have_tesseract()
    counts: Counter[str] = Counter()
    previous_status = {p: dict(e.get("clean") or {}) for p, e in live.items()}

    # 1. Qui reste à convertir ----------------------------------------------------------------
    # Les octets ne sont lus qu'au moment de lancer la conversion (`within_time_box`) : les lire tous
    # d'avance tenait en mémoire jusqu'à `max_raw_bytes` par document, et faisait tomber le pod.
    tasks: list[tuple[str, str, str]] = []
    failed: set[str] = set()
    for path in sorted(live):
        entry = live[path]
        raw = entry.get("raw_sha256")
        clean = entry.get("clean") or {}
        if raw is None or int(entry.get("raw_size") or 0) > s.max_raw_bytes:
            _reject(entry, raw, "too_large", now)
            failed.add(path)
            continue
        if not s.clean_force and clean.get("raw_sha256") == raw:
            reason = clean.get("reason")
            if reason in TERMINAL or (reason == "needs_ocr" and not tess):
                failed.add(path)
                continue
        kind = detect_kind(
            entry.get("mime", ""),
            (entry.get("meta") or {}).get("name") or entry.get("title", ""),
        )
        if kind is None:
            _reject(entry, raw, "unsupported_type", now)
            failed.add(path)
            continue
        if rt.store.exists(Store.converted_key(raw)) and not s.clean_force:
            counts["cache_hits"] += 1
            continue
        tasks.append((path, Store.raw_key(raw), kind))

    deadline = rt.deadline()
    stopped: str | None = None

    def within_time_box() -> Iterator[tuple[str, Callable[[], str]]]:
        """Plus de nouvelle conversion une fois la boîte de temps écoulée (le cache garde l'acquis)."""
        nonlocal stopped
        for path, key, kind in tasks:
            if deadline.expired():
                stopped = deadline.reason
                return
            yield path, partial(converter, rt.store.read(key), kind)

    if tasks:
        preload()

    # 2. Conversion isolée ---------------------------------------------------------------------
    for outcome in run_isolated(
        within_time_box(),
        workers=s.clean_workers,
        timeout=s.convert_timeout,
        memory_mb=s.convert_memory_mb,
    ):
        entry = live[outcome.key]
        if outcome.ok:
            rt.store.write(
                Store.converted_key(entry["raw_sha256"]), outcome.value.encode("utf-8")
            )
            counts["converted"] += 1
        else:
            reason, _, detail = outcome.value.partition(": ")
            _reject(entry, entry["raw_sha256"], reason, now)
            failed.add(outcome.key)
            log_event(
                "convert_failed", path=entry["path"], reason=reason, detail=detail[:200]
            )

    # 3. Lignes répétées du conteneur ----------------------------------------------------------
    usable = [
        p
        for p in sorted(live)
        if p not in failed
        and rt.store.exists(Store.converted_key(live[p]["raw_sha256"]))
    ]
    frequency: Counter[int] = Counter()
    for path in usable:
        text = rt.store.read(Store.converted_key(live[path]["raw_sha256"])).decode(
            "utf-8"
        )
        keys = {
            hash(k) for line, ok in iter_lines(text) if ok and (k := line_key(line))
        }
        frequency.update(keys)
    repeated: set[int] = set()
    if len(usable) >= s.boilerplate_min_docs:
        limit = s.boilerplate_threshold * len(usable)
        repeated = {h for h, c in frequency.items() if c >= limit}

    # 4. Nettoyage, portes de qualité ----------------------------------------------------------
    for path in usable:
        entry = live[path]
        raw = entry["raw_sha256"]
        raw_text = rt.store.read(Store.converted_key(raw)).decode("utf-8")
        text = strip_boilerplate(raw_text, repeated)
        old = entry.get("clean") or {}
        if len(text) > s.max_markdown_chars:
            _reject(entry, raw, "too_large", now)
            rt.store.delete(Store.clean_key(path))
            continue
        if useful_chars(text) < s.min_chars:
            reason = (
                "boilerplate_only"
                if useful_chars(raw_text) >= s.min_chars
                else "too_short"
            )
            _reject(entry, raw, reason, now)
            rt.store.delete(Store.clean_key(path))
            continue
        digest = sha256_hex(text.encode("utf-8"))
        if old.get("markdown_sha256") != digest or not rt.store.exists(
            Store.clean_key(path)
        ):
            rt.store.write(Store.clean_key(path), text.encode("utf-8"))
        entry["clean"] = {
            "status": "ok",
            "reason": None,
            "lang": detect_language(text),
            "chars": len(text),
            "markdown_sha256": digest,
            "duplicate_of": None,
            "simhash": f"{simhash(text):016x}",
            "raw_sha256": raw,
            "at": old.get("at") or now,
        }
    for path in live:
        if (live[path].get("clean") or {}).get("status") == "rejected" and (
            live[path]["clean"].get("reason") not in DUPLICATE_REASONS
        ):
            rt.store.delete(Store.clean_key(path))

    # 5. Doublons, sous la règle des ACL égales -----------------------------------------------
    apply_dedupe(manifest, s, now)

    # 6. Bilan --------------------------------------------------------------------------------
    for path, entry in live.items():
        clean = entry.get("clean") or {}
        counts[clean.get("status", "pending")] += 1
        if clean.get("status") == "rejected":
            counts[f"rejected.{clean.get('reason')}"] += 1
        before = previous_status.get(path) or {}
        if (
            before.get("status"),
            before.get("reason"),
            before.get("markdown_sha256"),
        ) != (
            clean.get("status"),
            clean.get("reason"),
            clean.get("markdown_sha256"),
        ):
            facts.document(entry)
            if clean.get("status") == "rejected":
                facts.rejection(entry, str(clean.get("reason")))
    manifest.save(rt.store)
    summary: dict[str, Any] = {
        "stage": "clean",
        "source": s.source,
        "container": s.container,
        "run_id": rt.run_id,
        "complete": stopped is None,
        "stopped": stopped,
        "pending": sum(1 for e in live.values() if not e.get("clean")),
        "seconds": round(rt.clock() - started, 1),
        "documents": len(live),
        "ok": counts["ok"],
        "rejected": counts["rejected"],
        "rejections": {
            k.split(".", 1)[1]: v
            for k, v in sorted(counts.items())
            if k.startswith("rejected.")
        },
        "converted": counts["converted"],
        "cache_hits": counts["cache_hits"],
        "boilerplate_lines": len(repeated),
        "ocr_available": tess,
        "exit_code": 0,
    }
    facts.run(summary)
    summary["tables_published"] = facts.publish()
    log_event("clean_done", **summary)
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("clean", run_clean, argv)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
