# SPDX-License-Identifier: Apache-2.0
"""Étape `load` : n'envoie à Ecphoria que ce qui a changé, et sait rejouer à tout moment.

Le manifeste porte, pour chaque document chargé, trois empreintes (`loaded`) : contenu Markdown,
ACL, facettes. Le plan d'une exécution se déduit de leur comparaison avec l'état courant :

    contenu ou facettes changés, jamais chargé   POST /documents/batch   (<= 200 documents, <= 8 Mo)
    ACL seule changée                            POST /documents/acl     (ni découpage ni embeddings)
    supprimé, ou devenu rejeté                   POST /documents/expire

Ordre d'exécution : ACL d'abord (une révocation passe avant tout le reste), puis expirations, puis
contenus. Une erreur par document, dans la réponse d'un lot, est consignée (`load_error`) et rejouée
à l'exécution suivante ; une requête qui échoue en bloc n'arrête pas les autres lots. Une seconde
exécution sans changement à la source n'envoie rien.
"""

from __future__ import annotations

import json
import sys
from collections.abc import Sequence
from dataclasses import dataclass, field
from typing import Any

from graal_corpus.acl import acl_digest
from graal_corpus.cli import run_stage
from graal_corpus.deadline import Deadline
from graal_corpus.facts import Facts
from graal_corpus.httpapi import Api, ApiError
from graal_corpus.manifest import Entry, Manifest
from graal_corpus.runtime import Runtime, log_event
from graal_corpus.storage import Store
from graal_corpus.util import digest_of

SAVE_EVERY_BATCHES = 10
ENVELOPE_BYTES = 2048
ERROR_SAMPLES = 10


def facets_of(entry: Entry) -> dict[str, Any]:
    clean = entry.get("clean") or {}
    facets: dict[str, Any] = {
        "source": entry.get("source"),
        "container": entry.get("container"),
        "title": entry.get("title"),
        "url": entry.get("url"),
        "author": entry.get("author"),
        "labels": entry.get("labels") or None,
        "mime": entry.get("mime"),
        "lang": clean.get("lang"),
        "modified_at": entry.get("modified_at"),
    }
    return {k: v for k, v in facets.items() if v not in (None, "", [])}


def digests_of(entry: Entry) -> dict[str, str]:
    clean = entry.get("clean") or {}
    return {
        "content_sha256": str(clean.get("markdown_sha256")),
        "acl_sha256": acl_digest(entry.get("acl")),
        "facets_sha256": digest_of(facets_of(entry)),
    }


@dataclass
class Plan:
    content: list[str] = field(default_factory=list)
    acl: list[str] = field(default_factory=list)
    expire: list[str] = field(default_factory=list)
    unchanged: int = 0


def plan_load(manifest: Manifest) -> Plan:
    plan = Plan()
    for path in sorted(manifest.entries):
        entry = manifest.entries[path]
        loaded = entry.get("loaded")
        ok = (
            not entry.get("deleted_at")
            and (entry.get("clean") or {}).get("status") == "ok"
        )
        if not ok:
            if loaded is not None:
                plan.expire.append(path)
            continue
        current = digests_of(entry)
        if loaded is None or loaded.get("content_sha256") != current["content_sha256"]:
            plan.content.append(path)
        elif loaded.get("facets_sha256") != current["facets_sha256"]:
            plan.content.append(path)
        elif loaded.get("acl_sha256") != current["acl_sha256"]:
            plan.acl.append(path)
        else:
            plan.unchanged += 1
    return plan


