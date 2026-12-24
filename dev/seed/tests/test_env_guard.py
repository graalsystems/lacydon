# SPDX-License-Identifier: Apache-2.0
"""The seed writes to dev/.env (that of STACK A) only if --api targets stack A.

On 2026-10-03, run against k3d, it replaced the stack A MCP agent with that of k3d.
"""

from pathlib import Path
from types import SimpleNamespace

import pytest

from graal_seed.steps import StepFailure, ApplicationStep, Options, env_guard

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
    file_path = tmp_path / ".env"
    file_path.write_text("GRAAL_MCP_CLIENT_ID=app-pile-a\n", encoding="utf-8")
    return file_path


def test_other_api_refused_and_nothing_written(env: Path) -> None:
    with pytest.raises(StepFailure, match="--without-env"):
        ApplicationStep()._write_env(_ctx(env, "http://127.0.0.1:53819"), APPLICATION)
    assert env.read_text(encoding="utf-8") == "GRAAL_MCP_CLIENT_ID=app-pile-a\n"


@pytest.mark.parametrize("api", ["http://localhost:8080", "http://127.0.0.1:8080/", "http://[::1]:8080"])
def test_pile_a_acceptee(env: Path, api: str) -> None:
    env_guard(_ctx(env, api))


def test_force_env(env: Path) -> None:
    assert ApplicationStep()._write_env(_ctx(env, "http://127.0.0.1:53819", force_env=True), APPLICATION) is True


def test_graal_stack_a_api_wins(env: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GRAAL_PILE_A_API", "http://localhost:18081")
    env_guard(_ctx(env, "http://localhost:18081"))
    with pytest.raises(StepFailure):
        env_guard(_ctx(env, "http://localhost:8080"))
