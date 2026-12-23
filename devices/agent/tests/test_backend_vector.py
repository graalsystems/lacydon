# SPDX-License-Identifier: Apache-2.0
"""The backend and the agent agree on the signed list of keys (protocol §3.1).

The vector is produced by graal-api (EdgeKeysListTest); TEST keys, without value.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization

from graal_edge_agent import enroll

VECTOR = (
    Path(__file__).resolve().parents[3] / "backend/app/src/test/resources/edge/keys-vector.json"
)


@pytest.mark.skipif(not VECTOR.exists(), reason="backend vector missing (partial repository)")
def test_list_signed_by_backend_is_accepted_by_agent():
    v = json.loads(VECTOR.read_text())
    trusted = {
        kid: serialization.load_pem_public_key(pem.encode()) for kid, pem in v["trusted"].items()
    }
    at, keys, signer = enroll.verify_key_list(v["response"], trusted)
    assert signer == v["expected"]["signer_kid"]
    assert at == v["expected"]["at"]
    assert sorted(keys) == sorted(v["expected"]["kids"])
