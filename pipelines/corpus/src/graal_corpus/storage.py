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

import errno
import hashlib
import json
import os
import uuid
from collections.abc import Iterator, Sequence
from typing import Any

import fsspec
from fsspec.implementations.local import LocalFileSystem

from graal_corpus.util import safe_name


class ConditionalWriteUnsupported(Exception):
    """Le stockage ne sait pas écrire sous condition (création exclusive, remplacement `If-Match`)."""


def _error_code(err: BaseException) -> str:
    """Code d'erreur S3 (`PreconditionFailed`…) porté par la cause botocore d'une erreur de s3fs."""
    response = getattr(err.__cause__, "response", None) or {}
    return str((response.get("Error") or {}).get("Code") or "")


def _lost_the_race(err: BaseException) -> bool:
    """412 (condition non remplie) ou 409 (écriture conditionnelle concurrente) : la place est prise."""
    response = getattr(err.__cause__, "response", None) or {}
    status = (response.get("ResponseMetadata") or {}).get("HTTPStatusCode")
    return (
        isinstance(err, FileExistsError)
        or status in (409, 412)
        or _error_code(err) in ("PreconditionFailed", "ConditionalRequestConflict")
    )


def _unsupported(err: BaseException) -> bool:
    """Le serveur ou le client refuse la condition elle-même (501 `NotImplemented`, paramètre inconnu)."""
    return isinstance(err, TypeError | NotImplementedError) or (
        isinstance(err, OSError) and err.errno in (errno.ENOSYS, errno.EINVAL)
    )


def encode_json(value: Any) -> bytes:
    return json.dumps(value, sort_keys=True, indent=1, ensure_ascii=False).encode()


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

    # Écritures conditionnelles (verrous) ---------------------------------------------------

    def create_exclusive(self, key: str, data: bytes) -> bool:
        """Crée la clé si elle n'existe pas : `True` si on l'a créée, `False` si elle existait.

        Local : fichier temporaire complet, puis `os.link` vers la clé (création exclusive, comme
        `O_CREAT | O_EXCL`, mais un lecteur ne voit jamais un fichier vide ou à moitié écrit).
        Objet S3 : `PUT` avec `If-None-Match: *` (`pipe_file(..., mode="create")` de s3fs).
        Lève `ConditionalWriteUnsupported` si le stockage ne sait pas le faire.
        """
        path = self._p(key)
        if self.local:
            return self._link_create(path, data)
        try:
            self.fs.pipe_file(path, data, mode="create")
        except Exception as err:
            if _lost_the_race(err):
                return False
            if _unsupported(err):
                raise ConditionalWriteUnsupported(str(err)) from err
            raise
        return True

    def read_versioned(self, key: str) -> tuple[bytes, str] | None:
        """Contenu et jeton de version (S3 : ETag ; local : empreinte du contenu), `None` si absent.

        S3 : l'ETag est lu AVANT le contenu. Si l'objet change entre les deux, le contenu est plus
        récent que le jeton, et `replace_if_unchanged` échoue (`If-Match`) : jamais l'inverse.
        """
        path = self._p(key)
        try:
            if self.local:
                data = self.read(key)
                return data, hashlib.sha256(data).hexdigest()
            etag = str(self.fs.info(path, refresh=True)["ETag"])
            return self.fs.cat_file(path), etag
        except FileNotFoundError:
            return None
        except (
            KeyError
        ) as err:  # un serveur qui ne renvoie pas d'ETag : pas de condition possible
            raise ConditionalWriteUnsupported("pas d'ETag dans la réponse") from err

    def replace_if_unchanged(self, key: str, data: bytes, token: str) -> bool:
        """Remplace la clé seulement si elle est restée telle que `read_versioned` l'a rendue.

        S3 : `PUT` avec `If-Match: <ETag>`, exact côté serveur. Local : relecture puis renommage
        atomique d'un fichier temporaire ; entre la relecture et le renommage, une fenêtre de
        quelques microsecondes reste ouverte (le système de fichiers local n'a pas de remplacement
        conditionnel).
        """
        path = self._p(key)
        if self.local:
            current = self.read_versioned(key)
            if current is None or current[1] != token:
                return False
            self.write(key, data)
            return True
        # Ceph RGW (constaté sur 19.2.0) ne compare que l'ETag SANS guillemets et refuse la forme normalisée en 412.
        # On retente donc sans eux : les deux essais portent la même condition, l'exclusivité reste exacte.
        for etag in dict.fromkeys((token, token.strip('"'))):
            try:
                self.fs.pipe_file(path, data, IfMatch=etag)
                return True
            except Exception as err:
                if isinstance(err, FileNotFoundError):
                    return False
                if _lost_the_race(err):
                    continue
                if _unsupported(err):
                    raise ConditionalWriteUnsupported(str(err)) from err
                raise
        return False

    def _link_create(self, path: str, data: bytes) -> bool:
        self.fs.makedirs(path.rsplit("/", 1)[0], exist_ok=True)
        tmp = f"{path}.{uuid.uuid4().hex}.tmp"
        try:
            with open(tmp, "wb") as handle:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
            try:
                os.link(tmp, path)
            except FileExistsError:
                return False
            except OSError as err:  # pas de lien dur (certains montages réseau)
                raise ConditionalWriteUnsupported(str(err)) from err
            return True
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)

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
        self.write(key, encode_json(value))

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
