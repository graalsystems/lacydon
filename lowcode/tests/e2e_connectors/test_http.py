# SPDX-License-Identifier: Apache-2.0
"""REST API source (lot L07 §5, proof F1.6): a local HTTP server (thread, `http.server`) paginates
(page, cursor, link) and requires a bearer token; the generated code (Pandas, PySpark) reads all the
pages with the token from `LOWCODE_SECRET_API_TOKEN` and writes a local CSV."""

import json
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

import pandas as pd
import pytest

from tests.e2e_connectors.conftest import LANGUAGES, execute

TOKEN = secrets.token_urlsafe(16)  # drawn at each session: no literal
ITEMS = [
    {"id": i, "ville": f"Ville {i}", "geo": {"cp": f"0600{i}"}} for i in range(1, 12)
]
SEEN = []


class Api(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body, headers=()):
        data = json.dumps(body).encode()
        self.send_response(status)
        for key, value in headers:
            self.send_header(key, value)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        SEEN.append(self.path)
        if self.headers.get("Authorization") != f"Bearer {TOKEN}":
            return self.reply(401, {"error": "token"})
        url = urlsplit(self.path)
        query = {k: v[0] for k, v in parse_qs(url.query).items()}
        if url.path == "/v1/page":
            page, size = int(query["page"]), int(query["per_page"])
            return self.reply(200, {"data": ITEMS[(page - 1) * size : page * size]})
        if url.path == "/v1/cursor":
            start = int(query.get("after", 0))
            chunk = ITEMS[start : start + 4]
            nxt = start + 4 if start + 4 < len(ITEMS) else None
            return self.reply(200, {"result": {"items": chunk}, "meta": {"next": nxt}})
        if url.path == "/v1/link":
            start = int(query.get("offset", 0))
            headers = []
            if start + 5 < len(ITEMS):
                headers = [("Link", f'</v1/link?offset={start + 5}>; rel="next"')]
            return self.reply(200, ITEMS[start : start + 5], headers)
        return self.reply(404, {"error": "absent"})


@pytest.fixture(scope="module")
def api():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Api)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{server.server_address[1]}"
    server.shutdown()


CASES = {
    "page": ("/v1/page", "data", {"type": "page", "param": "page", "size_param": "per_page", "size": 3}),
    "cursor": ("/v1/cursor", "result.items", {"type": "cursor", "param": "after", "cursor_path": "meta.next"}),
    "link": ("/v1/link", None, {"type": "link"}),
}  # fmt: skip


@pytest.mark.parametrize("language", LANGUAGES)
@pytest.mark.parametrize("kind", list(CASES))
def test_paginated_api_to_csv(client, api, kind, language, tmp_path):
    path, records_path, pagination = CASES[kind]
    obj = {"path": path, "pagination": pagination}
    if records_path:
        obj["records_path"] = records_path
    dag = {
        "id": f"e2e-http-{kind}",
        "tasks": [
            {
                "id": "api",
                "type": "read",
                "params": {
                    "type": "http",
                    "connector": {
                        "type": "http",
                        "options": {
                            "base_url": api,
                            "auth": {"type": "bearer", "token": "${secret:api-token}"},
                        },
                    },
                    "object": obj,
                },
            },
            {
                "id": "write",
                "type": "write",
                "dependency": ["api"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(tmp_path / "out"),
                    },
                },
            },
        ],
    }
    run = execute(
        client, dag, language, tmp_path, {"LOWCODE_SECRET_API_TOKEN": TOKEN}
    ).ok()
    out_path = tmp_path / "out.csv"
    files = sorted(out_path.glob("part-*.csv")) if out_path.is_dir() else [out_path]
    out = pd.concat([pd.read_csv(f) for f in files]).sort_values("id")
    assert out["id"].tolist() == list(range(1, 12))
    assert "geo.cp" in out.columns  # json_normalize
    (source,) = run.lines["GRAAL_OPENLINEAGE"]["inputs"]
    port = api.rsplit(":", 1)[1]
    assert (source["namespace"], source["name"]) == (f"http://127.0.0.1:{port}", path)
    fields = run.lines["GRAAL_OPENLINEAGE"]["outputs"][0]["facets"]["columnLineage"][
        "fields"
    ]
    assert fields["geo.cp"]["inputFields"][0]["field"] == "geo.cp"


def test_missing_token_fails_the_run(client, api, tmp_path):
    dag = {
        "id": "e2e-http-without-token",
        "tasks": [
            {
                "id": "api",
                "type": "read",
                "params": {
                    "type": "http",
                    "connector": {"type": "http", "options": {"base_url": api}},
                    "object": {"path": "/v1/link"},
                },
            },
            {"id": "show", "type": "preview", "dependency": ["api"], "params": {}},
        ],
    }
    run = execute(client, dag, "pandas", tmp_path)
    assert run.returncode != 0 and "401" in run.stderr
    assert "GRAAL_PREVIEW" not in run.lines
