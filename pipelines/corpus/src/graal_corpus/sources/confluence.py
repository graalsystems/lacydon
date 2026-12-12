# SPDX-License-Identifier: Apache-2.0
"""Confluence Cloud : pages d'un espace, corps `export_view`, permissions par page.

Points d'API employés (tous listés, avec ce qu'on en suppose, dans « Ce qui n'est pas prouvé » du README) :

    GET /wiki/api/v2/spaces[?keys=K]                          espaces
    GET /wiki/api/v2/spaces/{id}/pages                        inventaire des pages (curseur)
    GET /wiki/api/v2/pages/{id}?body-format=export_view&include-labels=true
    GET /wiki/api/v2/spaces/{id}/permissions                  droits de l'espace (opération read)
    GET /wiki/api/v2/folders/{id}                             parent d'un dossier
    GET /wiki/rest/api/content?spaceKey=K&type=page&expand=restrictions.read.restrictions.*
    GET /wiki/rest/api/content/{id}/restriction/byOperation/read
    GET /wiki/rest/api/group/{id}/membersByGroupId            développement d'un groupe
    GET /wiki/rest/api/user?accountId=…                       email et nom d'un compte

Détection de changement : `version.number`. Suppressions : comparaison avec l'inventaire complet.
"""

from __future__ import annotations

from collections.abc import Callable, Iterator, Mapping
from typing import Any
from urllib.parse import parse_qs, urlparse

from graal_corpus.acl import (
    GroupEntry,
    Layer,
    Member,
    OrgEntry,
    Overrides,
    UnresolvedEntry,
    UserEntry,
)
from graal_corpus.httpapi import Api, ApiError
from graal_corpus.records import (
    Checkpoint,
    DocMeta,
    Fetched,
    Remove,
    ScanEvent,
    SourceError,
    Upsert,
)
from graal_corpus.util import normalize_iso

MAX_DEPTH = 50


