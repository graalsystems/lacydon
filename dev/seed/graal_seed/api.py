# SPDX-License-Identifier: Apache-2.0
"""HTTP client of graal-api, bounded by the `backend/protocol/src/main/resources/merged.yaml` contract.

The media types are those of the contract, resource by resource — `application/vnd.graal.systems.v1.<type>+json`
with the EXACT `<type>` of the contract (`instance-type`, not `instancetype`: this trap has already cost an hour).
Every route is authenticated by `Authorization: Bearer` + `X-Tenant` (it is `X-Tenant` that chooses the
realm, dev/keycloak/README.md §6).

A 501 is raised as `FeatureDisabled`: it is a deliberately disabled function (rule 2 of CLAUDE.md),
never an outage to re-investigate — the steps classify it "blocked by", not "failure".
"""

from __future__ import annotations

from collections.abc import Callable
from typing import Any

import httpx

VND = "application/vnd.graal.systems.v1.{}+json"
PATCH = "application/json-patch+json;charset=UTF-8"


def vnd(type_: str) -> str:
    return VND.format(type_)


class ApiError(RuntimeError):
    def __init__(self, http_method: str, file_or_url_path: str, status: int, body: Any) -> None:
        self.http_method, self.file_or_url_path, self.status, self.body = http_method, file_or_url_path, status, body
        excerpt = body if isinstance(body, str) else _json_court(body)
        super().__init__(f"{http_method} {file_or_url_path} → http={status} {excerpt}")

    @property
    def code(self) -> str:
        if isinstance(self.body, dict):
            return str(self.body.get("code", ""))
        return ""

    @property
    def message(self) -> str:
        if isinstance(self.body, dict):
            return str(self.body.get("message", ""))
        return str(self.body)[:200]


class FeatureDisabled(ApiError):
    """501 `feature_disabled`: the function is disabled by decision, the message names which one."""


def _json_court(obj: Any, limit: int = 200) -> str:
    import json

    text_value = json.dumps(obj, ensure_ascii=False)
    return text_value if len(text_value) <= limit else text_value[:limit] + "…"


class Api:
    def __init__(self, url: str, tenant: str, token: Callable[[], str], timeout: float = 60.0) -> None:
        self.url = url.rstrip("/")
        self.tenant = tenant
        self._access_token = token
        self._http = httpx.Client(base_url=f"{self.url}/api/v1", timeout=timeout)

    def _headers(self, accept: str | None, content_type: str | None) -> dict[str, str]:
        headers = {"Authorization": f"Bearer {self._access_token()}", "X-Tenant": self.tenant}
        if accept:
            headers["Accept"] = accept
        if content_type:
            headers["Content-Type"] = content_type
        return headers

    def query_text(
        self,
        http_method: str,
        file_or_url_path: str,
        type_: str | None = None,
        body: Any = None,
        params: dict[str, Any] | None = None,
        file_list: Any = None,
        content_type: str | None = None,
    ) -> httpx.Response:
        """Raw response, without raising: to MEASURE a code (the report cites codes, not assumptions)."""
        accept = vnd(type_) if type_ else None
        ct = content_type or (accept if body is not None else None)
        return self._http.request(
            http_method,
            file_or_url_path,
            headers=self._headers(accept, None if file_list is not None else ct),
            json=body if (body is not None and file_list is None and ct != PATCH) else None,
            content=(_dumps(body) if ct == PATCH else None),
            params=params,
            files=file_list,
        )

    @staticmethod
    def _body(response: httpx.Response) -> Any:
        if not response.content:
            return None
        try:
            return response.json()
        except ValueError:
            return response.text

    def _verify(self, http_method: str, file_or_url_path: str, response: httpx.Response) -> Any:
        body = self._body(response)
        if response.status_code == 501:
            raise FeatureDisabled(http_method, file_or_url_path, 501, body)
        if response.status_code >= 400:
            raise ApiError(http_method, file_or_url_path, response.status_code, body)
        return body

    def get(self, file_or_url_path: str, type_: str, params: dict[str, Any] | None = None) -> Any:
        return self._verify("GET", file_or_url_path, self.query_text("GET", file_or_url_path, type_, params=params))

    def entries(self, file_or_url_path: str, type_: str, params: dict[str, Any] | None = None) -> list[dict]:
        """A list, which the route returns as an array or as a `Page` (`content`)."""
        body = self.get(file_or_url_path, type_, params)
        if isinstance(body, dict) and "content" in body:
            return list(body["content"])
        if isinstance(body, list):
            return body
        raise ApiError("GET", file_or_url_path, 200, f"unexpected response: {_json_court(body)}")

    def find(self, file_or_url_path: str, type_: str, params: dict[str, Any] | None = None, **criteria: Any) -> dict | None:
        """First element whose every criterion (first-level key) equals the expected value."""
        for element in self.entries(file_or_url_path, type_, params):
            if all(element.get(key_name) == value for key_name, value in criteria.items()):
                return element
        return None

    def post(self, file_or_url_path: str, type_: str, body: Any, params: dict[str, Any] | None = None) -> Any:
        return self._verify("POST", file_or_url_path, self.query_text("POST", file_or_url_path, type_, body=body, params=params))

    def post_file(self, file_or_url_path: str, type_: str, item_name: str, file_content: bytes) -> Any:
        file_list = {"filename": (item_name, file_content, "application/octet-stream")}
        return self._verify("POST", file_or_url_path, self.query_text("POST", file_or_url_path, type_, file_list=file_list))

    def patch(self, file_or_url_path: str, type_: str, operations: list[dict]) -> Any:
        return self._verify(
            "PATCH", file_or_url_path, self.query_text("PATCH", file_or_url_path, type_, body=operations, content_type=PATCH)
        )

    def delete(self, file_or_url_path: str, params: dict[str, Any] | None = None) -> int:
        response = self.query_text("DELETE", file_or_url_path, params=params)
        self._verify("DELETE", file_or_url_path, response)
        return response.status_code

    def status(self, http_method: str, file_or_url_path: str, type_: str | None = None, body: Any = None) -> tuple[int, Any]:
        """(HTTP code, body) without raising: for the measurements that must not stop the seed."""
        response = self.query_text(http_method, file_or_url_path, type_, body=body)
        return response.status_code, self._body(response)


def _dumps(obj: Any) -> bytes:
    import json

    return json.dumps(obj, ensure_ascii=False).encode("utf-8")
