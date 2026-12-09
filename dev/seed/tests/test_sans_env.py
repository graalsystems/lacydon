# SPDX-License-Identifier: Apache-2.0
"""`--sans-env` : seeder un autre environnement (k3d…) ne touche pas au dev/.env de la pile A.

Mesuré le 2026-10-03 : sans elle, le seed de k3d remplaçait GRAAL_MCP_CLIENT_ID/SECRET/REALM/TENANT
de la pile A par l'agent de k3d.
"""

from pathlib import Path
from types import SimpleNamespace

from graal_seed.etapes import EtapeApplication, Options

APPLICATION = {"id": "app-k3d", "remote_application_secret": "secret-k3d"}


def _ctx(env_file: Path, sans_env: bool) -> SimpleNamespace:
    return SimpleNamespace(
        options=Options(sans_env=sans_env),
        cfg=SimpleNamespace(env_file=env_file, tenant="graal-admin", api_url="http://localhost:8080"),
        ids={"realm": "admin"},
    )


def test_sans_env_n_ecrit_rien(tmp_path: Path) -> None:
    env = tmp_path / ".env"
    env.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    assert EtapeApplication()._ecrire_env(_ctx(env, sans_env=True), APPLICATION) is False
    assert env.read_text(encoding="utf-8") == "GRAAL_MCP_CLIENT_ID=app-pile-a\n"


def test_temoin_sans_l_option_le_seed_ecrit(tmp_path: Path) -> None:
    env = tmp_path / ".env"
    env.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    assert EtapeApplication()._ecrire_env(_ctx(env, sans_env=False), APPLICATION) is True
    assert "GRAAL_MCP_CLIENT_ID=app-k3d" in env.read_text(encoding="utf-8")


def test_sec10_une_application_relue_sans_secret_garde_le_env(tmp_path: Path) -> None:
    """SEC-10 : une application relue ne porte plus son secret ; dev/.env qui la porte déjà ne bouge pas."""
    env = tmp_path / ".env"
    contenu = "GRAAL_MCP_CLIENT_ID=app-k3d\nGRAAL_MCP_CLIENT_SECRET=secret-deja-la\n"
    env.write_text(contenu, encoding="utf-8")
    relue = {"id": "app-k3d"}
    assert EtapeApplication()._ecrire_env(_ctx(env, sans_env=False), relue) is False
    assert env.read_text(encoding="utf-8") == contenu


def test_sec10_sans_secret_ni_env_echoue_en_le_disant(tmp_path: Path) -> None:
    import pytest

    from graal_seed.etapes import EchecEtape

    env = tmp_path / ".env"
    env.write_text("", encoding="utf-8")
    with pytest.raises(EchecEtape, match="remote_application_secret"):
        EtapeApplication()._ecrire_env(_ctx(env, sans_env=False), {"id": "app-k3d"})
