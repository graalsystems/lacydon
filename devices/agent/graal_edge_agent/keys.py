# SPDX-License-Identifier: Apache-2.0
"""Clés, CSR, jeton broker et enveloppe signée (protocole v1, §3 et §5).

- Clé du device : ECDSA P-256, générée sur le boîtier, PKCS#8 PEM en 0600, jamais transmise.
- ``kid`` : 16 premiers caractères hex du SHA-256 de la clé publique (SubjectPublicKeyInfo DER).
- Enveloppe : ``{"payload": b64(octets), "sig": b64(DER ECDSA/SHA-256 sur CES octets), "kid": …}``.
  On signe les octets transmis, sans canonicalisation JSON.
- Jeton broker : ``GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>`` avec
  ``sig`` = ECDSA P-256/SHA-256 de ``GRAAL-EDGE-MQTT-V1\\n<t>\\n<d>\\n<exp>\\n<nonce>``.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import re
import secrets
from dataclasses import dataclass
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

TOKEN_PREFIX = "GRAAL-EDGE-V1"
TOKEN_SIGNED_PREFIX = "GRAAL-EDGE-MQTT-V1"
NONCE_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
# Le jeton est découpé sur « . » : ni le locataire ni le device ne peuvent en contenir.
TOKEN_PART_RE = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
MAX_ENVELOPE_BYTES = 1024 * 1024


class EnvelopeError(Exception):
    """Une enveloppe illisible ou non authentique. ``reason`` est le code rendu dans l'``ack``."""

    def __init__(self, reason: str, detail: str = "", message_id: str | None = None):
        super().__init__(f"{reason}: {detail}" if detail else reason)
        self.reason = reason
        self.detail = detail
        self.message_id = message_id


# ── clés ──────────────────────────────────────────────────────────────────────


def generate_key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def save_private_key(key: ec.EllipticCurvePrivateKey, path: Path) -> None:
    """Écrit la clé en 0600, de façon atomique, sans jamais l'exposer avec d'autres droits."""
    pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    tmp = path.with_name(path.name + ".tmp")
    if tmp.exists():
        tmp.unlink()
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        os.write(fd, pem)
        os.fsync(fd)
    finally:
        os.close(fd)
    os.replace(tmp, path)


def load_private_key(path: Path) -> ec.EllipticCurvePrivateKey:
    mode = path.stat().st_mode & 0o777
    if mode & 0o077:
        raise PermissionError(f"{path} : droits {oct(mode)}, 0600 attendu")
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError(f"{path} : une clé EC P-256 est attendue")
    return key


def load_or_create_key(path: Path) -> ec.EllipticCurvePrivateKey:
    if path.exists():
        return load_private_key(path)
    key = generate_key()
    save_private_key(key, path)
    return key


def public_key_pem(key: ec.EllipticCurvePublicKey) -> str:
    return key.public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    ).decode("ascii")


def load_public_key_pem(pem: str) -> ec.EllipticCurvePublicKey:
    key = serialization.load_pem_public_key(pem.encode("ascii"))
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("une clé publique EC P-256 est attendue")
    return key


def kid(key: ec.EllipticCurvePublicKey) -> str:
    spki = key.public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return hashlib.sha256(spki).hexdigest()[:16]


def make_csr(key: ec.EllipticCurvePrivateKey, common_name: str) -> str:
    """CSR PKCS#10 en PEM, signée par la clé du device (preuve de possession, §7)."""
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name[:64] or "graal-edge")])
    csr = x509.CertificateSigningRequestBuilder().subject_name(name).sign(key, hashes.SHA256())
    return csr.public_bytes(serialization.Encoding.PEM).decode("ascii")


def sign(key: ec.EllipticCurvePrivateKey, data: bytes) -> bytes:
    return key.sign(data, ec.ECDSA(hashes.SHA256()))


def verify(key: ec.EllipticCurvePublicKey, data: bytes, signature: bytes) -> bool:
    try:
        key.verify(signature, data, ec.ECDSA(hashes.SHA256()))
        return True
    except InvalidSignature:
        return False


# ── jeton broker (§5) ─────────────────────────────────────────────────────────


