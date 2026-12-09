# SPDX-License-Identifier: Apache-2.0
"""Tests de la sonde du test d'une connexion http (templates/graal_probe_http.py, ADR 0071 addendum du 2026-11-04).

Hors Maven (aucun Python dans `mvnw verify`), bibliothèque standard + pytest. Depuis la racine du dépôt :

    uv run --no-project --python 3.11 --with pytest python -m pytest -q backend/app/src/test/python/test_graal_probe_http.py

Un vrai serveur HTTP local (http.server, fil à part) joue l'API : 2xx, 401/403, 302 non suivi, délai, refus de
connexion. La sonde ne lit jamais le corps et n'imprime ni l'URL, ni une valeur d'en-tête envoyée.
"""

from __future__ import annotations

import base64
import importlib.util
import io
import json
import pathlib
import socket
import threading
import time
import urllib.parse
from contextlib import contextmanager, redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

PROBE = pathlib.Path(__file__).resolve().parents[2] / "main" / "resources" / "templates" / "graal_probe_http.py"
# Valeur de test construite (pas un littéral : gitleaks la prendrait pour une clé).
SECRET = "-".join(["jeton", "de", "test", "qui", "ne", "sort", "jamais"])


@pytest.fixture(scope="module")
def probe_module():
    spec = importlib.util.spec_from_file_location("graal_probe_http", PROBE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class Recorder:
    def __init__(self):
        self.requests = []


@contextmanager
def server(status=200, delay=0.0, location=None, server_header="nginx/1.25", body=b'{"secret":"corps"}'):
    recorder = Recorder()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            recorder.requests.append({"path": self.path, "headers": dict(self.headers)})
            if delay:
                time.sleep(delay)
            self.send_response(status)
            if location:
                self.send_header("Location", location)
            self.send_header("Server-Extra", "jamais")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def version_string(self):
            return server_header

        def log_message(self, *args):
            pass

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        yield "http://127.0.0.1:%d" % httpd.server_address[1], recorder
    finally:
        httpd.shutdown()
        httpd.server_close()


def run_main(module, argv, environ):
    out = io.StringIO()
    with redirect_stdout(out):
        code = module.main(argv, environ)
    return code, out.getvalue()


def parse(output):
    lines = [l for l in output.splitlines() if l.startswith("GRAAL_PROBE ")]
    assert len(lines) == 1, output
    return json.loads(lines[0][len("GRAAL_PROBE "):])


def test_2xx_with_bearer_prints_one_line_without_secret_url_or_body(probe_module):
    with server(status=200) as (url, rec):
        code, out = run_main(probe_module, ["probe", url + "/v1/ping?x=1", "bearer", "", "", "GRAAL_PROBE_SECRET"],
                             {"GRAAL_PROBE_SECRET": SECRET})
    assert code == 0
    result = parse(out)
    assert result["ok"] is True and result["status"] == 200 and result["error"] is None
    assert result["server"].startswith("nginx/1.25")
    assert isinstance(result["latency_ms"], int)
    assert rec.requests[0]["path"] == "/v1/ping?x=1"
    assert rec.requests[0]["headers"]["Authorization"] == "Bearer " + SECRET
    assert SECRET not in out and "127.0.0.1" not in out and "corps" not in out and "jamais" not in out


def test_basic_and_named_header(probe_module):
    with server(status=204) as (url, rec):
        assert probe_module.probe(url, "basic", "alice", "", SECRET)["ok"] is True
        assert probe_module.probe(url, "header", "", "X-Api-Key", SECRET)["ok"] is True
        assert probe_module.probe(url, "none", "", "", None)["ok"] is True
    assert rec.requests[0]["headers"]["Authorization"] == "Basic " + base64.b64encode(("alice:" + SECRET).encode()).decode()
    assert rec.requests[1]["headers"]["X-Api-Key"] == SECRET
    assert "Authorization" not in rec.requests[2]["headers"]


@pytest.mark.parametrize("status", [401, 403])
def test_auth_refused(probe_module, status):
    with server(status=status) as (url, _):
        result = probe_module.probe(url, "bearer", "", "", SECRET)
    assert result["ok"] is False and result["status"] == status and result["error"] is None


def test_302_is_not_followed(probe_module):
    with server(status=200) as (target, target_rec):
        with server(status=302, location=target + "/ailleurs") as (url, rec):
            result = probe_module.probe(url, "bearer", "", "", SECRET)
    assert result["ok"] is False and result["status"] == 302
    assert len(rec.requests) == 1
    assert target_rec.requests == [], "la redirection ne doit jamais être suivie (elle emporterait le jeton)"


def test_total_timeout(probe_module):
    with server(status=200, delay=2.0) as (url, _):
        start = time.monotonic()
        result = probe_module.probe(url, "none", total_timeout=0.5)
        elapsed = time.monotonic() - start
    assert result["ok"] is False and result["status"] is None and result["error"] == "timeout"
    assert elapsed < 1.9


def test_connection_refused_is_unreachable(probe_module):
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    result = probe_module.probe("http://127.0.0.1:%d/" % port, "none")
    assert result["ok"] is False and result["error"] == "unreachable"


@pytest.mark.parametrize("args", [
    ("ftp://example.com/", "none", "", "", None),
    ("", "none", "", "", None),
    ("http://127.0.0.1:1/", "bearer", "", "", None),               # authentification sans secret
    ("http://127.0.0.1:1/", "header", "", "Bad Header", SECRET),   # nom d'en-tête invalide
    ("http://127.0.0.1:1/", "bearer", "", "", "a\r\nX-Injecte: 1"),  # saut de ligne dans le secret
    ("http://127.0.0.1:1/", "oauth", "", "", SECRET),              # type inconnu
])
def test_config_errors_send_nothing(probe_module, args):
    result = probe_module.probe(*args)
    assert result["error"] == "config" and result["ok"] is False


def test_server_header_is_sanitized(probe_module):
    with server(status=200, server_header="x" * 100) as (url, _):
        result = probe_module.probe(url, "none")
    assert len(result["server"]) == 64


# ── ADR 0112 : modes OAuth (point de jeton en HTTPS, certificat jetable par openssl) ─────────────────

ACCESS = "-".join(["at", "obtenu", "par", "la", "sonde"])


@pytest.fixture(scope="module")
def tls(tmp_path_factory):
    import shutil
    import ssl
    import subprocess
    if shutil.which("openssl") is None:
        pytest.skip("openssl absent")
    d = tmp_path_factory.mktemp("tls")
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=127.0.0.1",
                    "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", str(d / "k.pem"), "-out", str(d / "c.pem")],
                   check=True, capture_output=True)
    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.load_cert_chain(str(d / "c.pem"), str(d / "k.pem"))
    client_ctx = ssl.create_default_context(cafile=str(d / "c.pem"))
    return server_ctx, client_ctx


