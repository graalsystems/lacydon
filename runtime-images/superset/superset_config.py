# SPDX-License-Identifier: Apache-2.0
"""Superset configuration of the graal workspace (docs/design/run-orchestrator.md §4.2).

- Ephemeral metadata: SQLite under $SUPERSET_HOME (default /tmp/superset), recreated at
  each startup by graal-superset-start (`superset db upgrade` then `superset init`).
- No secret in the image: SUPERSET_SECRET_KEY comes from the environment; failing that,
  graal-superset-start draws a random one for the lifetime of the pod (the metadata being
  ephemeral, nothing encrypted survives a restart anyway).
- Identity by header (AUTH_REMOTE_USER): the `guard` sidecar (§4.1) verifies the gateway
  JWT, strips the header received from the client and sets `X-Graal-User` = `sub`. Superset
  only believes this header on a connection coming from 127.0.0.1 (the guard is in the same
  pod); any REMOTE_USER value coming from elsewhere is erased.
"""

import os

from flask_appbuilder.security.manager import AUTH_REMOTE_USER
from superset.security import SupersetSecurityManager

SECRET_KEY = os.environ["SUPERSET_SECRET_KEY"]

_home = os.environ.get("SUPERSET_HOME", "/tmp/superset")
DATA_DIR = _home
SQLALCHEMY_DATABASE_URI = os.environ.get(
    "SUPERSET_DATABASE_URI", f"sqlite:///{_home}/superset.db"
)

AUTH_TYPE = AUTH_REMOTE_USER
AUTH_USER_REGISTRATION = True
# Single-user workspace: the only user admitted by `guard` is the owner.
AUTH_USER_REGISTRATION_ROLE = os.environ.get("GRAAL_SUPERSET_ROLE", "Admin")


class GraalSecurityManager(SupersetSecurityManager):
    """Hands /login/ to Flask-AppBuilder’s AuthRemoteUserView.

    Superset 6.1 registers its own login view (SupersetAuthView, the SPA page of the
    form) WHATEVER AUTH_TYPE is: REMOTE_USER was then never read and /login/
    returned 500 (measured on 2026-09-28). register_superset_auth_view = False is the hook
    Superset provides ("subclasses that provide their own auth view"): FAB then registers
    the view that matches AUTH_TYPE, here the remote user one.
    """

    register_superset_auth_view = False


CUSTOM_SECURITY_MANAGER = GraalSecurityManager
# Superset reads this key in EVERY SPA page as soon as AUTH_USER_REGISTRATION is true
# (KeyError otherwise). No reCAPTCHA here: registration is done through REMOTE_USER.
RECAPTCHA_PUBLIC_KEY = ""

_HEADER_KEY = "HTTP_" + os.environ.get("GRAAL_USER_HEADER", "X-Graal-User").upper().replace("-", "_")
_TRUSTED_PEERS = {"127.0.0.1", "::1"}


class GraalRemoteUserMiddleware:
    """Copies the guard’s identity header into REMOTE_USER, from 127.0.0.1 only."""

    def __init__(self, app):
        self.app = app

    def __call__(self, environ, start_response):
        environ.pop("REMOTE_USER", None)
        user = environ.pop(_HEADER_KEY, None)
        if user and environ.get("REMOTE_ADDR") in _TRUSTED_PEERS:
            environ["REMOTE_USER"] = user
        return self.app(environ, start_response)


ADDITIONAL_MIDDLEWARE = [GraalRemoteUserMiddleware]
