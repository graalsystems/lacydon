# SPDX-License-Identifier: Apache-2.0
"""Configuration du seed, au même contrat que `dev/lib/common.sh` :

- `dev/.env` est lu **clé par clé**, jamais sourcé (il contient des secrets) ;
- une variable d'environnement explicite gagne toujours sur `dev/.env` ;
- les valeurs non secrètes (URL Keycloak, port et identité S3) viennent de `docker compose config`,
  la source de vérité de la boucle locale — pas d'une copie en dur ici.

Rien de ce fichier n'écrit un secret ailleurs que dans `dev/.env` (gitignoré, chmod 600), et le
seul secret qu'il y écrit est celui de l'application `agent-mcp` (voir `etapes.py`).
"""

from __future__ import annotations

import functools
import json
import os
import re
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path

SEED_DIR = Path(__file__).resolve().parent.parent  # dev/seed
DEV_DIR = SEED_DIR.parent  # dev
REPO_ROOT = DEV_DIR.parent


def _fichier_env() -> Path:
    """`dev/.env` vit dans le CLONE PRINCIPAL : un worktree n'en a pas de copie (gitignoré).

    Même repli que `dev/lib/common.sh` (2026-09-26) : `GRAAL_DEV_ENV` l'emporte ; sinon celui du
    worktree s'il existe ; sinon celui du clone principal. Sans repli, le seed lancé depuis un
    worktree déclarait « GRAAL_SEED_CLIENT_SECRET absent de dev/.env » alors qu'il est là, à côté
    (mesuré le 2026-10-03, dev/k3d/platform/checks/deux-repliques.sh).
    """
    force = os.environ.get("GRAAL_DEV_ENV")
    if force:
        return Path(force)
    local = DEV_DIR / ".env"
    if local.is_file():
        return local
    try:
        commun = subprocess.run(
            ["git", "-C", str(DEV_DIR), "rev-parse", "--path-format=absolute", "--git-common-dir"],
            check=True, capture_output=True, text=True).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return local
    principal = Path(commun).parent / "dev" / ".env"
    return principal if principal.is_file() else local


ENV_FILE = _fichier_env()
COMPOSE_FILE = DEV_DIR / "compose.yaml"
DATA_DIR = DEV_DIR / "data"

# Même alphabet que `env_set` de common.sh : une valeur avec espace ou guillemet n'est pas relue
# correctement par `sed -n "s/^CLE=//p"`, donc on la refuse plutôt que de casser le fichier.
_VALEUR_OK = re.compile(r"^[A-Za-z0-9._:/@+=,-]*$")


class ConfigError(RuntimeError):
    """Une valeur indispensable manque : le message dit laquelle et où la poser."""


def env_get(cle: str, env_file: Path = ENV_FILE) -> str:
    """Variable d'environnement explicite, sinon dernière occurrence dans dev/.env, sinon ''."""
    valeur = os.environ.get(cle, "")
    if valeur:
        return valeur
    if not env_file.is_file():
        return ""
    trouve = ""
    for ligne in env_file.read_text(encoding="utf-8").splitlines():
        if ligne.startswith(f"{cle}="):
            trouve = ligne[len(cle) + 1 :]
    return trouve


def env_set(cle: str, valeur: str, env_file: Path = ENV_FILE) -> None:
    """Pose `cle=valeur` dans dev/.env (remplace ou ajoute), fichier temporaire + mv, chmod 600."""
    if not _VALEUR_OK.match(valeur):
        raise ConfigError(f"valeur non supportée pour {cle} (caractères permis : A-Z a-z 0-9 . _ : / @ + = , -)")
    lignes: list[str] = []
    if env_file.is_file():
        lignes = env_file.read_text(encoding="utf-8").splitlines()
    else:
        lignes = ["# dev/.env : valeurs LOCALES (gitignoré). Modèle : dev/.env.example."]
    remplace = False
    for i, ligne in enumerate(lignes):
        if ligne.startswith(f"{cle}="):
            lignes[i] = f"{cle}={valeur}"
            remplace = True
    if not remplace:
        lignes.append(f"{cle}={valeur}")
    _ecrire_env(env_file, lignes)


def env_unset(cle: str, env_file: Path = ENV_FILE) -> bool:
    """Retire `cle` de dev/.env. Rend True si une ligne a été retirée."""
    if not env_file.is_file():
        return False
    lignes = env_file.read_text(encoding="utf-8").splitlines()
    restantes = [ligne for ligne in lignes if not ligne.startswith(f"{cle}=")]
    if len(restantes) == len(lignes):
        return False
    _ecrire_env(env_file, restantes)
    return True


