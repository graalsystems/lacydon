# SPDX-License-Identifier: Apache-2.0
"""Étape `acl_refresh` : les permissions seules, la tâche fréquente et bon marché.

Relit les permissions à la source (aucun corps de document), recalcule les ACL, met à jour les
manifestes et envoie `POST /documents/acl`. C'est elle qui fait disparaître vite un droit révoqué :
le contenu n'est ni redécoupé ni réencodé. Elle constate aussi les pages disparues (suppression =
perte d'accès) et rejoue la règle des ACL égales sur les doublons, puisqu'un changement d'ACL peut
rendre distincts deux documents jusque-là équivalents.

Si la source ne répond pas (jeton expiré, erreur), le manifeste n'est pas modifié : l'ACL déjà chargée
reste celle d'avant, jamais une ACL devinée. L'exécution échoue (code 1) pour que cela se voie.
"""

from __future__ import annotations

import sys
from collections.abc import Sequence
from typing import Any

from graal_corpus.acl import resolve_acl
from graal_corpus.clean import apply_dedupe
from graal_corpus.cli import run_stage
from graal_corpus.extract import apply_acl
from graal_corpus.facts import Facts
from graal_corpus.load import EcphoriaClient, load_manifest, make_client
from graal_corpus.manifest import Manifest
from graal_corpus.runtime import Runtime, log_event
from graal_corpus.storage import Store


def run_acl_refresh(
    rt: Runtime, client: EcphoriaClient | None = None
) -> dict[str, Any]:
    with rt.container_lock("acl_refresh"):
        return _refresh(rt, client or make_client(rt))


def _refresh(rt: Runtime, client: EcphoriaClient) -> dict[str, Any]:
    s = rt.settings
    source, binding, api = rt.build_source()
    deadline = rt.deadline(binding)
    facts = Facts(rt, "acl_refresh")
    manifest = Manifest.load(rt.store, s.source, s.container)
    now = rt.now_iso()
    checked = changed = removed = 0
    stopped: str | None = None
    # Lecture complète d'abord : si la source échoue, rien n'est modifié.
    # Le curseur de `extract` n'est que lu (existence des fichiers SharePoint) : jamais écrit ici.
    state = rt.store.read_json(Store.state_key(s.source, s.container), {}) or {}
    results: list[tuple[str, Any]] = []
    for path, layers in source.refresh(
        s.container, manifest.live(), scan_state=state.get("scan") or {}
    ):
        if deadline.expired():
            stopped = deadline.reason
            break
        results.append((path, layers))
    for path, layers in results:
        entry = manifest.entries[path]
        checked += 1
        if layers is None:
            entry["deleted_at"] = now
            removed += 1
            facts.document(entry)
            continue
        resolved = resolve_acl(layers, public_as_unrestricted=s.public_as_unrestricted)
        if apply_acl(entry, resolved, now):
            changed += 1
            facts.permissions(entry)
    rededuped = apply_dedupe(manifest, s, now)
    loaded = load_manifest(rt, manifest, client, deadline, facts)
    manifest.save(rt.store)
    unresolved_docs = sum(
        1
        for e in manifest.live().values()
        if (e.get("acl_unresolved") or {}).get("count")
    )
    empty_docs = sum(1 for e in manifest.live().values() if e.get("acl") == [])
    complete = (
        stopped is None
        and source.complete
        and loaded["stopped"] is None
        and loaded["failed_requests"] == 0
    )
    summary: dict[str, Any] = {
        "stage": "acl_refresh",
        "source": s.source,
        "container": s.container,
        "run_id": rt.run_id,
        "complete": complete,
        "stopped": stopped or loaded["stopped"],
        "seconds": round(rt.clock() - deadline.started, 1),
        "checked": checked,
        "acl_changed": changed,
        "removed": removed,
        "dedupe_changed": len(rededuped),
        "acl_empty": empty_docs,
        "acl_unresolved_docs": unresolved_docs,
        "source_requests": api.requests,
        "ignored_sharing_links": getattr(source, "ignored_links", 0),
        **{f"load_{k}": v for k, v in loaded.items()},
        "exit_code": 1 if loaded["failed_requests"] else 0,
    }
    facts.run(summary)
    summary["tables_published"] = facts.publish()
    log_event(
        "acl_refresh_done",
        **{k: v for k, v in summary.items() if k != "load_error_samples"},
    )
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("acl_refresh", run_acl_refresh, argv)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
