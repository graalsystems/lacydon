# SPDX-License-Identifier: Apache-2.0
"""Contexte d'exécution d'une étape : réglages, stockage, horloge, transports HTTP, verrou, journal."""

from __future__ import annotations

import json
import logging
import sys
import time
import uuid
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlparse

import httpx

from graal_corpus.acl import Overrides
from graal_corpus.deadline import Deadline
from graal_corpus.httpapi import Api
from graal_corpus.settings import Binding, ConfigError, Settings
from graal_corpus.sources.confluence import ConfluenceSource
from graal_corpus.sources.sharepoint import SharePointSource
from graal_corpus.storage import Store
from graal_corpus.util import iso_utc

log = logging.getLogger("graal_corpus")
LOCK_TTL_SECONDS = 3 * 3600


class LockedError(Exception):
    """Un autre run écrit ce conteneur : l'étape se retire (code 75) plutôt que d'écraser."""


def log_event(event: str, **fields: Any) -> None:
    log.info(json.dumps({"event": event, **fields}, ensure_ascii=False, sort_keys=True))


@dataclass
class Runtime:
    settings: Settings
    store: Store
    clock: Callable[[], float] = time.time
    sleep: Callable[[float], None] = time.sleep
    transports: dict[str, httpx.BaseTransport] = field(default_factory=dict)
    run_id: str = field(default_factory=lambda: uuid.uuid4().hex[:12])

    @classmethod
    def from_settings(cls, settings: Settings, **kwargs: Any) -> Runtime:
        return cls(
            settings, Store(settings.storage_url, settings.storage_options), **kwargs
        )

    def now_iso(self) -> str:
        return iso_utc(self.clock())

    def api(self, key: str, binding: Binding) -> Api:
        verify: Any = binding.sslrootcert or True
        client = httpx.Client(
            headers=binding.headers,
            timeout=self.settings.http_timeout,
            follow_redirects=True,
            transport=self.transports.get(key),
            verify=verify if key not in self.transports else True,
        )
        return Api(client, max_retries=self.settings.http_retries, sleep=self.sleep)

    def deadline(self, *bindings: Binding) -> Deadline:
        expiries = tuple(b.token_expires_at for b in bindings if b.token_expires_at)
        return Deadline(
            self.settings.max_runtime_minutes * 60, expiries, clock=self.clock
        )

    def overrides(self) -> Overrides:
        return Overrides.load(self.settings.overrides_path)

    def build_source(self) -> tuple[Any, Binding, Api]:
        s = self.settings
        binding = s.source_binding()
        api = self.api(s.source, binding)
        overrides = self.overrides()
        if s.source == "confluence":
            host = s.confluence_site_host or urlparse(binding.base_url).netloc
            source: Any = ConfluenceSource(
                api,
                root_url=binding.base_url,
                site_host=host,
                overrides=overrides,
                org_groups=s.confluence_org_groups,
                max_pages=s.max_pages,
                max_raw_bytes=s.max_raw_bytes,
            )
        elif s.source == "sharepoint":
            source = SharePointSource(
                api,
                base_url=binding.base_url,
                overrides=overrides,
                extensions=s.extensions,
                max_pages=s.max_pages,
                max_raw_bytes=s.max_raw_bytes,
                file_permissions=s.file_permissions,
                permission_probe=s.permission_probe,
                max_group_members=s.max_group_members,
            )
        else:
            raise ConfigError("CORPUS_SOURCE doit valoir confluence ou sharepoint")
        return source, binding, api

    @contextmanager
    def container_lock(self, stage: str) -> Iterator[None]:
        """Verrou consultatif d'un conteneur (best effort : un PUT S3 n'est pas un `O_EXCL`).

        Il empêche l'usage normal fautif — un rafraîchissement lancé pendant une extraction — pas une
        course à la milliseconde.
        """
        s = self.settings
        key = Store.state_key(s.source, s.container).removesuffix(".json") + ".lock"
        held = self.store.read_json(key)
        if (
            held
            and held.get("expires_at", 0) > self.clock()
            and held.get("run_id") != self.run_id
        ):
            raise LockedError(
                f"{s.source}/{s.container} est verrouillé par l'étape {held.get('stage')} "
                f"({held.get('run_id')}) jusqu'à {iso_utc(held['expires_at'])}"
            )
        self.store.write_json(
            key,
            {
                "run_id": self.run_id,
                "stage": stage,
                "expires_at": self.clock() + LOCK_TTL_SECONDS,
            },
        )
        try:
            yield
        finally:
            self.store.delete(key)


def configure_logging() -> None:
    logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="%(message)s")
