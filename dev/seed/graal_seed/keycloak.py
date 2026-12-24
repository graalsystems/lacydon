# SPDX-License-Identifier: Apache-2.0
"""Keycloak tokens, with the same contract as `dev/lib/common.sh`:

- `client_token` = `client_credentials_token` (MACHINE token, `azp` = the client);
- `user_token` = `user_token` (USER token, `azp = graal-ui`): `azp` is what
  `TenantBasedReactiveAuthenticationManagerResolver` looks at to tell a USER from a CLIENT, and
  only a USER can create a project (otherwise `MISSING_OWNER`).

The `password` grant only exists on `graal-ui` if the client allows it: `bootstrap.sh --direct-grants`
for the `admin` realm, `GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true` on the API side for a tenant realm.
`open_direct_grants` is the DEV ONLY fallback when that is not the case (same gesture as
`enable_direct_grants` of bootstrap.sh, with the representation read back then sent again: a Keycloak PUT
without the rest of the representation would replace it — trap recorded in dev/CLAUDE.md).
"""

from __future__ import annotations

import base64
import json
import time
from collections.abc import Callable

import httpx


class TokenRejected(RuntimeError):
    def __init__(self, realm: str, client_id: str, error_text: str, description: str) -> None:
        super().__init__(f"token refused by Keycloak (realm {realm}, client {client_id}): {error_text} — {description}")
        self.error_text = error_text
        self.description = description


def _token(kc_url: str, realm: str, dataset: dict[str, str]) -> str:
    response = httpx.post(f"{kc_url}/realms/{realm}/protocol/openid-connect/token", data=dataset, timeout=15)
    if response.status_code != 200:
        try:
            body = response.json()
        except ValueError:
            body = {}
        raise TokenRejected(
            realm,
            dataset.get("client_id", "?"),
            str(body.get("error", response.status_code)),
            str(body.get("error_description", response.text[:200])),
        )
    return str(response.json()["access_token"])


def client_token(kc_url: str, realm: str, client_id: str, secret: str) -> str:
    return _token(kc_url, realm, {"grant_type": "client_credentials", "client_id": client_id, "client_secret": secret})


def user_token(kc_url: str, realm: str, client_id: str, username: str, password: str) -> str:
    return _token(
        kc_url,
        realm,
        {"grant_type": "password", "client_id": client_id, "username": username, "password": password},
    )


def payload(token: str) -> dict:
    """JWT payload, without signature verification: diagnostics only."""
    part = token.split(".")[1]
    part += "=" * (-len(part) % 4)
    return json.loads(base64.urlsafe_b64decode(part))


def realm_exists(kc_url: str, realm: str) -> bool:
    try:
        return httpx.get(f"{kc_url}/realms/{realm}/.well-known/openid-configuration", timeout=10).status_code == 200
    except httpx.HTTPError:
        return False


class Provider:
    """A token cached and renewed 30 s before its `exp`: the steps do not have to think about it."""

    def __init__(self, factory: Callable[[], str]) -> None:
        self._factory = factory
        self._access_token = ""
        self._exp = 0.0

    def __call__(self) -> str:
        if not self._access_token or time.time() > self._exp - 30:
            self._access_token = self._factory()
            self._exp = float(payload(self._access_token).get("exp", time.time() + 60))
        return self._access_token


def open_direct_grants(kc_url: str, admin_username: str, admin_password: str, realm: str, client_id: str) -> None:
    """DEV ONLY: allows the `password` grant on `<realm>/<client_id>` through the master realm admin."""
    admin = user_token(kc_url, "master", "admin-cli", admin_username, admin_password)
    headers = {"Authorization": f"Bearer {admin}"}
    clients = httpx.get(
        f"{kc_url}/admin/realms/{realm}/clients", params={"clientId": client_id}, headers=headers, timeout=15
    )
    clients.raise_for_status()
    found_items = [c for c in clients.json() if c.get("clientId") == client_id]
    if not found_items:
        raise RuntimeError(f"client {client_id} missing from realm {realm}")
    representation = found_items[0]
    representation["directAccessGrantsEnabled"] = True
    response = httpx.put(
        f"{kc_url}/admin/realms/{realm}/clients/{representation['id']}",
        json=representation,
        headers=headers,
        timeout=15,
    )
    response.raise_for_status()
