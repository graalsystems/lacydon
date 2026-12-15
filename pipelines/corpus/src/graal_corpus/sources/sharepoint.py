# SPDX-License-Identifier: Apache-2.0
"""SharePoint par Microsoft Graph : `delta` par bibliothèque (drive), téléchargement, permissions.

Points d'API employés (voir « Ce qui n'est pas prouvé » du README) :

    GET /sites/{siteId}/drives                                 bibliothèques d'un site
    GET /drives/{driveId}/root/delta                           changements (curseur = deltaLink)
    GET /drives/{driveId}/items/{id}/content                   octets (redirection préauthentifiée)
    GET /drives/{driveId}/items/{id}/permissions               droits effectifs (hérités ou propres)
    GET /groups/{id}/transitiveMembers/microsoft.graph.user    membres d'un groupe Entra
    GET /groups/{id}/owners                                    propriétaires d'un groupe 365
    GET /groups?$filter=mailNickname eq '<alias>'              groupe 365 d'un site
    GET /users/{id}?$select=mail,userPrincipalName             email d'un utilisateur
    GET /sites/{id}?$select=webUrl                             adresse d'un site

Conteneur = `<siteId>/<driveId>`. Chemin C2 = `sharepoint/<siteId>/<driveId>/<itemId>`.

**Dossiers retenus.** `CORPUS_SHAREPOINT_FOLDERS` et `CORPUS_SHAREPOINT_EXCLUDE_FOLDERS` limitent une
bibliothèque à des sous-arbres. Graph ne donne de delta que sur la racine d'une bibliothèque SharePoint :
tout est donc listé, et un fichier n'est retenu que si son dossier, remonté d'identifiant en
identifiant jusqu'à la racine, tombe dans le périmètre. Les dossiers vus par le delta sont gardés dans
le curseur (`folders`) : un dossier renommé ou déplacé reste juste, et à la fin d'une passe les
fichiers déjà connus sont reclassés (un dossier sorti du périmètre retire ses fichiers). Un fichier dont
la chaîne de dossiers est incomplète est écarté (`unscoped`). Changer le périmètre relance une passe
complète.

**Appels de permissions.** Par défaut (`CORPUS_FILE_PERMISSIONS=always`) les droits de chaque fichier
sont lus : c'est le seul mode exact. Le mode `auto` est une économie d'appels que l'opérateur choisit
en connaissance de cause : les droits d'un fichier y sont ceux de son dossier, sauf droits propres. On
lit alors ceux du dossier parent (un appel par dossier et par exécution), et ceux du fichier lui-même
SEULEMENT dans trois cas : (1) le fichier porte la facette `shared` (partagé, donc
susceptible d'avoir des droits propres) ; (2) il fait partie des `CORPUS_PERMISSION_PROBE` premiers
fichiers du dossier, lus en sonde : si l'un diffère du dossier, le dossier est marqué divergent et
TOUS ses fichiers sont lus un à un ; (3) le mode est `always`. `never` ne lit jamais que les dossiers.
Le risque d'`auto` et de `never` (un fichier à droits propres plus étroits que son dossier, non partagé,
hors sonde, dans un dossier non divergent, est alors indexé avec les droits du dossier : il est
SUR-PARTAGÉ) est dit dans le README ; c'est pourquoi aucun des deux n'est le défaut.
"""

from __future__ import annotations

import posixpath
import re
from collections.abc import Callable, Iterator, Mapping
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import quote, urlparse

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

GUID = r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
FEDERATED = re.compile(rf"federateddirectoryclaimprovider\|({GUID})(_o)?$")
TENANT_GROUP = re.compile(rf"\|tenant\|({GUID})$")
MEMBERSHIP = re.compile(r"\|membership\|(.+)$")
EVERYONE_MARKERS = ("c:0(.s|true", "spo-grid-all-users/")
MIME_BY_EXT = {
    "md": "text/markdown",
    "markdown": "text/markdown",
    "txt": "text/plain",
    "csv": "text/csv",
    "html": "text/html",
    "htm": "text/html",
    "pdf": "application/pdf",
    "docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
}


