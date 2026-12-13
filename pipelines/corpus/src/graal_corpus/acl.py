# SPDX-License-Identifier: Apache-2.0
"""Le coeur du modèle de sécurité : des permissions de source à la liste de principaux d'Ecphoria.

Fonctions pures, sans entrée-sortie. Le vocabulaire de sortie est le contrat C1 :

    user:<email en minuscules>   une personne
    atlassian:<accountId>        un compte Confluence dont l'email est masqué
    group:<id d'annuaire>        un groupe (seulement quand la liste est une union pure)
    org:all                      toute l'organisation

Modèle d'entrée : une permission de document est une **intersection de couches**, chaque couche
étant une **union d'entrées**. Confluence : couche 1 = droits de lecture de l'espace, puis une couche
par ancêtre (ou la page elle-même) qui porte une restriction de lecture — les restrictions
s'intersectent le long de la chaîne d'ancêtres. SharePoint : une seule couche (les droits effectifs
de l'élément).

Règles de sécurité, dans l'ordre où elles comptent :

1. **Échec fermé.** Un principal non résolu (groupe inconnu ou non développé, groupe de site non
   rattaché, utilisateur sans email ni compte) n'est jamais deviné : il ne contribue à rien, il est
   compté et échantillonné. S'il ne reste rien, la liste est `[]` (visible de personne), jamais
   `None`. Dans une intersection, perdre des membres d'une couche ne peut que rétrécir le résultat.
2. **Aplatir en personnes.** La sortie contient toujours les personnes (`user:` / `atlassian:`).
   `group:<id>` s'y ajoute seulement quand la liste est une union pure (une seule couche
   restrictive) : dans une intersection, un groupe ouvrirait le document à des gens qui ne
   passent pas les autres couches.
3. **`None` (sans restriction) n'est produit que si la source dit « public pour toute
   l'organisation » ET que l'opérateur a activé `CORPUS_PUBLIC_AS_UNRESTRICTED`.** Sinon ce cas
   donne `["org:all"]`.
"""

from __future__ import annotations

import json
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from graal_corpus.util import digest_of

ORG_ALL = "org:all"
SAMPLE_LIMIT = 5


@dataclass(frozen=True)
class Member:
    """Un membre développé d'un groupe, tel que la source le décrit."""

    email: str | None = None
    account_id: str | None = None
    label: str = ""


@dataclass(frozen=True)
class UserEntry:
    email: str | None = None
    account_id: str | None = None
    label: str = ""


@dataclass(frozen=True)
class GroupEntry:
    """Un groupe d'annuaire. `members=None` : impossible à développer (non résolu).

    `emit_group=False` quand le groupe n'est que le SOUS-ENSEMBLE d'un groupe plus large (les
    propriétaires d'un groupe 365) : émettre `group:<id>` ouvrirait le document à tous les membres.
    """

    group_id: str
    members: tuple[Member, ...] | None
    label: str = ""
    emit_group: bool = True


@dataclass(frozen=True)
class OrgEntry:
    """Toute l'organisation."""


@dataclass(frozen=True)
class UnresolvedEntry:
    label: str


Entry = UserEntry | GroupEntry | OrgEntry | UnresolvedEntry
Layer = tuple[Entry, ...]


@dataclass(frozen=True)
class ResolvedAcl:
    acl: list[str] | None
    unresolved: tuple[str, ...] = ()

    @property
    def unresolved_summary(self) -> dict[str, Any]:
        return {
            "count": len(self.unresolved),
            "samples": list(self.unresolved[:SAMPLE_LIMIT]),
        }


def user_principal(email: str | None, account_id: str | None) -> str | None:
    """`user:<email>` si l'email est exploitable, sinon `atlassian:<id>`, sinon rien."""
    mail = (email or "").strip().lower()
    if mail and "@" in mail and " " not in mail:
        return f"user:{mail}"
    account = (account_id or "").strip()
    if account:
        return f"atlassian:{account}"
    return None


@dataclass
class _LayerValue:
    everyone: bool = False
    users: set[str] = field(default_factory=set)
    groups: set[str] = field(default_factory=set)
    unresolved: list[str] = field(default_factory=list)


