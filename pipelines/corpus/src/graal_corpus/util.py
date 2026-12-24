# SPDX-License-Identifier: Apache-2.0
"""Small shared tools: digests, canonical JSON, timestamps, safe file names."""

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
    """Stable JSON (sorted keys, no spaces): the basis of all metadata fingerprints."""
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def digest_of(value: Any) -> str:
    return sha256_hex(canonical_json(value).encode("utf-8"))


def iso_utc(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, tz=UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_iso(value: str | None) -> float | None:
    """Epoch of an ISO 8601 timestamp (`Z` or offset); None if absent or unreadable."""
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
    """Canonical form `YYYY-MM-DDTHH:MM:SSZ` of a source timestamp (None if unreadable)."""
    epoch = parse_iso(value)
    return None if epoch is None else iso_utc(epoch)


_UNSAFE = re.compile(r"[^A-Za-z0-9._-]")


def safe_name(value: str) -> str:
    """Safe and stable file name of a container (`ENG`, `site,guid,guid/b!drive`).

    A name that is already safe stays as is; otherwise the safe characters are kept and a short
    digest of the original prevents two distinct containers from sharing a file.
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
