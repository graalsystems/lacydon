# SPDX-License-Identifier: Apache-2.0
"""Manifest of a container: one JSON line per document, the current truth.

Fields of a line:

    path, source, container, title, url, author, labels, mime, modified_at, version
    raw_sha256, raw_size            original bytes (raw_sha256 absent: file too large, not read)
    meta                            source-specific data (SharePoint parent, file name)
    acl                             list of C1 principals, or null (unrestricted)
    acl_unresolved                  {count, samples} of the unresolved principals
    acl_checked_at                  last read of the permissions
    clean                           {status ok|rejected, reason, lang, chars, markdown_sha256,
                                     duplicate_of, simhash, raw_sha256, at} or null (to be cleaned)
    loaded                          {content_sha256, acl_sha256, facets_sha256, at} or null
    load_error                      {at, error} of the last load attempt
    deleted_at                      date it disappeared at the source (the line stays, for expiry)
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
