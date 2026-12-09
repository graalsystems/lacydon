# SPDX-License-Identifier: Apache-2.0
"""Jetons Keycloak, au même contrat que `dev/lib/common.sh` :

- `jeton_client` = `client_credentials_token` (jeton MACHINE, `azp` = le client) ;
- `jeton_utilisateur` = `user_token` (jeton d'UTILISATEUR, `azp = graal-ui`) : c'est `azp` que
  `TenantBasedReactiveAuthenticationManagerResolver` regarde pour distinguer un USER d'un CLIENT, et
  seul un USER peut créer un projet (sinon `MISSING_OWNER`).

Le grant `password` n'existe sur `graal-ui` que si le client l'autorise : `bootstrap.sh --direct-grants`
pour le realm `admin`, `GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true` côté API pour un realm tenant.
`ouvrir_direct_grants` est le repli DEV SEULEMENT quand ce n'est pas le cas (même geste que
`enable_direct_grants` de bootstrap.sh, avec la représentation relue puis renvoyée : un PUT Keycloak
sans le reste de la représentation la remplacerait — piège consigné dans dev/CLAUDE.md).
"""

from __future__ import annotations

import base64
import json
import time
from collections.abc import Callable

import httpx


class JetonRefuse(RuntimeError):
    def __init__(self, realm: str, client_id: str, erreur: str, description: str) -> None:
        super().__init__(f"jeton refusé par Keycloak (realm {realm}, client {client_id}) : {erreur} — {description}")
        self.erreur = erreur
        self.description = description


def _token(kc_url: str, realm: str, donnees: dict[str, str]) -> str:
    reponse = httpx.post(f"{kc_url}/realms/{realm}/protocol/openid-connect/token", data=donnees, timeout=15)
    if reponse.status_code != 200:
        try:
            corps = reponse.json()
        except ValueError:
            corps = {}
        raise JetonRefuse(
            realm,
            donnees.get("client_id", "?"),
            str(corps.get("error", reponse.status_code)),
            str(corps.get("error_description", reponse.text[:200])),
        )
    return str(reponse.json()["access_token"])


def jeton_client(kc_url: str, realm: str, client_id: str, secret: str) -> str:
    return _token(kc_url, realm, {"grant_type": "client_credentials", "client_id": client_id, "client_secret": secret})


def jeton_utilisateur(kc_url: str, realm: str, client_id: str, username: str, password: str) -> str:
    return _token(
        kc_url,
        realm,
        {"grant_type": "password", "client_id": client_id, "username": username, "password": password},
    )


def payload(jeton: str) -> dict:
    """Charge utile du JWT, sans vérification de signature : diagnostic uniquement."""
    partie = jeton.split(".")[1]
    partie += "=" * (-len(partie) % 4)
    return json.loads(base64.urlsafe_b64decode(partie))


def realm_existe(kc_url: str, realm: str) -> bool:
    try:
        return httpx.get(f"{kc_url}/realms/{realm}/.well-known/openid-configuration", timeout=10).status_code == 200
    except httpx.HTTPError:
        return False


class Fournisseur:
    """Un jeton mis en cache et renouvelé 30 s avant son `exp` : les étapes n'y pensent pas."""

    def __init__(self, fabrique: Callable[[], str]) -> None:
        self._fabrique = fabrique
        self._jeton = ""
        self._exp = 0.0

    def __call__(self) -> str:
        if not self._jeton or time.time() > self._exp - 30:
            self._jeton = self._fabrique()
            self._exp = float(payload(self._jeton).get("exp", time.time() + 60))
        return self._jeton


def ouvrir_direct_grants(kc_url: str, admin_username: str, admin_password: str, realm: str, client_id: str) -> None:
    """DEV SEULEMENT : autorise le grant `password` sur `<realm>/<client_id>` via l'admin du realm master."""
    admin = jeton_utilisateur(kc_url, "master", "admin-cli", admin_username, admin_password)
    entetes = {"Authorization": f"Bearer {admin}"}
    clients = httpx.get(
        f"{kc_url}/admin/realms/{realm}/clients", params={"clientId": client_id}, headers=entetes, timeout=15
    )
    clients.raise_for_status()
    trouves = [c for c in clients.json() if c.get("clientId") == client_id]
    if not trouves:
        raise RuntimeError(f"client {client_id} absent du realm {realm}")
    representation = trouves[0]
    representation["directAccessGrantsEnabled"] = True
    reponse = httpx.put(
        f"{kc_url}/admin/realms/{realm}/clients/{representation['id']}",
        json=representation,
        headers=entetes,
        timeout=15,
    )
    reponse.raise_for_status()
