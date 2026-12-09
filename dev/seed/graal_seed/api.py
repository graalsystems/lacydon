# SPDX-License-Identifier: Apache-2.0
"""Client HTTP de graal-api, borné au contrat `backend/protocol/src/main/resources/merged.yaml`.

Les media types sont ceux du contrat, ressource par ressource — `application/vnd.graal.systems.v1.<type>+json`
avec le `<type>` EXACT du contrat (`instance-type`, pas `instancetype` : ce piège a déjà coûté une heure).
Toute route est authentifiée par `Authorization: Bearer` + `X-Tenant` (c'est `X-Tenant` qui choisit le
realm, dev/keycloak/README.md §6).

Un 501 est levé comme `FonctionCoupee` : c'est une fonction volontairement coupée (règle 2 de CLAUDE.md),
jamais une panne à réinstruire — les étapes le classent « bloqué par », pas « échec ».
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
    def __init__(self, methode: str, chemin: str, statut: int, corps: Any) -> None:
        self.methode, self.chemin, self.statut, self.corps = methode, chemin, statut, corps
        extrait = corps if isinstance(corps, str) else _json_court(corps)
        super().__init__(f"{methode} {chemin} → http={statut} {extrait}")

    @property
    def code(self) -> str:
        if isinstance(self.corps, dict):
            return str(self.corps.get("code", ""))
        return ""

    @property
    def message(self) -> str:
        if isinstance(self.corps, dict):
            return str(self.corps.get("message", ""))
        return str(self.corps)[:200]


class FonctionCoupee(ApiError):
    """501 `feature_disabled` : la fonction est coupée par décision, le message nomme laquelle."""


def _json_court(objet: Any, limite: int = 200) -> str:
    import json

    texte = json.dumps(objet, ensure_ascii=False)
    return texte if len(texte) <= limite else texte[:limite] + "…"


class Api:
    def __init__(self, url: str, tenant: str, jeton: Callable[[], str], timeout: float = 60.0) -> None:
        self.url = url.rstrip("/")
        self.tenant = tenant
        self._jeton = jeton
        self._http = httpx.Client(base_url=f"{self.url}/api/v1", timeout=timeout)

    def _entetes(self, accept: str | None, content_type: str | None) -> dict[str, str]:
        entetes = {"Authorization": f"Bearer {self._jeton()}", "X-Tenant": self.tenant}
        if accept:
            entetes["Accept"] = accept
        if content_type:
            entetes["Content-Type"] = content_type
        return entetes

    def requete(
        self,
        methode: str,
        chemin: str,
        type_: str | None = None,
        corps: Any = None,
        params: dict[str, Any] | None = None,
        fichiers: Any = None,
        content_type: str | None = None,
    ) -> httpx.Response:
        """Réponse brute, sans lever : pour MESURER un code (le rapport cite des codes, pas des suppositions)."""
        accept = vnd(type_) if type_ else None
        ct = content_type or (accept if corps is not None else None)
        return self._http.request(
            methode,
            chemin,
            headers=self._entetes(accept, None if fichiers is not None else ct),
            json=corps if (corps is not None and fichiers is None and ct != PATCH) else None,
            content=(_dumps(corps) if ct == PATCH else None),
            params=params,
            files=fichiers,
        )

    @staticmethod
    def _corps(reponse: httpx.Response) -> Any:
        if not reponse.content:
            return None
        try:
            return reponse.json()
        except ValueError:
            return reponse.text

    def _verifier(self, methode: str, chemin: str, reponse: httpx.Response) -> Any:
        corps = self._corps(reponse)
        if reponse.status_code == 501:
            raise FonctionCoupee(methode, chemin, 501, corps)
        if reponse.status_code >= 400:
            raise ApiError(methode, chemin, reponse.status_code, corps)
        return corps

    def get(self, chemin: str, type_: str, params: dict[str, Any] | None = None) -> Any:
        return self._verifier("GET", chemin, self.requete("GET", chemin, type_, params=params))

    def liste(self, chemin: str, type_: str, params: dict[str, Any] | None = None) -> list[dict]:
        """Une liste, que la route rende un tableau ou une `Page` (`content`)."""
        corps = self.get(chemin, type_, params)
        if isinstance(corps, dict) and "content" in corps:
            return list(corps["content"])
        if isinstance(corps, list):
            return corps
        raise ApiError("GET", chemin, 200, f"réponse inattendue : {_json_court(corps)}")

    def trouver(self, chemin: str, type_: str, params: dict[str, Any] | None = None, **criteres: Any) -> dict | None:
        """Premier élément dont chaque critère (clé de premier niveau) est égal à la valeur attendue."""
        for element in self.liste(chemin, type_, params):
            if all(element.get(cle) == valeur for cle, valeur in criteres.items()):
                return element
        return None

    def post(self, chemin: str, type_: str, corps: Any, params: dict[str, Any] | None = None) -> Any:
        return self._verifier("POST", chemin, self.requete("POST", chemin, type_, corps=corps, params=params))

    def post_fichier(self, chemin: str, type_: str, nom: str, contenu: bytes) -> Any:
        fichiers = {"filename": (nom, contenu, "application/octet-stream")}
        return self._verifier("POST", chemin, self.requete("POST", chemin, type_, fichiers=fichiers))

    def patch(self, chemin: str, type_: str, operations: list[dict]) -> Any:
        return self._verifier(
            "PATCH", chemin, self.requete("PATCH", chemin, type_, corps=operations, content_type=PATCH)
        )

    def delete(self, chemin: str, params: dict[str, Any] | None = None) -> int:
        reponse = self.requete("DELETE", chemin, params=params)
        self._verifier("DELETE", chemin, reponse)
        return reponse.status_code

    def statut(self, methode: str, chemin: str, type_: str | None = None, corps: Any = None) -> tuple[int, Any]:
        """(code HTTP, corps) sans lever : pour les mesures qui ne doivent pas arrêter le seed."""
        reponse = self.requete(methode, chemin, type_, corps=corps)
        return reponse.status_code, self._corps(reponse)


def _dumps(objet: Any) -> bytes:
    import json

    return json.dumps(objet, ensure_ascii=False).encode("utf-8")
