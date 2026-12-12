# SPDX-License-Identifier: Apache-2.0
"""Fixtures communes : stockage `file://`, horloge pilotable, fabrique de contextes d'exécution."""

from __future__ import annotations

import os
from collections.abc import Callable
from pathlib import Path
from typing import Any

import httpx
import pytest

from graal_corpus.fakes.confluence import FakeConfluence
from graal_corpus.fakes.ecphoria import FakeEcphoria
from graal_corpus.fakes.graph import FakeGraph
from graal_corpus.runtime import Runtime
from graal_corpus.settings import Settings

os.environ.setdefault(
    "RUNTIME__DLTHUB_TELEMETRY", "false"
)  # dlt ne sort jamais du test

T0 = 1_796_000_000.0  # 2026-11-30


class StepClock:
    """Horloge déterministe : chaque lecture avance de `step` secondes."""

    def __init__(self, start: float = T0, step: float = 0.0) -> None:
        self.t = start
        self.step = step

    def __call__(self) -> float:
        value = self.t
        self.t += self.step
        return value


class Env:
    """Un banc d'essai : stockage, faux services, fabrique de `Runtime`."""

    def __init__(self, tmp_path: Path) -> None:
        self.tmp = tmp_path
        self.storage = f"file://{tmp_path}/store"
        self.confluence = FakeConfluence()
        self.graph = FakeGraph()
        self.ecphoria = FakeEcphoria()
        self.sleeps: list[float] = []
        self.fake_ecphoria = True
        self.base: dict[str, str] = {
            "CORPUS_STORAGE_URL": self.storage,
            "CONFLUENCE_BASE_URL": "https://acme.atlassian.net/wiki",
            "CONFLUENCE_AUTH_HEADER": "Basic dGVzdDp0ZXN0",
            "GRAPH_BASE_URL": "https://graph.microsoft.com/v1.0",
            "GRAPH_TOKEN": "graph-token",
            "ECPHORIA_BASE_URL": "http://ecphoria.test:8432",
            "ECPHORIA_API_KEY": "writer-key",
            "ECPHORIA_TENANT": "t1",
            "CORPUS_TABLES": "0",
            "CORPUS_CLEAN_WORKERS": "2",
            "CORPUS_MIN_CHARS": "40",
            "CORPUS_BOILERPLATE_MIN_DOCS": "100",
        }

    def settings(self, source: str, container: str, **extra: str) -> Settings:
        env = {
            **self.base,
            "CORPUS_SOURCE": source,
            "CORPUS_CONTAINER": container,
            **extra,
        }
        return Settings.from_env(env=env)

    def runtime(
        self,
        source: str,
        container: str,
        *,
        clock: Callable[[], float] | None = None,
        ecphoria: httpx.BaseTransport | None = None,
        **extra: str,
    ) -> Runtime:
        transports: dict[str, httpx.BaseTransport] = {
            "confluence": self.confluence.transport(),
            "sharepoint": self.graph.transport(),
        }
        if self.fake_ecphoria:
            transports["ecphoria"] = ecphoria or self.ecphoria.transport()
        rt = Runtime.from_settings(
            self.settings(source, container, **extra),
            clock=clock or StepClock(),
            sleep=self.sleeps.append,
            transports=transports,
        )
        return rt


@pytest.fixture
def env(tmp_path: Path) -> Env:
    return Env(tmp_path)


def manifest_of(env: Env, source: str, container: str) -> dict[str, dict[str, Any]]:
    from graal_corpus.manifest import Manifest

    rt = env.runtime(source, container)
    return Manifest.load(rt.store, source, container).entries
