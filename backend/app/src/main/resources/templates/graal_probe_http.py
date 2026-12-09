"""La sonde du test d'une connexion http, exécutée dans un run de graal-run (ADR 0071, addendum du 2026-11-04).

Écrite par connection-probe.run.sh.ftl, lancée par
`python3 -I probe_http.py URL AUTH USER HEADER SECRET_ENV [TOKEN_URL CLIENT_ID SCOPE]`.
Bibliothèque standard seule : l'image python de runtime n'a rien à installer.

- UN GET sur URL, sans suivre de redirection (une redirection vers un autre hôte emporterait le jeton) ;
- délais : 10 s pour se connecter (TLS compris), 30 s au total jusqu'aux en-têtes de la réponse ;
- authentification : none, bearer, basic (USER + secret) ou header (en-tête HEADER = secret) ; le secret est lu
  dans la variable d'environnement SECRET_ENV (Secret du run), jamais en argument ;
- modes OAuth (ADR 0112) : `oauth2-client-credentials` poste au point de jeton TOKEN_URL `client_id`, `scope` et le
  secret client (SECRET_ENV) ; `oauth2-jwt-bearer` y poste l'assertion déjà signée par graal-api (SECRET_ENV) ; puis
  le GET part avec `Authorization: Bearer <jeton>`. https seulement, sans redirection, mêmes délais ; un refus du point
  de jeton rend `error=token` et `token_status` ; ni le jeton, ni le corps ne sont imprimés ;
- imprime UNE ligne `GRAAL_PROBE {"ok","status","server","latency_ms","error","token_status"}` : jamais le corps (il
  n'est pas lu), jamais la valeur d'un en-tête envoyé, jamais l'URL ; `server` = l'en-tête Server de la réponse, ASCII
  imprimable, 64 caractères au plus ; `error` dans une liste fermée (unreachable, timeout, tls, config, token) ;
- sort toujours en 0 : le résultat est dans la ligne, le run finit `complete`.

Tests : backend/app/src/test/python/test_graal_probe_http.py (hors Maven).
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
    """La connexion ne peut pas être testée telle qu'elle est déclarée (rien n'est envoyé)."""


class TokenError(Exception):
    """Le point de jeton a refusé, ou n'a rendu aucun jeton porteur utilisable (ADR 0112)."""

    def __init__(self, status=None):
        super().__init__()
        self.status = status


def _connection(parts, connect_timeout, context):
    if parts.scheme == "https":
        return http.client.HTTPSConnection(parts.hostname, parts.port, timeout=connect_timeout,
                                           context=context or ssl.create_default_context())
    return http.client.HTTPConnection(parts.hostname, parts.port, timeout=connect_timeout)


def _token(token_url, auth, client_id, scope, secret, connect_timeout, deadline, context):
    """Le jeton porteur obtenu auprès de TOKEN_URL (une requête, sans redirection) ; TokenError sinon."""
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
    """Le résultat de la sonde, sans rien imprimer. Ne lève jamais."""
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
        # Le corps n'est pas lu : la connexion est fermée tout de suite.
        return done(status=response.status, server=_server(response.getheader("Server")))
    except (socket.timeout, TimeoutError):
        return done(error="timeout")
    except (ssl.SSLError, ssl.CertificateError):
        return done(error="tls")
    except ValueError:
        # http.client refuse un en-tête invalide AVANT tout envoi.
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
