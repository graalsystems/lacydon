# SPDX-License-Identifier: Apache-2.0
"""Stockage du corpus : un préfixe fsspec (`s3://bucket/chemin` en production, `file://` en test).

Disposition (la même partout) :

    raw/<sha256 des octets>              octets d'origine, adressés par contenu
    converted/<sha256 des octets>.md     conversion brute (cache de l'étape clean)
    clean/<chemin du document>.md        Markdown nettoyé
    manifests/<source>/<conteneur>.jsonl une ligne par document : la vérité courante
    state/<source>/<conteneur>.json      curseurs et points de reprise
    tables/…                             faits Parquet (dlt)
"""

from __future__ import annotations

import json
import os
import uuid
from collections.abc import Iterator, Sequence
from typing import Any

import fsspec
from fsspec.implementations.local import LocalFileSystem

from graal_corpus.util import safe_name


class Store:
    def __init__(self, url: str, options: dict[str, Any] | None = None) -> None:
        self.url = url.rstrip("/")
        self.fs, root = fsspec.core.url_to_fs(self.url, **(options or {}))
        self.root = root.rstrip("/")
        self.local = isinstance(self.fs, LocalFileSystem)

    def _p(self, key: str) -> str:
        return f"{self.root}/{key.lstrip('/')}"

    def exists(self, key: str) -> bool:
        return bool(self.fs.exists(self._p(key)))

    def read(self, key: str) -> bytes:
        data: bytes = self.fs.cat_file(self._p(key))
        return data

    def write(self, key: str, data: bytes) -> None:
        """Écriture atomique : un lecteur voit l'ancien contenu ou le nouveau, jamais la moitié.

        Local : fichier temporaire puis `rename`. Objet S3 : un PUT est atomique par nature.
        """
        path = self._p(key)
        if self.local:
            self.fs.makedirs(path.rsplit("/", 1)[0], exist_ok=True)
            tmp = f"{path}.{uuid.uuid4().hex}.tmp"
            with open(tmp, "wb") as handle:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp, path)
        else:
            self.fs.pipe_file(path, data)

    def delete(self, key: str) -> None:
        if self.exists(key):
            self.fs.rm_file(self._p(key))

    def list(self, prefix: str) -> list[str]:
        """Clés (relatives à la racine) sous un préfixe, triées."""
        base = self._p(prefix).rstrip("/")
        if not self.fs.exists(base):
            return []
        found = self.fs.find(base)
        return sorted(str(p)[len(self.root) :].lstrip("/") for p in found)

    def read_json(self, key: str, default: Any = None) -> Any:
        if not self.exists(key):
            return default
        return json.loads(self.read(key).decode("utf-8"))

    def write_json(self, key: str, value: Any) -> None:
        self.write(
            key,
            json.dumps(value, sort_keys=True, indent=1, ensure_ascii=False).encode(),
        )

    def read_jsonl(self, key: str) -> Iterator[dict[str, Any]]:
        if not self.exists(key):
            return
        for line in self.read(key).decode("utf-8").splitlines():
            if line.strip():
                yield json.loads(line)

    def write_jsonl(self, key: str, rows: Sequence[dict[str, Any]]) -> None:
        body = "".join(
            json.dumps(r, sort_keys=True, ensure_ascii=False) + "\n" for r in rows
        )
        self.write(key, body.encode("utf-8"))

    # Clés du schéma de stockage ------------------------------------------------------------

    @staticmethod
    def raw_key(sha: str) -> str:
        return f"raw/{sha}"

    @staticmethod
    def converted_key(sha: str) -> str:
        return f"converted/{sha}.md"

    @staticmethod
    def clean_key(path: str) -> str:
        return f"clean/{path}.md"

    @staticmethod
    def manifest_key(source: str, container: str) -> str:
        return f"manifests/{source}/{safe_name(container)}.jsonl"

    @staticmethod
    def state_key(source: str, container: str) -> str:
        return f"state/{source}/{safe_name(container)}.json"
