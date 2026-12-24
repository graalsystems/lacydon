# SPDX-License-Identifier: Apache-2.0
"""The seed's S3 endpoint: the local stack by default, another storage on demand."""

from pathlib import Path

import pytest

from graal_seed import config


def _env(tmp_path: Path, **values: str) -> Path:
    file_path = tmp_path / ".env"
    base = {"S3_ACCESS_KEY": "key", "S3_SECRET_KEY": "secret", "GRAAL_SEED_CLIENT_SECRET": "x", "GRAAL_S3_PORT": "8333"}
    file_path.write_text("".join(f"{k}={v}\n" for k, v in {**base, **values}.items()), encoding="utf-8")
    return file_path


_KEYS = ("GRAAL_SEED_S3_ENDPOINT", "S3_ACCESS_KEY", "S3_SECRET_KEY", "GRAAL_SEED_CLIENT_SECRET", "GRAAL_S3_PORT")


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    # The explicit environment wins over the file: it must not leak from the workstation into the test.
    for key_name in _KEYS:
        monkeypatch.delenv(key_name, raising=False)


def test_default_endpoint_is_local_stack(tmp_path: Path) -> None:
    cfg = config.load("http://localhost:8080", "energie-demo", env_file=_env(tmp_path))
    assert cfg.s3_endpoint == "http://localhost:8333"


def test_endpoint_override_targets_another_storage(tmp_path: Path) -> None:
    file_path = _env(tmp_path, GRAAL_SEED_S3_ENDPOINT="http://10.0.40.1")
    cfg = config.load("http://localhost:18081", "energie-demo", env_file=file_path)
    assert cfg.s3_endpoint == "http://10.0.40.1"
