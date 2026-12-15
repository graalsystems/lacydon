# SPDX-License-Identifier: Apache-2.0
"""Étape `extract` : un conteneur (espace Confluence, bibliothèque SharePoint) par exécution.

Liste les changements, stocke les octets nouveaux (`raw/<sha256>`), résout les ACL, réécrit le
manifeste de façon atomique et sauvegarde le curseur. **Bornée en temps** : elle s'arrête proprement à
`CORPUS_MAX_RUNTIME_MINUTES` (45 par défaut) ou quelques minutes avant l'expiration d'un jeton OAuth —
jamais renouvelé pendant un run (ADR 0112) —, après avoir écrit un point de reprise. Le code de sortie
reste 0 ; le résumé porte `"complete": false`.

Reprise : le manifeste garde chaque document déjà traité (même version : ignoré) et le curseur de la
source (`state/…`, deltaLink SharePoint) dit où continuer.
"""

from __future__ import annotations

import sys
from collections.abc import Sequence
from typing import Any

from graal_corpus.acl import resolve_acl
from graal_corpus.cli import run_stage
from graal_corpus.facts import Facts
from graal_corpus.httpapi import AuthError
from graal_corpus.manifest import Entry, Manifest, new_entry
from graal_corpus.records import Checkpoint, Remove, Upsert
from graal_corpus.runtime import Runtime, log_event
from graal_corpus.storage import Store
from graal_corpus.util import sha256_hex

SAVE_EVERY = 100
ERROR_SAMPLES = 10


def apply_acl(entry: Entry, resolved_acl: Any, now: str) -> bool:
    """Pose l'ACL résolue ; vrai si elle a changé (liste ou non résolus)."""
    changed = entry.get("acl") != resolved_acl.acl or entry.get("acl_unresolved") != (
        resolved_acl.unresolved_summary
    )
    entry["acl"] = resolved_acl.acl
    entry["acl_unresolved"] = resolved_acl.unresolved_summary
    entry["acl_checked_at"] = now
    return bool(changed)


def run_extract(rt: Runtime) -> dict[str, Any]:
    with rt.container_lock("extract"):
        return _extract(rt)


def _extract(rt: Runtime) -> dict[str, Any]:
    s = rt.settings
    source, binding, api = rt.build_source()
    deadline = rt.deadline(binding)
    facts = Facts(rt, "extract")
    manifest = Manifest.load(rt.store, s.source, s.container)
    state: dict[str, Any] = (
        rt.store.read_json(Store.state_key(s.source, s.container), {}) or {}
    )
    known = manifest.live()
    stats = {
        "new": 0,
        "changed": 0,
        "removed": 0,
        "errors": 0,
        "acl_empty": 0,
        "acl_unresolved_docs": 0,
    }
    errors: list[str] = []
    stopped: str | None = None
    scan_state: dict[str, Any] = dict(state.get("scan") or {})
    since_save = 0

    def save() -> None:
        manifest.save(rt.store)
        state["scan"] = scan_state
        rt.store.write_json(Store.state_key(s.source, s.container), state)

    scan = source.scan(s.container, scan_state, known)
    finished = False
    try:
        for event in scan:
            if deadline.expired():
                stopped = deadline.reason
                break
            if isinstance(event, Checkpoint):
                scan_state = dict(event.state)
                save()
                since_save = 0
            elif isinstance(event, Remove):
                entry = manifest.entries.get(event.path)
                if entry and not entry.get("deleted_at"):
                    entry["deleted_at"] = rt.now_iso()
                    stats["removed"] += 1
                    facts.document(entry)
            elif isinstance(event, Upsert):
                try:
                    created = _upsert(rt, manifest, event, facts)
                except AuthError:
                    stopped = "auth_error"
                    break
                except Exception as err:  # noqa: BLE001 - un document ne casse pas le run
                    stats["errors"] += 1
                    if len(errors) < ERROR_SAMPLES:
                        errors.append(
                            f"{event.meta.path}: {type(err).__name__}: {err}"[:300]
                        )
                    log_event(
                        "document_failed", path=event.meta.path, error=str(err)[:300]
                    )
                    continue
                stats["new" if created else "changed"] += 1
                since_save += 1
                if since_save >= SAVE_EVERY:
                    manifest.save(rt.store)
                    since_save = 0
        else:
            finished = True
    finally:
        scan.close()
        save()
    if not finished and stopped is None:
        stopped = "error"
    if finished and not source.complete:
        stopped = "page_cap"
    for entry in manifest.live().values():
        if entry.get("acl") == []:
            stats["acl_empty"] += 1
        if (entry.get("acl_unresolved") or {}).get("count"):
            stats["acl_unresolved_docs"] += 1
    complete = finished and source.complete and stats["errors"] == 0
    summary: dict[str, Any] = {
        "stage": "extract",
        "source": s.source,
        "container": s.container,
        "run_id": rt.run_id,
        "complete": complete,
        "stopped": stopped if not complete else None,
        "seconds": round(rt.clock() - deadline.started, 1),
        "documents": len(manifest.live()),
        **stats,
        "api_requests": api.requests,
        "api_retries": api.retries,
        "list_pages": source.list_pages,
        "unscoped": getattr(source, "unscoped", 0),
        "error_samples": errors,
        "exit_code": 1 if stopped == "auth_error" else 0,
    }
    state.setdefault("runs", {})["extract"] = {
        k: v for k, v in summary.items() if k != "error_samples"
    }
    if complete:
        state["last_complete_extract_at"] = rt.now_iso()
    rt.store.write_json(Store.state_key(s.source, s.container), state)
    summary["tables_published"] = _publish(facts, manifest, summary)
    log_event(
        "extract_done", **{k: v for k, v in summary.items() if k != "error_samples"}
    )
    return summary


def _upsert(rt: Runtime, manifest: Manifest, event: Upsert, facts: Facts) -> bool:
    """Un document nouveau ou changé : octets, ACL, ligne de manifeste. Vrai si nouveau."""
    s = rt.settings
    fetched = event.fetch()
    meta = event.meta
    layers = event.layers()
    resolved = resolve_acl(layers, public_as_unrestricted=s.public_as_unrestricted)
    raw_sha: str | None = None
    if fetched.oversize is None:
        raw_sha = sha256_hex(fetched.data)
        if not rt.store.exists(Store.raw_key(raw_sha)):
            rt.store.write(Store.raw_key(raw_sha), fetched.data)
    previous = manifest.entries.get(meta.path)
    entry = (
        previous
        if previous is not None
        else new_entry(meta.path, meta.source, meta.container)
    )
    raw_changed = previous is None or entry.get("raw_sha256") != raw_sha
    entry.update(
        title=meta.title,
        url=meta.url,
        author=meta.author,
        labels=meta.labels,
        mime=fetched.mime or meta.mime,
        modified_at=meta.modified_at,
        version=meta.version,
        raw_sha256=raw_sha,
        raw_size=fetched.oversize
        if fetched.oversize is not None
        else len(fetched.data),
        meta=meta.meta,
        deleted_at=None,
    )
    if raw_changed:
        entry["clean"] = None
    apply_acl(entry, resolved, rt.now_iso())
    manifest.entries[meta.path] = entry
    facts.document(entry)
    facts.permissions(entry)
    return previous is None


def _publish(facts: Facts, manifest: Manifest, summary: dict[str, Any]) -> bool:
    facts.run(summary)
    return facts.publish()


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("extract", run_extract, argv)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
