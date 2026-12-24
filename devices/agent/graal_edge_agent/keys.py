# SPDX-License-Identifier: Apache-2.0
"""Keys, CSR, broker token and signed envelope (protocol v1, §3 and §5).

- Device key: ECDSA P-256, generated on the box, PKCS#8 PEM in 0600, never transmitted.
- ``kid``: first 16 hex characters of the SHA-256 of the public key (SubjectPublicKeyInfo DER).
- Envelope: ``{"payload": b64(bytes), "sig": b64(DER ECDSA/SHA-256 over THESE bytes), "kid": …}``.
  The transmitted bytes are signed, without JSON canonicalization.
- Broker token: ``GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>`` with
  ``sig`` = ECDSA P-256/SHA-256 of ``GRAAL-EDGE-MQTT-V1\\n<t>\\n<d>\\n<exp>\\n<nonce>``.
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
# The token is split on ".": neither the tenant nor the device may contain one.
TOKEN_PART_RE = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
MAX_ENVELOPE_BYTES = 1024 * 1024


class EnvelopeError(Exception):
    """An unreadable or non-authentic envelope. ``reason`` is the code returned in the ``ack``."""

    def __init__(self, reason: str, detail: str = "", message_id: str | None = None):
        super().__init__(f"{reason}: {detail}" if detail else reason)
        self.reason = reason
        self.detail = detail
        self.message_id = message_id


# ── keys ──────────────────────────────────────────────────────────────────────


def generate_key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def save_private_key(key: ec.EllipticCurvePrivateKey, path: Path) -> None:
    """Writes the key in 0600, atomically, without ever exposing it with other permissions."""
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
        raise PermissionError(f"{path}: mode {oct(mode)}, 0600 expected")
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError(f"{path}: an EC P-256 key is expected")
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
        raise ValueError("an EC P-256 public key is expected")
    return key


def kid(key: ec.EllipticCurvePublicKey) -> str:
    spki = key.public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return hashlib.sha256(spki).hexdigest()[:16]


def make_csr(key: ec.EllipticCurvePrivateKey, common_name: str) -> str:
    """PKCS#10 CSR in PEM, signed by the device key (proof of possession, §7)."""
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


# ── broker token (§5) ─────────────────────────────────────────────────────────


def broker_token(
    key: ec.EllipticCurvePrivateKey, tenant: str, device: str, exp: int, nonce: str | None = None
) -> str:
    if not TOKEN_PART_RE.match(tenant) or not TOKEN_PART_RE.match(device):
        raise ValueError("invalid tenant or device for the broker token (no '.')")
    nonce = nonce or secrets.token_urlsafe(24)
    if not NONCE_RE.match(nonce):
        raise ValueError("invalid nonce: 16 to 64 [A-Za-z0-9_-]")
    signed = f"{TOKEN_SIGNED_PREFIX}\n{tenant}\n{device}\n{exp}\n{nonce}".encode()
    sig = base64.urlsafe_b64encode(sign(key, signed)).decode("ascii").rstrip("=")
    return f"{TOKEN_PREFIX}.{tenant}.{device}.{exp}.{nonce}.{sig}"


def verify_broker_token(public: ec.EllipticCurvePublicKey, token: str, now: int) -> dict[str, str]:
    """The check graal-api performs; used by the tests and for diagnostics (``status``)."""
    parts = token.split(".")
    if len(parts) != 6 or parts[0] != TOKEN_PREFIX:
        raise ValueError("invalid token format")
    _, tenant, device, exp, nonce, sig = parts
    if not exp.isdigit() or not NONCE_RE.match(nonce):
        raise ValueError("invalid exp or nonce")
    if int(exp) < now or int(exp) > now + 300 + 60:  # §5: 300 s, plus 60 s of drift
        raise ValueError("token expired or too long")
    raw = base64.urlsafe_b64decode(sig + "=" * (-len(sig) % 4))
    signed = f"{TOKEN_SIGNED_PREFIX}\n{tenant}\n{device}\n{exp}\n{nonce}".encode()
    if not verify(public, signed, raw):
        raise ValueError("invalid token signature")
    return {"tenant": tenant, "device": device, "exp": exp, "nonce": nonce}


# ── envelope (§3) ────────────────────────────────────────────────────────────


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
    """The ``id`` of an UNauthenticated message, so that it can be acknowledged ``rejected`` (§3)."""
    try:
        value = json.loads(payload)
        mid = value.get("id") if isinstance(value, dict) else None
        return mid if isinstance(mid, str) and len(mid) <= 64 else None
    except (ValueError, UnicodeDecodeError):
        return None


def open_envelope(raw: bytes, keyring: dict[str, ec.EllipticCurvePublicKey]) -> Opened:
    """Verifies the envelope against the ``kid → key`` keyring; raises ``EnvelopeError`` otherwise."""
    if len(raw) > MAX_ENVELOPE_BYTES:
        raise EnvelopeError("MALFORMED", "envelope too large")
    try:
        env = json.loads(raw)
    except (ValueError, UnicodeDecodeError) as e:
        raise EnvelopeError("MALFORMED", "unreadable JSON envelope") from e
    if not isinstance(env, dict) or not all(
        isinstance(env.get(k), str) for k in ("payload", "sig", "kid")
    ):
        raise EnvelopeError("MALFORMED", "payload, sig and kid are required")
    try:
        payload = base64.b64decode(env["payload"], validate=True)
        signature = base64.b64decode(env["sig"], validate=True)
    except (binascii.Error, ValueError) as e:
        raise EnvelopeError("MALFORMED", "invalid base64") from e
    message_id = _peek_id(payload)
    public = keyring.get(env["kid"])
    if public is None:
        raise EnvelopeError("UNKNOWN_KID", f"kid {env['kid'][:16]!r} unknown", message_id)
    if not verify(public, payload, signature):
        raise EnvelopeError("BAD_SIGNATURE", "invalid signature", message_id)
    try:
        message = json.loads(payload)
    except (ValueError, UnicodeDecodeError) as e:
        raise EnvelopeError("MALFORMED", "unreadable JSON message", message_id) from e
    if not isinstance(message, dict):
        raise EnvelopeError("MALFORMED", "the message must be an object", message_id)
    return Opened(payload=payload, message=message, kid=env["kid"])
