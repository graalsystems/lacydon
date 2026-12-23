# SPDX-License-Identifier: Apache-2.0
"""Enrollment (protocol §7) and device identity.

``POST /api/v1/edge/enroll`` ``{code, csr, name?, agent_version}`` → 201
``{device_id, tenant, platform_kid, platform_public_key, mqtt: {url, topic_cmd, topic_evt, username}}``.

The platform key returned here is the trust ANCHOR (TOFU, protected by the single-use
code). Every later key must be endorsed by an already approved key (``PlatformKeyring``, §3.1).

The key is born on the box BEFORE the call and never leaves it (CSR, ADR 0085 §7). The code is
single-use: it is neither written to disk nor logged. Idempotent: an already enrolled device does not
call the API again (the code would be refused anyway, it is consumed).
"""

from __future__ import annotations

import json
import logging
import os
import re
import socket
import ssl
import urllib.error
import urllib.request
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

from cryptography.hazmat.primitives.asymmetric import ec

from . import __version__, keys
from .config import Config
from .protocol import KIND_KEYS, VERSION, topic_cmd, topic_evt

log = logging.getLogger("graal_edge_agent.enroll")

CODE_RE = re.compile(r"^[A-Z2-9]{4}-[A-Z2-9]{4}$")
IDENTITY_FILE = "identity.json"
KEY_FILE = "device.key"
PLATFORM_KEYS_FILE = "platform-keys.json"
STATE_FORMAT = 2  # platform-keys.json : {format, device_id, anchor_kid, at, keys}
MAX_PLATFORM_KEYS = 16
MAX_RESPONSE = 256 * 1024


class EnrollError(Exception):
    pass


class EnrollRefused(EnrollError):
    """Definitive refusal (unknown, expired or already used code, CSR refused, malformed code):
    retrying with the same code is useless."""


@dataclass(frozen=True)
class Identity:
    device_id: str
    tenant: str
    api_url: str
    platform_kid: str
    platform_public_key: str
    mqtt_url: str
    topic_cmd: str
    topic_evt: str
    username: str
    kid: str

    @classmethod
    def load(cls, state_dir: Path) -> Identity | None:
        path = state_dir / IDENTITY_FILE
        if not path.is_file():
            return None
        data = json.loads(path.read_text(encoding="utf-8"))
        return cls(**{k: data[k] for k in cls.__dataclass_fields__})

    def save(self, state_dir: Path) -> None:
        write_private_json(state_dir / IDENTITY_FILE, asdict(self))


# ── HTTP (urllib : corporate proxy through HTTPS_PROXY, extra CA allowed) ──────────


def ssl_context(ca_file: str | None) -> ssl.SSLContext:
    """Host store, plus the corporate CA if provided (§1)."""
    ctx = ssl.create_default_context()
    if ca_file:
        ctx.load_verify_locations(cafile=ca_file)
    return ctx


def _opener(config: Config) -> urllib.request.OpenerDirector:
    handlers: list[urllib.request.BaseHandler] = [
        urllib.request.HTTPSHandler(context=ssl_context(config.ca_file))
    ]
    if config.proxy:
        handlers.append(urllib.request.ProxyHandler({"https": config.proxy, "http": config.proxy}))
    return urllib.request.build_opener(*handlers)


def http_json(
    config: Config, method: str, url: str, body: dict[str, Any] | None = None, timeout: float = 30
) -> tuple[int, Any]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Accept", "application/json")
    req.add_header("User-Agent", f"graal-edge-agent/{__version__}")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with _opener(config).open(req, timeout=timeout) as resp:
            raw = resp.read(MAX_RESPONSE + 1)
            status = resp.status
    except urllib.error.HTTPError as e:
        raw, status = e.read(MAX_RESPONSE + 1), e.code
    if len(raw) > MAX_RESPONSE:
        raise EnrollError(f"{method} {url}: response too large")
    try:
        return status, json.loads(raw) if raw else None
    except ValueError:
        return status, None


# ── enrollment ────────────────────────────────────────────────────────────────


def key_path(config: Config) -> Path:
    return config.state_path / KEY_FILE


def device_key(config: Config) -> ec.EllipticCurvePrivateKey:
    return keys.load_private_key(key_path(config))