class ConfluenceSource:
    source = "confluence"

    def __init__(
        self,
        api: Api,
        *,
        root_url: str,
        site_host: str,
        overrides: Overrides | None = None,
        org_groups: frozenset[str] = frozenset(),
        max_pages: int = 100000,
        max_raw_bytes: int = 50 * 1024 * 1024,
    ) -> None:
        self.api = api
        base = root_url.rstrip("/")
        self.root = base[: -len("/wiki")] if base.endswith("/wiki") else base
        self.site_host = site_host
        self.overrides = overrides or Overrides()
        self.org_groups = org_groups
        self.max_pages = max_pages
        self.max_raw_bytes = max_raw_bytes
        self.list_pages = 0
        self.complete = True
        self._users: dict[str, dict[str, Any] | None] = {}
        self._groups: dict[str, tuple[Member, ...] | None] = {}
        self._snapshot: _Snapshot | None = None

    # Appels --------------------------------------------------------------------------------

    def _get(
        self, path: str, params: Mapping[str, Any] | None = None, **kw: Any
    ) -> Any:
        return self.api.get_json(f"{self.root}{path}", params, **kw)

    def _paginate_v2(
        self, path: str, params: Mapping[str, Any]
    ) -> Iterator[dict[str, Any]]:
        cursor: str | None = None
        while True:
            query = dict(params)
            if cursor:
                query["cursor"] = cursor
            data = self._get(path, query)
            self.list_pages += 1
            yield from data.get("results", [])
            nxt = (data.get("_links") or {}).get("next")
            cursor = (
                parse_qs(urlparse(nxt).query).get("cursor", [None])[0] if nxt else None
            )
            if not cursor:
                return
            if self.list_pages >= self.max_pages:
                self.complete = False
                return

    def _paginate_v1(
        self, path: str, params: Mapping[str, Any], limit: int
    ) -> Iterator[Any]:
        start = 0
        while True:
            data = self._get(path, {**params, "limit": limit, "start": start})
            self.list_pages += 1
            results = data.get("results", [])
            yield from results
            if not (data.get("_links") or {}).get("next") or not results:
                return
            start += len(results)
            if self.list_pages >= self.max_pages:
                self.complete = False
                return

    # Conteneurs ----------------------------------------------------------------------------

    def list_containers(self) -> list[str]:
        return sorted(
            s["key"] for s in self._paginate_v2("/wiki/api/v2/spaces", {"limit": 250})
        )

    def _space(self, key: str) -> dict[str, Any]:
        found = list(
            self._paginate_v2("/wiki/api/v2/spaces", {"keys": key, "limit": 1})
        )
        if not found:
            raise SourceError(f"espace Confluence introuvable : {key}")
        return found[0]

    def _inventory(self, space_id: str) -> list[dict[str, Any]]:
        return list(
            self._paginate_v2(
                f"/wiki/api/v2/spaces/{space_id}/pages",
                {"limit": 250, "status": "current"},
            )
        )

    # Extraction ----------------------------------------------------------------------------

    def path_for(self, space_key: str, page_id: str) -> str:
        return f"confluence/{self.site_host}/{space_key}/{page_id}"

    def scan(
        self,
        container: str,
        state: Mapping[str, Any],
        known: Mapping[str, Mapping[str, Any]],
    ) -> Iterator[ScanEvent]:
        space = self._space(container)
        space_id = str(space["id"])
        pages = self._inventory(space_id)
        snapshot = _Snapshot(space_id, container)
        for page in pages:
            snapshot.parents[str(page["id"])] = (
                str(page["parentId"]) if page.get("parentId") else None,
                page.get("parentType"),
            )
        self._snapshot = snapshot
        if self.complete:
            listed = {self.path_for(container, str(p["id"])) for p in pages}
            for path in sorted(set(known) - listed):
                yield Remove(path)
        for page in pages:
            page_id = str(page["id"])
            path = self.path_for(container, page_id)
            version = str((page.get("version") or {}).get("number", ""))
            previous = known.get(path)
            if (
                previous
                and previous.get("version") == version
                and previous.get("raw_sha256")
            ):
                continue
            meta = DocMeta(
                path=path,
                source="confluence",
                container=container,
                title=page.get("title") or page_id,
                url=self._url(page),
                author=None,
                labels=[],
                mime="text/html",
                modified_at=normalize_iso((page.get("version") or {}).get("createdAt")),
                version=version,
                meta={
                    "parent_id": page.get("parentId"),
                    "parent_type": page.get("parentType"),
                },
            )
            author_id = (page.get("version") or {}).get("authorId")
            yield Upsert(
                meta,
                self._fetcher(meta, page_id, author_id),
                self._layers(container, page_id),
            )
        yield Checkpoint({})

    def _url(self, page: Mapping[str, Any]) -> str | None:
        webui = (page.get("_links") or {}).get("webui")
        return f"https://{self.site_host}/wiki{webui}" if webui else None

    def _fetcher(
        self, meta: DocMeta, page_id: str, author_id: str | None
    ) -> Callable[[], Fetched]:
        def fetch() -> Fetched:
            data = self._get(
                f"/wiki/api/v2/pages/{page_id}",
                {"body-format": "export_view", "include-labels": "true"},
            )
            body = ((data.get("body") or {}).get("export_view") or {}).get(
                "value"
            ) or ""
            labels = ((data.get("labels") or {}).get("results")) or []
            meta.labels = sorted(
                {str(lb.get("name")) for lb in labels if lb.get("name")}
            )
            meta.title = data.get("title") or meta.title
            if author_id:
                info = self._user(author_id)
                meta.author = (info or {}).get("displayName") or (info or {}).get(
                    "publicName"
                )
            return Fetched(body.encode("utf-8"), "text/html")

        return fetch

    # Permissions ---------------------------------------------------------------------------

    def _layers(self, space_key: str, page_id: str) -> Callable[[], list[Layer]]:
        def build() -> list[Layer]:
            assert self._snapshot is not None
            return self._layers_now(self._snapshot, page_id)

        return build

    def refresh(
        self,
        container: str,
        entries: Mapping[str, Mapping[str, Any]],
        scan_state: Mapping[str, Any] | None = None,
    ) -> Iterator[tuple[str, list[Layer] | None]]:
        """Permissions seules : une paire (chemin, couches) par entrée, `None` si la page a disparu.

        `scan_state` (curseur de `extract`) est inutile ici : l'inventaire complet dit déjà ce qui existe.
        """
        space = self._space(container)
        space_id = str(space["id"])
        pages = self._inventory(space_id)
        snapshot = _Snapshot(space_id, container)
        for page in pages:
            snapshot.parents[str(page["id"])] = (
                str(page["parentId"]) if page.get("parentId") else None,
                page.get("parentType"),
            )
        self._snapshot = snapshot
        listed = {str(p["id"]) for p in pages}
        for path in sorted(entries):
            page_id = path.rsplit("/", 1)[-1]
            if page_id not in listed:
                yield path, None if self.complete else self._unknown_layers()
                continue
            yield path, self._layers_now(snapshot, page_id)

    @staticmethod
    def _unknown_layers() -> list[Layer]:
        return [(UnresolvedEntry("inventory_incomplete"),)]

    def _layers_now(self, snap: _Snapshot, page_id: str) -> list[Layer]:
        if snap.space_layer is None:
            snap.space_layer = self._space_layer(snap.space_id)
        layers: list[Layer] = [snap.space_layer]
        if snap.restrictions is None:
            snap.restrictions = self._bulk_restrictions(snap.space_key)
        seen: set[str] = set()
        current: tuple[str | None, str | None] = (page_id, "page")
        depth = 0
        while current[0] is not None and depth < MAX_DEPTH:
            cid, ctype = current
            assert cid is not None
            if cid in seen:
                break
            seen.add(cid)
            if cid in snap.restrictions:
                layer = snap.restrictions[cid]
            else:
                layer = self._direct_restrictions(cid)
                snap.restrictions[cid] = layer
            if layer is not None:
                layers.append(layer)
            if cid in snap.parents:
                current = snap.parents[cid]
            elif ctype == "folder":
                current = self._folder_parent(snap, cid)
            else:
                layers.append((UnresolvedEntry(f"ancestor:{cid}:{ctype}"),))
                break
            depth += 1
        return layers

    def _folder_parent(
        self, snap: _Snapshot, folder_id: str
    ) -> tuple[str | None, str | None]:
        data = self._get(f"/wiki/api/v2/folders/{folder_id}", missing_ok=True)
        if data is None:
            return None, None
        parent = (data.get("parentId"), data.get("parentType"))
        snap.parents[folder_id] = (
            str(parent[0]) if parent[0] else None,
            parent[1],
        )
        return snap.parents[folder_id]

    def _space_layer(self, space_id: str) -> Layer:
        entries: list[Any] = []
        for perm in self._paginate_v2(
            f"/wiki/api/v2/spaces/{space_id}/permissions", {"limit": 250}
        ):
            operation = perm.get("operation") or {}
            if operation.get("key") != "read" or operation.get("targetType") != "space":
                continue
            principal = perm.get("principal") or {}
            kind, pid = principal.get("type"), str(principal.get("id", ""))
            if kind == "user":
                entries.append(self._user_entry(pid, None))
            elif kind == "group":
                entries.extend(self._group_entries(pid, None))
            else:
                entries.append(UnresolvedEntry(f"space-principal:{kind}:{pid}"))
        return tuple(entries)

    def _bulk_restrictions(self, space_key: str) -> dict[str, Layer | None]:
        out: dict[str, Layer | None] = {}
        params = {
            "spaceKey": space_key,
            "type": "page",
            "expand": "restrictions.read.restrictions.user,restrictions.read.restrictions.group",
        }
        for item in self._paginate_v1("/wiki/rest/api/content", params, 100):
            read = ((item.get("restrictions") or {}).get("read") or {}).get(
                "restrictions"
            ) or {}
            out[str(item["id"])] = self._restriction_layer(read)
        return out

    def _direct_restrictions(self, content_id: str) -> Layer | None:
        data = self._get(
            f"/wiki/rest/api/content/{content_id}/restriction/byOperation/read",
            {"expand": "restrictions.user,restrictions.group"},
            missing_ok=True,
        )
        if data is None:
            return None
        return self._restriction_layer(data.get("restrictions") or {})

    def _restriction_layer(self, restrictions: Mapping[str, Any]) -> Layer | None:
        users = (restrictions.get("user") or {}).get("results") or []
        groups = (restrictions.get("group") or {}).get("results") or []
        if not users and not groups:
            return None  # aucune restriction à ce niveau : la couche n'existe pas
        entries: list[Any] = []
        for user in users:
            entries.append(
                self._user_entry(str(user.get("accountId", "")), user.get("email"))
            )
        for group in groups:
            gid = str(group.get("id") or "")
            if not gid:
                entries.append(UnresolvedEntry(f"group-without-id:{group.get('name')}"))
            else:
                entries.extend(self._group_entries(gid, group.get("name")))
        return tuple(entries)

    # Annuaire ------------------------------------------------------------------------------

    def _user(self, account_id: str) -> dict[str, Any] | None:
        if account_id not in self._users:
            try:
                data = self._get(
                    "/wiki/rest/api/user", {"accountId": account_id}, missing_ok=True
                )
            except ApiError:
                data = None
            self._users[account_id] = data
        return self._users[account_id]

    def _user_entry(self, account_id: str, email_hint: str | None) -> UserEntry:
        info = self._user(account_id) if account_id else None
        email = email_hint or (info or {}).get("email") or None
        return UserEntry(
            email=email, account_id=account_id or None, label=f"user:{account_id}"
        )

    def _group_entries(self, group_id: str, name: str | None) -> tuple[Any, ...]:
        if group_id in self.org_groups:
            return (OrgEntry(),)
        if group_id not in self._groups:
            self._groups[group_id] = self._expand_group(group_id)
        members = self._groups[group_id]
        if members is None:
            override = self.overrides.entries_for(
                [f"confluence-group:{group_id}", name or ""]
            )
            if override is not None:
                return override
            return (GroupEntry(group_id, None, label=f"group:{group_id}"),)
        return (GroupEntry(group_id, members, label=f"group:{group_id}"),)

    def _expand_group(self, group_id: str) -> tuple[Member, ...] | None:
        members: list[Member] = []
        start, limit = 0, 200
        while True:
            try:
                data = self._get(
                    f"/wiki/rest/api/group/{group_id}/membersByGroupId",
                    {"limit": limit, "start": start},
                    missing_ok=True,
                )
            except ApiError:
                return None
            if data is None:
                return None
            results = data.get("results", [])
            for user in results:
                account = str(user.get("accountId", ""))
                email = (
                    user.get("email")
                    or (self._user(account) or {}).get("email")
                    or None
                )
                members.append(
                    Member(
                        email=email, account_id=account or None, label=f"user:{account}"
                    )
                )
            if not (data.get("_links") or {}).get("next") or not results:
                return tuple(members)
            start += len(results)


class _Snapshot:
    """Ce qu'une exécution sait des permissions d'un espace (paresseux, jamais conservé)."""

    def __init__(self, space_id: str, space_key: str) -> None:
        self.space_id = space_id
        self.space_key = space_key
        self.parents: dict[str, tuple[str | None, str | None]] = {}
        self.space_layer: Layer | None = None
        self.restrictions: dict[str, Layer | None] | None = None
