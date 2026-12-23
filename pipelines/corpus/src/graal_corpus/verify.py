# SPDX-License-Identifier: Apache-2.0
"""Step `verify`: the manifests say N documents are loaded, does the store have N?

Compares the counts derived from the manifests (documents that are live, accepted, loaded) with
`GET /api/v1/documents/stats`: total, per source, per container, and `restricted`. A gap larger
than `CORPUS_VERIFY_TOLERANCE` (0 by default) is a drift: list written in the summary, exit
code 3.

Without `CORPUS_SOURCE`/`CORPUS_CONTAINER`, all the manifests of the storage are counted and the project
total is compared, `restricted` included; with them, only this container is (`by_container`), without
`restricted`: the statistics have none per container.

`restricted` counts (distinct) documents whose ACL is not null; an empty ACL `[]` (nobody
sees it) counts as restricted. On the manifest side, the **loaded** ACL is counted (the
`loaded.acl_sha256` digest), not that of the manifest, which may be ahead as long as `load` has not run.

These complete counts are served to the write, service and administration keys. A read-only
key only sees unrestricted documents: `documents` and `restricted` are truncated there. `verify`
therefore requires the write key; if the counts are those of a reader's view, it fails as a
configuration error (code 2) rather than report a drift that does not exist.
"""

from __future__ import annotations

import sys
from collections import Counter
from collections.abc import Sequence
from typing import Any

from graal_corpus.acl import acl_digest
from graal_corpus.cli import run_stage
from graal_corpus.load import EcphoriaClient, make_client
from graal_corpus.runtime import Runtime, log_event
from graal_corpus.settings import ConfigError

TOP_CONTAINERS = 50


UNRESTRICTED_DIGEST = acl_digest(None)


def expected_counts(rt: Runtime) -> tuple[int, Counter[str], Counter[str], int]:
    """Documents that are live, loaded and accepted: total, per source, per container, restricted.

    Restricted: the loaded ACL is not `None` (`[]` is one, the most closed).
    """
    total = 0
    restricted = 0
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
            if (entry["loaded"] or {}).get("acl_sha256") != UNRESTRICTED_DIGEST:
                restricted += 1
            by_source[entry["source"]] += 1
            by_container[entry["container"]] += 1
    return total, by_source, by_container, restricted


def _is_reader_view(
    total: int, restricted: int, documents: int, actual_restricted: int, tolerance: int
) -> bool:
    """The store answers as to a reader: no restricted ones, and exactly the restricted ones fewer."""
    return (
        restricted > tolerance
        and actual_restricted == 0
        and abs((total - restricted) - documents) <= tolerance
    )


def run_verify(rt: Runtime, client: EcphoriaClient | None = None) -> dict[str, Any]:
    s = rt.settings
    client = client or make_client(rt)
    stats = client.stats()
    total, by_source, by_container, restricted = expected_counts(rt)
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
        actual_documents = int(stats.get("documents", 0))
        actual_restricted = int(stats.get("restricted", 0))
        if _is_reader_view(
            total, restricted, actual_documents, actual_restricted, s.verify_tolerance
        ):
            raise ConfigError(
                "the Ecphoria accounts are those of a read-only key (no restricted "
                f"document, {restricted} expected, and {total - actual_documents} documents "
                "fewer than expected): verify requires the write key (`destination` role of the "
                "ECPHORIA binding), read-only does not see the restricted documents"
            )
        compare("documents", total, actual_documents)
        compare("restricted", restricted, actual_restricted)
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
                continue  # `by_container` only keeps the first 50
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
        "manifest_restricted": restricted,
        "store_documents": stats.get("documents"),
        "store_restricted": stats.get("restricted"),
        "drift": drift,
        "exit_code": 3 if drift else 0,
    }
    log_event("verify_done", ok=not drift, drift=len(drift))
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    return run_stage("verify", run_verify, argv, needs_target=False)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