def enroll(
    config: Config, api_url: str, code: str, name: str | None = None, *, http=http_json
) -> tuple[Identity, bool]:
    """``(identity, created)``; ``created`` is false if the device was already enrolled."""
    state = config.state_path
    existing = Identity.load(state)
    if existing is not None:
        log.info(
            "device already enrolled", extra={"device_id": existing.device_id, "tenant": existing.tenant}
        )
        return existing, False
    if not CODE_RE.match(code):
        raise EnrollRefused("invalid enrollment code: XXXX-XXXX expected ([A-Z2-9])")
    api_url = api_url.rstrip("/")
    if not api_url.startswith("https://") and not api_url.startswith("http://localhost"):
        raise EnrollRefused("the API must be on https")
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    # The key survives a failed enrollment: it is reused on the next attempt.
    key = keys.load_or_create_key(key_path(config))
    device_name = name or config.device_name or socket.gethostname()
    csr = keys.make_csr(key, device_name)
    status, resp = http(
        config,
        "POST",
        f"{api_url}/api/v1/edge/enroll",
        {"code": code, "csr": csr, "name": device_name, "agent_version": __version__},
    )
    if status == 400:
        body = resp if isinstance(resp, dict) else {}
        error = body.get("code") or body.get("error") or "ENROLLMENT_REFUSED"
        detail = str(body.get("message") or body.get("detail") or "")[:200]
        raise EnrollRefused(
            f"enrollment refused ({error}{': ' + detail if detail else ''}): code unknown, expired "
            "or already used, or CSR refused — request a new code in the console "
            "(Devices › Add an edge site)"
        )
    if status != 201 or not isinstance(resp, dict):
        raise EnrollError(f"enrollment: unexpected HTTP response {status}")
    identity = _identity_from(resp, api_url, keys.kid(key.public_key()))
    # New enrollment = new anchor (TOFU): a keyring from a previous enrollment no longer counts.
    (state / PLATFORM_KEYS_FILE).unlink(missing_ok=True)
    identity.save(state)
    log.info("device enrolled", extra={"device_id": identity.device_id, "tenant": identity.tenant})
    return identity, True


def _identity_from(resp: dict[str, Any], api_url: str, device_kid: str) -> Identity:
    try:
        device_id, tenant = str(resp["device_id"]), str(resp["tenant"])
        platform_pem, platform_kid = str(resp["platform_public_key"]), str(resp["platform_kid"])
        mqtt = resp["mqtt"]
        url = str(mqtt["url"])
    except (KeyError, TypeError) as e:
        raise EnrollError(f"incomplete enrollment response: {e}") from e
    platform_key = keys.load_public_key_pem(platform_pem)
    if keys.kid(platform_key) != platform_kid:
        raise EnrollError("platform_kid does not match platform_public_key")
    if not url.startswith("wss://") and not url.startswith("ws://localhost"):
        raise EnrollError(f"unexpected MQTT url: {url} (wss:// expected)")
    cmd, evt = topic_cmd(tenant, device_id), topic_evt(tenant, device_id)
    if mqtt.get("topic_cmd", cmd) != cmd or mqtt.get("topic_evt", evt) != evt:
        raise EnrollError("returned MQTT topics differ from those of protocol v1 (§2)")
    username = str(mqtt.get("username") or device_id)
    if username != device_id:
        raise EnrollError("MQTT user name differs from the device_id (§5)")
    return Identity(
        device_id=device_id,
        tenant=tenant,
        api_url=api_url,
        platform_kid=platform_kid,
        platform_public_key=platform_pem,
        mqtt_url=url,
        topic_cmd=cmd,
        topic_evt=evt,
        username=username,
        kid=device_kid,
    )


# ── platform keyring (§3.1: GET /api/v1/edge/keys, endorsed list) ─────


class KeyListError(Exception):
    """A refused list of keys: ``reason`` names the cause (WARN log), nothing is added."""

    def __init__(self, reason: str, detail: str = ""):
        super().__init__(f"{reason}: {detail}" if detail else reason)
        self.reason, self.detail = reason, detail


@dataclass(frozen=True)
class TrustedKey:
    public: ec.EllipticCurvePublicKey
    pem: str
    not_after: int | None = None  # Unix s; beyond it, the key no longer verifies anything

    def valid(self, now: float) -> bool:
        return self.not_after is None or now <= self.not_after

    def as_json(self, kid: str) -> dict[str, Any]:
        item: dict[str, Any] = {"kid": kid, "public_key_pem": self.pem}
        if self.not_after is not None:
            item["not_after"] = self.not_after
        return item


