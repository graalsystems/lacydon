# SPDX-License-Identifier: Apache-2.0
"""Extraction Confluence : pagination, détection de changement, suppression, permissions."""

from __future__ import annotations

import httpx
import pytest

from graal_corpus.extract import run_extract
from graal_corpus.settings import ConfigError, Settings
from tests.conftest import Env, manifest_of
from tests.scenarios import seed_confluence

HOST = "acme.atlassian.net"


def path(page_id: str) -> str:
    return f"confluence/{HOST}/ENG/{page_id}"


def extract(env: Env, **extra: str) -> dict:  # type: ignore[type-arg]
    return run_extract(env.runtime("confluence", "ENG", **extra))


def test_pages_are_paginated_stored_and_described(env: Env) -> None:
    seed_confluence(env.confluence)
    summary = extract(env)
    assert summary["complete"] is True
    assert summary["new"] == 5 and summary["documents"] == 5
    assert env.confluence.calls["space_pages"] == 3  # 5 pages, 2 par page d'API
    entries = manifest_of(env, "confluence", "ENG")
    assert sorted(entries) == [
        path(i) for i in ("1001", "1002", "1003", "1004", "1005")
    ]
    home = entries[path("1001")]
    assert home["title"] == "Accueil"
    assert home["url"] == f"https://{HOST}/wiki/spaces/ENG/pages/1001"
    assert home["labels"] == ["onboarding", "public"]
    assert home["author"] == "Auteur Page"
    assert home["version"] == "1" and home["mime"] == "text/html"
    assert home["modified_at"] == "2026-11-30T10:00:00Z"
    rt = env.runtime("confluence", "ENG")
    assert rt.store.exists(f"raw/{home['raw_sha256']}")
    assert b"Accueil" in rt.store.read(f"raw/{home['raw_sha256']}")


