# SPDX-License-Identifier: Apache-2.0
"""Enregistrements neutres échangés entre les sources et le moteur d'extraction.

Ni les sources ni ces types ne connaissent Ecphoria.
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
    # Données propres à la source, gardées au manifeste (parent SharePoint, nom du fichier…).
    meta: dict[str, Any] = field(default_factory=dict)


@dataclass
class Fetched:
    data: bytes
    mime: str
    # Taille réelle quand le fichier dépasse le plafond et n'a pas été téléchargé.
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
    """Point de reprise : `state` est le curseur à sauvegarder AVANT de continuer."""

    state: dict[str, Any]


ScanEvent = Upsert | Remove | Checkpoint


class SourceError(Exception):
    """Erreur d'une source qui n'est pas une erreur HTTP (conteneur inconnu, réponse inattendue)."""
