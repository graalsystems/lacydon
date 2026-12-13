# SPDX-License-Identifier: Apache-2.0
"""Doublons exacts et quasi-doublons, **sous la règle des ACL égales**.

Deux documents ne sont des doublons que si leurs listes de permissions sont ÉGALES : supprimer
une copie que d'autres personnes peuvent lire changerait qui voit le contenu. On garde le document
modifié le plus récemment (à égalité : le plus petit chemin).

Quasi-doublons : simhash 64 bits sur des tronçons de 3 mots ; distance de Hamming <= `max_distance`
(3 par défaut). L'index par bandes (`max_distance + 1` bandes) est exact : deux empreintes à
distance <= d partagent au moins une bande entière (principe des tiroirs), donc aucun candidat n'est
manqué. Les textes plus courts que `min_chars` ne sont comparés qu'en exact.
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass

WORD = re.compile(r"\w+", re.UNICODE)
BITS = 64


def simhash(text: str, shingle: int = 3) -> int:
    words = [w.lower() for w in WORD.findall(text)]
    if len(words) < shingle:
        grams = [" ".join(words)] if words else []
    else:
        grams = [
            " ".join(words[i : i + shingle]) for i in range(len(words) - shingle + 1)
        ]
    weights = [0] * BITS
    for gram in grams:
        h = int.from_bytes(
            hashlib.blake2b(gram.encode("utf-8"), digest_size=8).digest(), "big"
        )
        for bit in range(BITS):
            weights[bit] += 1 if (h >> bit) & 1 else -1
    value = 0
    for bit in range(BITS):
        if weights[bit] > 0:
            value |= 1 << bit
    return value


def hamming(a: int, b: int) -> int:
    return (a ^ b).bit_count()


@dataclass(frozen=True)
class Fingerprint:
    path: str
    modified_at: str | None
    markdown_sha256: str
    simhash: int
    chars: int
    acl_sha256: str


def _bands(value: int, count: int) -> list[tuple[int, int]]:
    size = BITS // count
    out: list[tuple[int, int]] = []
    for i in range(count):
        low = i * size
        high = BITS if i == count - 1 else low + size
        out.append((i, (value >> low) & ((1 << (high - low)) - 1)))
    return out


def find_duplicates(
    docs: list[Fingerprint], *, max_distance: int = 3, min_chars: int = 300
) -> dict[str, tuple[str, str]]:
    """chemin du doublon -> (chemin du document gardé, `duplicate` | `near_duplicate`)."""
    ordered = sorted(docs, key=lambda d: (-(_epoch_key(d.modified_at)), d.path))
    exact: dict[tuple[str, str], str] = {}
    buckets: dict[tuple[str, int, int], list[Fingerprint]] = {}
    result: dict[str, tuple[str, str]] = {}
    nbands = max_distance + 1
    for doc in ordered:
        key = (doc.markdown_sha256, doc.acl_sha256)
        if key in exact:
            result[doc.path] = (exact[key], "duplicate")
            continue
        if doc.chars >= min_chars:
            match = _near(doc, buckets, nbands, max_distance)
            if match is not None:
                result[doc.path] = (match.path, "near_duplicate")
                continue
        exact[key] = doc.path
        if doc.chars >= min_chars:
            for band, part in _bands(doc.simhash, nbands):
                buckets.setdefault((doc.acl_sha256, band, part), []).append(doc)
    return result


def _near(
    doc: Fingerprint,
    buckets: dict[tuple[str, int, int], list[Fingerprint]],
    nbands: int,
    max_distance: int,
) -> Fingerprint | None:
    best: Fingerprint | None = None
    best_d = max_distance + 1
    for band, part in _bands(doc.simhash, nbands):
        for candidate in buckets.get((doc.acl_sha256, band, part), ()):
            d = hamming(doc.simhash, candidate.simhash)
            if d < best_d or (
                d == best_d and best is not None and candidate.path < best.path
            ):
                best, best_d = candidate, d
    return best if best is not None and best_d <= max_distance else None


def _epoch_key(value: str | None) -> float:
    from graal_corpus.util import parse_iso

    return parse_iso(value) or 0.0
