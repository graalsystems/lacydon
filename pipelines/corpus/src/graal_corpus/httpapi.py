# SPDX-License-Identifier: Apache-2.0
"""Client HTTP des sources et d'Ecphoria : `Retry-After`, reprise sur 429/5xx, erreurs typées."""

from __future__ import annotations

import time
from collections.abc import Callable, Mapping
from datetime import UTC, datetime
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

RETRY_STATUS = {429, 500, 502, 503, 504}
MAX_SLEEP = 120.0


class ApiError(Exception):
    def __init__(self, status: int, url: str, body: str = "") -> None:
        super().__init__(f"HTTP {status} sur {url} : {body[:300]}")
        self.status = status
        self.url = url
        self.body = body


class AuthError(ApiError):
    """401/403 : jeton expiré ou droit manquant. Jamais rejoué."""


def retry_after_seconds(value: str | None, now: datetime | None = None) -> float | None:
    """`Retry-After` : un nombre de secondes ou une date HTTP."""
    if not value:
        return None
    value = value.strip()
    if value.isdigit():
        return float(value)
    try:
        when = parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None
    if when.tzinfo is None:
        when = when.replace(tzinfo=UTC)
    return max(0.0, (when - (now or datetime.now(UTC))).total_seconds())


class Api:
    """Un `httpx.Client` avec reprises. `sleep` est injectable pour que les tests n'attendent pas."""

    def __init__(
        self,
        client: httpx.Client,
        *,
        max_retries: int = 6,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.client = client
        self.max_retries = max_retries
        self.sleep = sleep
        self.requests = 0
        self.retries = 0

    def request(
        self,
        method: str,
        url: str,
        *,
        params: Mapping[str, Any] | None = None,
        json: Any = None,
        missing_ok: bool = False,
    ) -> httpx.Response | None:
        attempt = 0
        while True:
            self.requests += 1
            try:
                response = self.client.request(method, url, params=params, json=json)
            except httpx.TransportError as err:
                if attempt >= self.max_retries:
                    raise ApiError(0, url, f"réseau : {err}") from err
                self._wait(attempt, None)
                attempt += 1
                continue
            status = response.status_code
            if status in RETRY_STATUS and attempt < self.max_retries:
                self._wait(attempt, response.headers.get("Retry-After"))
                attempt += 1
                continue
            if status == 404 and missing_ok:
                return None
            if status in (401, 403):
                raise AuthError(status, url, response.text)
            if status >= 400:
                raise ApiError(status, url, response.text)
            return response

    def _wait(self, attempt: int, retry_after: str | None) -> None:
        self.retries += 1
        delay = retry_after_seconds(retry_after)
        if delay is None:
            delay = min(2.0**attempt, 60.0)
        self.sleep(min(delay, MAX_SLEEP))

    def get_json(
        self,
        url: str,
        params: Mapping[str, Any] | None = None,
        *,
        missing_ok: bool = False,
    ) -> Any:
        response = self.request("GET", url, params=params, missing_ok=missing_ok)
        return None if response is None else response.json()

    def post_json(self, url: str, body: Any) -> Any:
        response = self.request("POST", url, json=body)
        assert response is not None
        return response.json()

    def get_bytes(self, url: str, params: Mapping[str, Any] | None = None) -> bytes:
        response = self.request("GET", url, params=params)
        assert response is not None
        return response.content
