# SPDX-License-Identifier: Apache-2.0
"""Faux Microsoft Graph (SharePoint) sur `httpx.MockTransport`."""

from __future__ import annotations

import re
from collections import Counter
from typing import Any
from urllib.parse import quote

import httpx

BASE = "https://graph.microsoft.com/v1.0"


def user_grant(user_id: str, email: str | None = None) -> dict[str, Any]:
    user: dict[str, Any] = {"id": user_id, "displayName": user_id}
    if email:
        user["email"] = email
    return {"user": user}


def group_grant(group_id: str, name: str | None = None) -> dict[str, Any]:
    return {"group": {"id": group_id, "displayName": name or group_id}}


def site_group_grant(group_id: str, display: str) -> dict[str, Any]:
    return {"siteGroup": {"id": group_id, "displayName": display, "loginName": display}}


def site_user_grant(
    login: str, display: str = "", email: str | None = None
) -> dict[str, Any]:
    out: dict[str, Any] = {
        "id": login,
        "displayName": display or login,
        "loginName": login,
    }
    if email:
        out["email"] = email
    return {"siteUser": out}


class FakeGraph:
    def __init__(self, page_size: int = 3) -> None:
        self.page_size = page_size
        self.sites: dict[str, dict[str, Any]] = {}
        self.items: dict[
            str, dict[str, dict[str, Any]]
        ] = {}  # drive -> item id -> item
        self.groups: dict[str, dict[str, Any]] = {}
        self.users: dict[str, dict[str, Any]] = {}
        self.calls: Counter[str] = Counter()
        self.perm_calls: list[str] = []
        self.downloads: list[str] = []
        self.inject: dict[str, list[tuple[int, dict[str, str]]]] = {}
        self.seq = 0

    # Construction -------------------------------------------------------------------------

    def add_site(self, site_id: str, alias: str, drives: list[str]) -> None:
        self.sites[site_id] = {
            "id": site_id,
            "webUrl": f"https://contoso.sharepoint.com/sites/{alias}",
            "drives": list(drives),
        }
        for drive in drives:
            self.items[drive] = {
                "root": self._new("root", None, "root", folder=True, perms=[])
            }

    def add_user(self, user_id: str, mail: str | None, upn: str | None = None) -> None:
        self.users[user_id] = {
            "id": user_id,
            "mail": mail,
            "userPrincipalName": upn or mail or f"{user_id}@contoso.onmicrosoft.com",
        }

    def add_group(
        self,
        group_id: str,
        members: list[str] | None,
        owners: list[str] | None = None,
        *,
        nickname: str | None = None,
        unified: bool = False,
    ) -> None:
        self.groups[group_id] = {
            "id": group_id,
            "members": members,
            "owners": owners or [],
            "nickname": nickname,
            "types": ["Unified"] if unified else [],
        }

    def _new(
        self,
        item_id: str,
        parent: str | None,
        name: str,
        *,
        folder: bool = False,
        content: bytes = b"",
        mime: str = "text/plain",
        perms: list[dict[str, Any]] | None = None,
        shared: bool = False,
    ) -> dict[str, Any]:
        self.seq += 1
        return {
            "id": item_id,
            "parent": parent,
            "name": name,
            "folder": folder,
            "content": content,
            "mime": mime,
            "perms": perms,
            "shared": shared,
            "etag": 1,
            "seq": self.seq,
            "deleted": False,
            "modified": "2026-11-30T10:00:00Z",
        }

    def add_folder(
        self,
        drive: str,
        item_id: str,
        name: str,
        parent: str = "root",
        perms: list[dict[str, Any]] | None = None,
    ) -> None:
        self.items[drive][item_id] = self._new(
            item_id, parent, name, folder=True, perms=perms
        )

    def add_file(
        self,
        drive: str,
        item_id: str,
        name: str,
        content: bytes,
        *,
        parent: str = "root",
        perms: list[dict[str, Any]] | None = None,
        shared: bool = False,
        mime: str = "text/plain",
    ) -> None:
        self.items[drive][item_id] = self._new(
            item_id,
            parent,
            name,
            content=content,
            perms=perms,
            shared=shared,
            mime=mime,
        )

    def touch(self, drive: str, item_id: str, content: bytes | None = None) -> None:
        item = self.items[drive][item_id]
        if content is not None:
            item["content"] = content
        item["etag"] += 1
        self.seq += 1
        item["seq"] = self.seq

    def set_perms(
        self, drive: str, item_id: str, perms: list[dict[str, Any]] | None
    ) -> None:
        """Change des droits SANS changer le contenu ni la version : le delta ne le voit pas."""
        self.items[drive][item_id]["perms"] = perms

    def delete(self, drive: str, item_id: str) -> None:
        item = self.items[drive][item_id]
        item["deleted"] = True
        self.seq += 1
        item["seq"] = self.seq

    # Transport ----------------------------------------------------------------------------

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handle)

    ROUTES = [
        ("drives", r"^/v1.0/sites/([^/]+)/drives$"),
        ("delta", r"^/v1.0/drives/([^/]+)/root/delta$"),
        ("root", r"^/v1.0/drives/([^/]+)/root$"),
        ("content", r"^/v1.0/drives/([^/]+)/items/([^/]+)/content$"),
        ("item", r"^/v1.0/drives/([^/]+)/items/([^/]+)$"),
        ("permissions", r"^/v1.0/drives/([^/]+)/items/([^/]+)/permissions$"),
        ("members", r"^/v1.0/groups/([^/]+)/transitiveMembers/microsoft.graph.user$"),
        ("owners", r"^/v1.0/groups/([^/]+)/owners$"),
        ("groups", r"^/v1.0/groups$"),
        ("user", r"^/v1.0/users/([^/]+)$"),
        ("site", r"^/v1.0/sites/([^/]+)$"),
    ]

    def handle(self, request: httpx.Request) -> httpx.Response:
        path = request.url.path
        name, match = "", None
        for candidate, pattern in self.ROUTES:
            match = re.match(pattern, path)
            if match:
                name = candidate
                break
        if match is None:
            return httpx.Response(404, json={"error": {"code": "itemNotFound"}})
        self.calls[name] += 1
        queued = self.inject.get(name)
        if queued:
            status, headers = queued.pop(0)
            return httpx.Response(status, headers=headers, json={"error": "injected"})
        params = dict(request.url.params)
        status, body = getattr(self, f"_h_{name}")(match, params)
        if isinstance(body, bytes):
            return httpx.Response(status, content=body)
        return httpx.Response(status, json=body)

    # Calcul des droits --------------------------------------------------------------------

    def effective(self, drive: str, item_id: str) -> list[dict[str, Any]]:
        items = self.items[drive]
        item = items[item_id]
        if item["perms"] is not None:
            return [{**p, "id": f"{item_id}-{i}"} for i, p in enumerate(item["perms"])]
        parent = item["parent"]
        if parent is None:
            return []
        inherited = self.effective(drive, parent)
        return [{**p, "inheritedFrom": {"id": parent}} for p in inherited]

    def gone(self, drive: str, item_id: str) -> bool:
        """Absent, supprimé, ou sous un dossier supprimé (le Graph réel répond 404 à ses enfants)."""
        items = self.items.get(drive, {})
        current: str | None = item_id
        while current is not None:
            item = items.get(current)
            if item is None or item["deleted"]:
                return True
            current = item["parent"]
        return False

    # Routes -------------------------------------------------------------------------------

    def _h_drives(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        site = self.sites.get(m.group(1))
        if site is None:
            return 404, {}
        return 200, {"value": [{"id": d} for d in site["drives"]]}

    def _item_json(self, drive: str, item: dict[str, Any]) -> dict[str, Any]:
        out: dict[str, Any] = {
            "id": item["id"],
            "name": item["name"],
            "eTag": f'"{{{item["id"]}}},{item["etag"]}"',
            "cTag": f'"c:{item["etag"]}"',
            "size": len(item["content"]),
            "webUrl": f"https://contoso.sharepoint.com/{quote(item['name'])}",
            "lastModifiedDateTime": item["modified"],
            "lastModifiedBy": {"user": {"displayName": "Alice Martin"}},
            "parentReference": {"id": item["parent"], "driveId": drive},
        }
        if item["deleted"]:
            return {
                "id": item["id"],
                "deleted": {"state": "deleted"},
                "parentReference": out["parentReference"],
            }
        if item["folder"]:
            out["folder"] = {"childCount": 0}
        else:
            out["file"] = {"mimeType": item["mime"]}
        if item["shared"]:
            out["shared"] = {"scope": "users"}
        return out

    def _h_delta(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        drive = m.group(1)
        if drive not in self.items:
            return 404, {}
        token = int(params["token"]) if "token" in params else None
        skip = int(params.get("$skiptoken", "0"))
        horizon = int(params.get("_s", str(self.seq)))
        rows = sorted(
            (
                i
                for i in self.items[drive].values()
                if i["id"] != "root"
                and i["seq"] <= horizon
                and (token is None or i["seq"] > token)
                and not (token is None and i["deleted"])
            ),
            key=lambda i: i["seq"],
        )
        chunk = rows[skip : skip + self.page_size]
        body: dict[str, Any] = {"value": [self._item_json(drive, i) for i in chunk]}
        base = f"{BASE}/drives/{drive}/root/delta"
        if skip + self.page_size < len(rows):
            extra = f"&token={token}" if token is not None else ""
            body["@odata.nextLink"] = (
                f"{base}?$skiptoken={skip + self.page_size}&_s={horizon}{extra}"
            )
        else:
            body["@odata.deltaLink"] = f"{base}?token={horizon}"
        return 200, body

    def _h_root(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        return (200, {"id": "root"}) if m.group(1) in self.items else (404, {})

    def move(
        self,
        drive: str,
        item_id: str,
        parent: str | None = None,
        name: str | None = None,
    ) -> None:
        """Déplace ou renomme : seul l'élément revient dans le delta, pas ses descendants."""
        item = self.items[drive][item_id]
        item["parent"] = parent or item["parent"]
        item["name"] = name or item["name"]
        item["etag"] += 1
        self.seq += 1
        item["seq"] = self.seq

    def _h_content(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        item = self.items.get(m.group(1), {}).get(m.group(2))
        if item is None or self.gone(m.group(1), m.group(2)):
            return 404, {}
        self.downloads.append(m.group(2))
        return 200, item["content"]

    def _h_item(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        """`GET /drives/{d}/items/{id}` : l'existence seule (`$select=id`)."""
        if self.gone(m.group(1), m.group(2)):
            return 404, {"error": {"code": "itemNotFound"}}
        return 200, {"id": m.group(2)}

    def _h_permissions(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        drive, item_id = m.group(1), m.group(2)
        if self.gone(drive, item_id):
            return 404, {}
        self.perm_calls.append(item_id)
        perms = [
            {"roles": ["read"], "grantedToV2": p, **extra}
            for p, extra in self._split(drive, item_id)
        ]
        return 200, {"value": perms}

    def _split(
        self, drive: str, item_id: str
    ) -> list[tuple[dict[str, Any], dict[str, Any]]]:
        return [
            (
                {
                    k: v
                    for k, v in p.items()
                    if k not in ("id", "inheritedFrom", "roles")
                },
                {k: v for k, v in p.items() if k in ("id", "inheritedFrom")},
            )
            for p in self.effective(drive, item_id)
        ]

    def _h_members(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        return self._members_paged(
            self.groups.get(m.group(1)),
            "members",
            params,
            m.group(1),
            "transitiveMembers/microsoft.graph.user",
        )

    def _h_owners(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        return self._members_paged(
            self.groups.get(m.group(1)), "owners", params, m.group(1), "owners"
        )

    def _members_paged(
        self,
        group: dict[str, Any] | None,
        field: str,
        params: dict[str, str],
        gid: str,
        tail: str,
    ) -> tuple[int, Any]:
        if group is None or group[field] is None:
            return 404, {}
        skip = int(params.get("$skiptoken", "0"))
        users = [
            {
                "@odata.type": "#microsoft.graph.user",
                "id": u,
                "mail": self.users[u]["mail"],
                "userPrincipalName": self.users[u]["userPrincipalName"],
            }
            for u in group[field]
            if u in self.users
        ]
        chunk = users[skip : skip + self.page_size]
        body: dict[str, Any] = {"value": chunk}
        if skip + self.page_size < len(users):
            body["@odata.nextLink"] = (
                f"{BASE}/groups/{gid}/{tail}?$skiptoken={skip + self.page_size}"
            )
        return 200, body

    def _h_groups(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        match = re.search(r"mailNickname eq '([^']+)'", params.get("$filter", ""))
        nick = match.group(1) if match else None
        found = [
            {"id": g["id"], "groupTypes": g["types"]}
            for g in self.groups.values()
            if nick and g["nickname"] == nick
        ]
        return 200, {"value": found}

    def _h_user(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        user = self.users.get(m.group(1))
        if user is None:
            return 404, {}
        return 200, {
            "mail": user["mail"],
            "userPrincipalName": user["userPrincipalName"],
        }

    def _h_site(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        site = self.sites.get(m.group(1))
        if site is None:
            return 404, {}
        return 200, {"id": site["id"], "webUrl": site["webUrl"]}
