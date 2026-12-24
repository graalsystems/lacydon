# SPDX-License-Identifier: Apache-2.0
"""The requirements.txt of the Beam code only asks for what the beam-python image ships (2026-11-09).

graal-run has no network egress: a package absent from the image (`s3fs`, which Beam does not use)
cost one lost pip attempt on every low-code beam run (measured on the binary test bench, 2026-11-08).
"""

import io
import zipfile

from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router


def _requirements(connector: dict, obj_type: str) -> list[str]:
    app = FastAPI()
    app.include_router(router)
    dag = {
        "id": "beam-req",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "object": {"header": True, "type": obj_type, "path": "/in/conso"},
                    "connector": connector,
                    "structure": [
                        {"name": "region", "type": "str"},
                        {"name": "kwh", "type": "double"},
                    ],
                },
            },
            {
                "id": "ecrire",
                "type": "write",
                "dependency": ["read"],
                "params": {
                    "type": "file",
                    "object": {"header": True, "type": obj_type, "path": "/out/conso"},
                    "connector": connector,
                },
            },
        ],
    }
    r = TestClient(app).post(
        "/tasks/actions", json={"type": "code", "language": "beam", "dag": dag}
    )
    assert r.status_code == 200, r.text[:500]
    files = zipfile.ZipFile(io.BytesIO(r.content))
    return [
        line
        for line in files.read("requirements.txt").decode().splitlines()
        if line.strip()
    ]


def test_local_csv_needs_nothing_beyond_the_image():
    assert _requirements({"type": "local"}, "csv") == []


def test_s3_parquet_asks_only_for_beam_aws():
    reqs = _requirements({"type": "s3", "options": {"bucket": "b"}}, "parquet")
    assert "s3fs" not in reqs
    assert set(reqs) <= {"apache-beam[aws]"}
