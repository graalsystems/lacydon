# SPDX-License-Identifier: Apache-2.0
"""Test opt-in contre un VRAI Ecphoria, avec les fausses sources.

Ignoré sauf si `CORPUS_LIVE_ECPHORIA_URL` et `CORPUS_LIVE_ECPHORIA_KEY` (clé rédacteur) sont posées.
Facultatifs : `CORPUS_LIVE_ECPHORIA_SERVICE_KEY` (clé de rôle `service` : active les assertions de
recherche), `CORPUS_LIVE_ECPHORIA_TENANT`, `CORPUS_LIVE_ECPHORIA_SSLROOTCERT`.
Le projet est unique par exécution ; les documents créés sont expirés à la fin.
"""

from __future__ import annotations

import os
import uuid
from pathlib import Path

import httpx
import pytest

from tests.conftest import Env
from tests.e2e_flow import run_end_to_end

URL = os.environ.get("CORPUS_LIVE_ECPHORIA_URL", "").rstrip("/")
KEY = os.environ.get("CORPUS_LIVE_ECPHORIA_KEY", "")
SERVICE_KEY = os.environ.get("CORPUS_LIVE_ECPHORIA_SERVICE_KEY", "")
TENANT = os.environ.get("CORPUS_LIVE_ECPHORIA_TENANT", "")
CERT = os.environ.get("CORPUS_LIVE_ECPHORIA_SSLROOTCERT", "")

pytestmark = [
    pytest.mark.live,
    pytest.mark.skipif(
        not (URL and KEY),
        reason="CORPUS_LIVE_ECPHORIA_URL et CORPUS_LIVE_ECPHORIA_KEY non posées",
    ),
]


def _headers(key: str) -> dict[str, str]:
    headers = {"Authorization": f"Bearer {key}"}
    if TENANT:
        headers["X-Ecphoria-Tenant"] = TENANT
    return headers


def test_end_to_end_against_a_real_ecphoria(tmp_path: Path) -> None:
    project = f"corpus-live-{uuid.uuid4().hex[:8]}"
    env = Env(tmp_path)
    env.fake_ecphoria = False
    env.base.update(
        ECPHORIA_BASE_URL=URL, ECPHORIA_API_KEY=KEY, CORPUS_ECPHORIA_PROJECT=project
    )
    env.base.pop("ECPHORIA_TENANT")
    if TENANT:
        env.base["ECPHORIA_TENANT"] = TENANT
    if CERT:
        env.base["ECPHORIA_SSLROOTCERT"] = CERT
    verify: str | bool = CERT or True
    client = httpx.Client(base_url=f"{URL}/api/v1", timeout=60, verify=verify)

    def search(principals: list[str], query: str) -> set[str]:
        response = client.post(
            "/documents/search",
            headers=_headers(SERVICE_KEY),
            json={
                "query": query,
                "k": 20,
                "project": project,
                "principals": principals,
            },
        )
        assert response.status_code == 200, response.text
        return {hit["path"] for hit in response.json()["hits"]}

    def expire_all(paths: list[str]) -> None:
        client.post(
            "/documents/expire",
            headers=_headers(KEY),
            json={"project": project, "paths": paths},
        )

    try:
        run_end_to_end(env, search if SERVICE_KEY else None, expire_all)
    finally:
        client.close()