def broker_token(
    key: ec.EllipticCurvePrivateKey, tenant: str, device: str, exp: int, nonce: str | None = None
) -> str:
    if not TOKEN_PART_RE.match(tenant) or not TOKEN_PART_RE.match(device):
        raise ValueError("locataire ou device invalide pour le jeton broker (pas de « . »)")
    nonce = nonce or secrets.token_urlsafe(24)
    if not NONCE_RE.match(nonce):
        raise ValueError("nonce invalide : 16 à 64 [A-Za-z0-9_-]")
    signed = f"{TOKEN_SIGNED_PREFIX}\n{tenant}\n{device}\n{exp}\n{nonce}".encode()
    sig = base64.urlsafe_b64encode(sign(key, signed)).decode("ascii").rstrip("=")
    return f"{TOKEN_PREFIX}.{tenant}.{device}.{exp}.{nonce}.{sig}"


def verify_broker_token(public: ec.EllipticCurvePublicKey, token: str, now: int) -> dict[str, str]:
    """Le contrôle que fait graal-api ; sert aux tests et au diagnostic (``status``)."""
    parts = token.split(".")
    if len(parts) != 6 or parts[0] != TOKEN_PREFIX:
        raise ValueError("format de jeton invalide")
    _, tenant, device, exp, nonce, sig = parts
    if not exp.isdigit() or not NONCE_RE.match(nonce):
        raise ValueError("exp ou nonce invalide")
    if int(exp) < now or int(exp) > now + 300 + 60:  # §5 : 300 s, plus 60 s de dérive
        raise ValueError("jeton expiré ou trop long")
    raw = base64.urlsafe_b64decode(sig + "=" * (-len(sig) % 4))
    signed = f"{TOKEN_SIGNED_PREFIX}\n{tenant}\n{device}\n{exp}\n{nonce}".encode()
    if not verify(public, signed, raw):
        raise ValueError("signature du jeton invalide")
    return {"tenant": tenant, "device": device, "exp": exp, "nonce": nonce}


# ── enveloppe (§3) ────────────────────────────────────────────────────────────


def seal(key: ec.EllipticCurvePrivateKey, payload: bytes) -> bytes:
    envelope = {
        "payload": base64.b64encode(payload).decode("ascii"),
        "sig": base64.b64encode(sign(key, payload)).decode("ascii"),
        "kid": kid(key.public_key()),
    }
    return json.dumps(envelope, separators=(",", ":")).encode("ascii")


@dataclass(frozen=True)
class Opened:
    payload: bytes
    message: dict
    kid: str


def _peek_id(payload: bytes) -> str | None:
    """L'``id`` d'un message NON authentifié, pour pouvoir l'acquitter ``rejected`` (§3)."""
    try:
        value = json.loads(payload)
        mid = value.get("id") if isinstance(value, dict) else None
        return mid if isinstance(mid, str) and len(mid) <= 64 else None
    except (ValueError, UnicodeDecodeError):
        return None


def open_envelope(raw: bytes, keyring: dict[str, ec.EllipticCurvePublicKey]) -> Opened:
    """Vérifie l'enveloppe contre le trousseau ``kid → clé`` ; lève ``EnvelopeError`` sinon."""
    if len(raw) > MAX_ENVELOPE_BYTES:
        raise EnvelopeError("MALFORMED", "enveloppe trop grande")
    try:
        env = json.loads(raw)
    except (ValueError, UnicodeDecodeError) as e:
        raise EnvelopeError("MALFORMED", "enveloppe JSON illisible") from e
    if not isinstance(env, dict) or not all(
        isinstance(env.get(k), str) for k in ("payload", "sig", "kid")
    ):
        raise EnvelopeError("MALFORMED", "payload, sig et kid sont requis")
    try:
        payload = base64.b64decode(env["payload"], validate=True)
        signature = base64.b64decode(env["sig"], validate=True)
    except (binascii.Error, ValueError) as e:
        raise EnvelopeError("MALFORMED", "base64 invalide") from e
    message_id = _peek_id(payload)
    public = keyring.get(env["kid"])
    if public is None:
        raise EnvelopeError("UNKNOWN_KID", f"kid {env['kid'][:16]!r} inconnu", message_id)
    if not verify(public, payload, signature):
        raise EnvelopeError("BAD_SIGNATURE", "signature invalide", message_id)
    try:
        message = json.loads(payload)
    except (ValueError, UnicodeDecodeError) as e:
        raise EnvelopeError("MALFORMED", "message JSON illisible", message_id) from e
    if not isinstance(message, dict):
        raise EnvelopeError("MALFORMED", "le message doit être un objet", message_id)
    return Opened(payload=payload, message=message, kid=env["kid"])
