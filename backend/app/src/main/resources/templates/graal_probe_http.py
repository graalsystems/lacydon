"""The probe of the test of an http connection, executed in a run of graal-run (ADR 0071, addendum of 2026-11-04).

Written by connection-probe.run.sh.ftl, launched by
`python3 -I probe_http.py URL AUTH USER HEADER SECRET_ENV [TOKEN_URL CLIENT_ID SCOPE]`.
Standard library only: the python runtime image has nothing to install.

- ONE GET on URL, without following redirects (a redirect to another host would take the token with it);
- timeouts: 10 s to connect (TLS included), 30 s in total up to the response headers;
- authentication: none, bearer, basic (USER + secret) or header (header HEADER = secret); the secret is read
  from the SECRET_ENV environment variable (run's Secret), never as an argument;
- OAuth modes (ADR 0112): `oauth2-client-credentials` posts `client_id`, `scope` and the client secret
  (SECRET_ENV) to the TOKEN_URL token endpoint; `oauth2-jwt-bearer` posts there the assertion already signed by
  graal-api (SECRET_ENV); then the GET goes with `Authorization: Bearer <token>`. https only, without redirects,
  same timeouts; a refusal from the token endpoint returns `error=token` and `token_status`; neither the token nor
  the body is printed;
- prints ONE line `GRAAL_PROBE {"ok","status","server","latency_ms","error","token_status"}`: never the body (it
  is not read), never the value of a sent header, never the URL; `server` = the response's Server header, printable
  ASCII, 64 characters at most; `error` from a closed list (unreachable, timeout, tls, config, token);
- always exits 0: the result is in the line, the run ends `complete`.

Tests: backend/app/src/test/python/test_graal_probe_http.py (outside Maven).
"""

import base64
import http.client
import json
import os
import re
import socket
import ssl
import sys
import time
import urllib.parse

