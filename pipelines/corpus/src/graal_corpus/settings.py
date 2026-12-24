# SPDX-License-Identifier: Apache-2.0
"""Configuration: environment variables only (connection bindings + `CORPUS_*`).

The parameters of a workflow step arrive in three ways, merged in this order (the
last one wins): the environment, `GRAAL_WORKFLOW_PARAMETERS` (JSON object set by the platform),
then the `name=value` arguments of the command line. A parameter `container=ENG` becomes
`CORPUS_CONTAINER=ENG`; `target=confluence/ENG` gives `CORPUS_SOURCE` and `CORPUS_CONTAINER`.
"""

from __future__ import annotations

import json
import os
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field, replace
from typing import Any
from urllib.parse import urlparse

DEFAULT_EXTENSIONS = (
    "docx,pptx,xlsx,pdf,html,htm,md,markdown,txt,csv,rst,png,jpg,jpeg,tif,tiff"
)
GRAPH_VERSION = "/v1.0"
TRUE = {"1", "true", "yes", "on", "oui"}


class ConfigError(Exception):
    """Missing or invalid configuration: the step stops with code 2."""


def merge_params(
    argv: Sequence[str] | None = None, env: Mapping[str, str] | None = None
) -> dict[str, str]:
    """Environment merged with the parameters of the workflow and of the command line."""
    merged = dict(os.environ if env is None else env)
    params: dict[str, Any] = {}
    raw = merged.get("GRAAL_WORKFLOW_PARAMETERS", "").strip()
    if raw:
        try:
            decoded = json.loads(raw)
        except json.JSONDecodeError as err:
            raise ConfigError(
                f"GRAAL_WORKFLOW_PARAMETERS is not JSON: {err}"
            ) from err
        if isinstance(decoded, dict):
            params.update(decoded)
    for arg in argv or ():
        if "=" in arg:
            key, _, value = arg.partition("=")
            params[key.lstrip("-").strip()] = value
    for key, value in params.items():
        if value is None:
            continue
        text = value if isinstance(value, str) else json.dumps(value)
        if key == "target":
            source, _, container = text.partition("/")
            merged["CORPUS_SOURCE"], merged["CORPUS_CONTAINER"] = source, container
        else:
            merged[f"CORPUS_{key.upper()}"] = text
    return merged


def _int(env: Mapping[str, str], name: str, default: int) -> int:
    raw = env.get(name, "").strip()
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError as err:
        raise ConfigError(f"{name} must be an integer, got {raw!r}") from err


def _float(env: Mapping[str, str], name: str, default: float) -> float:
    raw = env.get(name, "").strip()
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError as err:
        raise ConfigError(f"{name} must be a number, got {raw!r}") from err


def _bool(env: Mapping[str, str], name: str, default: bool = False) -> bool:
    raw = env.get(name, "").strip().lower()
    return default if not raw else raw in TRUE


def _bars(env: Mapping[str, str], name: str) -> tuple[str, ...]:
    """List separated by `|`, which SharePoint forbids in a name (commas are allowed there)."""
    return tuple(
        x.strip().strip("/") for x in env.get(name, "").split("|") if x.strip()
    )


def _csv(env: Mapping[str, str], name: str, default: str = "") -> tuple[str, ...]:
    return tuple(x.strip() for x in env.get(name, default).split(",") if x.strip())


@dataclass(frozen=True)
class Binding:
    """Variables of a connection binding (ADR 0109/0112), read under a prefix."""

    prefix: str
    base_url: str
    headers: dict[str, str]
    token_expires_at: float | None
    sslrootcert: str | None = None
    extra: dict[str, str] = field(default_factory=dict)


def read_binding(env: Mapping[str, str], prefix: str) -> Binding | None:
    """The `http` (or datastore) binding with prefix `prefix`, or None if `<P>_BASE_URL` is missing."""
    base = env.get(f"{prefix}_BASE_URL", "").strip()
    if not base:
        return None
    header_name = env.get(f"{prefix}_AUTH_HEADER_NAME", "").strip() or "Authorization"
    headers: dict[str, str] = {}
    ready = env.get(f"{prefix}_AUTH_HEADER", "").strip()
    token = env.get(f"{prefix}_TOKEN", "").strip()
    user = env.get(f"{prefix}_USER", "")
    password = env.get(f"{prefix}_PASSWORD", "")
    if ready:
        headers[header_name] = ready
    elif token:
        headers[header_name] = (
            f"Bearer {token}" if header_name == "Authorization" else token
        )
    elif user and password:
        import base64

        headers[header_name] = (
            "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()
        )
    expires = env.get(f"{prefix}_TOKEN_EXPIRES_AT", "").strip()
    expires_at: float | None = None
    if expires:
        try:
            expires_at = float(expires)
        except ValueError as err:
            raise ConfigError(
                f"{prefix}_TOKEN_EXPIRES_AT is not an epoch date"
            ) from err
    cert = env.get(f"{prefix}_SSLROOTCERT", "").strip() or None
    return Binding(prefix, base.rstrip("/"), headers, expires_at, cert)