def parse_key_entries(items: Any) -> dict[str, TrustedKey]:
    """``[{kid, public_key_pem, not_after?}]`` → keyring. A single wrong entry refuses EVERYTHING: an
    entry silently discarded would amount to revocation (or, conversely, would hide a tampered list)."""
    if not isinstance(items, list) or not items:
        raise KeyListError("MALFORMED", "keys must be a non-empty list")
    if len(items) > MAX_PLATFORM_KEYS:
        raise KeyListError("MALFORMED", f"more than {MAX_PLATFORM_KEYS} keys")
    out: dict[str, TrustedKey] = {}
    for item in items:
        if not isinstance(item, dict):
            raise KeyListError("MALFORMED", "entry that is not an object")
        kid, pem, not_after = item.get("kid"), item.get("public_key_pem"), item.get("not_after")
        if not isinstance(kid, str) or not isinstance(pem, str):
            raise KeyListError("MALFORMED", "kid and public_key_pem are required")
        if not_after is not None and (
            isinstance(not_after, bool) or not isinstance(not_after, int) or not_after <= 0
        ):
            raise KeyListError("MALFORMED", f"invalid not_after of {kid[:16]!r}")
        try:
            public = keys.load_public_key_pem(pem)
        except ValueError as e:
            raise KeyListError("MALFORMED", f"key of {kid[:16]!r} unreadable or not P-256") from e
        if keys.kid(public) != kid:
            raise KeyListError("MALFORMED", f"kid {kid[:16]!r} does not match its key")
        if kid in out:
            raise KeyListError("MALFORMED", f"kid {kid[:16]!r} duplicated")
        out[kid] = TrustedKey(public, pem, not_after)
    return out


def verify_key_list(
    resp: Any, trusted: dict[str, ec.EllipticCurvePublicKey]
) -> tuple[int, dict[str, TrustedKey], str]:
    """Verifies the ``kind: keys`` envelope (§3.1) against the ALREADY approved keys.

    Returns ``(at, keyring, signer kid)``; raises ``KeyListError`` otherwise."""
    if not isinstance(resp, dict) or not all(
        isinstance(resp.get(k), str) for k in ("payload", "sig", "kid")
    ):
        raise KeyListError("UNSIGNED", "signed envelope {payload, sig, kid} expected")
    raw = json.dumps({k: resp[k] for k in ("payload", "sig", "kid")}).encode("ascii")
    try:
        opened = keys.open_envelope(raw, trusted)
    except keys.EnvelopeError as e:
        reason = "UNKNOWN_SIGNER" if e.reason == "UNKNOWN_KID" else e.reason
        raise KeyListError(reason, e.detail) from e
    message = opened.message
    if message.get("v") != VERSION or message.get("kind") != KIND_KEYS:
        raise KeyListError("MALFORMED", f"kind {message.get('kind')!r} (v1, 'keys' expected)")
    at = message.get("at")
    if isinstance(at, bool) or not isinstance(at, int) or at <= 0:
        raise KeyListError("MALFORMED", "at (Unix ms) required")
    body = message.get("body")
    if not isinstance(body, dict):
        raise KeyListError("MALFORMED", "body required")
    return at, parse_key_entries(body.get("keys")), opened.kid


