# SPDX-License-Identifier: Apache-2.0
"""Petits outils partagés : empreintes, JSON canonique, horodatages, noms de fichiers sûrs."""

from __future__ import annotations

import hashlib
import json
import re
from collections.abc import Iterable, Iterator
from datetime import UTC, datetime
from typing import Any, TypeVar

T = TypeVar("T")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def canonical_json(value: Any) -> str:
    """JSON stable (clés triées, sans espaces) : base de toutes les empreintes de métadonnées."""
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def digest_of(value: Any) -> str:
    return sha256_hex(canonical_json(value).encode("utf-8"))


def iso_utc(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, tz=UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_iso(value: str | None) -> float | None:
    """Epoch d'un horodatage ISO 8601 (`Z` ou décalage) ; None si absent ou illisible."""
    if not value:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=UTC)
    return parsed.timestamp()


def normalize_iso(value: str | None) -> str | None:
    """Forme canonique `YYYY-MM-DDTHH:MM:SSZ` d'un horodatage source (None si illisible)."""
    epoch = parse_iso(value)
    return None if epoch is None else iso_utc(epoch)


_UNSAFE = re.compile(r"[^A-Za-z0-9._-]")


def safe_name(value: str) -> str:
    """Nom de fichier sûr et stable d'un conteneur (`ENG`, `site,guid,guid/b!drive`).

    Un nom déjà sûr reste tel quel ; sinon les caractères sûrs sont gardés et une empreinte courte
    de l'original évite que deux conteneurs distincts partagent un fichier.
    """
    if _UNSAFE.search(value) is None and value not in {"", ".", ".."}:
        return value
    cleaned = _UNSAFE.sub("_", value).strip("._") or "container"
    return f"{cleaned[:80]}-{sha256_hex(value.encode('utf-8'))[:10]}"


def chunked(items: Iterable[T], size: int) -> Iterator[list[T]]:
    batch: list[T] = []
    for item in items:
        batch.append(item)
        if len(batch) >= size:
            yield batch
            batch = []
    if batch:
        yield batch
