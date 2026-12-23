# SPDX-License-Identifier: Apache-2.0
"""Read-only HTTP through ``curl``: a single implementation, with or without Kerberos.

``curl`` rather than ``urllib``: libcurl's SPNEGO (GSS-API, ``--negotiate``) reads the ticket cache that
the run's ``kinit`` init container wrote (``KRB5CCNAME``), without one more Python library. Arguments as a list
(never a shell), response bounded in size and time, no redirect followed, http and https only.
"""

import json
import os
import subprocess
import tempfile
from urllib.parse import quote, urlencode

# A ResourceManager response for 10,000 applications is ~15 MB; beyond, explicit refusal.
MAX_BYTES = 64 * 1024 * 1024
TIMEOUT_SECONDS = 120


class FetchError(Exception):
    """A call that did not return JSON: ``kind`` says why, for the report."""

    def __init__(self, kind, message, status=None):
        super().__init__(message)
        self.kind = kind
        self.status = status


def url(base, path, params=None):
    """``base`` (a connection URL validated by graal-api) + a path whose every segment is encoded."""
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
            # SPNEGO: "-u :" tells curl to take the identity from the ticket cache, without a password.
            cmd += ["--negotiate", "--user", ":"]
        return cmd + ["--", target]

    def get_json(self, target):
        fd, output = tempfile.mkstemp(prefix="graal-assess-", suffix=".json")
        os.close(fd)
        try:
            done = subprocess.run(self.command(target, output), capture_output=True, text=True,
                                  timeout=self.timeout + 10, check=False)
            if done.returncode == 63:
                raise FetchError("too_large", f"response larger than {self.max_bytes} bytes")
            if done.returncode in (6, 7):
                raise FetchError("unreachable", "host unreachable (" + done.stderr.strip()[:200] + ")")
            if done.returncode == 28:
                raise FetchError("timeout", f"no response within {self.timeout} s")
            if done.returncode != 0:
                raise FetchError("error", f"curl {done.returncode}: " + done.stderr.strip()[:200])
            status = int(done.stdout.strip() or 0)
            if status in (401, 403):
                hint = " (Kerberos ticket refused)" if self.kerberos else " (the source requires authentication)"
                raise FetchError("refused", f"HTTP {status}{hint}", status)
            if status == 404:
                raise FetchError("not_found", "HTTP 404: path missing (API version?)", status)
            if status < 200 or status >= 300:
                raise FetchError("error", f"HTTP {status}", status)
            with open(output, "rb") as body:
                try:
                    return json.load(body)
                except ValueError as e:
                    raise FetchError("not_json", f"unreadable response (not JSON: {e})", status) from e
        except subprocess.TimeoutExpired as e:
            raise FetchError("timeout", f"no response within {self.timeout} s") from e
        finally:
            os.unlink(output)