def _ecrire_env(env_file: Path, lignes: list[str]) -> None:
    # Le lien symbolique est suivi : on écrit dans le fichier cible, pas à la place du lien.
    cible = env_file.resolve()
    fd, tmp = tempfile.mkstemp(prefix=".env.", dir=str(cible.parent))
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write("\n".join(lignes) + "\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, cible)


@functools.cache
def compose_config() -> dict | None:
    """`docker compose config --format json` (défauts du compose + dev/.env). None si indisponible."""
    try:
        sortie = subprocess.run(
            ["docker", "compose", "-f", str(COMPOSE_FILE), "config", "--format", "json"],
            capture_output=True,
            text=True,
            timeout=30,
            check=True,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return None
    try:
        return json.loads(sortie)
    except json.JSONDecodeError:
        return None


def _compose_env(service: str, cle: str) -> str:
    cfg = compose_config()
    if not cfg:
        return ""
    return str(cfg.get("services", {}).get(service, {}).get("environment", {}).get(cle, "") or "")


def _compose_port(service: str, cible: int) -> str:
    cfg = compose_config()
    if not cfg:
        return ""
    for port in cfg.get("services", {}).get(service, {}).get("ports", []):
        if int(port.get("target", 0)) == cible:
            return str(port.get("published", ""))
    return ""


@dataclass(frozen=True)
class Config:
    api_url: str
    kc_url: str
    admin_realm: str
    admin_tenant: str
    tenant: str
    s3_endpoint: str
    s3_endpoint_interne: str
    s3_access_key: str
    s3_secret_key: str
    bucket: str
    seed_client_id: str
    seed_client_secret: str
    data_dir: Path
    env_file: Path

    # Secrets lus à la demande (jamais dans un repr, jamais journalisés).
    @property
    def demo_password(self) -> str:
        return env_get("GRAAL_DEMO_PASSWORD", self.env_file)

    @property
    def platform_admin_password(self) -> str:
        return env_get("PLATFORM_ADMIN_PASSWORD", self.env_file)

    @property
    def kc_admin_username(self) -> str:
        return env_get("KEYCLOAK_ADMIN_USERNAME", self.env_file) or "admin"

    @property
    def kc_admin_password(self) -> str:
        return env_get("KEYCLOAK_ADMIN_PASSWORD", self.env_file)

    @property
    def mode_essai(self) -> bool:
        """Locataire plateforme : pas de création de locataire ni d'utilisateur, platform-admin joue claire."""
        return self.tenant == self.admin_tenant


def charger(api_url: str, tenant: str, data_dir: Path | None = None, env_file: Path = ENV_FILE) -> Config:
    kc_url = env_get("KEYCLOAK_URL", env_file) or _compose_env("keycloak", "KC_HOSTNAME") or "http://localhost:8089"
    s3_port = env_get("GRAAL_S3_PORT", env_file) or _compose_port("seaweedfs", 8333) or "8333"
    s3_access_key = env_get("S3_ACCESS_KEY", env_file) or _compose_env("seaweedfs", "S3_ACCESS_KEY")
    s3_secret_key = env_get("S3_SECRET_KEY", env_file) or _compose_env("seaweedfs", "S3_SECRET_KEY")
    if not s3_access_key or not s3_secret_key:
        raise ConfigError(
            "identité S3 introuvable : ni S3_ACCESS_KEY/S3_SECRET_KEY dans l'environnement ou dev/.env, "
            "ni `docker compose -f dev/compose.yaml config` joignable"
        )
    seed_secret = env_get("GRAAL_SEED_CLIENT_SECRET", env_file)
    if not seed_secret:
        raise ConfigError("GRAAL_SEED_CLIENT_SECRET absent de dev/.env → dev/keycloak/bootstrap.sh")
    return Config(
        api_url=api_url.rstrip("/"),
        kc_url=kc_url.rstrip("/"),
        admin_realm=env_get("GRAAL_ADMIN_REALM", env_file) or "admin",
        admin_tenant="graal-admin",
        tenant=tenant,
        # D'où le SEED écrit les données (boto3, depuis le poste). Défaut : le SeaweedFS de la pile
        # locale. `GRAAL_SEED_S3_ENDPOINT` vise un autre stockage — le RGW Ceph du cluster `dev`
        # (`http://10.0.40.1`), que `localhost` en dur rendait inatteignable.
        s3_endpoint=env_get("GRAAL_SEED_S3_ENDPOINT", env_file) or f"http://localhost:{s3_port}",
        # `host.k3d.internal`, PAS `seaweedfs`. Cette URL est passée au JOB, qui tourne dans un
        # POD du cluster k3d — pas sur le réseau compose. Mesuré le 2026-09-26 avec `seaweedfs` :
        # le conteneur `driver` du job de démonstration sortait sur
        #   OSError: When getting information for key 'raw/eco2mix' in bucket 'energie-demo':
        #   AWS Error NETWORK_CONNECTION during HeadObject: curlCode: 28, Resolving timed out
        # après que l'init-container, lui, ait bien téléchargé le code. Le même nom est résolu des
        # deux côtés : k3d l'injecte dans ses nœuds, et `dev/api-image.sh` le donne au conteneur
        # graal-api par `--add-host host.k3d.internal:host-gateway`.
        s3_endpoint_interne=env_get("GRAAL_SEED_S3_ENDPOINT_INTERNE", env_file)
        or f"http://host.k3d.internal:{s3_port}",
        s3_access_key=s3_access_key,
        s3_secret_key=s3_secret_key,
        bucket=env_get("GRAAL_SEED_BUCKET", env_file) or tenant,
        seed_client_id=env_get("GRAAL_SEED_CLIENT_ID", env_file) or "graal-seed",
        seed_client_secret=seed_secret,
        data_dir=data_dir or DATA_DIR,
        env_file=env_file,
    )
