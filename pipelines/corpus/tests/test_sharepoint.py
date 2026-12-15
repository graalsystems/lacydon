# SPDX-License-Identifier: Apache-2.0
"""Extraction SharePoint : delta, reprise, suppression, permissions et résolution des groupes."""

from __future__ import annotations

import json

from graal_corpus.extract import run_extract
from graal_corpus.fakes.graph import (
    group_grant,
    site_group_grant,
    site_user_grant,
    user_grant,
)
from graal_corpus.storage import Store
from tests.conftest import T0, Env, manifest_of
from tests.scenarios import DRIVE, SITE, SP_CONTAINER, prose, seed_sharepoint

GUID = "11111111-2222-3333-4444-555555555555"


def path(item: str) -> str:
    return f"sharepoint/{SITE}/{DRIVE}/{item}"


def extract(env: Env, clock=None, **extra: str) -> dict:  # type: ignore[no-untyped-def,type-arg]
    return run_extract(env.runtime("sharepoint", SP_CONTAINER, clock=clock, **extra))


class JumpAfter:
    """Horloge qui saute d'une heure quand `counter()` atteint `limit` : arrêt déterministe."""

    def __init__(self, counter, limit: int, jump: float = 3600.0) -> None:  # type: ignore[no-untyped-def]
        self.counter, self.limit, self.jump = counter, limit, jump

    def __call__(self) -> float:
        return T0 + (self.jump if self.counter() >= self.limit else 0.0)


def test_delta_pages_are_followed_and_files_downloaded_once(env: Env) -> None:
    seed_sharepoint(env.graph)
    summary = extract(env)
    assert summary["complete"] is True and summary["new"] == 3
    assert env.graph.calls["delta"] == 2  # 5 éléments, 3 par page
    assert sorted(env.graph.downloads) == ["i-1", "i-2", "i-3"]
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-1")]
    assert entry["title"] == "politique.md"
    assert entry["author"] == "Alice Martin"
    assert entry["mime"] == "text/plain"
    assert entry["url"].startswith("https://contoso.sharepoint.com/")
    assert entry["meta"]["parent_id"] == "f-open"
    rt = env.runtime("sharepoint", SP_CONTAINER)
    assert rt.store.read(f"raw/{entry['raw_sha256']}").startswith(b"Politique.")