@dataclass(frozen=True)
class Settings:
    env: Mapping[str, str]
    storage_url: str
    storage_options: dict[str, Any]
    source: str
    container: str
    # Ecphoria
    project: str
    target_chars: int
    batch_docs: int
    batch_bytes: int
    acl_batch: int
    expire_batch: int
    # Permissions
    public_as_unrestricted: bool
    overrides_path: str | None
    confluence_site_host: str | None
    confluence_cloud_id: str | None
    confluence_org_groups: frozenset[str]
    file_permissions: str
    permission_probe: int
    max_group_members: int
    # Execution
    max_runtime_minutes: float
    max_pages: int
    http_retries: int
    http_timeout: float
    extensions: frozenset[str]
    sharepoint_folders: tuple[str, ...]
    sharepoint_exclude_folders: tuple[str, ...]
    max_raw_bytes: int
    # Cleanup
    min_chars: int
    max_markdown_chars: int
    convert_timeout: float
    convert_memory_mb: int
    clean_workers: int
    boilerplate_threshold: float
    boilerplate_min_docs: int
    simhash_distance: int
    near_dup_min_chars: int
    ocr_languages: str
    ocr_max_pages: int
    clean_force: bool
    # Tables, verification
    publish_tables: bool
    verify_tolerance: int
    prefixes: dict[str, str]

    @classmethod
    def from_env(
        cls, argv: Sequence[str] | None = None, env: Mapping[str, str] | None = None
    ) -> Settings:
        e = merge_params(argv, env)
        storage_url = e.get("CORPUS_STORAGE_URL", "").strip()
        options: dict[str, Any] = {}
        store_prefix = e.get("CORPUS_PREFIX_STORE", "STORE")
        if not storage_url:
            storage_url = e.get(f"{store_prefix}_URL", "").strip()
            if not storage_url:
                raise ConfigError(
                    f"storage missing: CORPUS_STORAGE_URL, or the s3 binding with prefix "
                    f"{store_prefix} ({store_prefix}_URL)"
                )
        if storage_url.startswith(("s3://", "s3a://")):
            storage_url = "s3://" + storage_url.split("://", 1)[1]
            key = e.get(f"{store_prefix}_ACCESS_KEY_ID", "")
            secret = e.get(f"{store_prefix}_SECRET_ACCESS_KEY", "")
            endpoint = e.get(f"{store_prefix}_ENDPOINT_URL", "")
            region = e.get(f"{store_prefix}_REGION", "")
            if key:
                options["key"], options["secret"] = key, secret
            if endpoint:
                options["endpoint_url"] = endpoint
            if region:
                options["client_kwargs"] = {"region_name": region}
        return cls(
            env=e,
            storage_url=storage_url,
            storage_options=options,
            source=e.get("CORPUS_SOURCE", "").strip().lower(),
            container=e.get("CORPUS_CONTAINER", "").strip(),
            project=e.get("CORPUS_ECPHORIA_PROJECT", "kb").strip() or "kb",
            target_chars=_int(e, "CORPUS_TARGET_CHARS", 1500),
            batch_docs=min(_int(e, "CORPUS_LOAD_BATCH_DOCS", 200), 200),
            batch_bytes=min(
                int(_float(e, "CORPUS_LOAD_BATCH_MB", 8) * 1024 * 1024), 8 * 1024**2
            ),
            acl_batch=_int(e, "CORPUS_ACL_BATCH", 500),
            expire_batch=_int(e, "CORPUS_EXPIRE_BATCH", 200),
            public_as_unrestricted=_bool(e, "CORPUS_PUBLIC_AS_UNRESTRICTED"),
            overrides_path=e.get("CORPUS_PRINCIPAL_OVERRIDES", "").strip() or None,
            confluence_site_host=e.get("CORPUS_CONFLUENCE_SITE_HOST", "").strip()
            or None,
            confluence_cloud_id=e.get("CORPUS_CONFLUENCE_CLOUD_ID", "").strip() or None,
            confluence_org_groups=frozenset(_csv(e, "CORPUS_CONFLUENCE_ORG_GROUPS")),
            file_permissions=e.get("CORPUS_FILE_PERMISSIONS", "always").strip().lower(),
            permission_probe=_int(e, "CORPUS_PERMISSION_PROBE", 2),
            max_group_members=_int(e, "CORPUS_MAX_GROUP_MEMBERS", 50000),
            max_runtime_minutes=_float(e, "CORPUS_MAX_RUNTIME_MINUTES", 45),
            max_pages=_int(e, "CORPUS_MAX_PAGES", 100000),
            http_retries=_int(e, "CORPUS_HTTP_MAX_RETRIES", 6),
            http_timeout=_float(e, "CORPUS_HTTP_TIMEOUT", 60),
            extensions=frozenset(
                x.lower().lstrip(".")
                for x in _csv(e, "CORPUS_EXTENSIONS", DEFAULT_EXTENSIONS)
            ),
            max_raw_bytes=int(_float(e, "CORPUS_MAX_RAW_MB", 50) * 1024 * 1024),
            sharepoint_folders=_bars(e, "CORPUS_SHAREPOINT_FOLDERS"),
            sharepoint_exclude_folders=_bars(e, "CORPUS_SHAREPOINT_EXCLUDE_FOLDERS"),
            min_chars=_int(e, "CORPUS_MIN_CHARS", 100),
            max_markdown_chars=_int(e, "CORPUS_MAX_MARKDOWN_CHARS", 2_000_000),
            convert_timeout=_float(e, "CORPUS_CONVERT_TIMEOUT_S", 120),
            convert_memory_mb=_int(e, "CORPUS_CONVERT_MEMORY_MB", 0),
            clean_workers=max(1, _int(e, "CORPUS_CLEAN_WORKERS", 2)),
            boilerplate_threshold=_float(e, "CORPUS_BOILERPLATE_THRESHOLD", 0.5),
            boilerplate_min_docs=_int(e, "CORPUS_BOILERPLATE_MIN_DOCS", 8),
            simhash_distance=_int(e, "CORPUS_SIMHASH_DISTANCE", 3),
            near_dup_min_chars=_int(e, "CORPUS_NEAR_DUP_MIN_CHARS", 300),
            ocr_languages=e.get("CORPUS_OCR_LANGUAGES", "fra+eng"),
            ocr_max_pages=_int(e, "CORPUS_OCR_MAX_PAGES", 30),
            clean_force=_bool(e, "CORPUS_CLEAN_FORCE"),
            publish_tables=_bool(e, "CORPUS_TABLES", True),
            verify_tolerance=_int(e, "CORPUS_VERIFY_TOLERANCE", 0),
            prefixes={
                "confluence": e.get("CORPUS_PREFIX_CONFLUENCE", "CONFLUENCE"),
                "sharepoint": e.get("CORPUS_PREFIX_GRAPH", "GRAPH"),
                "ecphoria": e.get("CORPUS_PREFIX_ECPHORIA", "ECPHORIA"),
                "store": store_prefix,
            },
        )

    def require_target(self) -> None:
        if self.source not in {"confluence", "sharepoint"}:
            raise ConfigError("CORPUS_SOURCE must be confluence or sharepoint")
        if not self.container:
            raise ConfigError(
                "CORPUS_CONTAINER is required (Confluence space, site/drive)"
            )

    def source_binding(self) -> Binding:
        prefix = self.prefixes[self.source]
        binding = read_binding(self.env, prefix)
        if binding is None:
            raise ConfigError(f"http binding missing: {prefix}_BASE_URL")
        # The address of a platform `http` connection has no path (`https://host[:port]`): the API
        # root is added here when one is needed.
        return replace(binding, base_url=self._api_root(binding.base_url))

    def _api_root(self, base_url: str) -> str:
        base = base_url.rstrip("/")
        if self.source == "sharepoint":
            return base if urlparse(base).path else f"{base}{GRAPH_VERSION}"
        if not self.confluence_cloud_id:
            return base
        # Scoped token (Atlassian service account): the gateway, never the site address.
        if not re.fullmatch(r"[0-9A-Za-z-]+", self.confluence_cloud_id):
            raise ConfigError("CORPUS_CONFLUENCE_CLOUD_ID: invalid identifier")
        if not self.confluence_site_host:
            raise ConfigError(
                "CORPUS_CONFLUENCE_SITE_HOST (<site>.atlassian.net) is mandatory with "
                "CORPUS_CONFLUENCE_CLOUD_ID: the gateway does not tell the site address"
            )
        return f"{base}/ex/confluence/{self.confluence_cloud_id}"

    def ecphoria_binding(self) -> Binding:
        prefix = self.prefixes["ecphoria"]
        binding = read_binding(self.env, prefix)
        if binding is None:
            raise ConfigError(
                f"Ecphoria store binding missing: {prefix}_BASE_URL"
            )
        key = self.env.get(f"{prefix}_API_KEY", "").strip()
        if not key:
            raise ConfigError(f"{prefix}_API_KEY is required")
        headers = {"Authorization": f"Bearer {key}"}
        tenant = self.env.get(f"{prefix}_TENANT", "").strip()
        if tenant:
            headers["X-Ecphoria-Tenant"] = tenant
        return Binding(prefix, binding.base_url, headers, None, binding.sslrootcert)
