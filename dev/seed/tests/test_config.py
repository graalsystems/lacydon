# SPDX-License-Identifier: Apache-2.0
"""L'endpoint S3 du seed : la pile locale par défaut, un autre stockage sur demande."""

from pathlib import Path

import pytest

from graal_seed import config


def _env(tmp_path: Path, **valeurs: str) -> Path:
    fichier = tmp_path / ".env"
    base = {"S3_ACCESS_KEY": "cle", "S3_SECRET_KEY": "secret", "GRAAL_SEED_CLIENT_SECRET": "x", "GRAAL_S3_PORT": "8333"}
    fichier.write_text("".join(f"{k}={v}\n" for k, v in {**base, **valeurs}.items()), encoding="utf-8")
    return fichier


_CLES = ("GRAAL_SEED_S3_ENDPOINT", "S3_ACCESS_KEY", "S3_SECRET_KEY", "GRAAL_SEED_CLIENT_SECRET", "GRAAL_S3_PORT")


@pytest.fixture(autouse=True)
def _environnement_propre(monkeypatch: pytest.MonkeyPatch) -> None:
    # L'environnement explicite gagne sur le fichier : il ne doit pas fuir du poste dans le test.
    for cle in _CLES:
        monkeypatch.delenv(cle, raising=False)


def test_endpoint_par_defaut_la_pile_locale(tmp_path: Path) -> None:
    cfg = config.charger("http://localhost:8080", "energie-demo", env_file=_env(tmp_path))
    assert cfg.s3_endpoint == "http://localhost:8333"


def test_endpoint_surcharge_vise_un_autre_stockage(tmp_path: Path) -> None:
    fichier = _env(tmp_path, GRAAL_SEED_S3_ENDPOINT="http://10.0.40.1")
    cfg = config.charger("http://localhost:18081", "energie-demo", env_file=fichier)
    assert cfg.s3_endpoint == "http://10.0.40.1"
