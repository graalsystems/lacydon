# SPDX-License-Identifier: Apache-2.0
"""verify : les manifestes contre `GET /documents/stats`."""

from __future__ import annotations

from graal_corpus.verify import run_verify
from tests.conftest import Env
from tests.flow import confluence, sharepoint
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