def _evaluate(layer: Iterable[Entry]) -> _LayerValue:
    value = _LayerValue()
    for entry in layer:
        if isinstance(entry, OrgEntry):
            value.everyone = True
        elif isinstance(entry, UserEntry):
            principal = user_principal(entry.email, entry.account_id)
            if principal is None:
                value.unresolved.append(entry.label or "user:?")
            else:
                value.users.add(principal)
        elif isinstance(entry, GroupEntry):
            if entry.members is None:
                value.unresolved.append(entry.label or f"group:{entry.group_id}")
                continue
            for member in entry.members:
                principal = user_principal(member.email, member.account_id)
                if principal is None:
                    value.unresolved.append(
                        member.label or f"member-of:{entry.group_id}"
                    )
                else:
                    value.users.add(principal)
            if entry.emit_group and entry.group_id:
                value.groups.add(f"group:{entry.group_id}")
        else:
            value.unresolved.append(entry.label)
    return value


def resolve_acl(
    layers: Sequence[Layer], *, public_as_unrestricted: bool = False
) -> ResolvedAcl:
    """Intersection des couches, aplatie en principaux C1, en échec fermé."""
    values = [_evaluate(layer) for layer in layers]
    unresolved: list[str] = []
    for value in values:
        for label in value.unresolved:
            if label not in unresolved:
                unresolved.append(label)
    if not values:
        # Aucune couche : la source n'a rien dit sur qui peut lire. On ne devine pas.
        return ResolvedAcl([], ("no_permission_information",))
    restrictive = [v for v in values if not v.everyone]
    if not restrictive:
        return ResolvedAcl(
            None if public_as_unrestricted else [ORG_ALL], tuple(unresolved)
        )
    users = set.intersection(*(v.users for v in restrictive))
    principals = set(users)
    if len(restrictive) == 1:
        principals |= restrictive[0].groups
    return ResolvedAcl(sorted(principals), tuple(unresolved))


def acl_digest(acl: list[str] | None) -> str:
    """Empreinte stable d'une liste de principaux (`null` et `[]` diffèrent)."""
    return digest_of(None if acl is None else sorted(acl))


class Overrides:
    """Fichier d'exceptions de l'opérateur, dernier recours pour un principal non résolu.

    Format JSON :

        {"principals": {"<clé>": ["alice@x.fr", "user:bob@x.fr", "group:<id>", "org:all"]},
         "m365_groups": {"<siteId>": "<id du groupe 365 du site>"}}

    Une clé est celle que la source écrit dans les principaux non résolus (`acl_unresolved`) ou l'un
    des identifiants listés dans le README (id de groupe de site, nom de connexion, nom affiché).
    """

    def __init__(
        self,
        principals: Mapping[str, Sequence[str]] | None = None,
        m365_groups: Mapping[str, str] | None = None,
    ) -> None:
        self.principals = {k: list(v) for k, v in (principals or {}).items()}
        self.m365_groups = dict(m365_groups or {})

    @classmethod
    def load(cls, path: str | None) -> Overrides:
        if not path:
            return cls()
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise ValueError("CORPUS_PRINCIPAL_OVERRIDES : un objet JSON est attendu")
        return cls(data.get("principals"), data.get("m365_groups"))

    def entries_for(self, keys: Iterable[str]) -> tuple[Entry, ...] | None:
        """Entrées de la première clé connue, ou None. Une valeur vide force « personne »."""
        for key in keys:
            if key in self.principals:
                return tuple(_override_entry(v, key) for v in self.principals[key])
        return None


def _override_entry(value: str, key: str) -> Entry:
    text = value.strip()
    if text == ORG_ALL:
        return OrgEntry()
    if text.startswith("group:"):
        return GroupEntry(text[6:], (), label=f"override:{key}")
    if text.startswith("atlassian:"):
        return UserEntry(account_id=text[10:], label=f"override:{key}")
    if text.startswith("user:"):
        text = text[5:]
    return UserEntry(email=text, label=f"override:{key}")
