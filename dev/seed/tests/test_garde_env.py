# SPDX-License-Identifier: Apache-2.0
"""Le seed n'écrit dans dev/.env (celui de la PILE A) que si --api vise la pile A.

Le 2026-10-03, lancé contre k3d, il a remplacé l'agent MCP de la pile A par celui de k3d.
"""

from pathlib import Path
from types import SimpleNamespace

import pytest

from graal_seed.etapes import EchecEtape, EtapeApplication, Options, garde_env

APPLICATION = {"id": "app-k3d", "remote_application_secret": "secret-k3d"}


def _ctx(env_file: Path, api: str, **options: bool) -> SimpleNamespace:
    return SimpleNamespace(
        options=Options(**options),
        cfg=SimpleNamespace(env_file=env_file, tenant="graal-admin", api_url=api),
        ids={"realm": "admin"},
    )


@pytest.fixture
def env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.delenv("GRAAL_PILE_A_API", raising=False)
    fichier = tmp_path / ".env"
    fichier.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    return fichier


def test_autre_api_refusee_et_rien_n_est_ecrit(env: Path) -> None:
    with pytest.raises(EchecEtape, match="--sans-env"):
        EtapeApplication()._ecrire_env(_ctx(env, "http://127.0.0.1:53819"), APPLICATION)
    assert env.read_text(encoding="utf-8") == "GRAAL_MCP_CLIENT_ID=app-pile-a\n"


@pytest.mark.parametrize("api", ["http://localhost:8080", "http://127.0.0.1:8080/", "http://[::1]:8080"])
def test_pile_a_acceptee(env: Path, api: str) -> None:
    garde_env(_ctx(env, api))


def test_force_env(env: Path) -> None:
    assert EtapeApplication()._ecrire_env(_ctx(env, "http://127.0.0.1:53819", force_env=True), APPLICATION) is True


def test_graal_pile_a_api_l_emporte(env: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GRAAL_PILE_A_API", "http://localhost:18081")
    garde_env(_ctx(env, "http://localhost:18081"))
    with pytest.raises(EchecEtape):
        garde_env(_ctx(env, "http://localhost:8080"))
