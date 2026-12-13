# SPDX-License-Identifier: Apache-2.0
"""Faux Ecphoria : le contrat C3 (API des documents) avec sa sémantique réelle.

Ce qui compte pour les tests de sécurité est reproduit : visibilité par ACL (`acl` nul = sans
restriction, `[]` = personne, sinon intersection non vide avec les principaux), mise à jour en place
de l'ACL et des facettes sans nouvelle version, expiration par chemin, statistiques, erreurs par
document dans un lot, rôles (seuls `service` et `admin` posent des principaux).
"""

from __future__ import annotations

import json
import re
from collections import Counter
from typing import Any

import httpx

MAX_DOCS = 500
MAX_BODY = 16 * 1024 * 1024
HEADING = re.compile(r"^#{1,6}\s+(.*)$", re.MULTILINE)


def sections_of(markdown: str) -> list[tuple[str, str]]:
    """(titre de section, texte) : découpe sur les titres, une section minimum."""
    parts: list[tuple[str, str]] = []
    trail = ""
    current: list[str] = []
    for line in markdown.split("\n"):
        match = HEADING.match(line)
        if match:
            if "".join(current).strip():
                parts.append((trail, "\n".join(current).strip()))
            trail, current = match.group(1).strip(), []
        else:
            current.append(line)
    if "".join(current).strip() or not parts:
        parts.append((trail, "\n".join(current).strip()))
    return parts


