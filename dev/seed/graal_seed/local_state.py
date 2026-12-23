# SPDX-License-Identifier: Apache-2.0
"""LOCAL cache of the assignment identifiers created by the seed (gitignored, in dev/data/).

Why it exists: `GET /assignments` returns 400 as soon as an assignment carries a principal of type
`client` or `group` (`RoleManager : Unknown principal type client`, measured on 2026-09-25) — yet that is
precisely the type RBAC requires for the `agent-mcp` application. The seed therefore cannot
FIND those assignments again to delete them on `--reset`; it notes their identifiers here when it
creates them. Existence, for its part, is verified by `GET /permissions` (the effective RBAC view), never
by this cache: it only serves deletion, and its absence is only a warning.
"""

from __future__ import annotations

import json
from pathlib import Path


class LocalState:
    def __init__(self, file_or_url_path: Path) -> None:
        self.file_or_url_path = file_or_url_path
        self._data: dict[str, list[str]] = {}
        if file_or_url_path.is_file():
            try:
                self._data = json.loads(file_or_url_path.read_text(encoding="utf-8"))
            except ValueError:
                self._data = {}

    def add(self, category: str, identifier: str) -> None:
        entries = self._data.setdefault(category, [])
        if identifier not in entries:
            entries.append(identifier)
            self._write()

    def discard(self, category: str, identifier: str) -> None:
        entries = self._data.get(category, [])
        if identifier in entries:
            entries.remove(identifier)
            self._write()

    def list_items(self, category: str) -> list[str]:
        return list(self._data.get(category, []))

    def _write(self) -> None:
        self.file_or_url_path.parent.mkdir(parents=True, exist_ok=True)
        self.file_or_url_path.write_text(json.dumps(self._data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
