# SPDX-License-Identifier: Apache-2.0
"""Enrôlement (protocole §7) et identité du device.

``POST /api/v1/edge/enroll`` ``{code, csr, name?, agent_version}`` → 201
``{device_id, tenant, platform_kid, platform_public_key, mqtt: {url, topic_cmd, topic_evt, username}}``.

La clé de la plateforme rendue ici est l'ANCRE de confiance (TOFU, protégée par le code à usage
unique). Toute clé suivante doit être endossée par une clé déjà approuvée (``PlatformKeyring``, §3.1).

La clé naît sur le boîtier AVANT l'appel et ne le quitte jamais (CSR, ADR 0085 §7). Le code est à
usage unique : il n'est ni écrit sur disque ni journalisé. Idempotent : un device déjà enrôlé ne
rappelle pas l'API (le code serait refusé de toute façon, il est consommé).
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
    """Refus définitif (code inconnu, expiré ou déjà utilisé, CSR refusée, code mal formé) :
    réessayer avec le même code ne sert à rien."""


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


# ── HTTP (urllib : proxy d'entreprise par HTTPS_PROXY, CA ajoutable) ──────────


def ssl_context(ca_file: str | None) -> ssl.SSLContext:
    """Magasin de l'hôte, plus la CA d'entreprise si elle est fournie (§1)."""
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
        raise EnrollError(f"{method} {url} : réponse trop grande")
    try:
        return status, json.loads(raw) if raw else None
    except ValueError:
        return status, None


# ── enrôlement ────────────────────────────────────────────────────────────────


def key_path(config: Config) -> Path:
    return config.state_path / KEY_FILE


def device_key(config: Config) -> ec.EllipticCurvePrivateKey:
    return keys.load_private_key(key_path(config))


def enroll(
    config: Config, api_url: str, code: str, name: str | None = None, *, http=http_json
) -> tuple[Identity, bool]:
    """``(identité, créée)`` ; ``créée`` est faux si le device était déjà enrôlé."""
    state = config.state_path
    existing = Identity.load(state)
    if existing is not None:
        log.info(
            "device déjà enrôlé", extra={"device_id": existing.device_id, "tenant": existing.tenant}
        )
        return existing, False
    if not CODE_RE.match(code):
        raise EnrollRefused("code d'enrôlement invalide : XXXX-XXXX attendu ([A-Z2-9])")
    api_url = api_url.rstrip("/")
    if not api_url.startswith("https://") and not api_url.startswith("http://localhost"):
        raise EnrollRefused("l'API doit être en https")
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    # La clé survit à un enrôlement échoué : on la réutilise au prochain essai.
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
            f"enrôlement refusé ({error}{' : ' + detail if detail else ''}) : code inconnu, expiré "
            "ou déjà utilisé, ou CSR refusée — demander un nouveau code dans la console "
            "(Appareils › Ajouter un site edge)"
        )
    if status != 201 or not isinstance(resp, dict):
        raise EnrollError(f"enrôlement : réponse HTTP {status} inattendue")
    identity = _identity_from(resp, api_url, keys.kid(key.public_key()))
    # Nouvel enrôlement = nouvelle ancre (TOFU) : un trousseau d'un enrôlement précédent ne compte plus.
    (state / PLATFORM_KEYS_FILE).unlink(missing_ok=True)
    identity.save(state)
    log.info("device enrôlé", extra={"device_id": identity.device_id, "tenant": identity.tenant})
    return identity, True


def _identity_from(resp: dict[str, Any], api_url: str, device_kid: str) -> Identity:
    try:
        device_id, tenant = str(resp["device_id"]), str(resp["tenant"])
        platform_pem, platform_kid = str(resp["platform_public_key"]), str(resp["platform_kid"])
        mqtt = resp["mqtt"]
        url = str(mqtt["url"])
    except (KeyError, TypeError) as e:
        raise EnrollError(f"réponse d'enrôlement incomplète : {e}") from e
    platform_key = keys.load_public_key_pem(platform_pem)
    if keys.kid(platform_key) != platform_kid:
        raise EnrollError("platform_kid ne correspond pas à platform_public_key")
    if not url.startswith("wss://") and not url.startswith("ws://localhost"):
        raise EnrollError(f"url MQTT inattendue : {url} (wss:// attendu)")
    cmd, evt = topic_cmd(tenant, device_id), topic_evt(tenant, device_id)
    if mqtt.get("topic_cmd", cmd) != cmd or mqtt.get("topic_evt", evt) != evt:
        raise EnrollError("sujets MQTT rendus différents de ceux du protocole v1 (§2)")
    username = str(mqtt.get("username") or device_id)
    if username != device_id:
        raise EnrollError("nom d'utilisateur MQTT différent du device_id (§5)")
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


# ── trousseau de la plateforme (§3.1 : GET /api/v1/edge/keys, liste endossée) ─────


class KeyListError(Exception):
    """Une liste de clés refusée : ``reason`` nomme la cause (journal WARN), rien n'est ajouté."""

    def __init__(self, reason: str, detail: str = ""):
        super().__init__(f"{reason}: {detail}" if detail else reason)
        self.reason, self.detail = reason, detail