class PlatformKeyring:
    """``kid → public key`` of the platform that signs the commands.

    - Anchor: the key returned at enrollment (TOFU, the only moment the agent trusts the channel,
      under the protection of the single-use code).
    - Afterwards, nothing gets in without **endorsement**: ``GET /api/v1/edge/keys`` returns a
      ``kind: keys`` envelope (§3.1) that must be signed by an already approved key. A proxy that decrypts
      TLS can therefore no longer inject its key.
    - The verified list is authoritative: an absent ``kid`` is removed (revocation), anchor included.
    - Anti-replay: a list older (``at``) than the last applied one is refused.
    - State: ``platform-keys.json`` in 0600, tied to the device and to the anchor of its enrollment.
    """

    REFRESH_MIN_S = 300

    def __init__(self, config: Config, identity: Identity, *, http=http_json, clock=None):
        import time

        self.config, self.identity, self.http = config, identity, http
        self.clock = clock or time.time
        self.at = 0  # Unix ms of the last applied list (0: the enrollment anchor alone)
        self._trusted: dict[str, TrustedKey] = {
            identity.platform_kid: TrustedKey(
                keys.load_public_key_pem(identity.platform_public_key),
                identity.platform_public_key,
            )
        }
        self._last_refresh: float | None = None
        self._load_state()

    @property
    def keys(self) -> dict[str, ec.EllipticCurvePublicKey]:
        """The keys valid NOW (``not_after`` not passed)."""
        now = self.clock()
        return {k: t.public for k, t in self._trusted.items() if t.valid(now)}

    def _state_file(self) -> Path:
        return self.config.state_path / PLATFORM_KEYS_FILE

    def _load_state(self) -> None:
        path = self._state_file()
        try:
            mode = path.stat().st_mode & 0o777
        except FileNotFoundError:
            return
        except OSError as e:
            log.warning("platform keyring unreadable", extra={"error": str(e)})
            return
        if mode & 0o077:
            log.warning(
                "platform keyring ignored: permissions too broad, 0600 expected; falling back to the "
                "enrollment key",
                extra={"path": str(path), "mode": oct(mode)},
            )
            return
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            log.warning("platform keyring unreadable", extra={"error": str(e)})
            return
        if isinstance(data, list):
            # Format from before endorsement: keys accepted without proof. Never taken over.
            log.warning(
                "old unendorsed keyring ignored: falling back to the enrollment key",
                extra={"path": str(path)},
            )
            return
        try:
            if not isinstance(data, dict) or data.get("format") != STATE_FORMAT:
                raise KeyListError("MALFORMED", "unknown format")
            if (
                data.get("device_id") != self.identity.device_id
                or data.get("anchor_kid") != self.identity.platform_kid
            ):
                raise KeyListError("MALFORMED", "keyring of another enrollment")
            at = data.get("at")
            if isinstance(at, bool) or not isinstance(at, int) or at < 0:
                raise KeyListError("MALFORMED", "invalid at")
            trusted = parse_key_entries(data.get("keys"))
        except KeyListError as e:
            log.warning(
                "platform keyring ignored: falling back to the enrollment key",
                extra={"reason": e.reason, "detail": e.detail},
            )
            return
        self._trusted, self.at = trusted, at

    def _save_state(self) -> None:
        state = {
            "format": STATE_FORMAT,
            "device_id": self.identity.device_id,
            "anchor_kid": self.identity.platform_kid,
            "at": self.at,
            "keys": [t.as_json(k) for k, t in self._trusted.items()],
        }
        try:
            write_private_json(self._state_file(), state)
        except OSError as e:  # memory stays up to date; the disk will be rewritten at the next list
            log.error("platform keyring not written", extra={"error": str(e)})

    def refresh(self) -> bool:
        """Rereads the published list (at most every 5 min). ``True`` if the valid keys changed."""
        now = self.clock()
        if self._last_refresh is not None and now - self._last_refresh < self.REFRESH_MIN_S:
            return False
        self._last_refresh = now
        try:
            status, resp = self.http(
                self.config, "GET", f"{self.identity.api_url}/api/v1/edge/keys", None, 10
            )
        except Exception as e:  # no network: we keep the known keyring
            log.warning("platform keys not reread", extra={"error": str(e)})
            return False
        if status != 200:
            log.warning("platform keys: unexpected response", extra={"status": status})
            return False
        before = self.keys
        try:
            at, trusted, signer = verify_key_list(resp, before)
        except KeyListError as e:
            log.warning(
                "list of platform keys refused: no key added or removed",
                extra={"reason": e.reason, "detail": e.detail},
            )
            return False
        if not any(t.valid(now) for t in trusted.values()):
            log.warning(
                "list of platform keys refused: no key still valid",
                extra={"reason": "NO_VALID_KEY"},
            )
            return False
        same = {k: (t.pem, t.not_after) for k, t in trusted.items()} == {
            k: (t.pem, t.not_after) for k, t in self._trusted.items()
        }
        if at < self.at:
            if not same:  # replicas with offset clocks: same content, nothing to say
                log.warning(
                    "list of platform keys refused: older than the last one "
                    "applied (replay)",
                    extra={"reason": "ROLLBACK", "at": at, "applied_at": self.at},
                )
            return False
        if same and at == self.at:
            return False
        added = sorted(set(trusted) - set(self._trusted))
        removed = sorted(set(self._trusted) - set(trusted))
        self._trusted, self.at = trusted, at
        self._save_state()
        if added or removed:
            log.info(
                "platform keyring updated",
                extra={"signer": signer, "added": added, "removed": removed, "at": at},
            )
        return self.keys.keys() != before.keys()


def write_private_json(path: Path, data: Any) -> None:
    """Writes ``data`` as JSON, in 0600, atomically."""
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        os.fchmod(f.fileno(), 0o600)  # a .tmp left with other permissions would keep its own
        json.dump(data, f, indent=2)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
