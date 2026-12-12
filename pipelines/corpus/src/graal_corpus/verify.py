# SPDX-License-Identifier: Apache-2.0
"""Étape `verify` : les manifestes disent N documents chargés, le magasin en a-t-il N ?

Compare les comptes déduits des manifestes (documents vivants, acceptés, chargés) à
`GET /api/v1/documents/stats` : total, par source, par conteneur. Un écart supérieur à
`CORPUS_VERIFY_TOLERANCE` (0 par défaut) est une dérive : liste écrite dans le résumé, code de sortie 3.

Sans `CORPUS_SOURCE`/`CORPUS_CONTAINER`, tous les manifestes du stockage sont comptés et le total du
projet est comparé ; avec, seul ce conteneur l'est (`by_container`). `restricted` n'est pas comparé :
le contrat C3 ne dit pas s'il compte des documents ou des sections.
"""

from __future__ import annotations

import sys
from collections import Counter
from collections.abc import Sequence
from typing import Any

from graal_corpus.cli import run_stage
from graal_corpus.load import EcphoriaClient, make_client
from graal_corpus.runtime import Runtime, log_event

TOP_CONTAINERS = 50


def expected_counts(rt: Runtime) -> tuple[int, Counter[str], Counter[str]]:
    total = 0
    by_source: Counter[str] = Counter()
    by_container: Counter[str] = Counter()
    s = rt.settings
    for key in rt.store.list("manifests"):
        if not key.endswith(".jsonl"):
            continue
        _, source, _name = key.split("/", 2)
        entries = list(rt.store.read_jsonl(key))
        for entry in entries:
            if (
                s.container
                and s.source
                and (entry["source"], entry["container"])
                != (
                    s.source,
                    s.container,
                )
            ):
                continue
            if entry.get("deleted_at") or entry.get("loaded") is None:
                continue
            if (entry.get("clean") or {}).get("status") != "ok":
                continue
            total += 1
            by_source[entry["source"]] += 1
            by_container[entry["container"]] += 1
    return total, by_source, by_container


def run_verify(rt: Runtime, client: EcphoriaClient | None = None) -> dict[str, Any]:
    s = rt.settings
    client = client or make_client(rt)
    stats = client.stats()
    total, by_source, by_container = expected_counts(rt)
    scoped = bool(s.container and s.source)
    drift: list[dict[str, Any]] = []

    def compare(scope: str, expected: int, actual: int) -> None:
        if abs(expected - actual) > s.verify_tolerance:
            drift.append({"scope": scope, "expected": expected, "actual": actual})

    actual_containers: dict[str, int] = dict(stats.get("by_container") or {})
    if scoped:
        compare(
            f"container:{s.container}",
            total,
            int(actual_containers.get(s.container, 0)),
        )
    else:
        compare("documents", total, int(stats.get("documents", 0)))
        actual_sources: dict[str, int] = dict(stats.get("by_source") or {})
        for source in sorted(set(by_source) | set(actual_sources)):
            compare(
                f"source:{source}",
                by_source[source],
                int(actual_sources.get(source, 0)),
            )
        truncated = len(actual_containers) >= TOP_CONTAINERS
        for container in sorted(set(by_container) | set(actual_containers)):
            if truncated and container not in actual_containers:
                continue  # `by_container` ne garde que les 50 premiers
            compare(
                f"container:{container}",
                by_container[container],
                int(actual_containers.get(container, 0)),
            )
    summary: dict[str, Any] = {
        "stage": "verify",
        "source": s.source or None,
        "container": s.container or None,
        "run_id": rt.run_id,
        "complete": True,
        "manifest_documents": total,
        "store_documents": stats.get("documents"),
        "drift": drift,
        "exit_code": 3 if drift else 0,
    }
    log_event("verify_done", ok=not drift, drift=len(drift))
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("verify", run_verify, argv, needs_target=False)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
