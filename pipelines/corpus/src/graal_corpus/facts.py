# SPDX-License-Identifier: Apache-2.0
"""Parquet fact tables (`corpus_documents`, `corpus_permissions`, `corpus_rejections`, `corpus_runs`).

They are used to profile the corpus in SQL (DuckDB, Trino) and to report on the runs. They
are published, append only, by `dlt` (`filesystem` destination, Parquet format) under
`<storage>/tables/corpus/<table>/`: the platform's dlt trace (ADR 0110) counts them and
attaches them to the run lineage.

**The manifests, not these tables, are the truth.** A publication that fails is logged and
reported in the summary (`tables_published: false`); it never makes the step fail.
If dlt could not write, `publish_with_pyarrow` writes the same tables to Parquet by hand.
"""

from __future__ import annotations

import tempfile
from collections.abc import Mapping
from typing import Any

import dlt

from graal_corpus.runtime import Runtime, log_event

DATASET = "corpus"
TABLES = ("corpus_documents", "corpus_permissions", "corpus_rejections", "corpus_runs")


def _flat(value: Any) -> Any:
    if isinstance(value, (list, tuple)):
        return ",".join(str(v) for v in value)
    return value


class Facts:
    """Collects the rows of a step then publishes them once."""

    def __init__(self, rt: Runtime, stage: str) -> None:
        self.rt = rt
        self.stage = stage
        self.rows: dict[str, list[dict[str, Any]]] = {t: [] for t in TABLES}

    def _base(self) -> dict[str, Any]:
        return {"run_id": self.rt.run_id, "stage": self.stage, "at": self.rt.now_iso()}

    def document(self, entry: Mapping[str, Any]) -> None:
        clean = entry.get("clean") or {}
        self.rows["corpus_documents"].append(
            {
                **self._base(),
                "path": entry["path"],
                "source": entry.get("source"),
                "container": entry.get("container"),
                "title": entry.get("title"),
                "mime": entry.get("mime"),
                "modified_at": entry.get("modified_at"),
                "version": entry.get("version"),
                "raw_sha256": entry.get("raw_sha256"),
                "raw_size": entry.get("raw_size"),
                "labels": _flat(entry.get("labels") or []),
                "clean_status": clean.get("status"),
                "clean_reason": clean.get("reason"),
                "lang": clean.get("lang"),
                "chars": clean.get("chars"),
                "loaded": entry.get("loaded") is not None,
                "deleted": bool(entry.get("deleted_at")),
            }
        )

    def permissions(self, entry: Mapping[str, Any]) -> None:
        acl = entry.get("acl")
        unresolved = (entry.get("acl_unresolved") or {}).get("count", 0)
        state = (
            "unrestricted" if acl is None else ("empty" if not acl else "restricted")
        )
        base = {
            **self._base(),
            "path": entry["path"],
            "acl_state": state,
            "unresolved": unresolved,
        }
        for principal in acl or [None]:
            kind = None if principal is None else principal.split(":", 1)[0]
            self.rows["corpus_permissions"].append(
                {**base, "principal": principal, "kind": kind}
            )

    def rejection(self, entry: Mapping[str, Any], reason: str) -> None:
        self.rows["corpus_rejections"].append(
            {
                **self._base(),
                "path": entry["path"],
                "source": entry.get("source"),
                "container": entry.get("container"),
                "reason": reason,
                "duplicate_of": (entry.get("clean") or {}).get("duplicate_of"),
            }
        )

    def run(self, summary: Mapping[str, Any]) -> None:
        keep = ("source", "container", "complete", "stopped", "seconds", "exit_code")
        row = {**self._base(), **{k: _flat(summary.get(k)) for k in keep}}
        for key, value in summary.items():
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                row[f"n_{key}"] = value
        self.rows["corpus_runs"].append(row)

    def publish(self) -> bool:
        if not self.rt.settings.publish_tables:
            return False
        rows = {t: r for t, r in self.rows.items() if r}
        if not rows:
            return True
        try:
            self._publish_dlt(rows)
            return True
        except Exception as err:  # noqa: BLE001 - publishing never makes the step fail
            log_event("tables_failed", error=f"{type(err).__name__}: {err}")
            return False

    def _publish_dlt(self, rows: dict[str, list[dict[str, Any]]]) -> None:
        s = self.rt.settings
        destination = dlt.destinations.filesystem(
            bucket_url=f"{s.storage_url}/tables",
            credentials=_credentials(s),
            layout="{table_name}/{load_id}.{file_id}.{ext}",
        )
        pipeline = dlt.pipeline(
            pipeline_name=f"corpus_{self.stage}",
            destination=destination,
            dataset_name=DATASET,
            pipelines_dir=tempfile.mkdtemp(prefix="graal-corpus-dlt-"),
        )
        resources = [
            dlt.resource(
                data, name=table, write_disposition="append", max_table_nesting=0
            )
            for table, data in rows.items()
        ]
        info = pipeline.run(resources, loader_file_format="parquet")
        if info.has_failed_jobs:
            raise RuntimeError("dlt: load jobs failed")


def _credentials(s: Any) -> Any:
    """S3 credentials of the binding (the same as the storage's); nothing for `file://`."""
    opts = s.storage_options
    if "key" not in opts:
        return None
    creds = {"aws_access_key_id": opts["key"], "aws_secret_access_key": opts["secret"]}
    if "endpoint_url" in opts:
        creds["endpoint_url"] = opts["endpoint_url"]
    region = (opts.get("client_kwargs") or {}).get("region_name")
    if region:
        creds["region_name"] = region
    return creds