@dataclass(frozen=True)
class TrustedKey:
    public: ec.EllipticCurvePublicKey
    pem: str
    not_after: int | None = None  # s Unix ; au-delà, la clé ne vérifie plus rien

    def valid(self, now: float) -> bool:
        return self.not_after is None or now <= self.not_after

    def as_json(self, kid: str) -> dict[str, Any]:
        item: dict[str, Any] = {"kid": kid, "public_key_pem": self.pem}
        if self.not_after is not None:
            item["not_after"] = self.not_after
        return item


def parse_key_entries(items: Any) -> dict[str, TrustedKey]:
    """``[{kid, public_key_pem, not_after?}]`` → trousseau. Une seule entrée fausse refuse TOUT : une
    entrée écartée en silence vaudrait révocation (ou, à l'inverse, masquerait une liste trafiquée)."""
    if not isinstance(items, list) or not items:
        raise KeyListError("MALFORMED", "keys doit être une liste non vide")
    if len(items) > MAX_PLATFORM_KEYS:
        raise KeyListError("MALFORMED", f"plus de {MAX_PLATFORM_KEYS} clés")
    out: dict[str, TrustedKey] = {}
    for item in items:
        if not isinstance(item, dict):
            raise KeyListError("MALFORMED", "entrée qui n'est pas un objet")
        kid, pem, not_after = item.get("kid"), item.get("public_key_pem"), item.get("not_after")
        if not isinstance(kid, str) or not isinstance(pem, str):
            raise KeyListError("MALFORMED", "kid et public_key_pem sont requis")
        if not_after is not None and (
            isinstance(not_after, bool) or not isinstance(not_after, int) or not_after <= 0
        ):
            raise KeyListError("MALFORMED", f"not_after de {kid[:16]!r} invalide")
        try:
            public = keys.load_public_key_pem(pem)
        except ValueError as e:
            raise KeyListError("MALFORMED", f"clé de {kid[:16]!r} illisible ou pas en P-256") from e
        if keys.kid(public) != kid:
            raise KeyListError("MALFORMED", f"kid {kid[:16]!r} ne correspond pas à sa clé")
        if kid in out:
            raise KeyListError("MALFORMED", f"kid {kid[:16]!r} en double")
        out[kid] = TrustedKey(public, pem, not_after)
    return out


def verify_key_list(
    resp: Any, trusted: dict[str, ec.EllipticCurvePublicKey]
) -> tuple[int, dict[str, TrustedKey], str]:
    """Vérifie l'enveloppe ``kind: keys`` (§3.1) contre les clés DÉJÀ approuvées.

    Rend ``(at, trousseau, kid du signataire)`` ; lève ``KeyListError`` sinon."""
    if not isinstance(resp, dict) or not all(
        isinstance(resp.get(k), str) for k in ("payload", "sig", "kid")
    ):
        raise KeyListError("UNSIGNED", "enveloppe signée {payload, sig, kid} attendue")
    raw = json.dumps({k: resp[k] for k in ("payload", "sig", "kid")}).encode("ascii")
    try:
        opened = keys.open_envelope(raw, trusted)
    except keys.EnvelopeError as e:
        reason = "UNKNOWN_SIGNER" if e.reason == "UNKNOWN_KID" else e.reason
        raise KeyListError(reason, e.detail) from e
    message = opened.message
    if message.get("v") != VERSION or message.get("kind") != KIND_KEYS:
        raise KeyListError("MALFORMED", f"kind {message.get('kind')!r} (v1, « keys » attendu)")
    at = message.get("at")
    if isinstance(at, bool) or not isinstance(at, int) or at <= 0:
        raise KeyListError("MALFORMED", "at (ms Unix) requis")
    body = message.get("body")
    if not isinstance(body, dict):
        raise KeyListError("MALFORMED", "body requis")
    return at, parse_key_entries(body.get("keys")), opened.kid


