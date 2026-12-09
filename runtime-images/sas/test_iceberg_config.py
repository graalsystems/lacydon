# SPDX-License-Identifier: Apache-2.0
"""LIBNAME … ICEBERG ouvre le catalogue que désigne `properties` de iceberg.json (ADR 0087, relevé sur dev
le 2026-10-26).

En mode rest, l'`uri` de premier niveau de iceberg.json reste la façade de graal-api, en LECTURE seule :
y écrire rend 503. `properties` désigne Polaris et le jeton de run comme `credential`. Rouge sans le
correctif : la bibliothèque ouvrait la façade (`uri`, `token`).

    PYTHONPATH=. python3 -m pytest test_iceberg_config.py      (ou python3 test_iceberg_config.py)
"""
import json
import os
import tempfile

import pyiceberg.catalog.rest as rest

from graal_sas.libraries import IcebergLibrary


def ouvrir(cfg):
    vus = []
    origine = rest.RestCatalog
    rest.RestCatalog = lambda name, **props: vus.append((name, props))
    try:
        with tempfile.TemporaryDirectory() as d:
            chemin = os.path.join(d, "iceberg.json")
            with open(chemin, "w") as f:
                json.dump(cfg, f)
            lib = IcebergLibrary("LAC", config_path=chemin)
    finally:
        rest.RestCatalog = origine
    return lib, vus


def test_mode_rest_polaris():
    lib, vus = ouvrir({"catalog": "graal", "uri": "http://api/iceberg/acme", "token": "jeton", "namespace": "t_acme",
                       "properties": {"type": "rest", "uri": "http://polaris:8181/api/catalog",
                                      "credential": "jeton", "warehouse": "graal"}})
    assert vus == [("graal", {"uri": "http://polaris:8181/api/catalog", "credential": "jeton", "warehouse": "graal"})]
    assert lib.namespace == "t_acme"


def test_forme_d_avant():
    _, vus = ouvrir({"uri": "http://api/iceberg/acme", "token": "jeton", "namespace": "t_acme"})
    assert vus == [("graal", {"uri": "http://api/iceberg/acme", "token": "jeton"})]


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
