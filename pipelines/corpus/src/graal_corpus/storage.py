# SPDX-License-Identifier: Apache-2.0
"""Corpus storage: an fsspec prefix (`s3://bucket/path` in production, `file://` in tests).

Layout (the same everywhere):

    raw/<sha256 of the bytes>            original bytes, content addressed
    converted/<sha256 of the bytes>.md   raw conversion (cache of the clean step)
    clean/<document path>.md             cleaned Markdown
    manifests/<source>/<container>.jsonl one line per document: the current truth
    state/<source>/<container>.json      cursors and checkpoints
    tables/…                             Parquet facts (dlt)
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
    """The storage cannot write conditionally (exclusive creation, `If-Match` replacement)."""


def _error_code(err: BaseException) -> str:
    """S3 error code (`PreconditionFailed`…) carried by the botocore cause of an s3fs error."""
    response = getattr(err.__cause__, "response", None) or {}
    return str((response.get("Error") or {}).get("Code") or "")


def _lost_the_race(err: BaseException) -> bool:
    """412 (condition not met) or 409 (concurrent conditional write): the slot is taken."""
    response = getattr(err.__cause__, "response", None) or {}
    status = (response.get("ResponseMetadata") or {}).get("HTTPStatusCode")
    return (
        isinstance(err, FileExistsError)
        or status in (409, 412)
        or _error_code(err) in ("PreconditionFailed", "ConditionalRequestConflict")
    )


def _unsupported(err: BaseException) -> bool:
    """The server or the client refuses the condition itself (501 `NotImplemented`, unknown parameter)."""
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
        """Atomic write: a reader sees the old content or the new one, never half.

        Local: temporary file then `rename`. S3 object: a PUT is atomic by nature.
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

    # Conditional writes (locks) -----------------------------------------------------------

    def create_exclusive(self, key: str, data: bytes) -> bool:
        """Creates the key if it does not exist: `True` if it was created, `False` if it existed.

        Local: complete temporary file, then `os.link` to the key (exclusive creation, like
        `O_CREAT | O_EXCL`, but a reader never sees an empty or half-written file).
        S3 object: `PUT` with `If-None-Match: *` (s3fs `pipe_file(..., mode="create")`).
        Raises `ConditionalWriteUnsupported` if the storage cannot do it.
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
        """Content and version token (S3: ETag; local: content digest), `None` if absent.

        S3: the ETag is read BEFORE the content. If the object changes between the two, the content is
        newer than the token, and `replace_if_unchanged` fails (`If-Match`): never the reverse.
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
        ) as err:  # a server that returns no ETag: no condition possible
            raise ConditionalWriteUnsupported("no ETag in the response") from err

    def replace_if_unchanged(self, key: str, data: bytes, token: str) -> bool:
        """Replaces the key only if it has stayed as `read_versioned` returned it.

        S3: `PUT` with `If-Match: <ETag>`, exact on the server side. Local: reread then atomic
        rename of a temporary file; between the reread and the rename, a window of
        a few microseconds stays open (the local file system has no conditional
        replacement).
        """
        path = self._p(key)
        if self.local:
            current = self.read_versioned(key)
            if current is None or current[1] != token:
                return False
            self.write(key, data)
            return True
        # Ceph RGW (observed on 19.2.0) only compares the ETag WITHOUT quotes and refuses the normalized form with 412.
        # So we retry without them: both attempts carry the same condition, exclusivity stays exact.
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
            except OSError as err:  # no hard link (some network mounts)
                raise ConditionalWriteUnsupported(str(err)) from err
            return True
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)

    def delete(self, key: str) -> None:
        if self.exists(key):
            self.fs.rm_file(self._p(key))

    def list(self, prefix: str) -> list[str]:
        """Keys (relative to the root) under a prefix, sorted."""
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

    # Keys of the storage layout -----------------------------------------------------------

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