class PlatformKeyring:
    """``kid → clé publique`` de la plateforme qui signe les commandes.

    - Ancre : la clé rendue à l'enrôlement (TOFU, le seul moment où l'agent fait confiance au canal,
      sous la protection du code à usage unique).
    - Ensuite, rien n'entre sans **endossement** : ``GET /api/v1/edge/keys`` rend une enveloppe
      ``kind: keys`` (§3.1) qui doit être signée par une clé déjà approuvée. Un proxy qui déchiffre le
      TLS ne peut donc plus injecter sa clé.
    - La liste vérifiée fait référence : un ``kid`` absent est retiré (révocation), y compris l'ancre.
    - Anti-rejeu : une liste plus ancienne (``at``) que la dernière appliquée est refusée.
    - État : ``platform-keys.json`` en 0600, lié au device et à l'ancre de son enrôlement.
    """

    REFRESH_MIN_S = 300

    def __init__(self, config: Config, identity: Identity, *, http=http_json, clock=None):
        import time

        self.config, self.identity, self.http = config, identity, http
        self.clock = clock or time.time
        self.at = 0  # ms Unix de la dernière liste appliquée (0 : l'ancre d'enrôlement seule)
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
        """Les clés valides MAINTENANT (``not_after`` non dépassé)."""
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
            log.warning("trousseau de la plateforme illisible", extra={"error": str(e)})
            return
        if mode & 0o077:
            log.warning(
                "trousseau de la plateforme ignoré : droits trop larges, 0600 attendu ; retour à la "
                "clé d'enrôlement",
                extra={"path": str(path), "mode": oct(mode)},
            )
            return
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            log.warning("trousseau de la plateforme illisible", extra={"error": str(e)})
            return
        if isinstance(data, list):
            # Format d'avant l'endossement : des clés acceptées sans preuve. Jamais reprises.
            log.warning(
                "ancien trousseau non endossé ignoré : retour à la clé d'enrôlement",
                extra={"path": str(path)},
            )
            return
        try:
            if not isinstance(data, dict) or data.get("format") != STATE_FORMAT:
                raise KeyListError("MALFORMED", "format inconnu")
            if (
                data.get("device_id") != self.identity.device_id
                or data.get("anchor_kid") != self.identity.platform_kid
            ):
                raise KeyListError("MALFORMED", "trousseau d'un autre enrôlement")
            at = data.get("at")
            if isinstance(at, bool) or not isinstance(at, int) or at < 0:
                raise KeyListError("MALFORMED", "at invalide")
            trusted = parse_key_entries(data.get("keys"))
        except KeyListError as e:
            log.warning(
                "trousseau de la plateforme ignoré : retour à la clé d'enrôlement",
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
        except OSError as e:  # la mémoire reste à jour ; le disque sera réécrit à la liste suivante
            log.error("trousseau de la plateforme non écrit", extra={"error": str(e)})

    def refresh(self) -> bool:
        """Relit la liste publiée (au plus toutes les 5 min). ``True`` si les clés valides ont changé."""
        now = self.clock()
        if self._last_refresh is not None and now - self._last_refresh < self.REFRESH_MIN_S:
            return False
        self._last_refresh = now
        try:
            status, resp = self.http(
                self.config, "GET", f"{self.identity.api_url}/api/v1/edge/keys", None, 10
            )
        except Exception as e:  # réseau absent : on garde le trousseau connu
            log.warning("clés de la plateforme non relues", extra={"error": str(e)})
            return False
        if status != 200:
            log.warning("clés de la plateforme : réponse inattendue", extra={"status": status})
            return False
        before = self.keys
        try:
            at, trusted, signer = verify_key_list(resp, before)
        except KeyListError as e:
            log.warning(
                "liste des clés de la plateforme refusée : aucune clé ajoutée ni retirée",
                extra={"reason": e.reason, "detail": e.detail},
            )
            return False
        if not any(t.valid(now) for t in trusted.values()):
            log.warning(
                "liste des clés de la plateforme refusée : aucune clé encore valide",
                extra={"reason": "NO_VALID_KEY"},
            )
            return False
        same = {k: (t.pem, t.not_after) for k, t in trusted.items()} == {
            k: (t.pem, t.not_after) for k, t in self._trusted.items()
        }
        if at < self.at:
            if not same:  # répliques à l'heure décalée : même contenu, rien à dire
                log.warning(
                    "liste des clés de la plateforme refusée : plus ancienne que la dernière "
                    "appliquée (rejeu)",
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
                "trousseau de la plateforme mis à jour",
                extra={"signer": signer, "added": added, "removed": removed, "at": at},
            )
        return self.keys.keys() != before.keys()


def write_private_json(path: Path, data: Any) -> None:
    """Écrit ``data`` en JSON, en 0600, de façon atomique."""
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        os.fchmod(f.fileno(), 0o600)  # un .tmp laissé avec d'autres droits garderait les siens
        json.dump(data, f, indent=2)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