class FakeEcphoria:
    def __init__(self) -> None:
        # clé -> (rôle, locataire) ; la clé du rédacteur et celle du service des tests.
        self.keys: dict[str, tuple[str, str]] = {
            "writer-key": ("writer", "t1"),
            "service-key": ("service", "t1"),
            "reader-key": ("reader", "t1"),
        }
        self.projects: dict[str, dict[str, dict[str, Any]]] = {}
        self.requests: list[
            tuple[str, str, int]
        ] = []  # (route, project, nb d'éléments)
        self.batches: list[list[str]] = []
        self.sent_content: Counter[str] = Counter()
        self.fail_paths: set[str] = set()
        self.inject: dict[str, list[int]] = {}
        self.role = ""  # rôle de la requête en cours (les statistiques en dépendent)

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handle)

    # Lecture directe pour les assertions des tests --------------------------------------------

    def docs(self, project: str = "kb") -> dict[str, dict[str, Any]]:
        return self.projects.get(project, {})

    def active(self, project: str = "kb") -> dict[str, dict[str, Any]]:
        return {p: d for p, d in self.docs(project).items() if d["active"]}

    @staticmethod
    def visible(doc: dict[str, Any], principals: list[str]) -> bool:
        acl = doc["acl"]
        return doc["active"] and (acl is None or bool(set(acl) & set(principals)))

    def visible_paths(self, principals: list[str], project: str = "kb") -> set[str]:
        return {p for p, d in self.docs(project).items() if self.visible(d, principals)}

    # HTTP -----------------------------------------------------------------------------------

    def _error(self, status: int, code: str, message: str) -> httpx.Response:
        return httpx.Response(
            status,
            json={"error": {"code": code, "message": message, "request_id": "req-1"}},
        )

    def handle(self, request: httpx.Request) -> httpx.Response:
        auth = request.headers.get("Authorization", "")
        key = auth.removeprefix("Bearer ").strip()
        if key not in self.keys:
            return self._error(401, "unauthorized", "clé inconnue")
        role, _tenant = self.keys[key]
        path = request.url.path
        route = path.removeprefix("/api/v1/documents/")
        queued = self.inject.get(route)
        if queued:
            return httpx.Response(queued.pop(0), headers={"Retry-After": "0"}, json={})
        if len(request.content) > MAX_BODY:
            return self._error(413, "payload_too_large", "corps trop gros")
        body = json.loads(request.content) if request.content else {}
        principals = body.get("principals") or [
            p for p in request.headers.get("X-Ecphoria-Principals", "").split(",") if p
        ]
        if principals and role not in ("service", "admin"):
            return self._error(403, "forbidden", "principals réservés au rôle service")
        write = role in ("writer", "admin")
        if route in ("batch", "acl", "expire", "prune") and not write:
            return self._error(403, "forbidden", "rôle rédacteur requis")
        if route in ("search", "read") and role not in ("service", "admin"):
            return self._error(403, "forbidden", "rôle service requis")
        handler = {
            "batch": self._batch,
            "acl": self._acl,
            "expire": self._expire,
            "search": self._search,
            "read": self._read,
            "stats": self._stats,
        }.get(route)
        if handler is None:
            return self._error(404, "not_found", path)
        project = body.get("project") or request.url.params.get("project") or ""
        if not project:
            return self._error(400, "invalid_request", "project requis")
        self.role = role
        status, payload = handler(project, body, principals)
        return httpx.Response(status, json=payload)

    # Routes ---------------------------------------------------------------------------------

    def _batch(
        self, project: str, body: dict[str, Any], _p: list[str]
    ) -> tuple[int, Any]:
        documents = body.get("documents") or []
        self.requests.append(("batch", project, len(documents)))
        if len(documents) > MAX_DOCS:
            return 400, {
                "error": {"code": "too_many_documents", "message": "500 au plus"}
            }
        store = self.projects.setdefault(project, {})
        results: list[dict[str, Any]] = []
        errors: list[dict[str, str]] = []
        self.batches.append([d.get("path", "") for d in documents])
        for doc in documents:
            path = doc.get("path")
            if not isinstance(path, str) or not path or "#" in path:
                errors.append({"path": str(path), "error": "chemin invalide"})
                continue
            if not (doc.get("content") or "").strip():
                errors.append({"path": path, "error": "contenu vide"})
                continue
            acl = doc.get("acl")
            if acl is not None and not (
                isinstance(acl, list) and all(isinstance(a, str) for a in acl)
            ):
                errors.append({"path": path, "error": "acl invalide"})
                continue
            if path in self.fail_paths:
                errors.append({"path": path, "error": "échec injecté"})
                continue
            chunks = len(sections_of(doc["content"]))
            existing = store.get(path)
            if (
                existing
                and existing["active"]
                and existing["content"] == doc["content"]
            ):
                existing.update(
                    acl=acl,
                    facets=doc.get("facets") or {},
                    metadata=doc.get("metadata") or {},
                    valid_from=doc.get("valid_from"),
                )
                results.append(
                    {
                        "path": path,
                        "chunks": chunks,
                        "inserted": 0,
                        "superseded": 0,
                        "confirmed": chunks,
                        "removed": 0,
                    }
                )
                continue
            superseded = existing["chunks"] if existing and existing["active"] else 0
            store[path] = {
                "content": doc["content"],
                "chunks": chunks,
                "acl": acl,
                "facets": doc.get("facets") or {},
                "metadata": doc.get("metadata") or {},
                "valid_from": doc.get("valid_from"),
                "active": True,
                "versions": (existing["versions"] + 1) if existing else 1,
            }
            self.sent_content[path] += 1
            results.append(
                {
                    "path": path,
                    "chunks": chunks,
                    "inserted": chunks,
                    "superseded": superseded,
                    "confirmed": 0,
                    "removed": 0,
                }
            )
        return 200, {"results": results, "errors": errors}

    def _acl(
        self, project: str, body: dict[str, Any], _p: list[str]
    ) -> tuple[int, Any]:
        updates = body.get("updates") or []
        self.requests.append(("acl", project, len(updates)))
        store = self.projects.setdefault(project, {})
        updated, unknown = 0, []
        for update in updates:
            doc = store.get(update.get("path"))
            if doc is None or not doc["active"]:
                unknown.append(update.get("path"))
                continue
            doc["acl"] = update.get("acl")
            updated += doc["chunks"]
        return 200, {"updated": updated, "unknown_paths": unknown}

    def _expire(
        self, project: str, body: dict[str, Any], _p: list[str]
    ) -> tuple[int, Any]:
        paths = body.get("paths") or []
        self.requests.append(("expire", project, len(paths)))
        store = self.projects.setdefault(project, {})
        expired = 0
        for path in paths:
            doc = store.get(path)
            if doc and doc["active"]:
                doc["active"] = False
                expired += doc["chunks"]
        return 200, {"expired": expired}

    def _search(
        self, project: str, body: dict[str, Any], principals: list[str]
    ) -> tuple[int, Any]:
        terms = [t for t in re.findall(r"\w+", (body.get("query") or "").lower()) if t]
        k = min(int(body.get("k", 5)), 20)
        hits: list[dict[str, Any]] = []
        for path, doc in sorted(self.docs(project).items()):
            if not self.visible(doc, principals):
                continue
            for ordinal, (trail, text) in enumerate(sections_of(doc["content"])):
                score = sum(text.lower().count(t) for t in terms)
                if score:
                    facets = doc["facets"]
                    hits.append(
                        {
                            "path": path,
                            "section": trail,
                            "ordinal": ordinal,
                            "excerpt": text[:600],
                            "score": float(score),
                            "title": facets.get("title"),
                            "url": facets.get("url"),
                            "source": facets.get("source"),
                            "container": facets.get("container"),
                            "modified_at": facets.get("modified_at"),
                        }
                    )
        hits.sort(key=lambda h: (-h["score"], h["path"]))
        return 200, {"mode": "lexical", "hits": hits[:k]}

    def _read(
        self, project: str, body: dict[str, Any], principals: list[str]
    ) -> tuple[int, Any]:
        doc = self.docs(project).get(body.get("path", ""))
        if doc is None or not self.visible(doc, principals):
            return 404, {"error": {"code": "not_found", "message": "document inconnu"}}
        return 200, {
            "path": body["path"],
            "title": doc["facets"].get("title"),
            "url": doc["facets"].get("url"),
            "markdown": doc["content"],
            "sections": [t for t, _ in sections_of(doc["content"])],
        }

    def _stats(
        self, project: str, _b: dict[str, Any], _p: list[str]
    ) -> tuple[int, Any]:
        active = self.active(project)
        if self.role == "reader":
            # Une clé de lecture seule ne voit que les documents non restreints (serveur réel).
            active = {p: d for p, d in active.items() if d["acl"] is None}
        by_source: Counter[str] = Counter()
        by_container: Counter[str] = Counter()
        for doc in active.values():
            by_source[doc["facets"].get("source", "")] += 1
            by_container[doc["facets"].get("container", "")] += 1
        return 200, {
            "documents": len(active),
            "sections": sum(d["chunks"] for d in active.values()),
            "restricted": sum(1 for d in active.values() if d["acl"] is not None),
            "by_source": dict(by_source),
            "by_container": dict(by_container.most_common(50)),
            "last_ingest_at": "2026-12-12T00:00:00Z",
        }
