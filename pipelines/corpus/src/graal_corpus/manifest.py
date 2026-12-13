# SPDX-License-Identifier: Apache-2.0
"""Manifeste d'un conteneur : une ligne JSON par document, la vérité courante.

Champs d'une ligne :

    path, source, container, title, url, author, labels, mime, modified_at, version
    raw_sha256, raw_size            octets d'origine (raw_sha256 absent : fichier trop gros, non lu)
    meta                            données propres à la source (parent SharePoint, nom du fichier)
    acl                             liste de principaux C1, ou null (sans restriction)
    acl_unresolved                  {count, samples} des principaux non résolus
    acl_checked_at                  dernière lecture des permissions
    clean                           {status ok|rejected, reason, lang, chars, markdown_sha256,
                                     duplicate_of, simhash, raw_sha256, at} ou null (à nettoyer)
    loaded                          {content_sha256, acl_sha256, facets_sha256, at} ou null
    load_error                      {at, error} de la dernière tentative de chargement
    deleted_at                      date de disparition à la source (la ligne reste, pour l'expiration)
"""

from __future__ import annotations

from collections.abc import Iterator
from typing import Any

from graal_corpus.storage import Store

Entry = dict[str, Any]


class Manifest:
    def __init__(
        self, source: str, container: str, entries: dict[str, Entry] | None = None
    ) -> None:
        self.source = source
        self.container = container
        self.entries: dict[str, Entry] = entries or {}

    @classmethod
    def load(cls, store: Store, source: str, container: str) -> Manifest:
        rows = store.read_jsonl(Store.manifest_key(source, container))
        return cls(source, container, {row["path"]: row for row in rows})

    def save(self, store: Store) -> None:
        rows = [self.entries[p] for p in sorted(self.entries)]
        store.write_jsonl(Store.manifest_key(self.source, self.container), rows)

    def live(self) -> dict[str, Entry]:
        return {p: e for p, e in self.entries.items() if not e.get("deleted_at")}

    def live_ok(self) -> Iterator[Entry]:
        for path in sorted(self.entries):
            entry = self.entries[path]
            if (
                not entry.get("deleted_at")
                and (entry.get("clean") or {}).get("status") == "ok"
            ):
                yield entry


def new_entry(path: str, source: str, container: str) -> Entry:
    return {
        "path": path,
        "source": source,
        "container": container,
        "title": "",
        "url": None,
        "author": None,
        "labels": [],
        "mime": "",
        "modified_at": None,
        "version": "",
        "raw_sha256": None,
        "raw_size": 0,
        "meta": {},
        "acl": [],
        "acl_unresolved": {"count": 0, "samples": []},
        "acl_checked_at": None,
        "clean": None,
        "loaded": None,
        "load_error": None,
        "deleted_at": None,
    }