@contextmanager
def token_server(server_ctx, status=200, body=None):
    recorder = Recorder()
    payload = body if body is not None else json.dumps({"token_type": "Bearer", "expires_in": 3599, "access_token": ACCESS}).encode()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            form = dict(urllib.parse.parse_qsl(self.rfile.read(length).decode()))
            recorder.requests.append({"path": self.path, "form": form})
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *args):
            pass

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    httpd.socket = server_ctx.wrap_socket(httpd.socket, server_side=True)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        yield "https://127.0.0.1:%d/tenant-x/oauth2/v2.0/token" % httpd.server_address[1], recorder
    finally:
        httpd.shutdown()
        httpd.server_close()


def test_oauth_client_credentials_then_get_with_the_token(probe_module, tls):
    server_ctx, client_ctx = tls
    with token_server(server_ctx) as (token_url, tokens), server(status=200) as (url, api):
        result = probe_module.probe(url + "/v1.0/me", "oauth2-client-credentials", "", "", SECRET, context=client_ctx,
                                    token_url=token_url, client_id="client-graph", scope="https://graph.microsoft.com/.default")
    assert result["ok"] is True and result["status"] == 200 and result["token_status"] is None
    assert tokens.requests[0]["form"] == {"grant_type": "client_credentials", "client_id": "client-graph",
                                          "scope": "https://graph.microsoft.com/.default", "client_secret": SECRET}
    assert api.requests[0]["headers"]["Authorization"] == "Bearer " + ACCESS


def test_oauth_jwt_bearer_posts_the_assertion(probe_module, tls):
    server_ctx, client_ctx = tls
    assertion = "en-tete.revendications.signature"
    with token_server(server_ctx) as (token_url, tokens), server(status=200) as (url, api):
        result = probe_module.probe(url, "oauth2-jwt-bearer", "", "", assertion, context=client_ctx, token_url=token_url)
    assert result["ok"] is True
    assert tokens.requests[0]["form"] == {"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": assertion}
    assert api.requests[0]["headers"]["Authorization"] == "Bearer " + ACCESS


def test_oauth_refused_reports_the_token_status_without_secret_or_body(probe_module, tls):
    server_ctx, client_ctx = tls
    refusal = json.dumps({"error": "invalid_client", "error_description": "detail-jamais-imprime"}).encode()
    with token_server(server_ctx, status=401, body=refusal) as (token_url, _), server(status=200) as (url, api):
        result = probe_module.probe(url, "oauth2-client-credentials", "", "", SECRET, context=client_ctx,
                                    token_url=token_url, client_id="client-graph")
    assert result["ok"] is False and result["error"] == "token" and result["token_status"] == 401 and result["status"] is None
    assert api.requests == [], "sans jeton, l'API n'est pas appelée"
    printed = probe_module.line(result)
    assert SECRET not in printed and "detail-jamais" not in printed and '"token_status":401' in printed


def test_oauth_without_bearer_token_or_https_token_url(probe_module, tls):
    server_ctx, client_ctx = tls
    with token_server(server_ctx, body=b'{"token_type":"mac","access_token":"x"}') as (token_url, _):
        result = probe_module.probe("http://127.0.0.1:1/", "oauth2-client-credentials", "", "", SECRET, context=client_ctx,
                                    token_url=token_url, client_id="c")
    assert result["error"] == "token" and result["token_status"] == 200
    plain = probe_module.probe("http://127.0.0.1:1/", "oauth2-client-credentials", "", "", SECRET,
                               token_url="http://127.0.0.1:1/token", client_id="c")
    assert plain["error"] == "config"
    no_client = probe_module.probe("http://127.0.0.1:1/", "oauth2-client-credentials", "", "", SECRET,
                                   token_url="https://127.0.0.1:1/token")
    assert no_client["error"] == "config"