def test_second_run_follows_the_delta_link_and_downloads_only_changes(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    state = env.runtime("sharepoint", SP_CONTAINER).store.read_json(
        Store.state_key("sharepoint", SP_CONTAINER)
    )
    assert "delta_link" in state["scan"] and "next_link" not in state["scan"]
    env.graph.downloads.clear()
    quiet = extract(env)
    assert quiet["new"] == 0 and quiet["changed"] == 0 and env.graph.downloads == []
    env.graph.touch(DRIVE, "i-1", prose("Politique révisée").encode())
    changed = extract(env)
    assert changed["changed"] == 1 and env.graph.downloads == ["i-1"]


def test_deleted_file_is_marked_deleted_from_the_delta(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    env.graph.delete(DRIVE, "i-3")
    summary = extract(env)
    assert summary["removed"] == 1
    assert (
        manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-3")]["deleted_at"]
        is not None
    )


def test_run_stopped_mid_way_resumes_without_downloading_twice(env: Env) -> None:
    seed_sharepoint(env.graph)
    first = extract(env, clock=JumpAfter(lambda: len(env.graph.downloads), 2))
    assert first["complete"] is False and first["stopped"] == "time_box"
    assert first["exit_code"] == 0
    assert first["documents"] == 2
    state = env.runtime("sharepoint", SP_CONTAINER).store.read_json(
        Store.state_key("sharepoint", SP_CONTAINER)
    )
    assert "next_link" in state["scan"]  # le curseur n'est pas à la fin
    second = extract(env)
    assert second["complete"] is True and second["documents"] == 3
    assert sorted(env.graph.downloads) == ["i-1", "i-2", "i-3"]  # chacun une seule fois


def test_run_stops_before_the_oauth_token_expires(env: Env) -> None:
    seed_sharepoint(env.graph)
    summary = extract(
        env,
        clock=JumpAfter(lambda: len(env.graph.downloads), 1, jump=500.0),
        GRAPH_TOKEN_EXPIRES_AT=str(T0 + 600),
    )
    assert summary["complete"] is False and summary["stopped"] == "token_expiring"
    assert summary["exit_code"] == 0
    assert len(env.graph.downloads) == 1


def test_lost_state_triggers_a_full_pass_that_still_detects_deletions(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    rt = env.runtime("sharepoint", SP_CONTAINER)
    rt.store.delete(Store.state_key("sharepoint", SP_CONTAINER))
    env.graph.items[DRIVE]["i-3"]["deleted"] = (
        True  # supprimé sans delta : le curseur est perdu
    )
    env.graph.items[DRIVE]["i-3"]["seq"] = 0
    summary = extract(env)
    assert summary["removed"] == 1
    assert manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-3")]["deleted_at"]


def test_unsupported_extensions_are_not_downloaded(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_file(DRIVE, "i-exe", "setup.exe", b"MZ", parent="f-open")
    extract(env)
    assert "i-exe" not in env.graph.downloads
    assert path("i-exe") not in manifest_of(env, "sharepoint", SP_CONTAINER)


def test_oversized_file_is_listed_but_not_downloaded(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_file(DRIVE, "i-big", "gros.txt", b"x" * 5000, parent="f-open")
    extract(env, CORPUS_MAX_RAW_MB="0.001")
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-big")]
    assert entry["raw_sha256"] is None and entry["raw_size"] == 5000
    assert "i-big" not in env.graph.downloads


def test_429_retry_after_is_honoured_on_download(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.inject["content"] = [(429, {"Retry-After": "3"})]
    summary = extract(env)
    assert summary["complete"] is True and 3.0 in env.sleeps


# Permissions ---------------------------------------------------------------------------------


def test_acl_comes_from_the_parent_folder_and_groups_are_expanded(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    entries = manifest_of(env, "sharepoint", SP_CONTAINER)
    assert entries[path("i-1")]["acl"] == [
        "group:eg-sales",
        "user:alice@x.fr",
        "user:bob@x.fr",
        "user:carol@x.fr",
    ]
    assert entries[path("i-2")]["acl"] == ["user:alice@x.fr"]


def test_large_entra_group_is_expanded_across_pages(env: Env) -> None:
    seed_sharepoint(env.graph)
    for i in range(7):
        env.graph.add_user(f"m{i}", f"m{i}@x.fr")
    env.graph.add_group("eg-big", [f"m{i}" for i in range(7)])
    env.graph.set_perms(DRIVE, "f-open", [group_grant("eg-big")])
    extract(env)
    acl = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-1")]["acl"]
    assert len([a for a in acl if a.startswith("user:")]) == 7 and "group:eg-big" in acl


def test_permission_calls_are_cached_per_folder_with_a_probe(env: Env) -> None:
    seed_sharepoint(env.graph)
    for n in range(6):
        env.graph.add_file(
            DRIVE, f"i-b{n}", f"b{n}.txt", prose(f"B{n}").encode(), parent="f-hr"
        )
    extract(env, CORPUS_FILE_PERMISSIONS="auto", CORPUS_PERMISSION_PROBE="2")
    # f-open : dossier + 2 sondes ; f-hr : dossier + 2 sondes. Pas 9 fichiers + 2 dossiers.
    assert len(env.graph.perm_calls) == 6
    assert env.graph.perm_calls.count("f-hr") == 1


def test_probe_finding_own_permissions_makes_the_folder_divergent(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.set_perms(
        DRIVE, "i-1", [user_grant("e-carol")]
    )  # droits propres, sondé en premier
    extract(env)
    entries = manifest_of(env, "sharepoint", SP_CONTAINER)
    assert entries[path("i-1")]["acl"] == ["user:carol@x.fr"]
    # i-3 (même dossier) est lu seul depuis que la sonde a trouvé une divergence.
    assert "i-3" in env.graph.perm_calls


def test_shared_file_always_reads_its_own_permissions(env: Env) -> None:
    seed_sharepoint(env.graph)
    for n in range(4):
        env.graph.add_file(
            DRIVE, f"i-s{n}", f"s{n}.txt", prose("S").encode(), parent="f-open"
        )
    env.graph.add_file(
        DRIVE,
        "i-shared",
        "partage.txt",
        prose("P").encode(),
        parent="f-open",
        perms=[user_grant("e-bob")],
        shared=True,
    )
    extract(env)
    assert manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-shared")]["acl"] == [
        "user:bob@x.fr"
    ]


def test_documented_residual_risk_and_the_always_switch(env: Env) -> None:
    """Un fichier à droits propres, non partagé, hors sonde : l'heuristique le manque. `always` le voit."""
    seed_sharepoint(env.graph)
    for n in range(4):
        env.graph.add_file(
            DRIVE, f"i-r{n}", f"r{n}.txt", prose("R").encode(), parent="f-open"
        )
    env.graph.set_perms(DRIVE, "i-r3", [user_grant("e-carol")])
    extract(env, CORPUS_FILE_PERMISSIONS="auto", CORPUS_PERMISSION_PROBE="1")
    auto = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-r3")]["acl"]
    assert "user:bob@x.fr" in auto  # sur-partage de l'heuristique, dit dans le README
    other = Env(env.tmp / "always")
    other.graph = env.graph
    run_extract(
        other.runtime("sharepoint", SP_CONTAINER, CORPUS_FILE_PERMISSIONS="always")
    )
    assert manifest_of(other, "sharepoint", SP_CONTAINER)[path("i-r3")]["acl"] == [
        "user:carol@x.fr"
    ]


def test_user_without_mail_is_looked_up_and_guest_without_mail_is_unresolved(
    env: Env,
) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_user("e-nomail", None, upn="nomail@contoso.com")
    env.graph.add_user(
        "e-guest", None, upn="guest_ext.com#EXT#@contoso.onmicrosoft.com"
    )
    env.graph.set_perms(
        DRIVE,
        "f-hr",
        [user_grant("e-nomail"), user_grant("e-guest"), user_grant("e-ghost")],
    )
    extract(env)
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    assert entry["acl"] == ["user:nomail@contoso.com"]
    assert entry["acl_unresolved"]["count"] == 2


def test_unknown_entra_group_fails_closed(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.set_perms(DRIVE, "f-hr", [group_grant("eg-deleted")])
    extract(env)
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    assert entry["acl"] == []
    assert entry["acl_unresolved"]["samples"] == ["group:eg-deleted"]


def test_site_groups_of_a_microsoft_365_site_resolve_to_the_group(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_group(
        "g-365",
        ["e-alice", "e-bob"],
        owners=["e-carol"],
        nickname="ventes",
        unified=True,
    )
    env.graph.set_perms(
        DRIVE,
        "f-hr",
        [
            site_group_grant("5", "Ventes Owners"),
            site_group_grant("6", "Ventes Members"),
            site_group_grant("7", "Ventes Visitors"),
        ],
    )
    extract(env)
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    # Owners = utilisateurs seuls ; Members = le groupe et ses membres ; Visitors = non résolu.
    assert entry["acl"] == [
        "group:g-365",
        "user:alice@x.fr",
        "user:bob@x.fr",
        "user:carol@x.fr",
    ]
    assert entry["acl_unresolved"]["count"] == 1
    assert "Visitors" in entry["acl_unresolved"]["samples"][0]


def test_site_group_without_m365_group_is_unresolved(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.set_perms(DRIVE, "f-hr", [site_group_grant("5", "Ventes Members")])
    extract(env)
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    assert entry["acl"] == [] and entry["acl_unresolved"]["count"] == 1


def test_overrides_file_resolves_what_the_source_cannot(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.set_perms(DRIVE, "f-hr", [site_group_grant("7", "Ventes Visitors")])
    overrides = env.tmp / "overrides.json"
    overrides.write_text(
        json.dumps({"principals": {f"siteGroup:{SITE}:7": ["Visiteur@X.fr"]}})
    )
    extract(env, CORPUS_PRINCIPAL_OVERRIDES=str(overrides))
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    assert (
        entry["acl"] == ["user:visiteur@x.fr"] and entry["acl_unresolved"]["count"] == 0
    )


def test_m365_group_can_be_given_by_the_operator(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_group(
        "g-ops", ["e-bob"], owners=[], unified=True
    )  # pas d'alias qui corresponde
    env.graph.set_perms(DRIVE, "f-hr", [site_group_grant("6", "Ventes Members")])
    overrides = env.tmp / "o.json"
    overrides.write_text(json.dumps({"m365_groups": {SITE: "g-ops"}}))
    extract(env, CORPUS_PRINCIPAL_OVERRIDES=str(overrides))
    assert manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]["acl"] == [
        "group:g-ops",
        "user:bob@x.fr",
    ]


def test_site_user_claims(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_group(GUID, ["e-alice"], owners=["e-carol"])
    env.graph.set_perms(
        DRIVE,
        "f-hr",
        [
            site_user_grant(
                f"c:0o.c|federateddirectoryclaimprovider|{GUID}_o"
            ),  # propriétaires
            site_user_grant("i:0#.f|membership|Dan@X.fr", "Dan"),
            site_user_grant(
                "c:0-.f|rolemanager|spo-grid-all-users/tenant"
            ),  # tout le monde
        ],
    )
    extract(env)
    assert manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]["acl"] == [
        "org:all"
    ]
    env.graph.set_perms(
        DRIVE,
        "f-hr",
        [
            site_user_grant(f"c:0o.c|federateddirectoryclaimprovider|{GUID}_o"),
            site_user_grant(f"c:0t.c|tenant|{GUID}"),
            site_user_grant("i:0#.f|membership|Dan@X.fr", "Dan"),
            site_user_grant("c:0u.c|weird", "Mystère"),
        ],
    )
    other = Env(env.tmp / "claims")
    other.graph = env.graph
    run_extract(
        other.runtime("sharepoint", SP_CONTAINER, CORPUS_FILE_PERMISSIONS="always")
    )
    entry = manifest_of(other, "sharepoint", SP_CONTAINER)[path("i-2")]
    # `_o` : propriétaires seuls (pas de group:) ; `|tenant|` : le groupe de sécurité (group:).
    assert entry["acl"] == [
        "group:" + GUID,
        "user:alice@x.fr",
        "user:carol@x.fr",
        "user:dan@x.fr",
    ]
    assert entry["acl_unresolved"]["count"] == 1


def test_sharing_links_other_than_named_users_never_widen_access(env: Env) -> None:
    seed_sharepoint(env.graph)
    item = env.graph.items[DRIVE]["f-hr"]
    item["perms"] = [user_grant("e-alice")]
    original = env.graph.effective

    def with_links(drive, item_id):  # type: ignore[no-untyped-def]
        perms = original(drive, item_id)
        if item_id == "f-hr":
            perms.append(
                {
                    "id": "lnk",
                    "roles": ["read"],
                    "link": {"scope": "organization"},
                    "grantedToV2": None,
                    "grantedToIdentitiesV2": [group_grant("eg-sales")],
                }
            )
        return perms

    env.graph.effective = with_links  # type: ignore[method-assign]
    extract(env)
    entry = manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-2")]
    assert entry["acl"] == ["user:alice@x.fr"]


def test_container_id_with_commas_gets_a_safe_manifest_name(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    keys = env.runtime("sharepoint", SP_CONTAINER).store.list("manifests/sharepoint")
    assert len(keys) == 1 and "," not in keys[0] and "!" not in keys[0]


def scoped_library(env: Env) -> None:
    """Deux arbres : « Process/Modèles » à garder, « Fraude » à écarter, plus un fichier à la racine."""
    seed_sharepoint(env.graph)
    g = env.graph
    g.add_folder(DRIVE, "f-proc", "Process")
    g.add_folder(DRIVE, "f-tpl", "Modèles", parent="f-proc")
    g.add_folder(DRIVE, "f-fraud", "Fraude")
    g.add_file(DRIVE, "i-tpl", "modele.md", prose("Modèle").encode(), parent="f-tpl")
    g.add_file(DRIVE, "i-fraud", "cas.md", prose("Cas").encode(), parent="f-fraud")
    g.add_file(DRIVE, "i-top", "lisezmoi.md", prose("Racine").encode())


def test_only_the_selected_folders_are_extracted(env: Env) -> None:
    scoped_library(env)
    summary = extract(env, CORPUS_SHAREPOINT_FOLDERS=" process/ | Public ")
    live = manifest_of(env, "sharepoint", SP_CONTAINER)
    assert sorted(p.rsplit("/", 1)[1] for p in live) == ["i-1", "i-3", "i-tpl"]
    assert "i-fraud" not in env.graph.downloads and "i-2" not in env.graph.downloads
    assert summary["unscoped"] == 0


def test_excluded_folders_are_left_out_and_the_rest_is_kept(env: Env) -> None:
    scoped_library(env)
    extract(env, CORPUS_SHAREPOINT_EXCLUDE_FOLDERS="Fraude|RH")
    live = manifest_of(env, "sharepoint", SP_CONTAINER)
    assert sorted(p.rsplit("/", 1)[1] for p in live) == ["i-1", "i-3", "i-top", "i-tpl"]


def test_a_folder_moved_out_of_scope_takes_its_known_files_with_it(env: Env) -> None:
    scoped_library(env)
    scope = {"CORPUS_SHAREPOINT_FOLDERS": "Process"}
    extract(env, **scope)
    assert path("i-tpl") in manifest_of(env, "sharepoint", SP_CONTAINER)
    env.graph.move(
        DRIVE, "f-tpl", parent="f-fraud"
    )  # seul le dossier revient dans le delta
    summary = extract(env, **scope)
    assert summary["removed"] == 1
    assert manifest_of(env, "sharepoint", SP_CONTAINER)[path("i-tpl")]["deleted_at"]


def test_a_renamed_folder_inside_the_scope_keeps_its_files(env: Env) -> None:
    scoped_library(env)
    scope = {"CORPUS_SHAREPOINT_FOLDERS": "Process"}
    extract(env, **scope)
    env.graph.move(DRIVE, "f-tpl", name="Gabarits")
    env.graph.touch(DRIVE, "i-tpl", prose("Modèle v2").encode())
    summary = extract(env, **scope)
    assert summary["removed"] == 0 and summary["changed"] == 1


def test_changing_the_scope_runs_a_full_pass(env: Env) -> None:
    scoped_library(env)
    extract(env)
    assert path("i-fraud") in manifest_of(env, "sharepoint", SP_CONTAINER)
    summary = extract(env, CORPUS_SHAREPOINT_EXCLUDE_FOLDERS="Fraude")
    entries = manifest_of(env, "sharepoint", SP_CONTAINER)
    assert entries[path("i-fraud")]["deleted_at"] and summary["removed"] == 1
    assert not entries[path("i-tpl")].get("deleted_at")


def test_a_file_whose_folder_chain_is_unknown_is_left_out(env: Env) -> None:
    seed_sharepoint(env.graph)
    env.graph.add_file(
        DRIVE, "i-orphan", "seul.md", prose("Orphelin").encode(), parent="f-absent"
    )
    summary = extract(env, CORPUS_SHAREPOINT_EXCLUDE_FOLDERS="RH")
    assert path("i-orphan") not in manifest_of(env, "sharepoint", SP_CONTAINER)
    assert summary["unscoped"] == 1


def test_without_scope_the_cursor_is_unchanged(env: Env) -> None:
    seed_sharepoint(env.graph)
    extract(env)
    before = env.graph.calls["delta"]
    extract(env)
    assert env.graph.calls["delta"] == before + 1 and env.graph.calls["root"] == 0