def split_container(container: str) -> tuple[str, str]:
    site_id, _, drive_id = container.rpartition("/")
    if not site_id or not drive_id:
        raise SourceError(
            f"conteneur SharePoint attendu sous la forme <siteId>/<driveId> : {container!r}"
        )
    return site_id, drive_id


def _folder_key(path: str) -> str:
    """Chemin de dossier comparable : sans `/` de bord ni d'espace autour, casse ignorée."""
    return "/".join(p.strip() for p in path.strip().strip("/").split("/")).casefold()


def extension_of(name: str) -> str:
    return posixpath.splitext(name)[1].lstrip(".").lower()


@dataclass
class _Folder:
    perms: list[dict[str, Any]]
    signature: frozenset[Any]
    probes: int = 0
    divergent: bool = False


@dataclass
class _Cache:
    folders: dict[str, _Folder] = field(default_factory=dict)
    gone: set[str] = field(
        default_factory=set
    )  # dossiers disparus : un seul appel chacun


def permission_signature(perms: list[dict[str, Any]]) -> frozenset[Any]:
    """Ce qui compte d'une liste de permissions : qui, avec quel rôle (ni l'id, ni l'héritage)."""
    out: set[Any] = set()
    for perm in perms:
        roles = tuple(sorted(perm.get("roles") or ()))
        for identity in _identities(perm):
            for kind, value in identity.items():
                if isinstance(value, Mapping):
                    out.add(
                        (
                            kind,
                            str(value.get("id") or value.get("loginName") or ""),
                            roles,
                        )
                    )
    return frozenset(out)


def _identities(perm: Mapping[str, Any]) -> list[Mapping[str, Any]]:
    """Les `identitySet` d'une permission (`grantedToV2`, ou `grantedToIdentitiesV2` d'un lien)."""
    found: list[Mapping[str, Any]] = []
    if perm.get("grantedToV2"):
        found.append(perm["grantedToV2"])
    found.extend(perm.get("grantedToIdentitiesV2") or [])
    return found


