# SPDX-License-Identifier: Apache-2.0
"""HTTP en lecture par ``curl`` : une seule implémentation, avec ou sans Kerberos.

``curl`` plutôt qu'``urllib`` : le SPNEGO de libcurl (GSS-API, ``--negotiate``) lit le cache de tickets que
l'init-container ``kinit`` du run a écrit (``KRB5CCNAME``), sans bibliothèque Python de plus. Arguments en liste
(jamais de shell), réponse bornée en taille et en temps, aucune redirection suivie, http et https seulement.
"""

import json
import os
import subprocess
import tempfile
from urllib.parse import quote, urlencode

# Une réponse de ResourceManager pour 10 000 applications fait ~15 Mo ; au-delà, refus nommé.
MAX_BYTES = 64 * 1024 * 1024
TIMEOUT_SECONDS = 120


class FetchError(Exception):
    """Un appel qui n'a pas rendu de JSON : ``kind`` dit pourquoi, pour le rapport."""

    def __init__(self, kind, message, status=None):
        super().__init__(message)
        self.kind = kind
        self.status = status


def url(base, path, params=None):
    """``base`` (une URL de connexion validée par graal-api) + un chemin dont chaque segment est encodé."""
    segments = "/".join(quote(s, safe="") for s in path.strip("/").split("/")) if path.strip("/") else ""
    full = base.rstrip("/") + ("/" + segments if segments else "")
    if params:
        full += "?" + urlencode(params)
    return full


class Fetcher:
    def __init__(self, kerberos=False, timeout=TIMEOUT_SECONDS, max_bytes=MAX_BYTES, curl="curl"):
        self.kerberos = kerberos
        self.timeout = timeout
        self.max_bytes = max_bytes
        self.curl = curl

    def command(self, target, output):
        cmd = [self.curl, "--silent", "--show-error", "--proto", "=http,https",
               "--max-time", str(self.timeout), "--max-filesize", str(self.max_bytes),
               "--header", "Accept: application/json",
               "--output", output, "--write-out", "%{http_code}"]
        if self.kerberos:
            # SPNEGO : « -u : » dit à curl de prendre l'identité du cache de tickets, sans mot de passe.
            cmd += ["--negotiate", "--user", ":"]
        return cmd + ["--", target]

    def get_json(self, target):
        fd, output = tempfile.mkstemp(prefix="graal-assess-", suffix=".json")
        os.close(fd)
        try:
            done = subprocess.run(self.command(target, output), capture_output=True, text=True,
                                  timeout=self.timeout + 10, check=False)
            if done.returncode == 63:
                raise FetchError("too_large", f"réponse de plus de {self.max_bytes} octets")
            if done.returncode in (6, 7):
                raise FetchError("unreachable", "hôte injoignable (" + done.stderr.strip()[:200] + ")")
            if done.returncode == 28:
                raise FetchError("timeout", f"pas de réponse en {self.timeout} s")
            if done.returncode != 0:
                raise FetchError("error", f"curl {done.returncode} : " + done.stderr.strip()[:200])
            status = int(done.stdout.strip() or 0)
            if status in (401, 403):
                hint = " (ticket Kerberos refusé)" if self.kerberos else " (la source exige une authentification)"
                raise FetchError("refused", f"HTTP {status}{hint}", status)
            if status == 404:
                raise FetchError("not_found", "HTTP 404 : chemin absent (version de l'API ?)", status)
            if status < 200 or status >= 300:
                raise FetchError("error", f"HTTP {status}", status)
            with open(output, "rb") as body:
                try:
                    return json.load(body)
                except ValueError as e:
                    raise FetchError("not_json", f"réponse illisible (pas du JSON : {e})", status) from e
        except subprocess.TimeoutExpired as e:
            raise FetchError("timeout", f"pas de réponse en {self.timeout} s") from e
        finally:
            os.unlink(output)
