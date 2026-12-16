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
from graal_corpus.storage import ConditionalWriteUnsupported, Store, encode_json
from graal_corpus.util import iso_utc

log = logging.getLogger("graal_corpus")
LOCK_TTL_SECONDS = 3 * 3600
LOCK_ATTEMPTS = 5  # reprises d'un verrou expiré disputé par plusieurs runs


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
    _lock_warned: bool = field(default=False, repr=False)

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
                include_folders=s.sharepoint_folders,
                exclude_folders=s.sharepoint_exclude_folders,
            )
        else:
            raise ConfigError("CORPUS_SOURCE doit valoir confluence ou sharepoint")
        return source, binding, api

    @contextmanager
    def container_lock(self, stage: str) -> Iterator[None]:
        """Verrou d'un conteneur : le fichier `state/<source>/<conteneur>.lock`.

        Quand le stockage sait écrire sous condition (S3 avec `If-None-Match` et `If-Match`, ou un
        système de fichiers local), la prise est exclusive : un seul de deux runs simultanés
        l'obtient, il n'y a plus de course entre le contrôle et l'écriture. Un verrou expiré ou
        illisible est repris par un remplacement conditionnel (jamais un PUT aveugle), et si un
        autre run l'a repris avant nous on relit.

        Sinon (le stockage refuse la condition), on revient au contrôle puis écriture : un
        avertissement, une fois par run, nomme le risque. Le format du fichier et sa durée de vie
        (`LOCK_TTL_SECONDS`) ne changent pas : un run d'une version précédente reste compatible.
        """
        s = self.settings
        key = Store.state_key(s.source, s.container).removesuffix(".json") + ".lock"
        try:
            self._acquire_exclusive(key, stage)
        except ConditionalWriteUnsupported as err:
            self._warn_lock_not_exclusive(err)
            self._acquire_best_effort(key, stage)
        try:
            yield
        finally:
            self._release(key)

    def _lock_body(self, stage: str) -> dict[str, Any]:
        return {
            "run_id": self.run_id,
            "stage": stage,
            "expires_at": self.clock() + LOCK_TTL_SECONDS,
        }

    def _locked_error(self, s: Settings, held: dict[str, Any]) -> LockedError:
        return LockedError(
            f"{s.source}/{s.container} est verrouillé par l'étape {held.get('stage')} "
            f"({held.get('run_id')}) jusqu'à {iso_utc(held['expires_at'])}"
        )

    def _held_by_other(self, held: dict[str, Any] | None) -> bool:
        return bool(
            held
            and held.get("expires_at", 0) > self.clock()
            and held.get("run_id") != self.run_id
        )

    def _acquire_exclusive(self, key: str, stage: str) -> None:
        for _ in range(LOCK_ATTEMPTS):
            if self.store.create_exclusive(key, encode_json(self._lock_body(stage))):
                return
            current = self.store.read_versioned(key)
            if current is None:
                continue  # libéré entre-temps : on retente la création
            raw, token = current
            try:
                held = json.loads(raw.decode("utf-8"))
            except ValueError:
                held = None  # illisible : repris comme un verrou expiré
            if self._held_by_other(held):
                raise self._locked_error(self.settings, held)
            if self.store.replace_if_unchanged(
                key, encode_json(self._lock_body(stage)), token
            ):
                return
            # Un autre run a repris le verrou avant nous : on relit ce qu'il a écrit.
        raise LockedError(
            f"{self.settings.source}/{self.settings.container} : verrou disputé, "
            f"{LOCK_ATTEMPTS} tentatives sans succès"
        )

    def _acquire_best_effort(self, key: str, stage: str) -> None:
        held = self.store.read_json(key)
        if self._held_by_other(held):
            raise self._locked_error(self.settings, held)
        self.store.write_json(key, self._lock_body(stage))

    def _warn_lock_not_exclusive(self, err: Exception) -> None:
        if self._lock_warned:
            return
        self._lock_warned = True
        log.warning(
            json.dumps(
                {
                    "event": "lock_not_exclusive",
                    "run_id": self.run_id,
                    "error": str(err)[:200],
                    "risk": "le stockage refuse les écritures conditionnelles : le verrou de "
                    "conteneur n'est plus exclusif, deux runs lancés à la même seconde peuvent "
                    "tous deux le croire pris et écrire le même manifeste",
                },
                ensure_ascii=False,
                sort_keys=True,
            )
        )

    def _release(self, key: str) -> None:
        """Libère le verrou, sauf s'il a été repris par un autre run (durée de vie dépassée)."""
        try:
            held = self.store.read_json(key)
        except ValueError:
            held = None
        if held is None or held.get("run_id") == self.run_id:
            self.store.delete(key)


def configure_logging() -> None:
    logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="%(message)s")
    # Une ligne par requête, adresse complète : celle d'un téléchargement SharePoint porte un jeton `tempauth`
    # qui ouvre le fichier pendant une heure. Les journaux d'un run sont lisibles du projet entier.
    for name in ("httpx", "httpcore"):
        logging.getLogger(name).setLevel(logging.WARNING)