def test_unchanged_pages_are_not_fetched_again_and_a_new_version_is(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    extract(env)
    bodies = env.confluence.calls["page"]
    second = extract(env)
    assert second["new"] == 0 and second["changed"] == 0
    assert env.confluence.calls["page"] == bodies  # aucun corps relu
    env.confluence.edit_page(ids["plain"], "<p>Nouveau texte du runbook</p>")
    third = extract(env)
    assert third["changed"] == 1
    assert env.confluence.calls["page"] == bodies + 1
    entry = manifest_of(env, "confluence", "ENG")[path(ids["plain"])]
    assert entry["version"] == "2"
    assert entry["clean"] is None  # à nettoyer de nouveau


def test_a_page_removed_at_the_source_is_marked_deleted(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    extract(env)
    env.confluence.delete_page(ids["home"])
    summary = extract(env)
    assert summary["removed"] == 1
    entries = manifest_of(env, "confluence", "ENG")
    assert entries[path(ids["home"])]["deleted_at"] is not None
    assert entries[path(ids["plain"])]["deleted_at"] is None
    assert summary["documents"] == 4


def test_restored_page_loses_its_deleted_mark(env: Env) -> None:
    seed_confluence(env.confluence)
    extract(env)
    page = dict(env.confluence.pages["1001"])
    env.confluence.delete_page("1001")
    extract(env)
    env.confluence.pages["1001"] = page
    extract(env)
    assert manifest_of(env, "confluence", "ENG")[path("1001")]["deleted_at"] is None


def test_space_permissions_union_with_group_expansion_and_hidden_email(
    env: Env,
) -> None:
    seed_confluence(env.confluence)
    extract(env)
    acl = manifest_of(env, "confluence", "ENG")[path("1001")]["acl"]
    # Union pure : personnes aplaties, email masqué -> atlassian:, groupe conservé.
    assert acl == [
        "atlassian:u-bob",
        "group:g-eng",
        "user:alice@x.fr",
        "user:carol@x.fr",
        "user:dave@x.fr",
    ]


def test_page_restriction_intersects_with_the_space(env: Env) -> None:
    seed_confluence(env.confluence)
    extract(env)
    entries = manifest_of(env, "confluence", "ENG")
    assert entries[path("1003")]["acl"] == ["user:alice@x.fr"]


def test_restrictions_inherited_from_ancestors_intersect_down_the_chain(
    env: Env,
) -> None:
    seed_confluence(env.confluence)
    extract(env)
    # 1004 est restreinte à {alice, bob} ET son parent 1003 à {alice} : l'intersection.
    assert manifest_of(env, "confluence", "ENG")[path("1004")]["acl"] == [
        "user:alice@x.fr"
    ]


def test_unrestricted_child_of_a_restricted_page_inherits_the_restriction(
    env: Env,
) -> None:
    seed_confluence(env.confluence)
    env.confluence.add_page(
        "ENG", "Sous-page", "<p>Texte</p>", page_id="1006", parent="1003"
    )
    extract(env)
    assert manifest_of(env, "confluence", "ENG")[path("1006")]["acl"] == [
        "user:alice@x.fr"
    ]


def test_group_restriction_in_an_intersection_emits_users_only(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.restrict("1002", groups=["g-eng"])
    extract(env)
    acl = manifest_of(env, "confluence", "ENG")[path("1002")]["acl"]
    # espace ∩ groupe g-eng = carol, dave ; pas de group:g-eng puisqu'il y a une intersection.
    assert acl == ["user:carol@x.fr", "user:dave@x.fr"]


def test_unresolvable_group_fails_closed_and_is_counted(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.add_group("g-ghost", "disparu", None)  # 404 au développement
    env.confluence.restrict("1005", groups=["g-ghost"])
    summary = extract(env)
    entry = manifest_of(env, "confluence", "ENG")[path("1005")]
    assert entry["acl"] == []
    assert entry["acl_unresolved"] == {"count": 1, "samples": ["group:g-ghost"]}
    assert summary["acl_empty"] == 1
    assert summary["acl_unresolved_docs"] == 1


def test_org_group_means_org_all_and_null_only_with_the_switch(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.add_space("PUB", [("group", "g-everyone")])
    env.confluence.add_page("PUB", "Annonce", "<p>Bonjour à tous</p>", page_id="2001")
    rt = env.runtime("confluence", "PUB", CORPUS_CONFLUENCE_ORG_GROUPS="g-everyone")
    run_extract(rt)
    assert manifest_of(env, "confluence", "PUB")[f"confluence/{HOST}/PUB/2001"][
        "acl"
    ] == ["org:all"]
    other = Env(env.tmp / "other")
    other.confluence = env.confluence
    rt2 = other.runtime(
        "confluence",
        "PUB",
        CORPUS_CONFLUENCE_ORG_GROUPS="g-everyone",
        CORPUS_PUBLIC_AS_UNRESTRICTED="1",
    )
    run_extract(rt2)
    assert (
        manifest_of(other, "confluence", "PUB")[f"confluence/{HOST}/PUB/2001"]["acl"]
        is None
    )


def test_folder_ancestor_restriction_is_applied(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.add_folder("f1", parent=None, users=["u-bob"])
    env.confluence.add_page(
        "ENG",
        "Dans un dossier",
        "<p>x</p>",
        page_id="1007",
        parent="f1",
        parent_type="folder",
    )
    extract(env)
    assert manifest_of(env, "confluence", "ENG")[path("1007")]["acl"] == [
        "atlassian:u-bob"
    ]


def test_ancestor_of_unknown_type_fails_closed(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.add_page(
        "ENG",
        "Sous un tableau blanc",
        "<p>x</p>",
        page_id="1008",
        parent="w9",
        parent_type="whiteboard",
    )
    extract(env)
    entry = manifest_of(env, "confluence", "ENG")[path("1008")]
    assert entry["acl"] == []
    assert entry["acl_unresolved"]["count"] == 1


def test_retry_after_is_honoured_on_429(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.inject["space_pages"] = [(429, {"Retry-After": "7"}), (503, {})]
    summary = extract(env)
    assert summary["complete"] is True and summary["documents"] == 5
    assert env.sleeps[:2] == [
        7.0,
        2.0,
    ]  # Retry-After d'abord, puis l'attente exponentielle
    assert summary["api_retries"] == 2


def test_authentication_failure_stops_cleanly_with_exit_code_1(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.inject["page"] = [(401, {})]
    summary = extract(env)
    assert summary["complete"] is False and summary["stopped"] == "auth_error"
    assert summary["exit_code"] == 1


def test_a_failing_document_is_reported_and_retried_next_run(env: Env) -> None:
    seed_confluence(env.confluence)
    env.confluence.inject["page"] = [
        (404, {})
    ]  # un corps introuvable : erreur du document
    first = extract(env)
    assert first["errors"] == 1 and first["complete"] is False
    assert first["documents"] == 4
    second = extract(env)
    assert second["complete"] is True and second["documents"] == 5


def test_page_cap_stops_the_listing_incomplete(env: Env) -> None:
    seed_confluence(env.confluence)
    summary = extract(env, CORPUS_MAX_PAGES="1")
    assert summary["complete"] is False and summary["stopped"] == "page_cap"
    assert summary["removed"] == 0  # un inventaire partiel ne supprime rien


def test_unknown_space_is_an_error(env: Env) -> None:
    seed_confluence(env.confluence)
    from graal_corpus.records import SourceError

    with pytest.raises(SourceError):
        run_extract(env.runtime("confluence", "NOPE"))


def test_missing_configuration_is_reported(env: Env) -> None:
    with pytest.raises(ConfigError):
        Settings.from_env(env={"CORPUS_SOURCE": "confluence"})
    with pytest.raises(ConfigError):
        env.settings("confluence", "ENG", CORPUS_MAX_PAGES="beaucoup")


def test_gateway_extraction_keeps_the_site_address_in_paths_and_links(env: Env) -> None:
    """Jeton à portées : les appels passent par la passerelle, les chemins gardent l'hôte du site."""
    seed_confluence(env.confluence)
    seen: list[str] = []
    handle = env.confluence.handle

    def gateway(request: httpx.Request) -> httpx.Response:
        seen.append(request.url.host + request.url.path)
        inner = request.url.copy_with(
            path=request.url.path.removeprefix("/ex/confluence/1f-ab")
        )
        return handle(httpx.Request(request.method, inner, headers=request.headers))

    env.confluence.transport = lambda: httpx.MockTransport(gateway)  # type: ignore[method-assign]
    summary = extract(
        env,
        CONFLUENCE_BASE_URL="https://api.atlassian.com",
        CORPUS_CONFLUENCE_CLOUD_ID="1f-ab",
        CORPUS_CONFLUENCE_SITE_HOST=HOST,
    )
    assert summary["complete"] is True and summary["documents"] == 5
    assert seen and all(
        u.startswith("api.atlassian.com/ex/confluence/1f-ab/wiki/") for u in seen
    )
    home = manifest_of(env, "confluence", "ENG")[path("1001")]
    assert home["url"] == f"https://{HOST}/wiki/spaces/ENG/pages/1001"
