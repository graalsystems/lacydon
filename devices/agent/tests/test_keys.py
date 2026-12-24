# SPDX-License-Identifier: Apache-2.0
"""Keys, kid, signed envelope (§3) and broker token (§5)."""

from __future__ import annotations

import base64
import hashlib
import json
import stat

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from graal_edge_agent import keys
from graal_edge_agent.keys import EnvelopeError


def test_kid_is_16_hex_of_sha256_of_spki_der():
    key = keys.generate_key()
    spki = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    assert keys.kid(key.public_key()) == hashlib.sha256(spki).hexdigest()[:16]
    assert len(keys.kid(key.public_key())) == 16


def test_key_written_as_0600_and_reread(tmp_path):
    path = tmp_path / "s" / "device.key"
    key = keys.load_or_create_key(path)
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    again = keys.load_or_create_key(path)
    assert keys.kid(again.public_key()) == keys.kid(key.public_key())


def test_key_readable_by_others_refused(tmp_path):
    path = tmp_path / "device.key"
    keys.save_private_key(keys.generate_key(), path)
    path.chmod(0o644)
    with pytest.raises(PermissionError):
        keys.load_private_key(path)


def test_p256_csr_signed_by_the_key():
    key = keys.generate_key()
    csr = x509.load_pem_x509_csr(keys.make_csr(key, "atelier-3").encode())
    assert csr.is_signature_valid
    assert isinstance(csr.public_key(), ec.EllipticCurvePublicKey)
    assert isinstance(csr.public_key().curve, ec.SECP256R1)
    assert keys.kid(csr.public_key()) == keys.kid(key.public_key())


# ── envelope ────────────────────────────────────────────────────────────────


def _ring(key):
    return {keys.kid(key.public_key()): key.public_key()}


def test_valid_signed_envelope():
    key = keys.generate_key()
    payload = b'{"v":1,"id":"x"}'
    env = json.loads(keys.seal(key, payload))
    assert set(env) == {"payload", "sig", "kid"}
    assert base64.b64decode(env["payload"]) == payload  # the transmitted BYTES are signed
    opened = keys.open_envelope(keys.seal(key, payload), _ring(key))
    assert opened.payload == payload and opened.message == {"v": 1, "id": "x"}


def test_forged_envelope_refused():
    key = keys.generate_key()
    env = json.loads(keys.seal(key, b'{"v":1,"id":"a"}'))
    env["payload"] = base64.b64encode(b'{"v":1,"id":"b"}').decode()
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(json.dumps(env).encode(), _ring(key))
    assert e.value.reason == "BAD_SIGNATURE"
    assert e.value.message_id == "b"  # to acknowledge rejected


def test_same_json_serialized_differently_does_not_verify():
    """No canonicalization: reordering the keys invalidates the signature."""
    key = keys.generate_key()
    env = json.loads(keys.seal(key, b'{"a":1,"b":2}'))
    env["payload"] = base64.b64encode(b'{"b":2,"a":1}').decode()
    with pytest.raises(EnvelopeError):
        keys.open_envelope(json.dumps(env).encode(), _ring(key))


def test_signature_of_another_key_under_the_right_kid_refused():
    good, evil = keys.generate_key(), keys.generate_key()
    env = json.loads(keys.seal(evil, b"{}"))
    env["kid"] = keys.kid(good.public_key())
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(json.dumps(env).encode(), _ring(good))
    assert e.value.reason == "BAD_SIGNATURE"


def test_unknown_kid_refused():
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(keys.seal(keys.generate_key(), b"{}"), _ring(keys.generate_key()))
    assert e.value.reason == "UNKNOWN_KID"


@pytest.mark.parametrize(
    "raw",
    [b"not json", b"[]", b'{"payload":"x"}', b'{"payload":"!!","sig":"AA==","kid":"k"}'],
)
def test_unreadable_envelope(raw):
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(raw, {})
    assert e.value.reason == "MALFORMED"


# ── broker token ─────────────────────────────────────────────────────────────


def test_broker_token_format_and_signature():
    key = keys.generate_key()
    token = keys.broker_token(key, "t1", "d1", 1_800_000_300, nonce="n" * 16)
    parts = token.split(".")
    assert parts[:5] == ["GRAAL-EDGE-V1", "t1", "d1", "1800000300", "n" * 16]
    assert "=" not in parts[5] and "+" not in parts[5] and "/" not in parts[5]  # base64url
    sig = base64.urlsafe_b64decode(parts[5] + "=" * (-len(parts[5]) % 4))
    signed = b"GRAAL-EDGE-MQTT-V1\nt1\nd1\n1800000300\n" + b"n" * 16
    assert keys.verify(key.public_key(), signed, sig)
    assert keys.verify_broker_token(key.public_key(), token, now=1_800_000_000)["device"] == "d1"


def test_expired_or_too_long_broker_token_refused():
    key = keys.generate_key()
    token = keys.broker_token(key, "t", "d", 1_800_000_000)
    with pytest.raises(ValueError):
        keys.verify_broker_token(key.public_key(), token, now=1_800_000_001)
    long_token = keys.broker_token(key, "t", "d", 1_800_007_201)
    with pytest.raises(ValueError):
        keys.verify_broker_token(key.public_key(), long_token, now=1_800_000_000)


def test_broker_token_random_nonce_compliant():
    token = keys.broker_token(keys.generate_key(), "t", "d", 1)
    assert keys.NONCE_RE.match(token.split(".")[4])


@pytest.mark.parametrize(
    "tenant,device,nonce", [("a.b", "d", None), ("t", "d", "court"), ("t", "d", "x" * 65)]
)
def test_broker_token_invalid_parts(tenant, device, nonce):
    with pytest.raises(ValueError):
        keys.broker_token(keys.generate_key(), tenant, device, 1, nonce=nonce)
