# SPDX-License-Identifier: Apache-2.0
"""Neutral records exchanged between the sources and the extraction engine.

Neither the sources nor these types know about Ecphoria.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from graal_corpus.acl import Layer


@dataclass
class DocMeta:
    path: str
    source: str
    container: str
    title: str
    url: str | None
    author: str | None
    labels: list[str]
    mime: str
    modified_at: str | None
    version: str
    # Source-specific data, kept in the manifest (SharePoint parent, file name…).
    meta: dict[str, Any] = field(default_factory=dict)


@dataclass
class Fetched:
    data: bytes
    mime: str
    # Actual size when the file exceeds the cap and was not downloaded.
    oversize: int | None = None


@dataclass
class Upsert:
    meta: DocMeta
    fetch: Callable[[], Fetched]
    layers: Callable[[], list[Layer]]


@dataclass
class Remove:
    path: str
    reason: str = "deleted_at_source"


@dataclass
class Checkpoint:
    """Checkpoint: `state` is the cursor to save BEFORE continuing."""

    state: dict[str, Any]


ScanEvent = Upsert | Remove | Checkpoint


class SourceError(Exception):
    """Error of a source that is not an HTTP error (unknown container, unexpected response)."""