class SharePointSource:
    source = "sharepoint"

    def __init__(
        self,
        api: Api,
        *,
        base_url: str,
        overrides: Overrides | None = None,
        extensions: frozenset[str] = frozenset(),
        max_pages: int = 100000,
        max_raw_bytes: int = 50 * 1024 * 1024,
        file_permissions: str = "always",
        permission_probe: int = 2,
        max_group_members: int = 50000,
        include_folders: tuple[str, ...] = (),
        exclude_folders: tuple[str, ...] = (),
    ) -> None:
        self.api = api
        self.include_folders = tuple(_folder_key(f) for f in include_folders)
        self.exclude_folders = tuple(_folder_key(f) for f in exclude_folders)
        self.unscoped = 0
        self.base = base_url.rstrip("/")
        self.overrides = overrides or Overrides()
        self.extensions = extensions
        self.max_pages = max_pages
        self.max_raw_bytes = max_raw_bytes
        self.file_permissions = file_permissions
        self.permission_probe = permission_probe
        self.max_group_members = max_group_members
        self.list_pages = 0
        self.complete = True
        self.ignored_links = 0
        self._cache = _Cache()
        self._users: dict[str, str | None] = {}
        self._groups: dict[tuple[str, bool], tuple[Member, ...] | None] = {}
        self._m365: dict[str, str | None] = {}

    def _url(self, path: str) -> str:
        return path if path.startswith("http") else f"{self.base}{path}"

    # Conteneurs ----------------------------------------------------------------------------

    def list_containers(self, site_id: str | None = None) -> list[str]:
        """Les bibliothèques (`<siteId>/<driveId>`) d'un site ; `site_id` obligatoire."""
        if not site_id:
            raise SourceError("lister les bibliothèques demande un identifiant de site")
        drives = self._paged(f"/sites/{site_id}/drives")
        return sorted(f"{site_id}/{d['id']}" for d in drives)

    def _paged(
        self, path: str, params: Mapping[str, Any] | None = None
    ) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        url: str | None = self._url(path)
        query = params
        while url:
            data = self.api.get_json(url, query)
            query = None
            out.extend(data.get("value", []))
            url = data.get("@odata.nextLink")
        return out

    # Extraction ----------------------------------------------------------------------------

    def path_for(self, site_id: str, drive_id: str, item_id: str) -> str:
        return f"sharepoint/{site_id}/{drive_id}/{item_id}"

    def scan(
        self,
        container: str,
        state: Mapping[str, Any],
        known: Mapping[str, Mapping[str, Any]],
    ) -> Iterator[ScanEvent]:
        site_id, drive_id = split_container(container)
        scope = self._scope_signature()
        if scope != (state.get("scope") or ""):
            # Périmètre nouveau ou changé : passe complète, les fichiers sortis sont retirés.
            state = {}
        full = (
            bool(state.get("full"))
            if state.get("next_link")
            else not state.get("delta_link")
        )
        seen: set[str] = set(state.get("seen", [])) if state.get("next_link") else set()
        folders: dict[str, list[str]] = {
            k: list(v) for k, v in (state.get("folders") or {}).items()
        }
        root_id = self._root_id(drive_id) if scope else ""
        url = state.get("next_link") or state.get("delta_link")
        url = url or f"/drives/{drive_id}/root/delta"
        params: Mapping[str, Any] | None = None if "?" in url else {"$top": 200}
        while True:
            data = self.api.get_json(self._url(url), params)
            params = None
            self.list_pages += 1
            if scope:
                # Les dossiers d'abord : un fichier peut précéder son dossier dans la page.
                for item in data.get("value", []):
                    if item.get("deleted") is not None:
                        folders.pop(str(item["id"]), None)
                    elif item.get("folder") is not None or item.get("root") is not None:
                        parent = (item.get("parentReference") or {}).get("id") or ""
                        folders[str(item["id"])] = [str(parent), item.get("name") or ""]
            for item in data.get("value", []):
                path = self.path_for(site_id, drive_id, str(item["id"]))
                if item.get("deleted") is not None:
                    if path in known:
                        yield Remove(path)
                    continue
                if item.get("folder") is not None or item.get("file") is None:
                    continue
                name = item.get("name") or ""
                if self.extensions and extension_of(name) not in self.extensions:
                    continue
                parent_id = str((item.get("parentReference") or {}).get("id") or "")
                if scope and not self._in_scope(parent_id, folders, root_id):
                    if path in known:
                        yield Remove(path)
                    continue
                seen.add(path)
                version = str(
                    item.get("eTag")
                    or item.get("cTag")
                    or item.get("lastModifiedDateTime")
                )
                previous = known.get(path)
                if (
                    previous
                    and previous.get("version") == version
                    and (previous.get("meta") or {}).get("parent_id") == parent_id
                ):
                    continue
                yield self._upsert(
                    container, site_id, drive_id, path, item, version, parent_id
                )
            next_link = data.get("@odata.nextLink")
            if next_link:
                yield Checkpoint(
                    self._scoped(
                        {"next_link": next_link, "full": full, "seen": sorted(seen)},
                        scope,
                        folders,
                    )
                )
                url = next_link
                if self.list_pages >= self.max_pages:
                    self.complete = False
                    return
                continue
            if full:
                for path in sorted(set(known) - seen):
                    yield Remove(path)
            elif scope:
                # Un dossier renommé ou déplacé ne fait pas revenir ses fichiers dans le delta.
                for path in sorted(set(known) - seen):
                    parent = str(
                        ((known[path].get("meta") or {}).get("parent_id")) or ""
                    )
                    if not self._in_scope(parent, folders, root_id, count=False):
                        yield Remove(path)
            yield Checkpoint(
                self._scoped(
                    {"delta_link": data.get("@odata.deltaLink")}, scope, folders
                )
            )
            return

    # Périmètre par dossiers ----------------------------------------------------------------

    def _scope_signature(self) -> str:
        if not self.include_folders and not self.exclude_folders:
            return ""
        return "|".join(
            ["+" + f for f in self.include_folders]
            + ["-" + f for f in self.exclude_folders]
        )

    @staticmethod
    def _scoped(
        state: dict[str, Any], scope: str, folders: dict[str, list[str]]
    ) -> dict[str, Any]:
        if scope:
            state["scope"] = scope
            state["folders"] = folders
        return state

    def _root_id(self, drive_id: str) -> str:
        data = self.api.get_json(
            self._url(f"/drives/{drive_id}/root"), {"$select": "id"}
        )
        return str(data["id"])

    def _in_scope(
        self,
        parent_id: str,
        folders: Mapping[str, list[str]],
        root_id: str,
        *,
        count: bool = True,
    ) -> bool:
        names: list[str] = []
        current = parent_id
        while current != root_id:
            folder = folders.get(current)
            if folder is None or len(names) > 256:
                if count:
                    self.unscoped += 1
                return False
            names.append(folder[1])
            current = folder[0]
        key = _folder_key("/".join(reversed(names)))

        def under(prefix: str) -> bool:
            return key == prefix or key.startswith(prefix + "/")

        if self.include_folders and not any(map(under, self.include_folders)):
            return False
        return not any(map(under, self.exclude_folders))

    def _upsert(
        self,
        container: str,
        site_id: str,
        drive_id: str,
        path: str,
        item: Mapping[str, Any],
        version: str,
        parent_id: str,
    ) -> Upsert:
        name = item.get("name") or str(item["id"])
        size = int(item.get("size") or 0)
        mime = (item.get("file") or {}).get("mimeType") or MIME_BY_EXT.get(
            extension_of(name), "application/octet-stream"
        )
        author = ((item.get("lastModifiedBy") or {}).get("user") or {}).get(
            "displayName"
        )
        meta = DocMeta(
            path=path,
            source="sharepoint",
            container=container,
            title=name,
            url=item.get("webUrl"),
            author=author,
            labels=[],
            mime=mime,
            modified_at=normalize_iso(item.get("lastModifiedDateTime")),
            version=version,
            meta={
                "parent_id": parent_id,
                "shared": item.get("shared") is not None,
                "name": name,
                "size": size,
                "site_id": site_id,
            },
        )
        item_id = str(item["id"])

        def fetch() -> Fetched:
            if size > self.max_raw_bytes:
                return Fetched(b"", mime, oversize=size)
            data = self.api.get_bytes(
                self._url(f"/drives/{drive_id}/items/{quote(item_id)}/content")
            )
            return Fetched(data, mime)

        def layers() -> list[Layer]:
            return self._layers(
                site_id, drive_id, item_id, parent_id, meta.meta["shared"]
            )

        return Upsert(meta, fetch, layers)

    # Rafraîchissement des permissions ------------------------------------------------------

    def refresh(
        self,
        container: str,
        entries: Mapping[str, Mapping[str, Any]],
        scan_state: Mapping[str, Any] | None = None,
    ) -> Iterator[tuple[str, list[Layer] | None]]:
        """Permissions seules ; `None` pour un fichier qui n'existe plus à la source.

        Mode `always` : chaque fichier est relu (`/permissions`), un 404 dit la suppression, sans
        appel de plus. Modes `auto` et `never` : les permissions d'un fichier sont déduites de son
        dossier, aucun appel par fichier ne dirait donc qu'il a disparu ; l'existence est établie à
        part, au moindre coût (voir `_vanished`). `scan_state` est le curseur de `extract`, lu sans
        jamais être avancé ni écrit.
        """
        site_id, drive_id = split_container(container)
        vanished = (
            set()
            if self.file_permissions == "always"
            else self._vanished(drive_id, entries, scan_state or {})
        )
        for path in sorted(entries):
            if path in vanished:
                yield path, None
                continue
            meta = entries[path].get("meta") or {}
            item_id = path.rsplit("/", 1)[-1]
            try:
                yield (
                    path,
                    self._layers(
                        site_id,
                        drive_id,
                        item_id,
                        str(meta.get("parent_id") or ""),
                        bool(meta.get("shared")),
                    ),
                )
            except _Gone:
                yield path, None

    def _vanished(
        self,
        drive_id: str,
        entries: Mapping[str, Mapping[str, Any]],
        scan_state: Mapping[str, Any],
    ) -> set[str]:
        """Chemins des fichiers supprimés, pour les entrées dont les droits ne sont pas relus un à un.

        Voie retenue, la plus sobre : le delta de la bibliothèque depuis le `delta_link` enregistré
        par `extract`. Il coûte une requête par page de changements depuis le dernier extract (une
        seule, le plus souvent), quel que soit le nombre de fichiers, alors que `GET …/items/{id}`
        en coûte un par fichier. Le curseur n'est pas avancé : on lit l'URL, on n'enregistre rien,
        `extract` reste seul propriétaire de l'état et verra les mêmes suppressions à son tour.

        Un dossier supprimé supprime ses fichiers : le delta ne liste que le dossier, les fichiers
        dont le dossier parent direct y figure sont donc retirés avec lui. Un fichier plus profond
        sous un ancêtre supprimé n'y figure pas ; il est repris par le chemin de lecture des
        droits, dont le dossier parent répond 404 (puis le fichier lui-même).

        Repli, un `GET /drives/{d}/items/{id}?$select=id` par fichier (404 : supprimé) : pas de
        `delta_link` (premier run interrompu, balayage en cours : il y a alors un `next_link`), un
        delta expiré (404 ou 410, `resyncRequired`) ou plus long que `max_pages`.
        """
        delta_link = (
            None if scan_state.get("next_link") else scan_state.get("delta_link")
        )
        if delta_link:
            deleted = self._deleted_since(str(delta_link))
            if deleted is not None:
                return {
                    path
                    for path, entry in entries.items()
                    if path.rsplit("/", 1)[-1] in deleted
                    or str((entry.get("meta") or {}).get("parent_id") or "") in deleted
                }
        gone: set[str] = set()
        for path in sorted(entries):
            item_id = path.rsplit("/", 1)[-1]
            found = self.api.get_json(
                self._url(f"/drives/{drive_id}/items/{quote(item_id)}"),
                {"$select": "id"},
                missing_ok=True,
            )
            if found is None:
                gone.add(path)
        return gone

    def _deleted_since(self, delta_link: str) -> set[str] | None:
        """Ids supprimés depuis `delta_link` ; `None` si le delta n'est pas utilisable."""
        deleted: set[str] = set()
        url: str | None = delta_link
        pages = 0
        while url:
            pages += 1
            if pages > self.max_pages:
                return None
            try:
                data = self.api.get_json(url)
            except ApiError as err:
                if err.status in (404, 410):
                    return None
                raise
            for item in data.get("value", []):
                if item.get("deleted") is not None:
                    deleted.add(str(item["id"]))
            url = data.get("@odata.nextLink")
        return deleted

    # Permissions ---------------------------------------------------------------------------

    def _layers(
        self, site_id: str, drive_id: str, item_id: str, parent_id: str, shared: bool
    ) -> list[Layer]:
        perms = self._effective_permissions(drive_id, item_id, parent_id, shared)
        return [self._layer(site_id, perms)]

    def _folder(self, drive_id: str, folder_id: str) -> _Folder:
        folder = self._cache.folders.get(folder_id)
        if folder is None:
            if folder_id in self._cache.gone:
                raise _Gone(folder_id)
            try:
                perms = self._fetch_permissions(drive_id, folder_id)
            except _Gone:
                self._cache.gone.add(folder_id)
                raise
            folder = _Folder(perms, permission_signature(perms))
            self._cache.folders[folder_id] = folder
        return folder

    def _fetch_permissions(self, drive_id: str, item_id: str) -> list[dict[str, Any]]:
        try:
            return self._paged(f"/drives/{drive_id}/items/{quote(item_id)}/permissions")
        except ApiError as err:
            if err.status == 404:
                raise _Gone(item_id) from err
            raise

    def _effective_permissions(
        self, drive_id: str, item_id: str, parent_id: str, shared: bool
    ) -> list[dict[str, Any]]:
        if not parent_id:
            return self._fetch_permissions(drive_id, item_id)
        mode = self.file_permissions
        try:
            folder = self._folder(drive_id, parent_id)
        except _Gone:
            # Dossier parent introuvable : on ne devine pas, le fichier est lu seul.
            return self._fetch_permissions(drive_id, item_id)
        if mode == "never":
            return folder.perms
        if mode == "always" or shared or folder.divergent:
            return self._fetch_permissions(drive_id, item_id)
        if folder.probes < self.permission_probe:
            folder.probes += 1
            own = self._fetch_permissions(drive_id, item_id)
            if permission_signature(own) != folder.signature:
                folder.divergent = True
            return own
        return folder.perms

    def _layer(self, site_id: str, perms: list[dict[str, Any]]) -> Layer:
        entries: list[Any] = []
        for perm in perms:
            if not perm.get("roles"):
                continue
            link = perm.get("link")
            if link and link.get("scope") != "users":
                # Un lien anonyme ou « toute l'organisation » n'ouvre pas la consultation du
                # corpus : le compter, ne pas l'élargir.
                self.ignored_links += 1
                continue
            for identity in _identities(perm):
                entries.extend(self._identity_entries(site_id, identity))
        return tuple(entries)

    def _identity_entries(self, site_id: str, identity: Mapping[str, Any]) -> list[Any]:
        out: list[Any] = []
        if identity.get("user"):
            user = identity["user"]
            out.append(
                self._graph_user(
                    str(user.get("id", "")), user.get("email"), user.get("displayName")
                )
            )
        if identity.get("group"):
            group = identity["group"]
            out.extend(
                self._graph_group(str(group.get("id", "")), group.get("displayName"))
            )
        if identity.get("siteUser"):
            out.extend(self._site_user(site_id, identity["siteUser"]))
        if identity.get("siteGroup"):
            out.extend(self._site_group(site_id, identity["siteGroup"]))
        if not out and not any(
            identity.get(k) for k in ("user", "group", "siteUser", "siteGroup")
        ):
            kinds = ",".join(sorted(identity)) or "vide"
            out.append(UnresolvedEntry(f"identity:{kinds}"))
        return out

    # Annuaire Entra ------------------------------------------------------------------------

    def _user_email(self, user_id: str) -> str | None:
        if user_id not in self._users:
            email: str | None = None
            try:
                data = self.api.get_json(
                    self._url(f"/users/{quote(user_id)}"),
                    {"$select": "mail,userPrincipalName"},
                    missing_ok=True,
                )
            except ApiError:
                data = None
            if data:
                upn = data.get("userPrincipalName") or ""
                email = data.get("mail") or (None if "#EXT#" in upn else upn) or None
            self._users[user_id] = email
        return self._users[user_id]

    def _graph_user(self, user_id: str, email: str | None, display: str | None) -> Any:
        label = f"user:{display or user_id}"
        if not email and user_id:
            email = self._user_email(user_id)
        return UserEntry(email=email, label=label)

    def _members(
        self, group_id: str, *, owners: bool = False
    ) -> tuple[Member, ...] | None:
        """Membres (ou propriétaires) d'un groupe ; None si inconnu, inaccessible ou trop grand."""
        key = (group_id, owners)
        if key not in self._groups:
            try:
                self._groups[key] = self._load_members(group_id, owners)
            except ApiError:
                self._groups[key] = None
        return self._groups[key]

    def _load_members(self, group_id: str, owners: bool) -> tuple[Member, ...] | None:
        path = f"/groups/{quote(group_id)}/" + (
            "owners" if owners else "transitiveMembers/microsoft.graph.user"
        )
        members: list[Member] = []
        url: str | None = self._url(path)
        params: Mapping[str, Any] | None = {
            "$select": "id,mail,userPrincipalName",
            "$top": 999,
        }
        while url:
            data = self.api.get_json(url, params, missing_ok=True)
            params = None
            if data is None:
                return None
            for user in data.get("value", []):
                if user.get("@odata.type") not in (None, "#microsoft.graph.user"):
                    continue
                upn = user.get("userPrincipalName") or ""
                email = user.get("mail") or (None if "#EXT#" in upn else upn) or None
                members.append(Member(email=email, label=f"user:{user.get('id')}"))
            if len(members) > self.max_group_members:
                return None
            url = data.get("@odata.nextLink")
        return tuple(members)

    def _graph_group(
        self, group_id: str, display: str | None, *, owners: bool = False
    ) -> list[Any]:
        label = f"group:{group_id}"
        members = self._members(group_id, owners=owners)
        if members is None:
            override = self.overrides.entries_for([f"group:{group_id}", display or ""])
            return (
                list(override)
                if override is not None
                else [GroupEntry(group_id, None, label)]
            )
        return [GroupEntry(group_id, members, label, emit_group=not owners)]

    # Groupes et utilisateurs SharePoint ----------------------------------------------------

    def _site_user(self, site_id: str, site_user: Mapping[str, Any]) -> list[Any]:
        login = str(site_user.get("loginName") or "")
        display = site_user.get("displayName") or login
        if any(marker in login for marker in EVERYONE_MARKERS):
            return [OrgEntry()]
        federated = FEDERATED.search(login)
        if federated:
            return self._graph_group(
                federated.group(1), display, owners=bool(federated.group(2))
            )
        tenant_group = TENANT_GROUP.search(login)
        if tenant_group:
            return self._graph_group(tenant_group.group(1), display)
        membership = MEMBERSHIP.search(login)
        email = site_user.get("email") or (membership.group(1) if membership else None)
        if email:
            return [UserEntry(email=email, label=f"user:{display}")]
        override = self.overrides.entries_for(
            [login, f"siteUser:{site_id}:{site_user.get('id')}"]
        )
        if override is not None:
            return list(override)
        return [UnresolvedEntry(f"siteUser:{login or site_user.get('id')}")]

    def _site_group(self, site_id: str, site_group: Mapping[str, Any]) -> list[Any]:
        gid = str(site_group.get("id", ""))
        display = str(site_group.get("displayName") or "")
        login = str(site_group.get("loginName") or "")
        override = self.overrides.entries_for(
            [f"siteGroup:{site_id}:{gid}", login, display]
        )
        if override is not None:
            return list(override)
        m365 = self._m365_group(site_id)
        lowered = display.lower()
        if m365 and lowered.endswith(" owners"):
            return self._graph_group(m365, display, owners=True)
        if m365 and lowered.endswith(" members"):
            return self._graph_group(m365, display)
        return [UnresolvedEntry(f"siteGroup:{site_id}:{gid}:{display}")]

    def _m365_group(self, site_id: str) -> str | None:
        """Groupe 365 du site : l'opérateur (`m365_groups`), sinon l'alias de l'adresse du site."""
        if site_id in self._m365:
            return self._m365[site_id]
        found = self.overrides.m365_groups.get(site_id)
        if found is None:
            try:
                site = self.api.get_json(
                    self._url(f"/sites/{quote(site_id)}"), {"$select": "webUrl"}
                )
                match = re.match(
                    r"^/sites/([^/]+)", urlparse((site or {}).get("webUrl", "")).path
                )
                if match:
                    data = self.api.get_json(
                        self._url("/groups"),
                        {
                            "$filter": f"mailNickname eq '{match.group(1)}'",
                            "$select": "id,groupTypes",
                        },
                    )
                    for group in (data or {}).get("value", []):
                        if "Unified" in (group.get("groupTypes") or []):
                            found = str(group["id"])
                            break
            except ApiError:
                found = None
        self._m365[site_id] = found
        return found


class _Gone(Exception):
    """L'élément n'existe plus à la source."""


FetchFn = Callable[[], Fetched]