class EcphoriaClient:
    """Les trois routes d'écriture et les statistiques du contrat C3."""

    def __init__(
        self, api: Api, base_url: str, project: str, target_chars: int
    ) -> None:
        self.api = api
        self.base = base_url.rstrip("/") + "/api/v1"
        self.project = project
        self.target_chars = target_chars

    def batch(self, documents: list[dict[str, Any]]) -> dict[str, Any]:
        body = {
            "project": self.project,
            "target_chars": self.target_chars,
            "documents": documents,
        }
        result: dict[str, Any] = self.api.post_json(
            f"{self.base}/documents/batch", body
        )
        return result

    def acl(self, updates: list[dict[str, Any]]) -> dict[str, Any]:
        body = {"project": self.project, "updates": updates}
        result: dict[str, Any] = self.api.post_json(f"{self.base}/documents/acl", body)
        return result

    def expire(self, paths: list[str]) -> dict[str, Any]:
        body = {"project": self.project, "paths": paths}
        result: dict[str, Any] = self.api.post_json(
            f"{self.base}/documents/expire", body
        )
        return result

    def stats(self) -> dict[str, Any]:
        result: dict[str, Any] = self.api.get_json(
            f"{self.base}/documents/stats", {"project": self.project}
        )
        return result


def make_client(rt: Runtime) -> EcphoriaClient:
    binding = rt.settings.ecphoria_binding()
    api = rt.api("ecphoria", binding)
    return EcphoriaClient(
        api, binding.base_url, rt.settings.project, rt.settings.target_chars
    )


def _document_payload(rt: Runtime, entry: Entry) -> dict[str, Any]:
    markdown = rt.store.read(Store.clean_key(entry["path"])).decode("utf-8")
    return {
        "path": entry["path"],
        "content": markdown,
        "valid_from": entry.get("modified_at"),
        "acl": entry.get("acl"),
        "facets": facets_of(entry),
        "metadata": {
            "provenance": {"source": f"{entry.get('source')}:{entry.get('container')}"},
            "version": entry.get("version"),
            "raw_sha256": entry.get("raw_sha256"),
        },
    }


def _size(document: dict[str, Any]) -> int:
    return len(json.dumps(document, ensure_ascii=False).encode("utf-8"))


