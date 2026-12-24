# SPDX-License-Identifier: Apache-2.0
"""E0 test bench: broker token and signed envelope of devices/protocol-v1.md (§3, §5), device and platform sides.

Depends on `cryptography` (bench image). The auth server itself verifies without dependencies (authsrv.py).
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
    """§5: GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>, sig over the context + fields separated by \\n.

    240 s by default: graal-api refuses an `exp` beyond now + 300 s (security review; e2e.sh).
    The auth server of the E0 bench (authsrv.py) accepts up to 3600 s."""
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
    """§3: the transmitted JSON bytes are signed, without canonicalization."""
    raw = json.dumps(msg, separators=(",", ":")).encode()
    sig = key.sign(raw, ec.ECDSA(hashes.SHA256()))
    return json.dumps({"payload": base64.b64encode(raw).decode(), "sig": base64.b64encode(sig).decode(),
                       "kid": kid(key.public_key())}, separators=(",", ":")).encode()


def open_envelope(data: bytes, public_key) -> dict:
    """Returns the message if the signature and the kid are good; raises ValueError otherwise."""
    env = json.loads(data)
    if env.get("kid") != kid(public_key):
        raise ValueError("unexpected kid")
    raw = base64.b64decode(env["payload"])
    try:
        public_key.verify(base64.b64decode(env["sig"]), raw, ec.ECDSA(hashes.SHA256()))
    except Exception as e:  # InvalidSignature
        raise ValueError("invalid signature") from e
    return json.loads(raw)


def env(name: str, default: str | None = None) -> str:
    v = os.environ.get(name, default)
    if v is None:
        raise SystemExit(f"required variable: {name}")
    return v
