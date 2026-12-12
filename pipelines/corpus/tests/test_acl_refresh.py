# SPDX-License-Identifier: Apache-2.0
"""acl_refresh : un droit révoqué à la source disparaît du magasin, sans rien réingérer."""

from __future__ import annotations

import pytest

from graal_corpus.fakes.graph import user_grant
from graal_corpus.httpapi import AuthError
from tests.conftest import Env, manifest_of
from tests.flow import confluence, refresh, sharepoint
from tests.scenarios import (
    DRIVE,
    SITE,
    SP_CONTAINER,
    prose,
    seed_confluence,
    seed_sharepoint,
)

HOST = "acme.atlassian.net"
CAROL = ["user:carol@x.fr"]


def cpath(page_id: str) -> str:
    return f"confluence/{HOST}/ENG/{page_id}"


def spath(item: str) -> str:
    return f"sharepoint/{SITE}/{DRIVE}/{item}"


def test_confluence_revoked_user_disappears_without_reingestion(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    seen_before = env.ecphoria.visible_paths(CAROL)
    assert seen_before == {cpath("1001"), cpath("1002"), cpath("1005")}
    ingested = dict(env.ecphoria.sent_content)
    env.confluence.groups["g-eng"]["members"] = ["u-dave"]  # carol quitte le groupe
    bodies = env.confluence.calls["page"]
    summary = refresh(env, "confluence", "ENG")
    assert summary["acl_changed"] == 3 and summary["complete"] is True
    assert (
        env.ecphoria.visible_paths(CAROL)
        == {cpath("1001"), cpath("1002"), cpath("1005")} - seen_before
    )
    assert env.ecphoria.visible_paths(["user:dave@x.fr"]) >= {cpath("1001")}
    assert env.ecphoria.sent_content == ingested  # aucun document réingéré
    assert (
        env.confluence.calls["page"] == bodies
    )  # aucun corps relu : permissions seules
    assert summary["load_sent_documents"] == 0 and summary["load_acl_updates"] == 3


def test_confluence_page_restriction_added_at_the_source_is_applied(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    # Une restriction ne change PAS la version de la page : l'extraction ne la verrait jamais.
    env.confluence.restrict(ids["plain"], users=["u-alice"])
    from graal_corpus.extract import run_extract

    assert run_extract(env.runtime("confluence", "ENG"))["changed"] == 0
    assert cpath(ids["plain"]) in env.ecphoria.visible_paths(CAROL)
    refresh(env, "confluence", "ENG")
    assert cpath(ids["plain"]) not in env.ecphoria.visible_paths(CAROL)
    assert cpath(ids["plain"]) in env.ecphoria.visible_paths(["user:alice@x.fr"])


def test_confluence_page_deleted_since_is_expired_by_the_refresh(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    confluence(env)
    env.confluence.delete_page(ids["home"])
    summary = refresh(env, "confluence", "ENG")
    assert summary["removed"] == 1 and summary["load_expired_documents"] == 1
    assert cpath(ids["home"]) not in env.ecphoria.active()


def test_sharepoint_revoked_user_disappears_without_reingestion(env: Env) -> None:
    seed_sharepoint(env.graph)
    sharepoint(env)
    assert env.ecphoria.visible_paths(CAROL) == {spath("i-1"), spath("i-3")}
    ingested = dict(env.ecphoria.sent_content)
    downloads = list(env.graph.downloads)
    env.graph.set_perms(
        DRIVE, "f-open", [user_grant("e-bob")]
    )  # le groupe des ventes est retiré
    summary = refresh(env, "sharepoint", SP_CONTAINER)
    assert summary["acl_changed"] == 2
    assert env.ecphoria.visible_paths(CAROL) == set()
    assert env.ecphoria.visible_paths(["user:bob@x.fr"]) == {spath("i-1"), spath("i-3")}
    assert env.ecphoria.sent_content == ingested and env.graph.downloads == downloads


def test_sharepoint_refresh_in_auto_mode_uses_few_permission_calls(env: Env) -> None:
    seed_sharepoint(env.graph)
    for n in range(8):
        env.graph.add_file(
            DRIVE, f"i-x{n}", f"x{n}.txt", prose(f"X{n}").encode(), parent="f-open"
        )
    sharepoint(env)
    env.graph.perm_calls.clear()
    refresh(env, "sharepoint", SP_CONTAINER, CORPUS_FILE_PERMISSIONS="auto")
    assert len(env.graph.perm_calls) <= 6  # 2 dossiers + sondes, pas 11 fichiers


def test_sharepoint_refresh_reads_every_file_by_default(env: Env) -> None:
    """Le défaut est exact : les droits propres d'un fichier ne sont jamais déduits du dossier."""
    seed_sharepoint(env.graph)
    for n in range(8):
        env.graph.add_file(
            DRIVE, f"i-x{n}", f"x{n}.txt", prose(f"X{n}").encode(), parent="f-open"
        )
    sharepoint(env)
    env.graph.perm_calls.clear()
    refresh(env, "sharepoint", SP_CONTAINER)
    assert {f"i-x{n}" for n in range(8)} <= set(env.graph.perm_calls)


def test_source_failure_leaves_the_loaded_acl_untouched_and_fails_loudly(
    env: Env,
) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    before = manifest_of(env, "confluence", "ENG")
    env.confluence.groups["g-eng"]["members"] = ["u-dave"]
    env.confluence.inject["space_perms"] = [(401, {})]
    with pytest.raises(AuthError):
        refresh(env, "confluence", "ENG")
    assert manifest_of(env, "confluence", "ENG") == before
    assert cpath("1001") in env.ecphoria.visible_paths(CAROL)  # stale, jamais deviné


def test_group_that_vanishes_fails_closed_at_refresh(env: Env) -> None:
    seed_confluence(env.confluence)
    confluence(env)
    env.confluence.groups["g-eng"]["members"] = None  # le groupe n'est plus lisible
    summary = refresh(env, "confluence", "ENG")
    assert summary["acl_unresolved_docs"] >= 3
    assert env.ecphoria.visible_paths(CAROL) == set()
    assert env.ecphoria.visible_paths(["user:alice@x.fr"]) >= {cpath("1001")}


def test_refresh_reapplies_the_equal_acl_rule_on_duplicates(env: Env) -> None:
    ids = seed_confluence(env.confluence)
    body = f"<h1>Même texte</h1><p>{prose('Même texte', 3)}</p>"
    a = env.confluence.add_page("ENG", "Copie A", body, page_id="3001")
    b = env.confluence.add_page("ENG", "Copie B", body, page_id="3002")
    confluence(env)
    kept = {cpath(a), cpath(b)} & set(env.ecphoria.active())
    assert len(kept) == 1  # une seule copie est dans le magasin : mêmes ACL
    env.confluence.restrict(
        b, users=["u-alice"]
    )  # les ACL divergent : plus des doublons
    summary = refresh(env, "confluence", "ENG")
    assert summary["dedupe_changed"] == 1
    assert {cpath(a), cpath(b)} <= set(env.ecphoria.active())
    assert cpath(b) not in env.ecphoria.visible_paths(CAROL)
    assert cpath(a) in env.ecphoria.visible_paths(CAROL)
    assert ids  # la graine reste utilisée
