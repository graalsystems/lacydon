# SPDX-License-Identifier: Apache-2.0
"""Le modèle de sécurité, fonction par fonction : chaque règle a son test qui échoue sans elle."""

from __future__ import annotations

import json

from graal_corpus.acl import (
    GroupEntry,
    Member,
    OrgEntry,
    Overrides,
    UnresolvedEntry,
    UserEntry,
    acl_digest,
    resolve_acl,
    user_principal,
)


def users(*emails: str) -> tuple[UserEntry, ...]:
    return tuple(UserEntry(email=e, label=e) for e in emails)


def test_emails_are_lowercased_and_prefixed() -> None:
    result = resolve_acl([users("Alice@Example.FR")])
    assert result.acl == ["user:alice@example.fr"]


def test_hidden_email_falls_back_to_atlassian_account_id() -> None:
    assert user_principal(None, "acc-1") == "atlassian:acc-1"
    assert user_principal("", "acc-1") == "atlassian:acc-1"
    layer = (UserEntry(email=None, account_id="acc-1"),)
    assert resolve_acl([layer]).acl == ["atlassian:acc-1"]


def test_user_without_email_or_account_is_unresolved_never_guessed() -> None:
    layer = (UserEntry(email=None, account_id=None, label="user:Bob"),)
    result = resolve_acl([layer])
    assert result.acl == []  # fail closed : jamais None
    assert result.unresolved == ("user:Bob",)
    assert result.unresolved_summary == {"count": 1, "samples": ["user:Bob"]}


def test_garbage_email_is_not_an_email() -> None:
    assert user_principal("not-an-email", None) is None
    assert user_principal("a b@x.fr", None) is None


def test_group_is_flattened_to_users_and_kept_as_group_in_a_pure_union() -> None:
    group = GroupEntry("g-1", (Member(email="b@x.fr"), Member(account_id="acc-2")))
    result = resolve_acl([(group, *users("a@x.fr"))])
    assert result.acl == ["atlassian:acc-2", "group:g-1", "user:a@x.fr", "user:b@x.fr"]


def test_unexpandable_group_is_unresolved_and_emits_no_group_principal() -> None:
    result = resolve_acl([(GroupEntry("g-9", None, "group:g-9"), *users("a@x.fr"))])
    assert result.acl == ["user:a@x.fr"]
    assert result.unresolved == ("group:g-9",)


def test_only_unresolved_remains_means_empty_list_not_null() -> None:
    result = resolve_acl(
        [(GroupEntry("g-9", None), UnresolvedEntry("siteGroup:Visitors"))]
    )
    assert result.acl == []
    assert result.acl is not None
    assert result.unresolved_summary["count"] == 2


def test_intersection_of_space_and_page_restriction() -> None:
    space = users("a@x.fr", "b@x.fr", "c@x.fr")
    page = users("b@x.fr", "c@x.fr", "d@x.fr")
    assert resolve_acl([space, page]).acl == ["user:b@x.fr", "user:c@x.fr"]


def test_intersection_never_emits_group_principals() -> None:
    members = (Member(email="a@x.fr"), Member(email="b@x.fr"))
    space = (GroupEntry("g-space", members),)
    page = (GroupEntry("g-page", (Member(email="b@x.fr"),)),)
    result = resolve_acl([space, page])
    assert result.acl == ["user:b@x.fr"]  # ni group:g-space ni group:g-page


def test_disjoint_layers_give_an_empty_list() -> None:
    assert resolve_acl([users("a@x.fr"), users("b@x.fr")]).acl == []


def test_unresolved_member_of_an_intersected_layer_can_only_shrink_the_result() -> None:
    space = users("a@x.fr", "b@x.fr")
    page = (UserEntry(email="a@x.fr"), UnresolvedEntry("group:ghost"))
    result = resolve_acl([space, page])
    assert result.acl == ["user:a@x.fr"]
    assert result.unresolved == ("group:ghost",)


def test_org_wide_layer_is_not_a_restriction_in_an_intersection() -> None:
    result = resolve_acl([(OrgEntry(),), users("a@x.fr")])
    assert result.acl == ["user:a@x.fr"]


def test_pure_union_survives_an_org_wide_layer_for_groups() -> None:
    group = (GroupEntry("g-1", (Member(email="a@x.fr"),)),)
    assert resolve_acl([(OrgEntry(),), group]).acl == ["group:g-1", "user:a@x.fr"]


def test_org_wide_is_org_all_by_default() -> None:
    assert resolve_acl([(OrgEntry(),)]).acl == ["org:all"]
    assert resolve_acl([(OrgEntry(), *users("a@x.fr"))]).acl == ["org:all"]


def test_org_wide_is_null_only_with_the_operator_switch() -> None:
    assert resolve_acl([(OrgEntry(),)], public_as_unrestricted=True).acl is None


def test_switch_never_makes_a_restricted_document_unrestricted() -> None:
    assert resolve_acl([users("a@x.fr")], public_as_unrestricted=True).acl == [
        "user:a@x.fr"
    ]
    assert resolve_acl([()], public_as_unrestricted=True).acl == []


def test_no_layer_at_all_is_fail_closed() -> None:
    result = resolve_acl([], public_as_unrestricted=True)
    assert result.acl == []


def test_empty_layer_means_nobody() -> None:
    assert resolve_acl([()]).acl == []


def test_owners_subset_does_not_emit_the_group_principal() -> None:
    owners = GroupEntry("g-365", (Member(email="boss@x.fr"),), emit_group=False)
    assert resolve_acl([(owners,)]).acl == ["user:boss@x.fr"]


def test_unresolved_samples_are_capped_and_deduplicated() -> None:
    layer = tuple(UnresolvedEntry(f"u{i % 8}") for i in range(20))
    summary = resolve_acl([layer]).unresolved_summary
    assert summary["count"] == 8
    assert len(summary["samples"]) == 5


def test_digest_distinguishes_null_empty_and_order_insensitive() -> None:
    assert acl_digest(None) != acl_digest([])
    assert acl_digest(["b", "a"]) == acl_digest(["a", "b"])
    assert acl_digest(["a"]) != acl_digest(["a", "b"])


def test_overrides_file_resolves_a_principal_as_last_resort(tmp_path) -> None:  # type: ignore[no-untyped-def]
    path = tmp_path / "overrides.json"
    path.write_text(
        json.dumps(
            {
                "principals": {
                    "siteGroup:s1:7": [
                        "Alice@X.fr",
                        "group:g-77",
                        "atlassian:acc-9",
                        "org:all",
                    ],
                    "empty": [],
                },
                "m365_groups": {"s1": "g-365"},
            }
        )
    )
    overrides = Overrides.load(str(path))
    entries = overrides.entries_for(["nope", "siteGroup:s1:7"])
    assert entries is not None
    result = resolve_acl([entries])
    assert result.acl == ["org:all"]  # org:all est dans la liste : toute l'organisation
    only = overrides.entries_for(["siteGroup:s1:7"])
    assert only is not None
    assert resolve_acl([only[:3]]).acl == [
        "atlassian:acc-9",
        "group:g-77",
        "user:alice@x.fr",
    ]
    assert overrides.entries_for(["unknown"]) is None
    assert overrides.entries_for(["empty"]) == ()
    assert resolve_acl([()]).acl == []
    assert overrides.m365_groups == {"s1": "g-365"}
