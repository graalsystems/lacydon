# SPDX-License-Identifier: Apache-2.0
"""Enchaînements d'étapes pour les tests de bout en bout."""

from __future__ import annotations

from typing import Any

from graal_corpus.acl_refresh import run_acl_refresh
from graal_corpus.clean import run_clean
from graal_corpus.extract import run_extract
from graal_corpus.load import run_load
from tests.conftest import Env
from tests.scenarios import SP_CONTAINER


def pipeline(
    env: Env, source: str, container: str, **extra: str
) -> dict[str, dict[str, Any]]:
    """extract -> clean -> load, un conteneur ; renvoie le résumé de chaque étape."""
    out: dict[str, dict[str, Any]] = {}
    out["extract"] = run_extract(env.runtime(source, container, **extra))
    out["clean"] = run_clean(env.runtime(source, container, **extra))
    out["load"] = run_load(env.runtime(source, container, **extra))
    return out


def refresh(env: Env, source: str, container: str, **extra: str) -> dict[str, Any]:
    return run_acl_refresh(env.runtime(source, container, **extra))


def confluence(env: Env, **extra: str) -> dict[str, dict[str, Any]]:
    return pipeline(env, "confluence", "ENG", **extra)


def sharepoint(env: Env, **extra: str) -> dict[str, dict[str, Any]]:
    return pipeline(env, "sharepoint", SP_CONTAINER, **extra)
