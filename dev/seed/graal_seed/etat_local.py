# SPDX-License-Identifier: Apache-2.0
"""Cache LOCAL des identifiants d'affectation créés par le seed (gitignoré, dans dev/data/).

Pourquoi il existe : `GET /assignments` rend 400 dès qu'une affectation porte un principal de type
`client` ou `group` (`RoleManager : Unknown principal type client`, mesuré le 2026-09-25) — or c'est
précisément ce type que le RBAC exige pour l'application `agent-mcp`. Le seed ne peut donc pas
RETROUVER ces affectations pour les supprimer au `--reset` ; il note leurs identifiants ici quand il
les crée. L'existence, elle, est vérifiée par `GET /permissions` (la vue effective du RBAC), jamais
par ce cache : il ne sert qu'à la suppression, et son absence n'est qu'un avertissement.
"""

from __future__ import annotations

import json
from pathlib import Path


class EtatLocal:
    def __init__(self, chemin: Path) -> None:
        self.chemin = chemin
        self._donnees: dict[str, list[str]] = {}
        if chemin.is_file():
            try:
                self._donnees = json.loads(chemin.read_text(encoding="utf-8"))
            except ValueError:
                self._donnees = {}

    def ajouter(self, categorie: str, identifiant: str) -> None:
        liste = self._donnees.setdefault(categorie, [])
        if identifiant not in liste:
            liste.append(identifiant)
            self._ecrire()

    def retirer(self, categorie: str, identifiant: str) -> None:
        liste = self._donnees.get(categorie, [])
        if identifiant in liste:
            liste.remove(identifiant)
            self._ecrire()

    def lister(self, categorie: str) -> list[str]:
        return list(self._donnees.get(categorie, []))

    def _ecrire(self) -> None:
        self.chemin.parent.mkdir(parents=True, exist_ok=True)
        self.chemin.write_text(json.dumps(self._donnees, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
