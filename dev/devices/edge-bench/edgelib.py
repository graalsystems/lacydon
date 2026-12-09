# SPDX-License-Identifier: Apache-2.0
"""Banc E0 : jeton broker et enveloppe signée de devices/protocole-v1.md (§3, §5), côté device et plateforme.

Dépend de `cryptography` (image du banc). Le serveur d'auth, lui, vérifie sans dépendance (authsrv.py).
"""
import base64
import hashlib
import json
import os
import secrets
import time
import uuid

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

TOKEN_PREFIX = "GRAAL-EDGE-V1"
TOKEN_CONTEXT = "GRAAL-EDGE-MQTT-V1"


def b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def load_private(path: str):
    with open(path, "rb") as f:
        return serialization.load_pem_private_key(f.read(), password=None)


def load_public(path: str):
    with open(path, "rb") as f:
        return serialization.load_pem_public_key(f.read())


def kid(public_key) -> str:
    der = public_key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    return hashlib.sha256(der).hexdigest()[:16]


def make_token(key, tenant: str, device: str, ttl_s: int = 240, now: int | None = None, nonce: str | None = None) -> str:
    """§5 : GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>, sig sur le contexte + champs séparés par \\n.

    240 s par défaut : graal-api refuse un `exp` au-delà de maintenant + 300 s (revue sécurité ; e2e.sh).
    Le serveur d'auth du banc E0 (authsrv.py) accepte jusqu'à 3600 s."""
    exp = int(now if now is not None else time.time()) + ttl_s
    nonce = nonce or secrets.token_urlsafe(18)
    signed = f"{TOKEN_CONTEXT}\n{tenant}\n{device}\n{exp}\n{nonce}".encode()
    sig = key.sign(signed, ec.ECDSA(hashes.SHA256()))
    return f"{TOKEN_PREFIX}.{tenant}.{device}.{exp}.{nonce}.{b64url(sig)}"


def message(kind: str, tenant: str, device: str, body: dict, **extra) -> dict:
    msg = {"v": 1, "id": str(uuid.uuid4()), "kind": kind, "tenant": tenant, "device": device,
           "at": int(time.time() * 1000), "body": body}
    msg.update(extra)
    return msg


def seal(msg: dict, key) -> bytes:
    """§3 : on signe les octets JSON transmis, sans canonicalisation."""
    raw = json.dumps(msg, separators=(",", ":")).encode()
    sig = key.sign(raw, ec.ECDSA(hashes.SHA256()))
    return json.dumps({"payload": base64.b64encode(raw).decode(), "sig": base64.b64encode(sig).decode(),
                       "kid": kid(key.public_key())}, separators=(",", ":")).encode()


def open_envelope(data: bytes, public_key) -> dict:
    """Rend le message si la signature et le kid sont bons ; lève ValueError sinon."""
    env = json.loads(data)
    if env.get("kid") != kid(public_key):
        raise ValueError("kid inattendu")
    raw = base64.b64decode(env["payload"])
    try:
        public_key.verify(base64.b64decode(env["sig"]), raw, ec.ECDSA(hashes.SHA256()))
    except Exception as e:  # InvalidSignature
        raise ValueError("signature invalide") from e
    return json.loads(raw)


def env(name: str, default: str | None = None) -> str:
    v = os.environ.get(name, default)
    if v is None:
        raise SystemExit(f"variable requise : {name}")
    return v
