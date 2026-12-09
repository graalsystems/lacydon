# SPDX-License-Identifier: Apache-2.0
"""Configuration Superset de l'espace graal (docs/design/orchestrateur-runs.md §4.2).

- Métadonnées éphémères : SQLite sous $SUPERSET_HOME (défaut /tmp/superset), recréées à
  chaque démarrage par graal-superset-start (`superset db upgrade` puis `superset init`).
- Aucun secret dans l'image : SUPERSET_SECRET_KEY vient de l'environnement ; à défaut,
  graal-superset-start en tire une au hasard pour la durée du pod (les métadonnées étant
  éphémères, rien de chiffré ne survit de toute façon à un redémarrage).
- Identité par en-tête (AUTH_REMOTE_USER) : le sidecar `guard` (§4.1) vérifie le JWT de
  la passerelle, retire l'en-tête reçu du client et pose `X-Graal-User` = `sub`. Superset
  ne croit cet en-tête que sur une connexion venue de 127.0.0.1 (le garde est dans le même
  pod) ; toute valeur REMOTE_USER venue d'ailleurs est effacée.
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
# Espace mono-utilisateur : le seul utilisateur admis par `guard` est le propriétaire.
AUTH_USER_REGISTRATION_ROLE = os.environ.get("GRAAL_SUPERSET_ROLE", "Admin")


class GraalSecurityManager(SupersetSecurityManager):
    """Rend /login/ à la vue AuthRemoteUserView de Flask-AppBuilder.

    Superset 6.1 enregistre sa propre vue de connexion (SupersetAuthView, la page SPA du
    formulaire) QUEL QUE SOIT AUTH_TYPE : REMOTE_USER n'était alors jamais lu et /login/
    rendait 500 (mesuré le 2026-09-28). register_superset_auth_view = False est le crochet
    prévu par Superset (« subclasses that provide their own auth view ») : FAB enregistre
    alors la vue qui correspond à AUTH_TYPE, ici celle de l'utilisateur distant.
    """

    register_superset_auth_view = False


CUSTOM_SECURITY_MANAGER = GraalSecurityManager
# Superset lit cette clé dans TOUTE page SPA dès que AUTH_USER_REGISTRATION est vrai
# (KeyError sinon). Aucun reCAPTCHA ici : l'inscription est faite par REMOTE_USER.
RECAPTCHA_PUBLIC_KEY = ""

_HEADER_KEY = "HTTP_" + os.environ.get("GRAAL_USER_HEADER", "X-Graal-User").upper().replace("-", "_")
_TRUSTED_PEERS = {"127.0.0.1", "::1"}


class GraalRemoteUserMiddleware:
    """Recopie l'en-tête d'identité du garde dans REMOTE_USER, depuis 127.0.0.1 seulement."""

    def __init__(self, app):
        self.app = app

    def __call__(self, environ, start_response):
        environ.pop("REMOTE_USER", None)
        user = environ.pop(_HEADER_KEY, None)
        if user and environ.get("REMOTE_ADDR") in _TRUSTED_PEERS:
            environ["REMOTE_USER"] = user
        return self.app(environ, start_response)


ADDITIONAL_MIDDLEWARE = [GraalRemoteUserMiddleware]