MARKER = "GRAAL_PROBE "
CONNECT_TIMEOUT = 10.0
TOTAL_TIMEOUT = 30.0
AUTH_TYPES = ("none", "bearer", "basic", "header")
OAUTH_TYPES = ("oauth2-client-credentials", "oauth2-jwt-bearer")
JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer"
MAX_TOKEN_RESPONSE = 1024 * 1024
_BEARER = re.compile(r"^[A-Za-z0-9._~+/-]+=*$")
_TOKEN = re.compile(r"^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
_UNPRINTABLE = re.compile(r"[^\x20-\x7e]")


class ConfigError(Exception):
    """The connection cannot be tested as declared (nothing is sent)."""


class TokenError(Exception):
    """The token endpoint refused, or returned no usable bearer token (ADR 0112)."""

    def __init__(self, status=None):
        super().__init__()
        self.status = status


def _connection(parts, connect_timeout, context):
    if parts.scheme == "https":
        return http.client.HTTPSConnection(parts.hostname, parts.port, timeout=connect_timeout,
                                           context=context or ssl.create_default_context())
    return http.client.HTTPConnection(parts.hostname, parts.port, timeout=connect_timeout)


def _token(token_url, auth, client_id, scope, secret, connect_timeout, deadline, context):
    """The bearer token obtained from TOKEN_URL (one request, without redirects); TokenError otherwise."""
    parts = urllib.parse.urlsplit(token_url or "")
    if parts.scheme != "https" or not parts.hostname or parts.query or parts.fragment:
        raise ConfigError()
    if not secret or "\r" in secret or "\n" in secret:
        raise ConfigError()
    if auth == "oauth2-jwt-bearer":
        form = {"grant_type": JWT_BEARER_GRANT, "assertion": secret}
    else:
        if not client_id:
            raise ConfigError()
        form = {"grant_type": "client_credentials", "client_id": client_id}
        if scope:
            form["scope"] = scope
        form["client_secret"] = secret
    body = urllib.parse.urlencode(form)
    connection = _connection(parts, connect_timeout, context)
    try:
        connection.connect()
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise socket.timeout()
        connection.sock.settimeout(remaining)
        connection.request("POST", (parts.path or "/"), body=body, headers={
            "Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded",
            "User-Agent": "graal-connection-test"})
        response = connection.getresponse()
        payload = response.read(MAX_TOKEN_RESPONSE + 1)
        if not 200 <= response.status < 300:
            raise TokenError(response.status)
        if len(payload) > MAX_TOKEN_RESPONSE:
            raise TokenError(response.status)
        try:
            data = json.loads(payload.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            raise TokenError(response.status)
        token = data.get("access_token") if isinstance(data, dict) else None
        kind = data.get("token_type") if isinstance(data, dict) else None
        if not isinstance(token, str) or not _BEARER.match(token) \
                or (kind is not None and (not isinstance(kind, str) or kind.lower() != "bearer")):
            raise TokenError(response.status)
        return token
    finally:
        try:
            connection.close()
        except Exception:
            pass


def _headers(auth, username, header, secret):
    headers = {"Accept": "application/json", "User-Agent": "graal-connection-test"}
    auth = auth or "none"
    if auth not in AUTH_TYPES:
        raise ConfigError()
    if auth == "none":
        return headers
    if not secret or "\r" in secret or "\n" in secret:
        raise ConfigError()
    if auth == "bearer":
        headers["Authorization"] = "Bearer " + secret
    elif auth == "basic":
        if ":" in (username or ""):
            raise ConfigError()
        token = base64.b64encode(((username or "") + ":" + secret).encode("utf-8")).decode("ascii")
        headers["Authorization"] = "Basic " + token
    else:
        if not header or not _TOKEN.match(header):
            raise ConfigError()
        headers[header] = secret
    return headers


def _server(value):
    if not value:
        return None
    printable = _UNPRINTABLE.sub("", value).strip()
    return printable[:64] or None


def probe(url, auth="none", username="", header="", secret=None,
          connect_timeout=CONNECT_TIMEOUT, total_timeout=TOTAL_TIMEOUT, context=None,
          token_url="", client_id="", scope=""):
    """The probe's result, without printing anything. Never raises."""
    start = time.monotonic()

    def done(**fields):
        fields.setdefault("status", None)
        fields.setdefault("server", None)
        fields.setdefault("error", None)
        fields.setdefault("token_status", None)
        fields["ok"] = fields["status"] is not None and 200 <= fields["status"] < 300
        fields["latency_ms"] = int((time.monotonic() - start) * 1000)
        return fields

    try:
        parts = urllib.parse.urlsplit(url or "")
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise ConfigError()
        oauth = auth in OAUTH_TYPES
        headers = _headers("none" if oauth else auth, username, header, secret)
        target = parts.path or "/"
        if parts.query:
            target += "?" + parts.query
        port = parts.port
    except (ConfigError, ValueError):
        return done(error="config")

    if oauth:
        try:
            token = _token(token_url, auth, client_id, scope, secret, connect_timeout, start + total_timeout, context)
            headers["Authorization"] = "Bearer " + token
        except ConfigError:
            return done(error="config")
        except TokenError as e:
            return done(error="token", token_status=e.status)
        except (socket.timeout, TimeoutError, ssl.SSLError, ssl.CertificateError, OSError, http.client.HTTPException, ValueError):
            return done(error="token")

    connection = None
    try:
        connection = _connection(parts, connect_timeout, context)
        connection.connect()
        remaining = total_timeout - (time.monotonic() - start)
        if remaining <= 0:
            return done(error="timeout")
        connection.sock.settimeout(remaining)
        connection.request("GET", target, headers=headers)
        response = connection.getresponse()
        # The body is not read: the connection is closed right away.
        return done(status=response.status, server=_server(response.getheader("Server")))
    except (socket.timeout, TimeoutError):
        return done(error="timeout")
    except (ssl.SSLError, ssl.CertificateError):
        return done(error="tls")
    except ValueError:
        # http.client refuses an invalid header BEFORE anything is sent.
        return done(error="config")
    except (OSError, http.client.HTTPException):
        return done(error="unreachable")
    finally:
        if connection is not None:
            try:
                connection.close()
            except Exception:
                pass


def line(result):
    return MARKER + json.dumps({k: result.get(k) for k in ("ok", "status", "server", "latency_ms", "error", "token_status")},
                               separators=(",", ":"))


def main(argv, environ):
    args = list(argv[1:]) + [""] * 8
    url, auth, username, header, secret_env, token_url, client_id, scope = args[:8]
    secret = environ.get(secret_env) if secret_env else None
    print(line(probe(url, auth or "none", username, header, secret,
                     token_url=token_url, client_id=client_id, scope=scope)), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv, os.environ))
