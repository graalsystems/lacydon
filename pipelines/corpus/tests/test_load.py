# SPDX-License-Identifier: Apache-2.0
"""Chargement : ne renvoyer que ce qui a changé, par la bonne route, et rejouer sans risque."""

from __future__ import annotations

import json

import httpx
import pytest

from graal_corpus.clean import run_clean
from graal_corpus.extract import run_extract
from graal_corpus.load import plan_load, run_load
from graal_corpus.manifest import Manifest
from tests.conftest import T0, Env, manifest_of
from tests.flow import confluence
from tests.helpers import seed
from tests.scenarios import prose, seed_confluence

HOST = "acme.atlassian.net"


def path(page_id: str) -> str:
    return f"confluence/{HOST}/ENG/{page_id}"


def test_first_load_sends_content_acl_and_facets(env: Env) -> None:
    seed_confluence(env.confluence)
    out = confluence(env)
    assert out["load"]["sent_documents"] == 5 and out["load"]["complete"] is True
    docs = env.ecphoria.active()
    assert sorted(docs) == [path(i) for i in ("1001", "1002", "1003", "1004", "1005")]
    secret = docs[path("1003")]
    assert secret["acl"] == ["user:alice@x.fr"]
    assert (
        secret["facets"]["source"] == "confluence"
        and secret["facets"]["container"] == "ENG"
    )
    assert secret["facets"]["title"] == "Salaires" and secret["facets"]["lang"] == "fr"
    assert secret["facets"]["modified_at"] == "2026-11-30T10:00:00Z"
    assert secret["valid_from"] == "2026-11-30T10:00:00Z"
    assert docs[path("1001")]["facets"]["labels"] == ["onboarding", "public"]
    assert docs[path("1001")]["content"].startswith("# Accueil")


