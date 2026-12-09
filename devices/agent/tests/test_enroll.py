# SPDX-License-Identifier: Apache-2.0
"""Enrôlement (§7) contre une fausse API, configuration, journal. Le trousseau de la plateforme est
dans ``test_platform_keys.py``."""

from __future__ import annotations

import json
import logging
import stat

import pytest
from conftest import DEVICE, TENANT
from cryptography import x509

from graal_edge_agent import config as config_mod
from graal_edge_agent import keys
from graal_edge_agent.enroll import EnrollError, Identity, enroll
from graal_edge_agent.log import JsonFormatter, redact

CODE = "ABCD-EF23"


class FakeApi:
    def __init__(self, platform, status=201, **over):
        self.platform, self.status, self.over = platform, status, over
        self.calls: list[tuple[str, str, dict | None]] = []

    def __call__(self, config, method, url, body=None, timeout=30):
        self.calls.append((method, url, body))
        if self.status != 201:
            return self.status, {"code": "ENROLLMENT_REFUSED", "message": "code expiré"}
        resp = {
            "device_id": DEVICE,
            "tenant": TENANT,
            "platform_kid": self.platform.kid,
            "platform_public_key": keys.public_key_pem(self.platform.key.public_key()),
            "mqtt": {
                "url": "wss://api.example/mqtt",
                "topic_cmd": f"graal/v1/{TENANT}/{DEVICE}/cmd",
                "topic_evt": f"graal/v1/{TENANT}/{DEVICE}/evt",
                "username": DEVICE,
            },
        }
        resp.update(self.over)
        return 201, resp


def test_enrolement_cree_cle_csr_et_identite(config, platform):
    api = FakeApi(platform)
    identity, created = enroll(config, "https://api.example/", CODE, "atelier-3", http=api)
    assert created and identity.device_id == DEVICE and identity.tenant == TENANT
    method, url, body = api.calls[0]
    assert (method, url) == ("POST", "https://api.example/api/v1/edge/enroll")
    assert body["code"] == CODE and body["name"] == "atelier-3" and body["agent_version"]
    csr = x509.load_pem_x509_csr(body["csr"].encode())
    assert csr.is_signature_valid
    key_file = config.state_path / "device.key"
    assert stat.S_IMODE(key_file.stat().st_mode) == 0o600
    assert (
        keys.kid(csr.public_key())
        == identity.kid
        == keys.kid(keys.load_private_key(key_file).public_key())
    )
    saved = json.loads((config.state_path / "identity.json").read_text())
    assert CODE not in json.dumps(saved)  # le code n'est jamais écrit
    assert "PRIVATE" not in json.dumps(saved)
    assert Identity.load(config.state_path) == identity


def test_enrolement_idempotent(config, platform):
    api = FakeApi(platform)
    first, _ = enroll(config, "https://api.example", CODE, http=api)
    again, created = enroll(config, "https://api.example", "ZZZZ-ZZZZ", http=api)
    assert not created and again == first and len(api.calls) == 1


def test_enrolement_refuse(config, platform):
    with pytest.raises(EnrollError, match="ENROLLMENT_REFUSED"):
        enroll(config, "https://api.example", CODE, http=FakeApi(platform, status=400))
    assert Identity.load(config.state_path) is None
    # la clé est gardée pour l'essai suivant (même kid)
    kid = keys.kid(keys.load_private_key(config.state_path / "device.key").public_key())
    identity, _ = enroll(config, "https://api.example", CODE, http=FakeApi(platform))
    assert identity.kid == kid


@pytest.mark.parametrize("code", ["abcd-ef23", "ABCD-EF2", "ABCD_EF23", "ABCD-EF01"])
def test_code_invalide(config, platform, code):
    with pytest.raises(EnrollError, match="code"):
        enroll(config, "https://api.example", code, http=FakeApi(platform))


def test_api_en_clair_refusee(config, platform):
    with pytest.raises(EnrollError, match="https"):
        enroll(config, "http://api.example", CODE, http=FakeApi(platform))


@pytest.mark.parametrize(
    "over,match",
    [
        ({"platform_kid": "0000000000000000"}, "platform_kid"),
        ({"mqtt": {"url": "tcp://api.example:1883"}}, "url MQTT"),
        ({"mqtt": {"url": "wss://api.example/mqtt", "topic_cmd": "graal/v1/x/y/cmd"}}, "sujets"),
        ({"mqtt": {"url": "wss://api.example/mqtt", "username": "autre"}}, "utilisateur"),
    ],
)
def test_reponse_incoherente_refusee(config, platform, over, match):
    with pytest.raises(EnrollError, match=match):
        enroll(config, "https://api.example", CODE, http=FakeApi(platform, **over))
    assert Identity.load(config.state_path) is None


def test_nouvel_enrolement_repart_de_la_nouvelle_ancre(config, platform):
    """Un trousseau laissé par un enrôlement précédent ne survit pas au nouveau (TOFU)."""
    config.state_path.mkdir(parents=True)
    stale = config.state_path / "platform-keys.json"
    stale.write_text("{}")
    enroll(config, "https://api.example", CODE, http=FakeApi(platform))
    assert not stale.exists()


# ── configuration ────────────────────────────────────────────────────────────


def test_configuration_fichier_puis_env(tmp_path):
    path = tmp_path / "edge-agent.yaml"
    path.write_text("api_url: https://a.example\nrun_namespace: autre\npresence_interval_s: 30\n")
    cfg = config_mod.load(
        str(path),
        env={"GRAAL_EDGE_API_URL": "https://b.example", "HTTPS_PROXY": "http://proxy:3128"},
    )
    assert cfg.api_url == "https://b.example" and cfg.run_namespace == "autre"
    assert cfg.presence_interval_s == 30 and cfg.proxy == "http://proxy:3128"
    assert config_mod.load(str(tmp_path / "absent.yaml"), env={}).state_dir == "/var/lib/graal-edge"


@pytest.mark.parametrize("text", ["inconnue: 1\n", "token_ttl_s: 7200\n", "- liste\n"])
def test_configuration_invalide(tmp_path, text):
    path = tmp_path / "c.yaml"
    path.write_text(text)
    with pytest.raises(config_mod.ConfigError):
        config_mod.load(str(path), env={})


# ── journal ──────────────────────────────────────────────────────────────────


def test_journal_json_sans_secret(device_key):
    token = keys.broker_token(device_key, "t", "d", 1)
    pem = device_key.private_bytes(
        keys.serialization.Encoding.PEM,
        keys.serialization.PrivateFormat.PKCS8,
        keys.serialization.NoEncryption(),
    ).decode()
    text = redact(f"jeton {token} clé {pem} code ABCD-EF23")
    assert token not in text and "PRIVATE KEY" not in text and "ABCD-EF23" not in text
    run_id = "47c9ad43-2345-6789-4abc-0123456789ab"
    assert redact(f"run {run_id} code ABCD-EF23.") == f"run {run_id} code [code masqué]."
    record = logging.LogRecord("x", logging.INFO, "f", 1, "connexion %s", (token,), None)
    record.error = f"échec {token}"
    line = json.loads(JsonFormatter().format(record))
    assert line["level"] == "INFO" and token not in json.dumps(line)