def load_manifest(
    rt: Runtime,
    manifest: Manifest,
    client: EcphoriaClient,
    deadline: Deadline,
    facts: Facts,
    *,
    only: Sequence[str] = ("acl", "expire", "content"),
) -> dict[str, Any]:
    """Applique le plan au magasin et met à jour `loaded` du manifeste (sans l'écrire en fin)."""
    s = rt.settings
    plan = plan_load(manifest)
    out: dict[str, Any] = {
        "unchanged": plan.unchanged,
        "sent_documents": 0,
        "acl_updates": 0,
        "expired_documents": 0,
        "batches": 0,
        "document_errors": 0,
        "failed_requests": 0,
        "stopped": None,
        "error_samples": [],
    }
    since_save = 0

    def note_error(path: str, error: str) -> None:
        manifest.entries[path]["load_error"] = {
            "at": rt.now_iso(),
            "error": error[:500],
        }
        out["document_errors"] += 1
        if len(out["error_samples"]) < ERROR_SAMPLES:
            out["error_samples"].append(f"{path}: {error}"[:300])

    def checkpoint(force: bool = False) -> None:
        nonlocal since_save
        since_save += 1
        if force or since_save >= SAVE_EVERY_BATCHES:
            manifest.save(rt.store)
            since_save = 0

    def stop() -> bool:
        if deadline.expired():
            out["stopped"] = deadline.reason
            return True
        return False

    # 1. ACL seules : une révocation passe avant tout le reste ---------------------------------
    if "acl" in only:
        for start in range(0, len(plan.acl), s.acl_batch):
            if stop():
                break
            paths = plan.acl[start : start + s.acl_batch]
            updates = [
                {"path": p, "acl": manifest.entries[p].get("acl")} for p in paths
            ]
            try:
                response = client.acl(updates)
            except ApiError as err:
                out["failed_requests"] += 1
                log_event("acl_failed", error=str(err)[:300])
                continue
            unknown = set(response.get("unknown_paths") or [])
            for p in paths:
                entry = manifest.entries[p]
                if p in unknown:
                    # Le magasin ne connaît pas ce document : il faut le renvoyer en entier.
                    entry["loaded"] = None
                    note_error(p, "unknown_path")
                    continue
                entry["loaded"] = {
                    **entry["loaded"],
                    "acl_sha256": digests_of(entry)["acl_sha256"],
                    "at": rt.now_iso(),
                }
                entry["load_error"] = None
            out["acl_updates"] += len(paths) - len(unknown & set(paths))
            checkpoint()

    # 2. Expirations ---------------------------------------------------------------------------
    if "expire" in only:
        for start in range(0, len(plan.expire), s.expire_batch):
            if stop():
                break
            paths = plan.expire[start : start + s.expire_batch]
            try:
                client.expire(paths)
            except ApiError as err:
                out["failed_requests"] += 1
                log_event("expire_failed", error=str(err)[:300])
                continue
            for p in paths:
                manifest.entries[p]["loaded"] = None
                manifest.entries[p]["load_error"] = None
            out["expired_documents"] += len(paths)
            checkpoint()

    # 3. Contenus, par lots bornés en nombre et en octets --------------------------------------
    if "content" in only:
        pending = list(plan.content)
        while pending and not stop():
            batch: list[dict[str, Any]] = []
            size = ENVELOPE_BYTES
            taken = 0
            for path in pending:
                entry = manifest.entries[path]
                try:
                    doc = _document_payload(rt, entry)
                except (FileNotFoundError, OSError) as err:
                    taken += 1
                    note_error(path, f"clean_missing: {err}")
                    continue
                doc_size = _size(doc)
                if doc_size + ENVELOPE_BYTES > s.batch_bytes:
                    taken += 1
                    note_error(path, f"too_large_for_batch: {doc_size} octets")
                    continue
                if batch and (
                    len(batch) >= s.batch_docs or size + doc_size > s.batch_bytes
                ):
                    break
                batch.append(doc)
                size += doc_size
                taken += 1
            pending = pending[taken:]
            if not batch:
                continue
            sent = {d["path"]: digests_of(manifest.entries[d["path"]]) for d in batch}
            try:
                response = client.batch(batch)
            except ApiError as err:
                out["failed_requests"] += 1
                log_event("batch_failed", error=str(err)[:300], documents=len(batch))
                continue
            out["batches"] += 1
            errored = {
                e.get("path"): str(e.get("error")) for e in response.get("errors") or []
            }
            done = {r.get("path") for r in response.get("results") or []}
            for path, digest in sent.items():
                entry = manifest.entries[path]
                if path in errored:
                    note_error(path, errored[path])
                elif path in done:
                    entry["loaded"] = {**digest, "at": rt.now_iso()}
                    entry["load_error"] = None
                    out["sent_documents"] += 1
                else:
                    note_error(path, "absent de la réponse du lot")
            checkpoint()
    checkpoint(force=True)
    for path in plan.content + plan.acl + plan.expire:
        facts.document(manifest.entries[path])
    return out


def run_load(rt: Runtime, client: EcphoriaClient | None = None) -> dict[str, Any]:
    with rt.container_lock("load"):
        return _load(rt, client or make_client(rt))


def _load(rt: Runtime, client: EcphoriaClient) -> dict[str, Any]:
    s = rt.settings
    deadline = rt.deadline()
    facts = Facts(rt, "load")
    manifest = Manifest.load(rt.store, s.source, s.container)
    result = load_manifest(rt, manifest, client, deadline, facts)
    manifest.save(rt.store)
    complete = result["stopped"] is None and result["failed_requests"] == 0
    summary: dict[str, Any] = {
        "stage": "load",
        "source": s.source,
        "container": s.container,
        "run_id": rt.run_id,
        "complete": complete,
        "seconds": round(rt.clock() - deadline.started, 1),
        **result,
        "api_requests": client.api.requests,
        "api_retries": client.api.retries,
        "exit_code": 1 if result["failed_requests"] else 0,
    }
    facts.run(summary)
    summary["tables_published"] = facts.publish()
    log_event("load_done", **{k: v for k, v in summary.items() if k != "error_samples"})
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("load", run_load, argv)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
