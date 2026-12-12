# SPDX-License-Identifier: Apache-2.0
"""Faux Confluence Cloud (REST v2 + v1) sur `httpx.MockTransport`."""

from __future__ import annotations

import re
from collections import Counter
from typing import Any

import httpx


class FakeConfluence:
    def __init__(self, host: str = "acme.atlassian.net", page_size: int = 2) -> None:
        self.host = host
        self.page_size = page_size
        self.spaces: dict[str, dict[str, Any]] = {}
        self.pages: dict[str, dict[str, Any]] = {}
        self.folders: dict[str, dict[str, Any]] = {}
        self.space_read: dict[str, list[tuple[str, str]]] = {}
        self.groups: dict[str, dict[str, Any]] = {}
        self.users: dict[str, dict[str, Any]] = {}
        self.calls: Counter[str] = Counter()
        self.inject: dict[str, list[tuple[int, dict[str, str]]]] = {}
        self._next = 100
        self.clock = "2026-11-30T10:00:00.000Z"

    # Construction -------------------------------------------------------------------------

    def add_user(
        self, account_id: str, email: str | None, name: str | None = None
    ) -> None:
        self.users[account_id] = {
            "accountId": account_id,
            "displayName": name or account_id,
            **({"email": email} if email else {}),
        }

    def add_group(self, group_id: str, name: str, members: list[str] | None) -> None:
        self.groups[group_id] = {"id": group_id, "name": name, "members": members}

    def add_space(self, key: str, read: list[tuple[str, str]]) -> None:
        self.spaces[key] = {"id": str(len(self.spaces) + 1), "key": key}
        self.space_read[key] = list(read)

    def add_page(
        self,
        space: str,
        title: str,
        body: str,
        *,
        page_id: str | None = None,
        parent: str | None = None,
        parent_type: str = "page",
        users: list[str] | None = None,
        groups: list[str] | None = None,
        labels: list[str] | None = None,
        author: str = "u-author",
    ) -> str:
        self._next += 1
        pid = page_id or str(self._next)
        self.pages[pid] = {
            "id": pid,
            "space": space,
            "title": title,
            "body": body,
            "version": 1,
            "parent": parent,
            "parent_type": parent_type if parent else None,
            "users": list(users or []),
            "groups": list(groups or []),
            "labels": list(labels or []),
            "author": author,
            "status": "current",
            "modified": self.clock,
        }
        return pid

    def add_folder(
        self, folder_id: str, parent: str | None = None, users: list[str] | None = None
    ) -> None:
        self.folders[folder_id] = {
            "id": folder_id,
            "parent": parent,
            "parent_type": "folder" if parent in self.folders else "page",
            "users": list(users or []),
            "groups": [],
        }

    def edit_page(
        self, page_id: str, body: str, modified: str = "2026-12-01T09:00:00.000Z"
    ) -> None:
        page = self.pages[page_id]
        page["body"] = body
        page["version"] += 1
        page["modified"] = modified

    def delete_page(self, page_id: str) -> None:
        del self.pages[page_id]

    def restrict(
        self,
        page_id: str,
        users: list[str] | None = None,
        groups: list[str] | None = None,
    ) -> None:
        self.pages[page_id]["users"] = list(users or [])
        self.pages[page_id]["groups"] = list(groups or [])

    # Transport ----------------------------------------------------------------------------

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handle)

    def handle(self, request: httpx.Request) -> httpx.Response:
        route, match = self._route(request.url.path)
        self.calls[route] += 1
        queued = self.inject.get(route)
        if queued:
            status, headers = queued.pop(0)
            return httpx.Response(status, headers=headers, json={"message": "injected"})
        if route == "unknown":
            return httpx.Response(404, json={"message": f"no route {request.url.path}"})
        params = dict(request.url.params)
        handler = getattr(self, f"_h_{route}")
        status, body = handler(match, params)
        return httpx.Response(status, json=body)

    ROUTES = [
        ("spaces", r"^/wiki/api/v2/spaces$"),
        ("space_pages", r"^/wiki/api/v2/spaces/(\w+)/pages$"),
        ("space_perms", r"^/wiki/api/v2/spaces/(\w+)/permissions$"),
        ("page", r"^/wiki/api/v2/pages/(\w+)$"),
        ("folder", r"^/wiki/api/v2/folders/(\w+)$"),
        ("content_list", r"^/wiki/rest/api/content$"),
        ("restriction", r"^/wiki/rest/api/content/(\w+)/restriction/byOperation/read$"),
        ("members", r"^/wiki/rest/api/group/([\w-]+)/membersByGroupId$"),
        ("user", r"^/wiki/rest/api/user$"),
    ]

    def _route(self, path: str) -> tuple[str, re.Match[str] | None]:
        for name, pattern in self.ROUTES:
            found = re.match(pattern, path)
            if found:
                return name, found
        return "unknown", None

    def _page_slice(
        self, items: list[Any], params: dict[str, str], path: str, extra: str = ""
    ) -> tuple[list[Any], dict[str, Any]]:
        offset = int(params.get("cursor", "0"))
        size = min(int(params.get("limit", "25")), self.page_size)
        chunk = items[offset : offset + size]
        links: dict[str, Any] = {}
        if offset + size < len(items):
            links["next"] = f"{path}?cursor={offset + size}&limit={size}{extra}"
        return chunk, {"_links": links}

    def _h_spaces(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        items = [
            s
            for s in self.spaces.values()
            if "keys" not in params or s["key"] == params["keys"]
        ]
        chunk, links = self._page_slice(items, params, "/wiki/api/v2/spaces")
        return 200, {
            "results": [{"id": s["id"], "key": s["key"]} for s in chunk],
            **links,
        }

    def _space_by_id(self, space_id: str) -> str | None:
        for key, space in self.spaces.items():
            if space["id"] == space_id:
                return key
        return None

    def _h_space_pages(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        key = self._space_by_id(m.group(1))
        if key is None:
            return 404, {}
        items = [
            p
            for p in self.pages.values()
            if p["space"] == key and p["status"] == "current"
        ]
        items.sort(key=lambda p: p["id"])
        chunk, links = self._page_slice(
            items, params, f"/wiki/api/v2/spaces/{m.group(1)}/pages"
        )
        results = [
            {
                "id": p["id"],
                "title": p["title"],
                "status": p["status"],
                "parentId": p["parent"],
                "parentType": p["parent_type"],
                "version": {
                    "number": p["version"],
                    "createdAt": p["modified"],
                    "authorId": p["author"],
                },
                "_links": {"webui": f"/spaces/{key}/pages/{p['id']}"},
            }
            for p in chunk
        ]
        return 200, {"results": results, **links}

    def _h_page(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        page = self.pages.get(m.group(1))
        if page is None:
            return 404, {}
        return 200, {
            "id": page["id"],
            "title": page["title"],
            "body": {
                "export_view": {"representation": "export_view", "value": page["body"]}
            },
            "labels": {"results": [{"name": n} for n in page["labels"]]},
        }

    def _h_space_perms(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        key = self._space_by_id(m.group(1))
        if key is None:
            return 404, {}
        entries = [
            {
                "id": f"{kind}-{pid}",
                "principal": {"type": kind, "id": pid},
                "operation": {"key": "read", "targetType": "space"},
            }
            for kind, pid in self.space_read[key]
        ]
        entries.append(  # un droit d'écriture ne doit jamais être lu comme un droit de lecture
            {
                "id": "noise",
                "principal": {"type": "user", "id": "u-writer-only"},
                "operation": {"key": "create", "targetType": "page"},
            }
        )
        chunk, links = self._page_slice(
            entries, params, f"/wiki/api/v2/spaces/{m.group(1)}/permissions"
        )
        return 200, {"results": chunk, **links}

    def _h_folder(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        folder = self.folders.get(m.group(1))
        if folder is None:
            return 404, {}
        return 200, {
            "id": folder["id"],
            "parentId": folder["parent"],
            "parentType": folder["parent_type"],
        }

    def _restriction_obj(self, item: dict[str, Any]) -> dict[str, Any]:
        return {
            "user": {"results": [self.users_view(u) for u in item["users"]]},
            "group": {
                "results": [
                    {
                        "type": "group",
                        "name": self.groups.get(g, {}).get("name", g),
                        "id": g,
                    }
                    for g in item["groups"]
                ]
            },
        }

    def users_view(self, account_id: str) -> dict[str, Any]:
        # La liste de restrictions ne porte pas l'email : il faut chercher le compte.
        return {"type": "known", "accountId": account_id, "displayName": account_id}

    def _h_content_list(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        items = [p for p in self.pages.values() if p["space"] == params.get("spaceKey")]
        items.sort(key=lambda p: p["id"])
        start = int(params.get("start", "0"))
        size = min(int(params.get("limit", "25")), self.page_size)
        chunk = items[start : start + size]
        body: dict[str, Any] = {
            "results": [
                {
                    "id": p["id"],
                    "type": "page",
                    "restrictions": {
                        "read": {
                            "operation": "read",
                            "restrictions": self._restriction_obj(p),
                        }
                    },
                }
                for p in chunk
            ],
            "_links": {},
        }
        if start + size < len(items):
            body["_links"]["next"] = f"/wiki/rest/api/content?start={start + size}"
        return 200, body

    def _h_restriction(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        item = self.pages.get(m.group(1)) or self.folders.get(m.group(1))
        if item is None:
            return 404, {}
        return 200, {"operation": "read", "restrictions": self._restriction_obj(item)}

    def _h_members(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        group = self.groups.get(m.group(1))
        if group is None or group["members"] is None:
            return 404, {}
        start = int(params.get("start", "0"))
        size = min(int(params.get("limit", "25")), self.page_size)
        chunk = group["members"][start : start + size]
        body: dict[str, Any] = {
            "results": [
                {
                    "accountId": a,
                    "displayName": a,
                    # L'email d'un membre n'est pas dans cette liste : il faut chercher le compte.
                }
                for a in chunk
            ],
            "_links": {},
        }
        if start + size < len(group["members"]):
            body["_links"]["next"] = "next"
        return 200, body

    def _h_user(self, m: Any, params: dict[str, str]) -> tuple[int, Any]:
        user = self.users.get(params.get("accountId", ""))
        return (200, user) if user else (404, {})
