# SPDX-License-Identifier: Apache-2.0
"""LIBNAME … ICEBERG opens the catalog designated by `properties` of iceberg.json (ADR 0087, observed on dev
on 2026-10-26).

In rest mode, the top-level `uri` of iceberg.json remains graal-api’s façade, READ-only:
writing to it returns 503. `properties` designates Polaris and the run token as `credential`. Red without the
fix: the library opened the façade (`uri`, `token`).

    PYTHONPATH=. python3 -m pytest test_iceberg_config.py      (or python3 test_iceberg_config.py)
"""
import json
import os
import tempfile

import pyiceberg.catalog.rest as rest

from graal_sas.libraries import IcebergLibrary


def open_session(cfg):
    seen_keys = []
    origin = rest.RestCatalog
    rest.RestCatalog = lambda name, **props: seen_keys.append((name, props))
    try:
        with tempfile.TemporaryDirectory() as d:
            file_or_url_path = os.path.join(d, "iceberg.json")
            with open(file_or_url_path, "w") as f:
                json.dump(cfg, f)
            lib = IcebergLibrary("LAC", config_path=file_or_url_path)
    finally:
        rest.RestCatalog = origin
    return lib, seen_keys


def test_mode_rest_polaris():
    lib, seen_keys = open_session({"catalog": "graal", "uri": "http://api/iceberg/acme", "token": "token", "namespace": "t_acme",
                       "properties": {"type": "rest", "uri": "http://polaris:8181/api/catalog",
                                      "credential": "token", "warehouse": "graal"}})
    assert seen_keys == [("graal", {"uri": "http://polaris:8181/api/catalog", "credential": "token", "warehouse": "graal"})]
    assert lib.namespace == "t_acme"


def test_previous_shape():
    _, seen_keys = open_session({"uri": "http://api/iceberg/acme", "token": "token", "namespace": "t_acme"})
    assert seen_keys == [("graal", {"uri": "http://api/iceberg/acme", "token": "token"})]


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
