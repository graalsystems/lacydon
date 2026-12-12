# SPDX-License-Identifier: Apache-2.0
"""Tables de faits Parquet publiées par dlt."""

from __future__ import annotations

import pyarrow.parquet as pq
import pytest

from graal_corpus.facts import Facts
from tests.conftest import Env
from tests.flow import confluence
from tests.scenarios import seed_confluence

TABLES = ("corpus_documents", "corpus_permissions", "corpus_rejections", "corpus_runs")


def read(env: Env, table: str) -> list[dict]:  # type: ignore[type-arg]
    root = env.tmp / "store" / "tables" / "corpus" / table
    rows: list[dict] = []  # type: ignore[type-arg]
    for f in sorted(root.glob("*.parquet")):
        rows.extend(pq.read_table(f).to_pylist())
    return rows


def test_each_stage_appends_parquet_tables_through_dlt(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    env.confluence.edit_page(ids["plain"], "<p>vide</p>")
    out = confluence(env, CORPUS_TABLES="1", RUNTIME__DLTHUB_TELEMETRY="false")
    assert all(out[s]["tables_published"] for s in out)
    documents = read(env, "corpus_documents")
    assert {r["stage"] for r in documents} == {"extract", "clean", "load"}
    extracted = [r for r in documents if r["stage"] == "extract"]
    assert len(extracted) == 5 and {r["source"] for r in extracted} == {"confluence"}
    assert any(
        r["clean_reason"] == "too_short" for r in documents if r["stage"] == "clean"
    )
    permissions = read(env, "corpus_permissions")
    secret = [r for r in permissions if r["path"].endswith("/1003")]
    assert [r["principal"] for r in secret] == ["user:alice@x.fr"]
    assert secret[0]["acl_state"] == "restricted" and secret[0]["kind"] == "user"
    rejections = read(env, "corpus_rejections")
    assert [(r["reason"]) for r in rejections] == ["too_short"]
    runs = read(env, "corpus_runs")
    assert sorted(r["stage"] for r in runs) == ["clean", "extract", "load"]
    load = next(r for r in runs if r["stage"] == "load")
    assert load["n_sent_documents"] == 4 and load["complete"] in (True, "True")


def test_tables_are_append_only(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env, CORPUS_TABLES="1")
    first = len(read(env, "corpus_runs"))
    confluence(env, CORPUS_TABLES="1")
    assert (
        len(read(env, "corpus_runs")) == first + 3
    )  # une ligne par étape et par exécution


def test_a_publication_failure_never_fails_the_stage(
    env: Env, monkeypatch: pytest.MonkeyPatch
) -> None:
    seed_confluence(env.confluence)

    def boom(self, rows):  # type: ignore[no-untyped-def]
        raise RuntimeError("destination indisponible")

    monkeypatch.setattr(Facts, "_publish_dlt", boom)
    out = confluence(env, CORPUS_TABLES="1")
    assert (
        out["extract"]["tables_published"] is False
        and out["load"]["sent_documents"] == 5
    )
    assert not (env.tmp / "store" / "tables").exists()


def test_tables_can_be_switched_off(env: Env) -> None:
    seed_confluence(env.confluence)
    out = confluence(env, CORPUS_TABLES="0")
    assert out["extract"]["tables_published"] is False
    assert not (env.tmp / "store" / "tables").exists()