def test_second_run_without_source_change_sends_nothing(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    requests = list(env.ecphoria.requests)
    again = confluence(env)
    assert again["load"]["sent_documents"] == 0 and again["load"]["unchanged"] == 5
    assert env.ecphoria.requests == requests  # pas une seule requête de plus


def test_changed_content_is_the_only_thing_resent(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.confluence.edit_page(
        ids["plain"], f"<h1>Runbook</h1><p>{prose('Runbook révisé')}</p>"
    )
    out = confluence(env)
    assert out["load"]["sent_documents"] == 1
    assert env.ecphoria.sent_content[path(ids["plain"])] == 2
    assert env.ecphoria.sent_content[path(ids["home"])] == 1


def test_acl_only_change_uses_the_acl_route_and_resends_no_content(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    assert (
        env.ecphoria.visible_paths(["user:bob@x.fr"]) == set()
    )  # bob a un email masqué
    env.confluence.restrict(ids["plain"], users=["u-alice"])
    # La restriction ne change pas la version de la page : seul acl_refresh la voit.
    from tests.flow import refresh

    summary = refresh(env, "confluence", "ENG")
    assert summary["acl_changed"] == 1
    assert env.ecphoria.requests[-1][0] == "acl"
    assert env.ecphoria.sent_content[path(ids["plain"])] == 1
    assert env.ecphoria.active()[path(ids["plain"])]["acl"] == ["user:alice@x.fr"]


def test_deleted_page_is_expired(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.confluence.delete_page(ids["home"])
    out = confluence(env)
    assert out["load"]["expired_documents"] == 1
    assert path(ids["home"]) not in env.ecphoria.active()
    again = confluence(env)
    assert again["load"]["expired_documents"] == 0  # une seule fois


def test_a_document_that_becomes_rejected_is_expired(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.confluence.edit_page(ids["plain"], "<p>vide</p>")
    out = confluence(env)
    assert out["clean"]["rejections"] == {"too_short": 1}
    assert out["load"]["expired_documents"] == 1
    assert path(ids["plain"]) not in env.ecphoria.active()


def test_per_document_errors_are_recorded_and_retried_next_run(env: Env) -> None:
    seed_confluence(env.confluence)
    env.ecphoria.fail_paths = {path("1002")}
    first = confluence(env)
    assert (
        first["load"]["sent_documents"] == 4 and first["load"]["document_errors"] == 1
    )
    assert first["load"]["complete"] is True and first["load"]["exit_code"] == 0
    entry = manifest_of(env, "confluence", "ENG")[path("1002")]
    assert entry["loaded"] is None and "échec injecté" in entry["load_error"]["error"]
    env.ecphoria.fail_paths = set()
    second = confluence(env)
    assert (
        second["load"]["sent_documents"] == 1 and second["load"]["document_errors"] == 0
    )
    assert path("1002") in env.ecphoria.active()
    assert manifest_of(env, "confluence", "ENG")[path("1002")]["load_error"] is None
    assert env.ecphoria.sent_content[path("1001")] == 1  # les autres : jamais renvoyés


def test_a_failed_request_does_not_mark_documents_as_loaded(env: Env) -> None:
    seed_confluence(env.confluence)
    env.ecphoria.inject["batch"] = [500] * 20  # au-delà des reprises
    out = confluence(env)
    assert out["load"]["failed_requests"] == 1 and out["load"]["exit_code"] == 1
    assert out["load"]["complete"] is False and env.ecphoria.active() == {}
    assert all(
        e["loaded"] is None for e in manifest_of(env, "confluence", "ENG").values()
    )
    env.ecphoria.inject["batch"] = []
    retry = confluence(env)
    assert retry["load"]["sent_documents"] == 5 and retry["load"]["exit_code"] == 0


def test_unknown_path_on_acl_update_resends_the_content(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.ecphoria.docs()[path(ids["plain"])]["active"] = (
        False  # expiré côté magasin, à notre insu
    )
    env.confluence.restrict(ids["plain"], users=["u-alice"])
    from tests.flow import refresh

    first = refresh(env, "confluence", "ENG")
    assert first["load_document_errors"] == 1
    again = confluence(env)
    assert again["load"]["sent_documents"] == 1
    assert env.ecphoria.active()[path(ids["plain"])]["acl"] == ["user:alice@x.fr"]


def test_acl_updates_go_before_contents(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.confluence.restrict(ids["plain"], users=["u-alice"])
    env.confluence.edit_page(
        ids["home"], f"<h1>Accueil</h1><p>{prose('Accueil neuf')}</p>"
    )
    run_extract(env.runtime("confluence", "ENG"))
    run_clean(env.runtime("confluence", "ENG"))
    before = len(env.ecphoria.requests)
    from tests.flow import refresh

    refresh(env, "confluence", "ENG")
    routes = [r for r, *_ in env.ecphoria.requests[before:]]
    assert routes == ["acl", "batch"]


def _many(env: Env, n: int) -> None:
    rt = env.runtime("confluence", "ENG")
    seed(
        rt,
        [
            {
                "path": f"confluence/h/ENG/{i:04d}",
                "data": prose(f"Sujet {i}").encode(),
                "name": f"{i}.md",
                "acl": ["org:all"],
            }
            for i in range(n)
        ],
    )
    run_clean(rt)


def test_batches_never_exceed_200_documents(env: Env) -> None:
    _many(env, 250)
    out = run_load(env.runtime("confluence", "ENG"))
    sizes = [n for route, _, n in env.ecphoria.requests if route == "batch"]
    assert out["sent_documents"] == 250
    assert sizes == [200, 50]


def test_batches_never_exceed_the_byte_budget(env: Env) -> None:
    _many(env, 30)
    seen: list[int] = []
    inner = env.ecphoria.transport()

    def spy(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/batch"):
            seen.append(len(request.content))
        return inner.handle_request(request)

    out = run_load(
        env.runtime(
            "confluence",
            "ENG",
            ecphoria=httpx.MockTransport(spy),
            CORPUS_LOAD_BATCH_MB="0.004",
        )
    )
    assert out["sent_documents"] == 30
    assert len(seen) > 5 and max(seen) <= 0.004 * 1024 * 1024


def test_document_larger_than_a_whole_batch_is_reported_not_sent(env: Env) -> None:
    _many(env, 3)
    out = run_load(env.runtime("confluence", "ENG", CORPUS_LOAD_BATCH_MB="0.002"))
    assert out["document_errors"] == 3 and out["sent_documents"] == 0
    assert "too_large_for_batch" in out["error_samples"][0]


def test_run_stopped_by_the_time_box_resumes(env: Env) -> None:
    _many(env, 30)

    class Clock:
        def __call__(self) -> float:
            return T0 + (3600 if len(env.ecphoria.requests) >= 1 else 0)

    first = run_load(
        env.runtime("confluence", "ENG", clock=Clock(), CORPUS_LOAD_BATCH_DOCS="10")
    )
    assert first["complete"] is False and first["stopped"] == "time_box"
    assert first["sent_documents"] == 10
    second = run_load(env.runtime("confluence", "ENG", CORPUS_LOAD_BATCH_DOCS="10"))
    assert second["complete"] is True and second["sent_documents"] == 20
    assert set(env.ecphoria.sent_content.values()) == {1}


def test_reader_key_cannot_write(env: Env) -> None:
    _many(env, 2)
    out = run_load(env.runtime("confluence", "ENG", ECPHORIA_API_KEY="reader-key"))
    assert out["failed_requests"] == 1 and out["exit_code"] == 1


def test_plan_is_pure_and_distinguishes_the_three_routes(env: Env) -> None:
    _many(env, 3)
    manifest = Manifest.load(
        env.runtime("confluence", "ENG").store, "confluence", "ENG"
    )
    plan = plan_load(manifest)
    assert len(plan.content) == 3 and plan.acl == [] and plan.expire == []
    json.dumps(plan.__dict__)  # sérialisable
    with pytest.raises(AssertionError):
        assert plan.unchanged == 3


def test_plan_resends_content_when_only_the_markdown_changed() -> None:
    """Sans changement de facettes ni d'ACL, un Markdown différent doit quand même repartir."""
    from graal_corpus.load import digests_of

    entry = {
        "path": "confluence/h/ENG/1",
        "source": "confluence",
        "container": "ENG",
        "title": "t",
        "acl": ["user:a@x.fr"],
        "clean": {"status": "ok", "markdown_sha256": "new"},
    }
    old = digests_of({**entry, "clean": {"status": "ok", "markdown_sha256": "old"}})
    entry["loaded"] = old
    manifest = Manifest("confluence", "ENG", {entry["path"]: entry})
    plan = plan_load(manifest)
    assert plan.content == [entry["path"]]
    assert plan.acl == [] and plan.unchanged == 0
