# SPDX-License-Identifier: Apache-2.0
"""De bout en bout sur les faux services : extract -> clean -> load -> acl_refresh, deux sources."""

from __future__ import annotations

from tests.conftest import Env
from tests.e2e_flow import run_end_to_end


def test_end_to_end_over_both_sources(env: Env) -> None:
    def search(principals: list[str], query: str) -> set[str]:
        status, body = env.ecphoria._search("kb", {"query": query, "k": 20}, principals)
        assert status == 200
        return {hit["path"] for hit in body["hits"]}

    run_end_to_end(env, search, lambda paths: None)
