# SPDX-License-Identifier: Apache-2.0
"""The end-to-end scenario, shared by the test on fake services and the test on a real Ecphoria.

extract -> clean -> load -> acl_refresh on Confluence AND SharePoint, then the store is queried
as a reader would (asserted principals) to check WHO sees WHAT.
"""

from __future__ import annotations

from collections.abc import Callable

from graal_corpus.fakes.graph import user_grant
from graal_corpus.load import make_client
from graal_corpus.verify import run_verify
from tests.conftest import Env
from tests.flow import confluence, refresh, sharepoint
from tests.scenarios import DRIVE, SITE, SP_CONTAINER, seed_confluence, seed_sharepoint

HOST = "acme.atlassian.net"
SearchFn = Callable[[list[str], str], set[str]]


def cpath(page_id: str) -> str:
    return f"confluence/{HOST}/ENG/{page_id}"


def spath(item: str) -> str:
    return f"sharepoint/{SITE}/{DRIVE}/{item}"


def run_end_to_end(
    env: Env, search: SearchFn | None, expire_all: Callable[[list[str]], None]
) -> None:
    """`search(principals, requête)` returns the visible paths; None: no service key."""
    ids = seed_confluence(env.confluence)
    seed_sharepoint(env.graph)

    c = confluence(env)
    s = sharepoint(env)
    paths = [cpath(i) for i in ids.values()] + [spath(i) for i in ("i-1", "i-2", "i-3")]
    try:
        assert c["load"]["sent_documents"] == 5 and s["load"]["sent_documents"] == 3
        assert c["load"]["complete"] and s["load"]["complete"]

        # The store agrees with the manifests.
        assert run_verify(env.runtime("", ""))["drift"] == []

        if search is not None:
            alice, carol = ["user:alice@x.fr"], ["user:carol@x.fr"]
            # Each one only sees what the source opens to them.
            assert cpath("1003") in search(alice, "Salaires")
            assert search(carol, "Salaires") == set()
            assert cpath("1005") in search(carol, "Runbook")
            assert spath("i-2") not in search(carol, "Contrat")
            assert spath("i-2") in search(alice, "Contrat")
            assert (
                search([], "Runbook") == set()
            )  # without principal: only the unrestricted
            assert (
                search(["org:all"], "Runbook") == set()
            )  # org:all is in none of these ACLs

        # Revocation at the source: carol loses everything, through acl_refresh alone.
        env.confluence.groups["g-eng"]["members"] = ["u-dave"]
        env.graph.set_perms(DRIVE, "f-open", [user_grant("e-bob")])
        rc = refresh(env, "confluence", "ENG")
        rs = refresh(env, "sharepoint", SP_CONTAINER)
        assert rc["load_sent_documents"] == 0 and rs["load_sent_documents"] == 0
        assert rc["acl_changed"] == 3 and rs["acl_changed"] == 2
        if search is not None:
            assert search(["user:carol@x.fr"], "Runbook") == set()
            assert cpath("1005") in search(["user:dave@x.fr"], "Runbook")
            assert spath("i-1") in search(["user:bob@x.fr"], "Politique")
            assert spath("i-1") not in search(["user:carol@x.fr"], "Politique")

        # A deleted page leaves the store on the next pass.
        env.confluence.delete_page(ids["plain"])
        again = confluence(env)
        assert again["load"]["expired_documents"] == 1
        if search is not None:
            assert search(["user:dave@x.fr"], "Runbook") == set()
        assert run_verify(env.runtime("", ""))["drift"] == []
        assert make_client(env.runtime("", "")).stats()["documents"] == 7
    finally:
        expire_all(paths)
