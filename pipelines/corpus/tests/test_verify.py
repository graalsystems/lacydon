# SPDX-License-Identifier: Apache-2.0
"""verify : les manifestes contre `GET /documents/stats`."""

from __future__ import annotations

import pytest

from graal_corpus.cli import run_stage
from graal_corpus.manifest import Manifest
from graal_corpus.settings import ConfigError
from graal_corpus.verify import run_verify
from tests.conftest import Env
from tests.flow import confluence, refresh, sharepoint
from tests.scenarios import SP_CONTAINER, seed_confluence, seed_sharepoint


def verify(env: Env, **extra: str) -> dict:  # type: ignore[type-arg]
    return run_verify(env.runtime("confluence", "ENG", **extra))


def test_no_drift_after_a_complete_load(env: Env) -> None:
    seed_confluence(env.confluence)
    seed_sharepoint(env.graph)
    confluence(env)
    sharepoint(env)
    summary = run_verify(env.runtime("", ""))
    assert summary["drift"] == [] and summary["exit_code"] == 0
    assert summary["manifest_documents"] == 8 and summary["store_documents"] == 8


def test_drift_is_detected_and_named(env: Env) -> None:
    seed_confluence(env.confluence)
    seed_sharepoint(env.graph)
    confluence(env)
    sharepoint(env)
    # Quelqu'un expire deux documents directement dans le magasin.
    for path in list(env.ecphoria.active())[:2]:
        env.ecphoria.docs()[path]["active"] = False
    summary = run_verify(env.runtime("", ""))
    assert summary["exit_code"] == 3
    scopes = {d["scope"]: (d["expected"], d["actual"]) for d in summary["drift"]}
    assert scopes["documents"] == (8, 6)
    assert any(s.startswith("source:") for s in scopes) and any(
        s.startswith("container:") for s in scopes
    )


def test_scoped_to_a_container(env: Env) -> None:
    seed_confluence(env.confluence)
    seed_sharepoint(env.graph)
    confluence(env)
    sharepoint(env)
    ok = verify(env)
    assert ok["drift"] == [] and ok["manifest_documents"] == 5
    for path in [p for p in env.ecphoria.active() if p.startswith("confluence/")][:1]:
        env.ecphoria.docs()[path]["active"] = False
    drifted = verify(env)
    assert drifted["exit_code"] == 3 and drifted["drift"][0] == {
        "scope": "container:ENG",
        "expected": 5,
        "actual": 4,
    }
    assert run_verify(env.runtime("sharepoint", SP_CONTAINER))["drift"] == []


def test_tolerance_allows_a_small_gap(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    path = next(iter(env.ecphoria.active()))
    env.ecphoria.docs()[path]["active"] = False
    assert verify(env)["exit_code"] == 3
    assert verify(env, CORPUS_VERIFY_TOLERANCE="1")["exit_code"] == 0


def test_documents_never_loaded_are_not_expected(env: Env) -> None:
    seed_confluence(env.confluence)
    from graal_corpus.extract import run_extract

    run_extract(env.runtime("confluence", "ENG"))  # extrait mais ni nettoyé ni chargé
    assert verify(env)["manifest_documents"] == 0


def _restricted_paths(env: Env) -> list[str]:
    return sorted(p for p, d in env.ecphoria.active().items() if d["acl"] is not None)


def test_restricted_agrees_after_a_complete_load(env: Env) -> None:
    seed_confluence(env.confluence)
    seed_sharepoint(env.graph)
    confluence(env)
    sharepoint(env)
    summary = run_verify(env.runtime("", ""))
    assert summary["drift"] == [] and summary["exit_code"] == 0
    assert summary["manifest_restricted"] == summary["store_restricted"]
    assert summary["manifest_restricted"] > 0  # le scénario porte bien des restrictions


def test_restricted_gap_is_a_drift_like_any_other(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    # Quelqu'un ouvre un document directement dans le magasin : le total ne bouge pas.
    target = _restricted_paths(env)[0]
    env.ecphoria.docs()[target]["acl"] = None
    summary = run_verify(env.runtime("", ""))
    scopes = {d["scope"]: (d["expected"], d["actual"]) for d in summary["drift"]}
    assert summary["exit_code"] == 3
    expected = summary["manifest_restricted"]
    assert scopes == {"restricted": (expected, expected - 1)}


def test_an_empty_acl_counts_as_restricted(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    env.confluence.add_group("g-ghost", "disparu", None)  # illisible : la page se ferme
    env.confluence.restrict("1005", groups=["g-ghost"])
    refresh(env, "confluence", "ENG")
    rt = env.runtime("", "")
    empty = [
        e
        for e in Manifest.load(rt.store, "confluence", "ENG").live().values()
        if e["acl"] == []
    ]
    assert len(empty) == 1
    assert env.ecphoria.docs()[empty[0]["path"]]["acl"] == []
    summary = run_verify(rt)
    assert summary["drift"] == [] and summary["exit_code"] == 0
    assert summary["manifest_restricted"] == summary["store_restricted"]
    assert summary["manifest_restricted"] == len(_restricted_paths(env))


def test_restricted_counts_the_loaded_acl_not_the_manifest_one(env: Env) -> None:
    """Le manifeste peut être en avance sur le magasin tant que `load` n'a pas tourné."""
    seed_confluence(env.confluence)
    confluence(env)
    rt = env.runtime("confluence", "ENG")
    manifest = Manifest.load(rt.store, "confluence", "ENG")
    entry = next(e for e in manifest.live().values() if e["acl"] is not None)
    entry["acl"] = None  # ACL calculée, pas encore chargée
    manifest.save(rt.store)
    summary = run_verify(env.runtime("", ""))
    assert summary["drift"] == [] and summary["exit_code"] == 0


def test_container_scope_does_not_compare_restricted(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    env.ecphoria.docs()[_restricted_paths(env)[0]]["acl"] = None
    assert verify(env)["drift"] == [] and verify(env)["exit_code"] == 0
    assert run_verify(env.runtime("", ""))["exit_code"] == 3  # sans périmètre : vu


def test_a_reader_key_view_fails_clearly_instead_of_reporting_drift(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    rt = env.runtime("", "", ECPHORIA_API_KEY="reader-key")
    with pytest.raises(ConfigError, match="clé de lecture seule"):
        run_verify(rt)
    assert run_stage("verify", run_verify, runtime=rt, needs_target=False) == 2
