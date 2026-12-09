# SPDX-License-Identifier: Apache-2.0
"""Clés, kid, enveloppe signée (§3) et jeton broker (§5)."""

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


def test_kid_est_16_hex_du_sha256_du_spki_der():
    key = keys.generate_key()
    spki = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    assert keys.kid(key.public_key()) == hashlib.sha256(spki).hexdigest()[:16]
    assert len(keys.kid(key.public_key())) == 16


def test_cle_ecrite_en_0600_et_relue(tmp_path):
    path = tmp_path / "s" / "device.key"
    key = keys.load_or_create_key(path)
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    again = keys.load_or_create_key(path)
    assert keys.kid(again.public_key()) == keys.kid(key.public_key())


def test_cle_lisible_par_d_autres_refusee(tmp_path):
    path = tmp_path / "device.key"
    keys.save_private_key(keys.generate_key(), path)
    path.chmod(0o644)
    with pytest.raises(PermissionError):
        keys.load_private_key(path)


def test_csr_p256_signee_par_la_cle():
    key = keys.generate_key()
    csr = x509.load_pem_x509_csr(keys.make_csr(key, "atelier-3").encode())
    assert csr.is_signature_valid
    assert isinstance(csr.public_key(), ec.EllipticCurvePublicKey)
    assert isinstance(csr.public_key().curve, ec.SECP256R1)
    assert keys.kid(csr.public_key()) == keys.kid(key.public_key())


# ── enveloppe ────────────────────────────────────────────────────────────────


def _ring(key):
    return {keys.kid(key.public_key()): key.public_key()}


def test_enveloppe_signee_valide():
    key = keys.generate_key()
    payload = b'{"v":1,"id":"x"}'
    env = json.loads(keys.seal(key, payload))
    assert set(env) == {"payload", "sig", "kid"}
    assert base64.b64decode(env["payload"]) == payload  # on signe les OCTETS transmis
    opened = keys.open_envelope(keys.seal(key, payload), _ring(key))
    assert opened.payload == payload and opened.message == {"v": 1, "id": "x"}


def test_enveloppe_falsifiee_refusee():
    key = keys.generate_key()
    env = json.loads(keys.seal(key, b'{"v":1,"id":"a"}'))
    env["payload"] = base64.b64encode(b'{"v":1,"id":"b"}').decode()
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(json.dumps(env).encode(), _ring(key))
    assert e.value.reason == "BAD_SIGNATURE"
    assert e.value.message_id == "b"  # pour acquitter rejected


def test_meme_json_autrement_serialise_ne_verifie_pas():
    """Pas de canonicalisation : réordonner les clés invalide la signature."""
    key = keys.generate_key()
    env = json.loads(keys.seal(key, b'{"a":1,"b":2}'))
    env["payload"] = base64.b64encode(b'{"b":2,"a":1}').decode()
    with pytest.raises(EnvelopeError):
        keys.open_envelope(json.dumps(env).encode(), _ring(key))


def test_signature_d_une_autre_cle_sous_le_bon_kid_refusee():
    good, evil = keys.generate_key(), keys.generate_key()
    env = json.loads(keys.seal(evil, b"{}"))
    env["kid"] = keys.kid(good.public_key())
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(json.dumps(env).encode(), _ring(good))
    assert e.value.reason == "BAD_SIGNATURE"


def test_kid_inconnu_refuse():
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(keys.seal(keys.generate_key(), b"{}"), _ring(keys.generate_key()))
    assert e.value.reason == "UNKNOWN_KID"


@pytest.mark.parametrize(
    "raw",
    [b"pas du json", b"[]", b'{"payload":"x"}', b'{"payload":"!!","sig":"AA==","kid":"k"}'],
)
def test_enveloppe_illisible(raw):
    with pytest.raises(EnvelopeError) as e:
        keys.open_envelope(raw, {})
    assert e.value.reason == "MALFORMED"


# ── jeton broker ─────────────────────────────────────────────────────────────


def test_jeton_broker_format_et_signature():
    key = keys.generate_key()
    token = keys.broker_token(key, "t1", "d1", 1_800_000_300, nonce="n" * 16)
    parts = token.split(".")
    assert parts[:5] == ["GRAAL-EDGE-V1", "t1", "d1", "1800000300", "n" * 16]
    assert "=" not in parts[5] and "+" not in parts[5] and "/" not in parts[5]  # base64url
    sig = base64.urlsafe_b64decode(parts[5] + "=" * (-len(parts[5]) % 4))
    signed = b"GRAAL-EDGE-MQTT-V1\nt1\nd1\n1800000300\n" + b"n" * 16
    assert keys.verify(key.public_key(), signed, sig)
    assert keys.verify_broker_token(key.public_key(), token, now=1_800_000_000)["device"] == "d1"


def test_jeton_broker_expire_ou_trop_long_refuse():
    key = keys.generate_key()
    token = keys.broker_token(key, "t", "d", 1_800_000_000)
    with pytest.raises(ValueError):
        keys.verify_broker_token(key.public_key(), token, now=1_800_000_001)
    long_token = keys.broker_token(key, "t", "d", 1_800_007_201)
    with pytest.raises(ValueError):
        keys.verify_broker_token(key.public_key(), long_token, now=1_800_000_000)


def test_jeton_broker_nonce_aleatoire_conforme():
    token = keys.broker_token(keys.generate_key(), "t", "d", 1)
    assert keys.NONCE_RE.match(token.split(".")[4])


@pytest.mark.parametrize(
    "tenant,device,nonce", [("a.b", "d", None), ("t", "d", "court"), ("t", "d", "x" * 65)]
)
def test_jeton_broker_parties_invalides(tenant, device, nonce):
    with pytest.raises(ValueError):
        keys.broker_token(keys.generate_key(), tenant, device, 1, nonce=nonce)
