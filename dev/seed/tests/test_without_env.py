# SPDX-License-Identifier: Apache-2.0
"""`--without-env`: seeding another environment (k3d…) does not touch the dev/.env of stack A.

Measured on 2026-10-03: without it, the k3d seed replaced GRAAL_MCP_CLIENT_ID/SECRET/REALM/TENANT
of stack A with the k3d agent.
"""

from pathlib import Path
from types import SimpleNamespace

from graal_seed.steps import ApplicationStep, Options

APPLICATION = {"id": "app-k3d", "remote_application_secret": "secret-k3d"}


def _ctx(env_file: Path, without_env: bool) -> SimpleNamespace:
    return SimpleNamespace(
        options=Options(without_env=without_env),
        cfg=SimpleNamespace(env_file=env_file, tenant="graal-admin", api_url="http://localhost:8080"),
        ids={"realm": "admin"},
    )


def test_without_env_writes_nothing(tmp_path: Path) -> None:
    env = tmp_path / ".env"
    env.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    assert ApplicationStep()._write_env(_ctx(env, without_env=True), APPLICATION) is False
    assert env.read_text(encoding="utf-8") == "GRAAL_MCP_CLIENT_ID=app-pile-a\n"


def test_control_without_the_option_the_seed_writes(tmp_path: Path) -> None:
    env = tmp_path / ".env"
    env.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    assert ApplicationStep()._write_env(_ctx(env, without_env=False), APPLICATION) is True
    assert "GRAAL_MCP_CLIENT_ID=app-k3d" in env.read_text(encoding="utf-8")


def test_sec10_an_application_reread_without_secret_keeps_the_env(tmp_path: Path) -> None:
    """SEC-10: an application read back no longer carries its secret; a dev/.env that already has it does not move."""
    env = tmp_path / ".env"
    file_content = "GRAAL_MCP_CLIENT_ID=app-k3d\nGRAAL_MCP_CLIENT_SECRET=secret-already-there\n"
    env.write_text(file_content, encoding="utf-8")
    reread_app = {"id": "app-k3d"}
    assert ApplicationStep()._write_env(_ctx(env, without_env=False), reread_app) is False
    assert env.read_text(encoding="utf-8") == file_content


def test_sec10_without_secret_or_env_fails_saying_so(tmp_path: Path) -> None:
    import pytest

    from graal_seed.steps import StepFailure

    env = tmp_path / ".env"
    env.write_text("", encoding="utf-8")
    with pytest.raises(StepFailure, match="remote_application_secret"):
        ApplicationStep()._write_env(_ctx(env, without_env=False), {"id": "app-k3d"})
