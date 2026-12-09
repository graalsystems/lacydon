# SPDX-License-Identifier: Apache-2.0
"""Le backend et l'agent s'accordent sur la liste de clés signée (protocole §3.1).

Le vecteur est produit par graal-api (EdgeKeysListTest) ; clés de TEST, sans valeur.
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


@pytest.mark.skipif(not VECTOR.exists(), reason="vecteur du backend absent (dépôt partiel)")
def test_la_liste_signee_par_le_backend_est_acceptee_par_l_agent():
    v = json.loads(VECTOR.read_text())
    trusted = {
        kid: serialization.load_pem_public_key(pem.encode()) for kid, pem in v["trusted"].items()
    }
    at, keys, signer = enroll.verify_key_list(v["response"], trusted)
    assert signer == v["expected"]["signer_kid"]
    assert at == v["expected"]["at"]
    assert sorted(keys) == sorted(v["expected"]["kids"])
