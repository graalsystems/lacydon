# SPDX-License-Identifier: Apache-2.0
"""The heart of the security model: from source permissions to Ecphoria's list of principals.

Pure functions, no input/output. The output vocabulary is contract C1:

    user:<lowercase email>       a person
    atlassian:<accountId>        a Confluence account whose email is hidden
    group:<directory id>         a group (only when the list is a pure union)
    org:all                      the whole organization

Input model: a document permission is an **intersection of layers**, each layer
being a **union of entries**. Confluence: layer 1 = the space's read rights, then one layer
per ancestor (or the page itself) that carries a read restriction: restrictions
intersect along the ancestor chain. SharePoint: a single layer (the effective rights
of the item).

Security rules, in the order in which they matter:

1. **Fail closed.** An unresolved principal (unknown or unexpanded group, unattached site
   group, user with neither email nor account) is never guessed: it contributes nothing, it is
   counted and sampled. If nothing remains, the list is `[]` (visible to nobody), never
   `None`. In an intersection, losing members of a layer can only narrow the result.
2. **Flatten into people.** The output always contains the people (`user:` / `atlassian:`).
   `group:<id>` is added only when the list is a pure union (a single restrictive
   layer): in an intersection, a group would open the document to people who do not
   pass the other layers.
3. **`None` (unrestricted) is only produced if the source says "public for the whole
   organization" AND the operator has enabled `CORPUS_PUBLIC_AS_UNRESTRICTED`.** Otherwise this case
   gives `["org:all"]`.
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
    """An expanded member of a group, as the source describes it."""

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
    """A directory group. `members=None`: impossible to expand (unresolved).

    `emit_group=False` when the group is only the SUBSET of a larger group (the
    owners of a 365 group): emitting `group:<id>` would open the document to all members.
    """

    group_id: str
    members: tuple[Member, ...] | None
    label: str = ""
    emit_group: bool = True


@dataclass(frozen=True)
class OrgEntry:
    """The whole organization."""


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
    """`user:<email>` if the email is usable, otherwise `atlassian:<id>`, otherwise nothing."""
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
    """Intersection of the layers, flattened into C1 principals, fail closed."""
    values = [_evaluate(layer) for layer in layers]
    unresolved: list[str] = []
    for value in values:
        for label in value.unresolved:
            if label not in unresolved:
                unresolved.append(label)
    if not values:
        # No layer: the source said nothing about who can read. We do not guess.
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
    """Stable fingerprint of a list of principals (`null` and `[]` differ)."""
    return digest_of(None if acl is None else sorted(acl))


class Overrides:
    """Operator exception file, last resort for an unresolved principal.

    JSON format:

        {"principals": {"<key>": ["alice@x.fr", "user:bob@x.fr", "group:<id>", "org:all"]},
         "m365_groups": {"<siteId>": "<id of the site's 365 group>"}}

    A key is the one the source writes in the unresolved principals (`acl_unresolved`) or one
    of the identifiers listed in the README (site group id, login name, display name).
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
            raise ValueError("CORPUS_PRINCIPAL_OVERRIDES: a JSON object is expected")
        return cls(data.get("principals"), data.get("m365_groups"))

    def entries_for(self, keys: Iterable[str]) -> tuple[Entry, ...] | None:
        """Entries of the first known key, or None. An empty value forces "nobody"."""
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
