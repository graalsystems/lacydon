# SPDX-License-Identifier: Apache-2.0
"""Les objets du seed, un par étape : `appliquer` (idempotent), `verifier` (rien n'est créé),
`supprimer` (ce que le seed a créé, et rien d'autre).

Chaque étape parle au contrat (`api.py`) avec le jeton qui convient :

- `ctx.api_admin` : jeton MACHINE `graal-seed` (realm `admin`), `X-Tenant: graal-admin` — locataires ;
- `ctx.api_seed`  : même jeton, `X-Tenant: <locataire de démo>` — utilisateurs et affectations de rôles
  (un client du realm `admin` affecte sans contrôle : `RoleManager.createRoleAssignment`) ;
- `ctx.api_user`  : jeton d'UTILISATEUR de `claire` (`azp = graal-ui`) — tout ce qui exige un
  propriétaire (projet, bucket, graphe, job, expérience, application), sinon `MISSING_OWNER`.

Ce qui est mesuré et non supposé est dit dans `Etat.detail` ; ce qui est coupé par décision est
`bloque` avec le numéro du chantier qui doit livrer (11 : locataires et coffre, 12 : exécution).
"""

from __future__ import annotations

import base64
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

from . import donnees as d
from .api import Api, ApiError, FonctionCoupee
from .config import Config, env_get, env_set, env_unset
from .etat_local import EtatLocal
from .keycloak import (
    Fournisseur,
    JetonRefuse,
    jeton_client,
    jeton_utilisateur,
    ouvrir_direct_grants,
    payload,
)
from .stockage import Stockage, md5_hex

SEED_DIR = Path(__file__).resolve().parent.parent

# Identifiants stables : c'est sur eux que l'idempotence repose (on cherche avant de créer).
NOM_UTILISATEUR = "claire"
NOM_ADMIN = "admin-demo"
NOM_PROJET = "previsions"
NOM_GROUPE = "data-team"
NOM_APPLICATION = "agent-mcp"
NOM_COUCHE = "raw"
NOM_BASE = "energie_demo"
NOM_GRAPHE = "previsions-conso-temperature"
NOM_JOB = "job_conso_temp"
NOM_EXPERIENCE = "previsions-conso"
NOM_INFRA = "ce-cluster"
NOM_IDENTITE = "previsions-runner"
# Le label d'un bucket qui désigne le projet dont les runs low-code reçoivent ses clés
# (backend : LowCodeCredentials.PROJECT_LABEL, fix/lowcode-definition-2).
LABEL_PROJET = "graal.systems/project"
FICHIER_JOB = "job_conso_temp.py"
LABELS = {"graal.seed": "demo"}
# MARQUE : tout objet que le seed crée la porte dans sa `description`, et `--reset` ne supprime QUE
# ce qui la porte. Raison mesurée (2026-09-25) : le locataire `energie-demo` avait été créé par le
# chantier 11 ; un `--reset` d'essai a supprimé LEUR utilisateur `claire` et tenté un
# `DELETE /tenants/energie-demo` (refusé en 500). Un seed qui détruit ce qu'il n'a pas créé est un
# piège, pas un outil. Les objets qui ont des `labels` au contrat portent en plus `graal.seed=demo`.
MARQUE = "créé par dev/seed"
ANNEES = range(2019, 2027)

# Rôles seedés par Liquibase (contexte `graal`, init-data-role.csv) : identifiants FIXES.
ROLE_TENANT_ADMIN = "0000-0000-0000-0001"
ROLE_TENANT_PRIVILEGED = "0000-0000-0000-0002"
ROLE_PROJECT_CONTRIBUTOR = "0000-0000-0000-0005"
ROLE_BUCKET_OWNER = "0000-0000-0000-0020"
ROLE_BUCKET_CONTRIBUTOR = "0000-0000-0000-0021"
ROLE_BUCKET_READER = "0000-0000-0000-0022"
ROLE_SECRET_READER = "0000-0000-0000-0016"
ROLE_JOB_READER = "0000-0000-0000-0010"
ROLE_INFRASTRUCTURE_READER = "0000-0000-0000-0013"
ROLE_WORKFLOW_OWNER = "0000-0000-0000-0023"
# R2.4 (contexte `graal`, update-0.8-data-role.csv) : `/audit/read`, évalué sur le LOCATAIRE.
ROLE_AUDIT_READER = "0000-0000-0000-0050"
# `/catalog/read` (dette 55, 2026-10-02) : depuis le RBAC du catalogue, une couche n'est listée
# qu'à qui peut la lire — `list_catalog` de l'agent MCP rendait un catalogue vide.
ROLE_CATALOG_READER = "0000-0000-0000-0049"
# `/identity/use` sur UNE identité (iam-updates-1.2, revue de sécurité du 2026-10-02) : poser cette
# identité sur un job. Sans lui, `create_job` de l'agent MCP rend 400 IDENTITY_NOT_USABLE.
ROLE_IDENTITY_USER = "0000-0000-0000-0051"


@dataclass
class Etat:
    statut: str  # ok | absent | bloque | echec | saute
    detail: str = ""
    bloque_par: str = ""

    @classmethod
    def ok(cls, detail: str = "") -> Etat:
        return cls("ok", detail)

    @classmethod
    def absent(cls, detail: str = "") -> Etat:
        return cls("absent", detail)

    @classmethod
    def bloque(cls, par: str, detail: str = "") -> Etat:
        return cls("bloque", detail, par)

    @classmethod
    def echec(cls, detail: str) -> Etat:
        return cls("echec", detail)

    @classmethod
    def saute(cls, detail: str) -> Etat:
        return cls("saute", detail)


class EchecEtape(RuntimeError):
    """Une étape ne peut pas continuer et sait dire pourquoi (données absentes, mot de passe manquant…)."""


@dataclass
class Options:
    sans_donnees: bool = False
    garder_donnees: bool = False
    sans_csv: bool = False
    ouvrir_grant: bool = False
    # Seed d'un AUTRE environnement que la pile A (k3d…) : rien n'est lu ni écrit pour l'agent MCP
    # dans dev/.env. Sans elle, seeder k3d remplaçait GRAAL_MCP_CLIENT_ID/SECRET/REALM/TENANT et
    # GRAAL_MCP_IDENTITY_ID de la PILE A par ceux de k3d (mesuré le 2026-10-03).
    sans_env: bool = False
    # Écrire dans dev/.env alors que --api n'est PAS la pile A : refusé sans elle (garde_env).
    force_env: bool = False
    mesurer_run: bool = False
    reset_locataire: bool = False
    reset_force: bool = False
    kubeconfig: Path | None = None
    contexte_k8s: str = ""
    in_cluster: bool = False


@dataclass
class Contexte:
    cfg: Config
    options: Options
    journal: Callable[[str], None]
    stockage: Stockage
    api_admin: Api
    api_seed: Api
    _api_user: Api | None = None
    _api_admin_user: Api | None = None
    ids: dict[str, Any] = field(default_factory=dict)
    etat_local: EtatLocal | None = None

    @property
    def api_user(self) -> Api:
        if self._api_user is None:
            self._api_user = _api_utilisateur(self)
        return self._api_user

    @property
    def api_admin_user(self) -> Api:
        """Jeton d'UTILISATEUR de `admin-demo` (Tenant Administrator).

        Il existe parce que certains objets sont des gestes d'ADMINISTRATION du locataire, pas
        des gestes de contributeur — et qu'un jeton MACHINE ne peut pas les faire non plus :
        toute création exige un propriétaire, et une Application n'en est pas un
        (`400 MISSING_OWNER`, mesuré le 2026-09-26). Le bucket est le premier cas.
        """
        # Mode essai : platform-admin joue claire ET admin-demo — il n'y a pas d'`admin-demo` dans le
        # realm `admin`, et demander son jeton avec le mot de passe de platform-admin rend
        # `invalid_grant` (mesuré en CI web-live le 2026-09-29).
        if self.cfg.mode_essai:
            return self.api_user
        if self._api_admin_user is None:
            self._api_admin_user = _api_utilisateur(self, utilisateur=NOM_ADMIN)
        return self._api_admin_user


def construire(cfg: Config, options: Options, journal: Callable[[str], None]) -> Contexte:
    jeton_seed = Fournisseur(
        lambda: jeton_client(
            cfg.kc_url, cfg.admin_realm, cfg.seed_client_id, cfg.seed_client_secret
        )
    )
    return Contexte(
        cfg=cfg,
        options=options,
        journal=journal,
        stockage=Stockage(cfg.s3_endpoint, cfg.s3_access_key, cfg.s3_secret_key),
        api_admin=Api(cfg.api_url, cfg.admin_tenant, jeton_seed),
        api_seed=Api(cfg.api_url, cfg.tenant, jeton_seed),
        etat_local=EtatLocal(cfg.data_dir / f"seed-etat-{cfg.tenant}.json"),
    )


# ── « est-ce à nous ? » : aucun objet ne se supprime sans réponse positive ─────────────────────────
def noter(ctx: Contexte, categorie: str, objet: dict) -> dict:
    """Note l'id d'un objet CRÉÉ par le seed dans le cache local (`dev/data/seed-etat-<locataire>.json`).

    La MARQUE dans `description` ne suffit pas : `GET /users` rend `description: null` (le backend ne la
    persiste pas), et surtout un objet trouvé par NOM peut appartenir à quelqu'un d'autre. Mesuré le
    2026-09-26 : le projet `previsions` du locataire d'essai du chantier 11 a été trouvé par nom puis
    supprimé par `--reset`. Depuis, `--reset` ne supprime que ce que `est_a_nous` reconnaît."""
    if ctx.etat_local and objet.get("id"):
        ctx.etat_local.ajouter(categorie, objet["id"])
    return objet


def est_a_nous(ctx: Contexte, categorie: str, objet: dict) -> bool:
    """Vrai si le seed a créé cet objet : marque dans `description`, ou id dans le cache local.

    `--reset-force` répond oui à tout : à n'employer que sur un locataire d'essai dont on est sûr
    (objets créés avant l'existence du cache, par exemple). Il ne lève PAS la protection du
    locataire lui-même, qui reste conditionnée à `--reset-locataire` ET à la marque."""
    if ctx.options.reset_force:
        return True
    if MARQUE in (objet.get("description") or ""):
        return True
    return ctx.etat_local is not None and str(objet.get("id")) in ctx.etat_local.lister(categorie)


def oublier(ctx: Contexte, categorie: str, objet: dict) -> None:
    if ctx.etat_local and objet.get("id"):
        ctx.etat_local.retirer(categorie, objet["id"])


def epargne(nom_objet: str, quoi: str) -> Etat:
    return Etat.saute(f"{quoi} NON créé par le seed ({nom_objet}) : conservé")


# ── affectations de rôles : existence par GET /permissions, suppression par le cache local ─────────
def permissions(
    ctx: Contexte, ressource: str, rid: str, type_principal: str, principal: str
) -> list[str]:
    """Permissions EFFECTIVES d'un principal sur une ressource : la vue du RBAC, pas une supposition."""
    reponse = ctx.api_seed.requete(
        "GET",
        "/permissions",
        params={
            "resource_type": ressource,
            "resource_id": rid,
            "principal_type": type_principal,
            "principal_id": principal,
        },
    )
    if reponse.status_code != 200:
        raise ApiError("GET", "/permissions", reponse.status_code, reponse.text[:200])
    return list(reponse.json())


def _permission_couverte(droits: list[str], permission: str) -> bool:
    """Réplique `AbstractRbacService.checkPermissions` (backend, `shared/rbac-security`) : `permission`
    est couverte si elle est présente telle quelle, ou si un préfixe `/xxx/*` la couvre.

    Sert à ne PAS confondre « le principal a une permission quelconque sur la ressource » (ce que
    fait `affecter`, plus bas) et « le principal a CETTE permission ». La différence est réelle :
    `GET /permissions` sur une ressource remonte AUSSI, en base, toute permission d'un rôle affecté
    au niveau `tenant` (`findPermissionsForPrincipalAndResource`, `… or (resource_type = 'tenant'
    and resource_id = :tenant_id)`), quel que soit le type de la ressource interrogée. Mesuré le
    2026-09-28 : `claire` (Tenant Privileged, tenant-wide) fait remonter `/job/*`, `/user/*`,
    `/project/*`… sur une requête `resource_type=bucket` — jamais `/bucket/*` ni `/bucket/read`."""
    for p in droits:
        if p.endswith("*"):
            if permission.startswith(p[:-2]):
                return True
        elif p == permission:
            return True
    return False


def affecter(
    ctx: Contexte, role: str, type_principal: str, principal: str, ressource: str, rid: str
) -> bool:
    """Pose l'affectation si le principal n'a encore aucune permission sur la ressource. Rend True si posée."""
    if permissions(ctx, ressource, rid, type_principal, principal):
        return False
    cree = ctx.api_seed.post(
        "/assignments",
        "assignment",
        {
            "role_id": role,
            "principal_type": type_principal,
            "principal_id": principal,
            "resource_type": ressource,
            "resource_id": rid,
        },
    )
    if ctx.etat_local and cree.get("id"):
        ctx.etat_local.ajouter("assignments", cree["id"])
    return True


def affecter_si_permission_manquante(
    ctx: Contexte,
    role: str,
    type_principal: str,
    principal: str,
    ressource: str,
    rid: str,
    permission: str,
) -> bool:
    """Comme `affecter`, mais vérifie LA permission précise (`_permission_couverte`), pas « une
    permission quelconque ». Nécessaire pour un principal qui porte par ailleurs un rôle tenant-wide
    (Tenant Administrator, Tenant Privileged) : `affecter` le croirait déjà pourvu sur N'IMPORTE
    quelle ressource, sans jamais poser le rôle précis demandé (bucket energie-demo, dette 22)."""
    if _permission_couverte(
        permissions(ctx, ressource, rid, type_principal, principal), permission
    ):
        return False
    cree = ctx.api_seed.post(
        "/assignments",
        "assignment",
        {
            "role_id": role,
            "principal_type": type_principal,
            "principal_id": principal,
            "resource_type": ressource,
            "resource_id": rid,
        },
    )
    if ctx.etat_local and cree.get("id"):
        ctx.etat_local.ajouter("assignments", cree["id"])
    return True


def supprimer_affectation(ctx: Contexte, aid: str) -> bool:
    """`DELETE /assignments/{id}` SUPPRIME la ligne mais répond 404 `ASSIGNMENT_NOT_FOUND` (mesuré le
    2026-09-25 : GET 200 → DELETE 404 → GET 404 ; `deleteRoleAssignment` rend `Mono<Void>`, le handler
    bascule sur `switchIfEmpty`). On ne croit donc pas le code : on relit. Rend True si la ligne a disparu."""
    ctx.api_seed.requete("DELETE", f"/assignments/{aid}")
    code, _ = ctx.api_seed.statut("GET", f"/assignments/{aid}", "assignment")
    if ctx.etat_local:
        ctx.etat_local.retirer("assignments", aid)
    return code == 404


def desaffecter(
    ctx: Contexte, principal: str, ressource: str, rid: str, role: str | None = None
) -> tuple[int, str]:
    """Supprime les affectations d'un principal sur une ressource — d'UN rôle seulement si `role` est
    donné : par l'énumération quand elle répond, sinon par le cache local. Rend (nombre supprimé, note)."""
    supprimes = 0
    reponse = ctx.api_seed.requete(
        "GET",
        "/assignments",
        "roleprincipalassignment",
        params={"resource_type": ressource, "resource_id": rid},
    )
    if reponse.status_code == 200:
        for a in reponse.json():
            meme_role = role in (None, a["assignment"].get("role_id"))
            if a["assignment"]["principal_id"] == principal and meme_role:
                supprimes += supprimer_affectation(ctx, a["assignment"]["id"])
        return supprimes, ""
    # Énumération cassée (400 « Unknown principal type client ») : on se rabat sur le cache.
    if not ctx.etat_local:
        return 0, "énumération indisponible et pas de cache : affectations orphelines possibles"
    for aid in ctx.etat_local.lister("assignments"):
        code, corps = ctx.api_seed.statut("GET", f"/assignments/{aid}", "assignment")
        if code == 404:
            ctx.etat_local.retirer("assignments", aid)
            continue
        if (
            code == 200
            and isinstance(corps, dict)
            and corps.get("principal_id") == principal
            and role in (None, corps.get("role_id"))
        ):
            supprimes += supprimer_affectation(ctx, aid)
    return supprimes, f"énumération → {reponse.status_code}, cache local utilisé"


PILE_A_API = "http://localhost:8080"
_LOCAL = {"localhost", "127.0.0.1", "::1"}


def _cible(url: str) -> tuple[str, str, int | None]:
    morceaux = urlsplit(url.strip().rstrip("/"))
    hote = (morceaux.hostname or "").lower()
    return (morceaux.scheme, "localhost" if hote in _LOCAL else hote, morceaux.port)


def garde_env(ctx: Contexte) -> None:
    """dev/.env est celui de la PILE A : n'y écrire que si --api la vise.

    Le 2026-10-03, le seed lancé contre k3d a remplacé l'agent MCP de la pile A par celui de k3d.
    L'API de la pile A : `GRAAL_PILE_A_API` (environnement ou dev/.env), sinon le défaut du seed.
    `--sans-env` n'écrit rien ; `--force-env` assume l'écriture ailleurs.
    """
    if ctx.options.force_env:
        return
    pile_a = env_get("GRAAL_PILE_A_API", ctx.cfg.env_file) or PILE_A_API
    if _cible(ctx.cfg.api_url) != _cible(pile_a):
        raise EchecEtape(
            f"écriture dans dev/.env refusée : --api {ctx.cfg.api_url} n'est pas la pile A ({pile_a}). "
            "Autre environnement : --sans-env ; écrire quand même : --force-env"
        )


def _env_agent(ctx: Contexte, cle: str) -> str:
    """Une clé de l'agent MCP dans dev/.env ; vide sous `--sans-env` (autre environnement)."""
    return "" if ctx.options.sans_env else env_get(cle, ctx.cfg.env_file)


def principal_agent(ctx: Contexte) -> tuple[str, str] | None:
    """(« client », id) de l'application agent-mcp, ou None. Une Application n'est listée que pour son
    propriétaire (claire) : sous un autre utilisateur, l'id configuré (GRAAL_MCP_CLIENT_ID) sert."""
    application = ctx.api_user.trouver("/applications", "application", name=NOM_APPLICATION)
    if application:
        return ("client", application["id"])
    configure = _env_agent(ctx, "GRAAL_MCP_CLIENT_ID")
    return ("client", configure) if configure else None


def _api_utilisateur(ctx: Contexte, utilisateur: str | None = None) -> Api:
    """Jeton d'utilisateur : `claire` sur le realm du locataire, ou `platform-admin` en mode essai."""
    cfg = ctx.cfg
    if cfg.mode_essai:
        realm, utilisateur, mot_de_passe = (
            cfg.admin_realm,
            utilisateur or "platform-admin",
            cfg.platform_admin_password,
        )
        if not mot_de_passe:
            raise EchecEtape(
                "PLATFORM_ADMIN_PASSWORD absent de dev/.env → dev/keycloak/bootstrap.sh"
            )
    else:
        # GRAAL_SEED_UTILISATEUR : qui porte le jeton d'UTILISATEUR. Défaut `claire`, comme le scénario.
        # Utile quand `claire` existe déjà avec un mot de passe qu'on ne connaît pas (locataire créé par
        # un autre chantier) : on mesure alors le chemin utilisateur avec `admin-demo`, créé par le seed.
        realm = ctx.ids.get("realm", "")
        utilisateur = (
            utilisateur or env_get("GRAAL_SEED_UTILISATEUR", cfg.env_file) or NOM_UTILISATEUR
        )
        mot_de_passe = cfg.demo_password
        if not realm:
            raise EchecEtape("realm du locataire inconnu : l'étape locataire n'a pas abouti")
        if not mot_de_passe:
            raise EchecEtape(
                "GRAAL_DEMO_PASSWORD absent de l'environnement : le mot de passe de claire vient de là"
            )

    def fabrique() -> str:
        try:
            return jeton_utilisateur(cfg.kc_url, realm, "graal-ui", utilisateur, mot_de_passe)
        except JetonRefuse as e:
            if e.erreur == "unauthorized_client" and ctx.options.ouvrir_grant:
                ctx.journal(
                    f"grant password fermé sur {realm}/graal-ui : ouverture (DEV SEULEMENT, --ouvrir-grant)"
                )
                ouvrir_direct_grants(
                    cfg.kc_url, cfg.kc_admin_username, cfg.kc_admin_password, realm, "graal-ui"
                )
                return jeton_utilisateur(cfg.kc_url, realm, "graal-ui", utilisateur, mot_de_passe)
            raise

    fournisseur = Fournisseur(fabrique)
    jeton = fournisseur()
    charge = payload(jeton)
    if charge.get("azp") != "graal-ui":
        raise EchecEtape(
            f"le jeton de {utilisateur} porte azp={charge.get('azp')} : ce n'est pas un jeton d'utilisateur"
        )
    ctx.journal(f"jeton utilisateur : {utilisateur}@{realm} (azp=graal-ui)")
    return Api(cfg.api_url, cfg.tenant, fournisseur)


# ── socle des étapes ──────────────────────────────────────────────────────────────────────────────
class Etape:
    nom = ""
    depend_du_locataire = True

    def verifier(self, ctx: Contexte) -> Etat:
        raise NotImplementedError

    def appliquer(self, ctx: Contexte) -> Etat:
        raise NotImplementedError

    def supprimer(self, ctx: Contexte) -> Etat:
        raise NotImplementedError


# ── 1. données S3 ─────────────────────────────────────────────────────────────────────────────────
class EtapeDonnees(Etape):
    nom = "données S3 (raw/, curated/ vide)"
    depend_du_locataire = False

    @staticmethod
    def _cles_attendues() -> list[str]:
        return [f"raw/eco2mix/year={an}/data.parquet" for an in ANNEES] + [
            f"raw/temperature/year={an}/data.parquet" for an in ANNEES
        ]

    def verifier(self, ctx: Contexte) -> Etat:
        if ctx.options.sans_donnees:
            return Etat.saute("--sans-donnees")
        st, bucket = ctx.stockage, ctx.cfg.bucket
        if not st.bucket_existe(bucket):
            return Etat.absent(f"bucket s3://{bucket} absent")
        presentes = {o.cle: o for o in st.lister(bucket, "raw/")}
        manquantes = [c for c in self._cles_attendues() if c not in presentes]
        curated = st.lister(bucket, "curated/")
        taille = sum(o.taille for o in presentes.values())
        if manquantes:
            return Etat.absent(
                f"{len(manquantes)} objet(s) manquant(s) sous raw/ (ex. {manquantes[0]})"
            )
        if curated:
            return Etat.absent(
                f"curated/ contient {len(curated)} objet(s) : la démo doit partir de vide"
            )
        return Etat.ok(
            f"{len(presentes)} objets sous raw/ ({taille / 2**20:.1f} Mio), curated/ vide"
        )

    def appliquer(self, ctx: Contexte) -> Etat:
        if ctx.options.sans_donnees:
            return Etat.saute("--sans-donnees")
        cfg, st, bucket = ctx.cfg, ctx.stockage, ctx.cfg.bucket
        t0 = time.monotonic()
        if not st.bucket_existe(bucket):
            st.creer_bucket(bucket)
            ctx.journal(f"bucket s3://{bucket} créé sur {cfg.s3_endpoint}")
        fichiers_eco = sorted(cfg.data_dir.glob("eco2mix-regional-cons-def/year=*/data.parquet"))
        fichiers_temp = sorted(
            cfg.data_dir.glob("temperature-quotidienne-regionale/year=*/data.parquet")
        )
        if not fichiers_eco or not fichiers_temp:
            raise EchecEtape(
                f"données locales absentes dans {cfg.data_dir} : "
                "uv run dev/demo-data/fetch.py --start-year 2019 --end-year 2026 (≈4 min)"
            )
        envoyes = 0
        octets = 0
        # éCO2mix : TOUT concaténer avant d'agréger (piège 3 : les fichiers ODRÉ sont découpés sur l'UTC).
        eco = d.concatener([d.lire_parquet(f) for f in fichiers_eco])
        jour, rapport = d.preparer_eco2mix(eco)
        ctx.journal(
            f"éCO2mix : {rapport.lignes_entree} lignes → {rapport.lignes_sortie} jours×régions ; "
            f"ND={rapport.eolien_nd}, doublons nature={rapport.doublons_nature}, "
            f"lignes qui changeraient de jour en UTC={rapport.lignes_changeant_de_jour_si_utc}, "
            f"natures={rapport.natures}, couverture {rapport.couverture[0]} → {rapport.couverture[1]}"
        )
        for an, table in d.partitionner_par_annee(jour).items():
            contenu = d.en_parquet(table)
            envoye, _ = st.deposer(bucket, f"raw/eco2mix/year={an}/data.parquet", contenu)
            envoyes += envoye
            octets += len(contenu)
        temp = d.concatener([d.lire_parquet(f) for f in fichiers_temp])
        temperature, rapport_t = d.preparer_temperature(temp)
        ctx.journal(
            f"températures : {rapport_t.lignes_entree} lignes → {rapport_t.lignes_sortie} ; "
            f"couverture {rapport_t.couverture[0]} → {rapport_t.couverture[1]}"
        )
        for an, table in d.partitionner_par_annee(temperature).items():
            contenu = d.en_parquet(table)
            envoye, _ = st.deposer(bucket, f"raw/temperature/year={an}/data.parquet", contenu)
            envoyes += envoye
            octets += len(contenu)
        csv = cfg.data_dir / "eco2mix-regional-cons-def/raw/eco2mix-regional-cons-def-2025.csv"
        if csv.is_file() and not ctx.options.sans_csv:
            contenu = csv.read_bytes()
            brut = d.lire_csv_brut(
                contenu
            )  # piège 1 : on vérifie qu'il se lit, on le dépose tel quel
            d.caster_eolien(brut)  # piège 2 : et que ND se traite
            envoye, _ = st.deposer(bucket, f"raw/eco2mix-brut/{csv.name}", contenu)
            envoyes += envoye
            octets += len(contenu)
        purges = st.supprimer_prefixe(bucket, "curated/")
        ctx.ids["couverture"] = {"eco2mix": rapport.couverture, "temperature": rapport_t.couverture}
        ctx.ids["rapport_donnees"] = {"eco2mix": rapport, "temperature": rapport_t}
        return Etat.ok(
            f"{envoyes} objet(s) envoyé(s), {octets / 2**20:.1f} Mio au total, curated/ purgé ({purges}) "
            f"en {time.monotonic() - t0:.1f}s"
        )

    def supprimer(self, ctx: Contexte) -> Etat:
        if ctx.options.sans_donnees or ctx.options.garder_donnees:
            return Etat.saute("données conservées")
        st, bucket = ctx.stockage, ctx.cfg.bucket
        if not st.bucket_existe(bucket):
            return Etat.absent("bucket déjà absent")
        n = st.supprimer_prefixe(bucket, "raw/") + st.supprimer_prefixe(bucket, "curated/")
        restants = st.lister(bucket)
        if restants:
            return Etat.ok(
                f"{n} objet(s) supprimé(s) ; bucket conservé ({len(restants)} objet(s) étrangers au seed)"
            )
        st.supprimer_bucket(bucket)
        return Etat.ok(f"{n} objet(s) et le bucket supprimés")


# ── 2. locataire ──────────────────────────────────────────────────────────────────────────────────
class EtapeLocataire(Etape):
    nom = "locataire"
    depend_du_locataire = False

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_admin.trouver("/tenants", "tenant", id=ctx.cfg.tenant)

    def verifier(self, ctx: Contexte) -> Etat:
        locataire = self._trouver(ctx)
        if not locataire:
            return Etat.absent(f"locataire {ctx.cfg.tenant} absent de GET /tenants")
        ctx.ids["realm"] = locataire.get("realm", "")
        return Etat.ok(f"{ctx.cfg.tenant} (realm {ctx.ids['realm']})")

    def appliquer(self, ctx: Contexte) -> Etat:
        etat = self.verifier(ctx)
        if etat.statut == "ok":
            return etat
        if ctx.cfg.mode_essai:
            return Etat.echec(
                "le locataire plateforme devrait exister : le seed Liquibase (contexte graal) n'a pas tourné"
            )
        try:
            cree = ctx.api_admin.post(
                "/tenants",
                "tenant",
                {
                    "id": ctx.cfg.tenant,
                    "name": "Énergie démo",
                    "email": f"contact@{ctx.cfg.tenant}.test",
                    "description": f"Locataire de démonstration graal (scénario v0) — {MARQUE}",
                },
            )
        except FonctionCoupee as e:
            # 501 tenant-secret-store : les identifiants S3 d'un locataire n'ont plus de coffre (J2 §4bis).
            return Etat.bloque("11", f"POST /tenants → 501 {e.code} : {e.message}")
        ctx.ids["realm"] = cree.get("realm", "")
        return Etat.ok(f"{ctx.cfg.tenant} créé (realm {ctx.ids['realm']})")

    def supprimer(self, ctx: Contexte) -> Etat:
        if ctx.cfg.mode_essai:
            return Etat.saute("jamais le locataire plateforme")
        locataire = self._trouver(ctx)
        if not locataire:
            return Etat.absent("déjà absent")
        if MARQUE not in (locataire.get("description") or ""):
            return Etat.saute(
                f"locataire {ctx.cfg.tenant} NON créé par le seed (description sans « {MARQUE} ») : conservé"
            )
        if not ctx.options.reset_locataire:
            return Etat.saute(
                "locataire conservé (--reset-locataire pour le supprimer avec son realm)"
            )
        code = ctx.api_admin.delete(f"/tenants/{ctx.cfg.tenant}")
        return Etat.ok(f"DELETE /tenants/{ctx.cfg.tenant} → {code}")


# ── 3. utilisateurs et rôles ──────────────────────────────────────────────────────────────────────
class EtapeStockageEssai(Etape):
    """Mode essai : le locataire plateforme reçoit un stockage de bibliothèques.

    Le seed Liquibase crée `graal-admin` sans aucune clé `libraries-blob-storage-*` : le code d'un job
    n'y est jamais rattaché et l'acte 4 échoue. `POST /tenants/{id}/storage` (9e27385b, réservé à
    l'administrateur de la plateforme) crée le bucket, scelle les identifiants (ADR 0015) et rend le
    locataire caviardé. Jamais par un PATCH, qui écrirait les secrets en clair. Hors mode essai : sans
    objet, `POST /tenants` provisionne déjà le stockage du locataire de démo.
    """

    nom = "stockage du locataire plateforme (mode essai)"
    depend_du_locataire = False
    CLE_BUCKET = "libraries-blob-storage-bucket"

    def _bucket(self, ctx: Contexte) -> str:
        locataire = ctx.api_admin.trouver("/tenants", "tenant", id=ctx.cfg.tenant) or {}
        return str((locataire.get("metadata") or {}).get(self.CLE_BUCKET) or "")

    def verifier(self, ctx: Contexte) -> Etat:
        if not ctx.cfg.mode_essai:
            return Etat.saute("hors mode essai : POST /tenants provisionne le stockage")
        bucket = self._bucket(ctx)
        if not bucket:
            return Etat.absent(f"{ctx.cfg.tenant} sans {self.CLE_BUCKET}")
        return Etat.ok(f"bucket {bucket}")

    def appliquer(self, ctx: Contexte) -> Etat:
        etat = self.verifier(ctx)
        if etat.statut in ("ok", "saute"):
            return etat
        locataire = ctx.api_admin.post(f"/tenants/{ctx.cfg.tenant}/storage", "tenant", None)
        bucket = str((locataire.get("metadata") or {}).get(self.CLE_BUCKET) or "")
        if not bucket:
            return Etat.echec(f"POST /tenants/{ctx.cfg.tenant}/storage n'a pas posé {self.CLE_BUCKET}")
        return Etat.ok(f"POST /tenants/{ctx.cfg.tenant}/storage → bucket {bucket}")

    def supprimer(self, ctx: Contexte) -> Etat:
        return Etat.saute("le stockage du locataire plateforme n'est jamais retiré par le seed")


class EtapeUtilisateurs(Etape):
    nom = "utilisateurs claire + admin-demo, rôles"
    WORKFLOW_CREATE = "/workflow/create"

    ATTENDUS = (
        (NOM_UTILISATEUR, "Claire", "Dupont", f"data engineer — {MARQUE}"),
        (NOM_ADMIN, "Admin", "Démo", f"administrateur du locataire — {MARQUE}"),
    )

    @staticmethod
    def _roles_voulus(ctx: Contexte) -> list[tuple[str, str, str, str]]:
        """(utilisateur, rôle, type de ressource, id de ressource)."""
        tenant = ctx.cfg.tenant
        return [
            (NOM_UTILISATEUR, ROLE_TENANT_PRIVILEGED, "tenant", tenant),
            (
                NOM_UTILISATEUR,
                ROLE_BUCKET_OWNER,
                "bucket",
                tenant,
            ),  # `/bucket/edit` au niveau locataire
            (NOM_ADMIN, ROLE_TENANT_ADMIN, "tenant", tenant),
        ]

    def _utilisateurs(self, ctx: Contexte) -> dict[str, dict]:
        return {u["username"]: u for u in ctx.api_seed.liste("/users", "user") if u.get("username")}

    # MODE ESSAI : platform-admin joue claire ET admin-demo, donc il porte Tenant Administrator sur le
    # locataire d'administration. C'était posé À LA MAIN sur la base du poste (2026-09-25, J3-13) et
    # jamais rejoué : sur une base neuve (CI web-live, R1.4), les specs live de la console trouvaient
    # un bouton « Créer » désactivé et `GET /permissions` vide.
    PLATEFORME = "platform-admin"

    def _plateforme(self, ctx: Contexte) -> dict | None:
        # PAS `GET /users` : platform-admin vit dans le realm `admin` sans ligne d'utilisateur du
        # locataire (mesuré en CI : absent de la liste, mais owner du projet qu'il crée). `GET /me`
        # avec SON jeton rend l'identifiant que le RBAC évalue.
        moi = ctx.api_user.get("/me", "user")
        return moi if isinstance(moi, dict) and moi.get("id") else None

    def _verifier_essai(self, ctx: Contexte) -> Etat:
        admin = self._plateforme(ctx)
        if not admin:
            return Etat.absent(f"{self.PLATEFORME} : GET /me sans identifiant")
        if not permissions(ctx, "tenant", ctx.cfg.tenant, "user", admin["id"]):
            return Etat.absent(f"{self.PLATEFORME} sans droit sur le locataire {ctx.cfg.tenant}")
        return Etat.ok(f"mode essai : {self.PLATEFORME} joue claire, Tenant Administrator sur {ctx.cfg.tenant}")

    def verifier(self, ctx: Contexte) -> Etat:
        if ctx.cfg.mode_essai:
            return self._verifier_essai(ctx)
        existants = self._utilisateurs(ctx)
        manquants = [nom for nom, *_ in self.ATTENDUS if nom not in existants]
        if manquants:
            return Etat.absent(f"utilisateur(s) absent(s) : {manquants}")
        for nom, *_ in self.ATTENDUS:
            ctx.ids[f"user:{nom}"] = existants[nom]["id"]
        manque_roles = [
            f"{u}@{typ}"
            for u, _role, typ, rid in self._roles_voulus(ctx)
            if not permissions(ctx, typ, rid, "user", existants[u]["id"])
        ]
        if manque_roles:
            return Etat.absent(f"affectation(s) absente(s) : {manque_roles}")
        if not _permission_couverte(
            permissions(ctx, "tenant", ctx.cfg.tenant, "user", existants[NOM_UTILISATEUR]["id"]), self.WORKFLOW_CREATE
        ):
            return Etat.absent(f"{NOM_UTILISATEUR} sans {self.WORKFLOW_CREATE} sur le locataire")
        return Etat.ok(
            f"{', '.join(n for n, *_ in self.ATTENDUS)} + {len(self._roles_voulus(ctx))} affectations"
        )

    def appliquer(self, ctx: Contexte) -> Etat:
        if ctx.cfg.mode_essai:
            admin = self._plateforme(ctx)
            if not admin:
                return Etat.absent(f"{self.PLATEFORME} : GET /me sans identifiant")
            pose = affecter(ctx, ROLE_TENANT_ADMIN, "user", admin["id"], "tenant", ctx.cfg.tenant)
            etat = self._verifier_essai(ctx)
            return Etat.ok(f"{etat.detail} ({'posé' if pose else 'déjà là'})") if etat.statut == "ok" else etat
        if not ctx.cfg.demo_password:
            raise EchecEtape(
                "GRAAL_DEMO_PASSWORD absent de l'environnement (mot de passe de claire et d'admin-demo)"
            )
        existants = self._utilisateurs(ctx)
        crees = []
        for nom, prenom, famille, description in self.ATTENDUS:
            if nom in existants:
                ctx.ids[f"user:{nom}"] = existants[nom]["id"]
                continue
            cree = ctx.api_seed.post(
                "/users",
                "user",
                {
                    "username": nom,
                    "firstname": prenom,
                    "lastname": famille,
                    "email": f"{nom}@{ctx.cfg.tenant}.test",
                    "description": description,
                    "password": ctx.cfg.demo_password,
                },
            )
            ctx.ids[f"user:{nom}"] = cree["id"]
            # `GET /users` rend `description: null` (mesuré 2026-09-25 : le backend ne la persiste pas),
            # donc la MARQUE ne suffit pas pour un utilisateur : on note son id dans le cache local.
            noter(ctx, "users", cree)
            crees.append(nom)
        posees = 0
        for u, role, typ, rid in self._roles_voulus(ctx):
            posees += affecter(ctx, role, "user", ctx.ids[f"user:{u}"], typ, rid)
        # Workflow Owner sur le LOCATAIRE : c'est là que createWorkflow vérifie /workflow/create, et
        # Tenant Privileged porte /job/* mais AUCUNE permission /workflow/* (catalogue du 2026-10-01).
        # `affecter` ne pose rien quand claire a déjà UNE permission sur la ressource — ce qui est le
        # cas (Tenant Privileged) : on vise donc la permission précise.
        posees += affecter_si_permission_manquante(
            ctx, ROLE_WORKFLOW_OWNER, "user", ctx.ids[f"user:{NOM_UTILISATEUR}"],
            "tenant", ctx.cfg.tenant, self.WORKFLOW_CREATE,
        )
        return Etat.ok(f"créés : {crees or 'aucun (déjà là)'} ; {posees} affectation(s) posée(s)")

    def supprimer(self, ctx: Contexte) -> Etat:
        if ctx.cfg.mode_essai:
            return Etat.saute("mode essai")
        existants = self._utilisateurs(ctx)
        supprimes = []
        epargnes = []
        for nom, *_ in self.ATTENDUS:
            if nom not in existants:
                continue
            uid = existants[nom]["id"]
            if not est_a_nous(ctx, "users", existants[nom]):
                # Un homonyme créé par quelqu'un d'autre (chantier 11, console, main) n'est pas à nous.
                epargnes.append(nom)
                continue
            for _, _role, typ, rid in self._roles_voulus(ctx):
                desaffecter(ctx, uid, typ, rid)
            ctx.api_seed.delete(f"/users/{uid}")
            oublier(ctx, "users", existants[nom])
            supprimes.append(nom)
        note = f" ; épargné(s) car sans la marque « {MARQUE} » : {epargnes}" if epargnes else ""
        if not supprimes:
            return Etat.absent(f"déjà absents{note}")
        return Etat.ok(f"supprimés : {supprimes}{note}")


# ── 4. projet ─────────────────────────────────────────────────────────────────────────────────────
class EtapeProjet(Etape):
    nom = "projet previsions (créé par claire)"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver("/projects", "project", name=NOM_PROJET)

    def verifier(self, ctx: Contexte) -> Etat:
        projet = self._trouver(ctx)
        if not projet:
            return Etat.absent("projet previsions absent de GET /projects")
        ctx.ids["projet"] = projet["id"]
        return Etat.ok(f"{projet['id']} (owner {projet.get('owner', '?')})")

    def appliquer(self, ctx: Contexte) -> Etat:
        etat = self.verifier(ctx)
        if etat.statut == "ok":
            return etat
        projet = ctx.api_user.post(
            "/projects",
            "project",
            {
                "name": NOM_PROJET,
                "description": (
                    f"Prévision de la consommation régionale à partir de la température (démo) — {MARQUE}"
                ),
                "labels": LABELS,
            },
        )
        noter(ctx, "projects", projet)
        ctx.ids["projet"] = projet["id"]
        return Etat.ok(f"créé : {projet['id']} (owner {projet.get('owner', '?')})")

    def supprimer(self, ctx: Contexte) -> Etat:
        projet = self._trouver(ctx)
        if not projet:
            return Etat.absent("déjà absent")
        if not est_a_nous(ctx, "projects", projet):
            return epargne(f"projet {projet['id']}", "projet previsions")
        # `DELETE /projects/{id}` ne retire pas les affectations du projet (mesuré en base : 3 lignes
        # `role_assignment` orphelines après une suppression, dont le Project Owner posé par l'API).
        # On les retire d'abord — l'énumération répond dès que les principaux client/group sont partis.
        retirees = 0
        reponse = ctx.api_seed.requete(
            "GET",
            "/assignments",
            "roleprincipalassignment",
            params={"resource_type": "project", "resource_id": projet["id"]},
        )
        if reponse.status_code == 200:
            for a in reponse.json():
                retirees += supprimer_affectation(ctx, a["assignment"]["id"])
        code = ctx.api_user.delete(f"/projects/{projet['id']}")
        oublier(ctx, "projects", projet)
        return Etat.ok(
            f"{retirees} affectation(s) retirée(s) ; DELETE /projects/{projet['id']} → {code}"
        )


# ── 5. groupe data-team + rôle sur le projet ──────────────────────────────────────────────────────
class EtapeGroupe(Etape):
    nom = "groupe data-team + rôle Project Contributor"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver("/groups", "group", name=NOM_GROUPE)

    def verifier(self, ctx: Contexte) -> Etat:
        groupe = self._trouver(ctx)
        if not groupe:
            return Etat.absent("groupe data-team absent")
        ctx.ids["groupe"] = groupe["id"]
        if "projet" not in ctx.ids:
            return Etat.absent("projet inconnu : affectation invérifiable")
        droits = permissions(ctx, "project", ctx.ids["projet"], "group", groupe["id"])
        if not droits:
            return Etat.absent("groupe présent, aucune permission sur previsions")
        return Etat.ok(f"{groupe['id']}, permissions sur previsions : {droits}")

    def appliquer(self, ctx: Contexte) -> Etat:
        groupe = self._trouver(ctx)
        if not groupe:
            # Créer et supprimer un groupe exige /group/create et /group/delete (2026-10-03, dette 18 :
            # avant, aucun droit n'était vérifié). Seul Tenant Administrator les porte : admin-demo,
            # pas claire (Tenant Privileged, 403 mesuré sur la pile A).
            groupe = noter(
                ctx,
                "groups",
                ctx.api_admin_user.post(
                    "/groups",
                    "group",
                    {
                        "name": NOM_GROUPE,
                        "description": f"Équipe data de la régie (démo) — {MARQUE}",
                    },
                ),
            )
        ctx.ids["groupe"] = groupe["id"]
        posee = affecter(
            ctx, ROLE_PROJECT_CONTRIBUTOR, "group", groupe["id"], "project", ctx.ids["projet"]
        )
        return Etat.ok(
            f"{groupe['id']}, Project Contributor sur previsions ({'posé' if posee else 'déjà là'})"
        )

    def supprimer(self, ctx: Contexte) -> Etat:
        groupe = self._trouver(ctx)
        if not groupe:
            return Etat.absent("déjà absent")
        if not est_a_nous(ctx, "groups", groupe):
            return epargne(f"groupe {groupe['id']}", "groupe data-team")
        note = ""
        if "projet" in ctx.ids:
            n, note = desaffecter(ctx, groupe["id"], "project", ctx.ids["projet"])
            note = f" ; {n} affectation(s) supprimée(s) {note}".rstrip()
        code = ctx.api_admin_user.delete(f"/groups/{groupe['id']}")
        oublier(ctx, "groups", groupe)
        return Etat.ok(f"DELETE /groups/{groupe['id']} → {code}{note}")


# ── 6. application agent-mcp ──────────────────────────────────────────────────────────────────────
class EtapeApplication(Etape):
    nom = "application agent-mcp (secret → dev/.env), limitée à previsions + Audit Reader"
    PERMISSION_AUDIT = "/audit/read"

    CLES_ENV = (
        "GRAAL_MCP_CLIENT_ID",
        "GRAAL_MCP_CLIENT_SECRET",
        "GRAAL_MCP_REALM",
        "GRAAL_MCP_TENANT",
    )

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver("/applications", "application", name=NOM_APPLICATION)

    def _env_porte(self, ctx: Contexte, application: dict) -> bool:
        """dev/.env porte déjà l'identifiant ET un secret pour cette application (ou --sans-env)."""
        if ctx.options.sans_env:
            return True
        return env_get("GRAAL_MCP_CLIENT_ID", ctx.cfg.env_file) == application["id"] and bool(
            env_get("GRAAL_MCP_CLIENT_SECRET", ctx.cfg.env_file)
        )

    def _ecrire_env(self, ctx: Contexte, application: dict) -> bool:
        """Le secret n'est écrit QUE dans dev/.env (gitignoré). Rend True si quelque chose a changé.

        SEC-10 (2026-10-06) : l'API ne rend plus `remote_application_secret` qu'à la CRÉATION ; une
        application relue n'en porte pas. dev/.env qui la porte déjà reste tel quel."""
        if ctx.options.sans_env:
            return False
        secret = application.get("remote_application_secret") or ""
        if not secret:
            if self._env_porte(ctx, application):
                return False
            raise EchecEtape(
                "l'API n'a pas rendu remote_application_secret : rien à écrire dans dev/.env"
            )
        voulu = {
            "GRAAL_MCP_CLIENT_ID": application["id"],
            "GRAAL_MCP_CLIENT_SECRET": secret,
            "GRAAL_MCP_REALM": ctx.ids.get("realm", ""),
            "GRAAL_MCP_TENANT": ctx.cfg.tenant,
        }
        change = False
        for cle, valeur in voulu.items():
            if env_get(cle, ctx.cfg.env_file) != valeur:
                garde_env(ctx)
                env_set(cle, valeur, ctx.cfg.env_file)
                change = True
        return change

    def verifier(self, ctx: Contexte) -> Etat:
        application = self._trouver(ctx)
        if not application:
            return Etat.absent("application agent-mcp absente")
        ctx.ids["application"] = application["id"]
        if not ctx.options.sans_env and env_get("GRAAL_MCP_CLIENT_ID", ctx.cfg.env_file) != application["id"]:
            return Etat.absent("application présente mais dev/.env ne porte pas son identifiant")
        droits = (
            permissions(ctx, "project", ctx.ids["projet"], "client", application["id"])
            if "projet" in ctx.ids
            else []
        )
        if not droits:
            return Etat.absent("application présente, aucune permission sur previsions")
        # `list_audit_actions` (MCP) lit `GET /audit/actions`, gardé par `/audit/read` sur le locataire
        # (`AuditActionManager`) : sans Audit Reader, l'outil rend 403 alors que le site annonce
        # « audit humain et agent ». Posé ICI, de façon déclarative, jamais à la main dans la console.
        if not _permission_couverte(
            permissions(ctx, "tenant", ctx.cfg.tenant, "client", application["id"]),
            self.PERMISSION_AUDIT,
        ):
            return Etat.absent(f"application sans {self.PERMISSION_AUDIT} sur le locataire")
        return Etat.ok(
            f"{application['id']} (client Keycloak = cet id), secret dans dev/.env, permissions {droits}"
            f" + {self.PERMISSION_AUDIT}"
        )

    def appliquer(self, ctx: Contexte) -> Etat:
        application = self._trouver(ctx)
        cree = False
        # SEC-10 (2026-10-06) : le secret ne se relit plus. Une application à nous dont dev/.env ne porte pas
        # le secret est supprimée puis recréée (la création le rend, une fois) ; celle d'un autre est épargnée.
        if (
            application
            and not application.get("remote_application_secret")
            and not self._env_porte(ctx, application)
        ):
            if not est_a_nous(ctx, "applications", application):
                raise EchecEtape(
                    f"application {application['id']} sans secret relisible (SEC-10) et non créée par le "
                    "seed : la supprimer à la main pour que le seed la recrée"
                )
            self.supprimer(ctx)
            application = None
        if not application:
            application = ctx.api_user.post(
                "/applications",
                "application",
                {
                    "name": NOM_APPLICATION,
                    "description": (
                        f"Compte de service de l'agent MCP, limité au projet previsions — {MARQUE}"
                    ),
                },
            )
            cree = True
            noter(ctx, "applications", application)
        ctx.ids["application"] = application["id"]
        change = self._ecrire_env(ctx, application)
        # Contributor, pas Owner : « sans outil de suppression » (scénario §1). Principal `client`,
        # identifiant = le clientId Keycloak = l'id de l'application (AbstractRbacService, S3).
        affecter(
            ctx, ROLE_PROJECT_CONTRIBUTOR, "client", application["id"], "project", ctx.ids["projet"]
        )
        # Lecture seule, sur le locataire : c'est la portée où `/audit/read` est évalué.
        affecter_si_permission_manquante(
            ctx,
            ROLE_AUDIT_READER,
            "client",
            application["id"],
            "tenant",
            ctx.cfg.tenant,
            self.PERMISSION_AUDIT,
        )
        return Etat.ok(
            f"{'créée' if cree else 'déjà là'} : {application['id']} ; dev/.env "
            f"{'mis à jour' if change else 'inchangé'} ; Project Contributor sur previsions"
            f" ; Audit Reader sur {ctx.cfg.tenant}"
        )

    def supprimer(self, ctx: Contexte) -> Etat:
        application = self._trouver(ctx)
        if not ctx.options.sans_env and any(env_get(cle, ctx.cfg.env_file) for cle in self.CLES_ENV):
            garde_env(ctx)
        retirees = [] if ctx.options.sans_env else [cle for cle in self.CLES_ENV if env_unset(cle, ctx.cfg.env_file)]
        if not application:
            return Etat.absent(f"déjà absente ; clés retirées de dev/.env : {retirees}")
        if not est_a_nous(ctx, "applications", application):
            return epargne(f"application {application['id']}", "application agent-mcp")
        note = ""
        if "projet" in ctx.ids:
            n, note = desaffecter(ctx, application["id"], "project", ctx.ids["projet"])
            note = f" ; {n} affectation(s) supprimée(s) {note}".rstrip()
        n, note_t = desaffecter(ctx, application["id"], "tenant", ctx.cfg.tenant)
        note += f" ; {n} sur le locataire {note_t}".rstrip()
        code = ctx.api_user.delete(f"/applications/{application['id']}")
        oublier(ctx, "applications", application)
        return Etat.ok(
            f"DELETE /applications/{application['id']} → {code}{note} ; clés retirées de dev/.env : {retirees}"
        )


# ── 7. déclaration du bucket ──────────────────────────────────────────────────────────────────────
class EtapeBucket(Etape):
    """Déclarer un bucket au catalogue de graal.

    ⚠️ Par le jeton PLATEFORME, pas par celui de `claire`. Déclarer un bucket exige
    `/bucket/edit` **sur ce bucket** — un droit qui ne peut pas exister avant lui. Mesuré le
    2026-09-26 : `POST /buckets` en tant que claire rend
    `UNAUTHORIZED (400 jusqu’à la dette 13 du backend, 403 depuis le 2026-10-02) … /bucket/edit on bucket <nom>`, quels que soient ses rôles de projet.
    C'est un geste d'administration du locataire, pas un geste de contributeur ; le faire porter
    par un utilisateur de projet était une erreur de ce seed, pas un défaut de la plateforme.
    (Reste ouvert côté produit : faut-il un droit de CRÉATION au niveau du locataire ? C'est
    écrit dans docs/handoff/J3.md.)
    """

    nom = "bucket energie-demo déclaré (uri s3) + Bucket Reader pour agent-mcp"
    PERMISSION_LECTURE = "/bucket/read"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_admin_user.trouver("/buckets", "bucket", name=ctx.cfg.bucket)

    def _application(self, ctx: Contexte) -> dict | None:
        """Recherchée par NOM, indépendamment de `ctx.ids` : à `--reset` (ordre inverse des étapes)
        comme à `--etapes bucket` seul, l'étape « application » n'a pas forcément déjà tourné dans
        CETTE exécution alors que l'application, elle, existe bien côté API."""
        return ctx.api_user.trouver("/applications", "application", name=NOM_APPLICATION)

    @staticmethod
    def _principal_agent(application: dict) -> tuple[str, str] | None:
        """(type_principal, id) réellement vérifié par le RBAC pour un appel de cette application.

        R2.1 (revue du 2026-09-28) : `("client", application["id"])`. Une Application graal
        n'hérite PLUS des droits de son créateur : `TenantBasedReactiveAuthenticationManagerResolver`
        ignore la revendication `user` (que les clients Keycloak créés avant R2.1 portent encore)
        et classe le jeton en CLIENT, vérifié sous son `azp` = l'id de l'application. Avant R2.1,
        c'était `("user", application["user_id"])` — l'agent avait tout ce qu'avait claire."""
        return ("client", application["id"])

    def verifier(self, ctx: Contexte) -> Etat:
        bucket = self._trouver(ctx)
        if not bucket:
            # `POST /buckets` passe par le magasin de secrets du locataire (clés S3 du bucket) : sans
            # `vault-endpoint` dans ses métadonnées, l'API rend 501 tenant-secret-store (journal :
            # « vault-endpoint / vault-token absents des metadonnees »). C'est le chantier 11, pas un manque.
            locataire = ctx.api_admin.get(f"/tenants/{ctx.cfg.tenant}", "tenant")
            if not (locataire.get("metadata") or {}).get("vault-endpoint"):
                return Etat.bloque(
                    "11", f"bucket {ctx.cfg.bucket} non déclaré ; locataire sans magasin de secrets"
                )
            return Etat.absent(f"bucket {ctx.cfg.bucket} absent de GET /buckets")
        ctx.ids["bucket"] = bucket["id"]
        detail = f"{bucket['id']} → {bucket.get('uri', {}).get('path', '?')}"
        # Dette 22 (backend/CLAUDE.md) : `/bucket/read` est évalué AVANT l'existence de la ressource,
        # donc `list_bucket_files` du MCP rend UNAUTHORIZED (400 jusqu’à la dette 13 du backend, 403 depuis le 2026-10-02) tant que l'application `agent-mcp`
        # (principal `client`, R2.1) n'a pas le rôle `Bucket Reader` sur CE bucket précis.
        application = self._application(ctx)
        if not application:
            return Etat.absent(
                f"{detail} ; application agent-mcp absente : Bucket Reader invérifiable"
            )
        principal = self._principal_agent(application)
        droits = permissions(ctx, "bucket", bucket["id"], *principal)
        # `_permission_couverte`, PAS « la liste est non vide » : une liste non vide qui ne couvre
        # pas `/bucket/read` EST absente.
        if not _permission_couverte(droits, self.PERMISSION_LECTURE):
            return Etat.absent(
                f"{detail} ; agent-mcp ({principal[0]} {principal[1]}) sans {self.PERMISSION_LECTURE} "
                f"sur ce bucket (droits actuels : {droits})"
            )
        endpoint_actuel = (bucket.get("uri") or {}).get("endpoint")
        if endpoint_actuel != ctx.cfg.s3_endpoint_interne:
            # Voir `appliquer` : un bucket créé avant le correctif `host.k3d.internal`
            # (`dev/CLAUDE.md`, piège « jamais seaweedfs ») garde `endpoint: http://seaweedfs:8333`
            # en base — `GET /buckets/{id}/data` sort alors en 400 anonyme (UnknownHostException),
            # RBAC ou pas.
            return Etat.absent(
                f"{detail} ; agent-mcp : {droits} sur ce bucket ; MAIS endpoint périmé "
                f"({endpoint_actuel!r} ≠ {ctx.cfg.s3_endpoint_interne!r})"
            )
        return Etat.ok(f"{detail} ; agent-mcp : {droits} sur ce bucket")

    def appliquer(self, ctx: Contexte) -> Etat:
        bucket = self._trouver(ctx)
        cree = False
        if not bucket:
            bucket = ctx.api_admin_user.post(
                "/buckets",
                "bucket",
                {
                    "name": ctx.cfg.bucket,
                    "description": (
                        f"Données ODRÉ de la démo (raw/ pré-agrégé, curated/ rempli par le pipeline) — {MARQUE}"
                    ),
                    "labels": LABELS,
                    "uri": {
                        "type": "s3",
                        "path": f"s3://{ctx.cfg.bucket}",
                        "endpoint": ctx.cfg.s3_endpoint_interne,
                        "region": "us-east-1",
                        "access_key": ctx.cfg.s3_access_key,
                        "secret_key": ctx.cfg.s3_secret_key,
                    },
                },
            )
            cree = True
            noter(ctx, "buckets", bucket)
        ctx.ids["bucket"] = bucket["id"]
        # Auto-réparation : un bucket créé AVANT le correctif « host.k3d.internal, jamais seaweedfs »
        # (`dev/CLAUDE.md`, piège du même nom) garde en base un `endpoint` que graal-api, lui, ne
        # résout plus (mesuré le 2026-09-28 sur ce bucket même : `http://seaweedfs:8333` au lieu de
        # `http://host.k3d.internal:8333`). Conséquence : `GET /buckets/{id}/data` sort en 400
        # anonyme (`UnknownHostException: <bucket>.<host>` — le SDK S3 préfixe le nom du bucket au
        # nom d'hôte, virtual-hosted-style), pour QUICONQUE lit ce bucket, RBAC ou pas.
        note_endpoint = ""
        endpoint_actuel = (bucket.get("uri") or {}).get("endpoint")
        if not cree and endpoint_actuel != ctx.cfg.s3_endpoint_interne:
            bucket = ctx.api_admin_user.patch(
                f"/buckets/{bucket['id']}",
                "bucket",
                [{"op": "replace", "path": "/uri/endpoint", "value": ctx.cfg.s3_endpoint_interne}],
            )
            note_endpoint = (
                f" ; endpoint réparé ({endpoint_actuel!r} → {ctx.cfg.s3_endpoint_interne!r})"
            )
        # Mesure : la console parcourt un bucket par GET /buckets/{id}/data?path= — on dit si ça répond.
        code, corps = ctx.api_admin_user.statut(
            "GET", f"/buckets/{bucket['id']}/data?path=raw/", "file"
        )
        n = len(corps) if isinstance(corps, list) else "?"
        note_role = " ; application agent-mcp absente : Bucket Reader non posé"
        application = self._application(ctx)
        principal = self._principal_agent(application) if application else None
        if principal:
            # Sans ce rôle sur l'APPLICATION elle-même (R2.1 : elle n'hérite plus de claire, voir
            # `_principal_agent`), `GET /buckets/{id}/data` rend 400 `/bucket/read on bucket <id>`
            # UNAUTHORIZED pour l'agent MCP. `affecter_si_permission_manquante` : ne pose Bucket
            # Reader que si `/bucket/read` n'est pas déjà couvert.
            posee = affecter_si_permission_manquante(
                ctx, ROLE_BUCKET_READER, *principal, "bucket", bucket["id"], self.PERMISSION_LECTURE
            )
            note_role = (
                f" ; Bucket Reader pour agent-mcp ({principal[0]} {principal[1]}) "
                f"{'posé' if posee else 'déjà là'} sur ce bucket"
            )
        return Etat.ok(
            f"{'créé' if cree else 'déjà là'} : {bucket['id']}{note_endpoint} ; "
            f"GET …/data?path=raw/ → {code} ({n} entrées)"
            f"{note_role}"
        )

    def supprimer(self, ctx: Contexte) -> Etat:
        bucket = self._trouver(ctx)
        if not bucket:
            return Etat.absent("déjà absent")
        if not est_a_nous(ctx, "buckets", bucket):
            return epargne(f"bucket {bucket['id']}", "bucket déclaré")
        note = ""
        application = self._application(ctx)
        principal = self._principal_agent(application) if application else None
        if principal:
            n, note_desaffect = desaffecter(ctx, principal[1], "bucket", bucket["id"])
            note = f" ; {n} affectation(s) agent-mcp retirée(s) {note_desaffect}".rstrip()
        code = ctx.api_admin_user.delete(f"/buckets/{bucket['id']}")
        oublier(ctx, "buckets", bucket)
        return Etat.ok(f"DELETE /buckets/{bucket['id']} → {code}{note}")


# ── 8. catalogue ──────────────────────────────────────────────────────────────────────────────────
class EtapeCatalogue(Etape):
    nom = "catalogue : couche raw, base energie_demo, tables, champs ; Catalog Reader pour agent-mcp"
    PERMISSION_CATALOGUE = "/catalog/read"

    def _lecteur_agent(self, ctx: Contexte) -> tuple[tuple[str, str] | None, bool]:
        """(principal de l'agent, a-t-il `/catalog/read` sur le locataire ?)."""
        principal = principal_agent(ctx)
        if not principal:
            return None, False
        droits = permissions(ctx, "tenant", ctx.cfg.tenant, *principal)
        return principal, _permission_couverte(droits, self.PERMISSION_CATALOGUE)

    TABLES = {
        "eco2mix": ("éCO2mix régional, moyenne quotidienne", "raw/eco2mix/", d.SCHEMA_ECO2MIX_JOUR),
        "temperature": (
            "Température quotidienne régionale",
            "raw/temperature/",
            d.SCHEMA_TEMPERATURE,
        ),
    }

    @staticmethod
    def _base(ctx: Contexte) -> str:
        return f"/layers/{NOM_COUCHE}/databases/{NOM_BASE}"

    def _description(self, ctx: Contexte, table: str, titre: str) -> str:
        couverture = ctx.ids.get("couverture", {}).get(table)
        mesure = (
            f"couverture MESURÉE {couverture[0]} → {couverture[1]}"
            if couverture
            else "couverture : non mesurée"
        )
        # Piège 6 : on cite la couverture constatée, jamais la description du portail.
        return f"{titre} — source ODRÉ (Licence Ouverte v2.0), 4 régions ; {mesure}"

    def verifier(self, ctx: Contexte) -> Etat:
        api = ctx.api_user
        code, _ = api.statut("GET", f"/layers/{NOM_COUCHE}", "layer")
        if code != 200:
            return Etat.absent(f"GET /layers/{NOM_COUCHE} → {code}")
        code, _ = api.statut("GET", self._base(ctx), "database")
        if code != 200:
            return Etat.absent(f"GET {self._base(ctx)} → {code}")
        manque = []
        champs = 0
        for table, (_, _, schema) in self.TABLES.items():
            code, _ = api.statut("GET", f"{self._base(ctx)}/tables/{table}", "table")
            if code != 200:
                manque.append(table)
                continue
            presents = {
                f["technical_name"]
                for f in api.liste(f"{self._base(ctx)}/tables/{table}/fields", "field")
            }
            attendus = {nom for nom, *_ in schema}
            if attendus - presents:
                manque.append(f"{table}:{sorted(attendus - presents)}")
            champs += len(presents & attendus)
        if manque:
            return Etat.absent(f"tables/champs manquants : {manque}")
        principal, lit = self._lecteur_agent(ctx)
        if principal and not lit:
            return Etat.absent(
                f"agent-mcp ({principal[1]}) sans {self.PERMISSION_CATALOGUE} : list_catalog rendrait un catalogue vide"
            )
        note = " ; agent-mcp lit le catalogue" if principal else " ; application agent-mcp absente"
        return Etat.ok(f"raw/{NOM_BASE} : {len(self.TABLES)} tables, {champs} champs{note}")

    def appliquer(self, ctx: Contexte) -> Etat:
        api = ctx.api_user
        crees: list[str] = []
        code, _ = api.statut("GET", f"/layers/{NOM_COUCHE}", "layer")
        if code != 200:
            api.post(
                "/layers",
                "layer",
                {
                    "technical_name": NOM_COUCHE,
                    "name": "Raw",
                    "description": "Données brutes déposées par les producteurs",
                },
            )
            crees.append("couche raw")
        code, _ = api.statut("GET", self._base(ctx), "database")
        if code != 200:
            api.post(
                f"/layers/{NOM_COUCHE}/databases",
                "database",
                {
                    "technical_name": NOM_BASE,
                    "name": "energie-demo",
                    "description": "Jeux ODRÉ de la régie (démo)",
                },
            )
            crees.append(f"base {NOM_BASE}")
        for table, (titre, prefixe, schema) in self.TABLES.items():
            code, _ = api.statut("GET", f"{self._base(ctx)}/tables/{table}", "table")
            if code != 200:
                api.post(
                    f"{self._base(ctx)}/tables",
                    "table",
                    {
                        "technical_name": table,
                        "name": table,
                        "type": "file",
                        "format": "parquet",
                        "uri": f"s3://{ctx.cfg.bucket}/{prefixe}",
                        "description": self._description(ctx, table, titre),
                    },
                )
                crees.append(f"table {table}")
            presents = {
                f["technical_name"]
                for f in api.liste(f"{self._base(ctx)}/tables/{table}/fields", "field")
            }
            for nom, type_, nullable, description in schema:
                if nom in presents:
                    continue
                api.post(
                    f"{self._base(ctx)}/tables/{table}/fields",
                    "field",
                    {
                        "technical_name": nom,
                        "name": nom,
                        "type": type_,
                        "nullable": nullable,
                        "description": description,
                    },
                )
                crees.append(f"{table}.{nom}")
        # Lecture seule, sur le locataire de la démo : la portée où `/catalog/read` d'une couche est
        # évalué pour un principal sans rôle propre à la couche (dette 55).
        principal = principal_agent(ctx)
        note = " ; application agent-mcp absente : Catalog Reader non posé"
        if principal:
            posee = affecter_si_permission_manquante(
                ctx, ROLE_CATALOG_READER, *principal, "tenant", ctx.cfg.tenant, self.PERMISSION_CATALOGUE
            )
            note = f" ; Catalog Reader pour agent-mcp {'posé' if posee else 'déjà là'} sur {ctx.cfg.tenant}"
        return Etat.ok(
            f"{len(crees)} objet(s) créé(s)"
            + (f" : {crees[:4]}…" if len(crees) > 4 else f" : {crees}")
            + note
        )

    def supprimer(self, ctx: Contexte) -> Etat:
        api = ctx.api_user
        supprimes = []
        code, _ = api.statut("GET", self._base(ctx), "database")
        if code == 200:
            for table in self.TABLES:
                code_t, _ = api.statut("GET", f"{self._base(ctx)}/tables/{table}", "table")
                if code_t != 200:
                    continue
                for champ in api.liste(f"{self._base(ctx)}/tables/{table}/fields", "field"):
                    api.delete(f"{self._base(ctx)}/tables/{table}/fields/{champ['technical_name']}")
                api.delete(f"{self._base(ctx)}/tables/{table}")
                supprimes.append(table)
            api.delete(self._base(ctx))
            supprimes.append(NOM_BASE)
        code, _ = api.statut("GET", f"/layers/{NOM_COUCHE}", "layer")
        if code == 200 and not api.liste(f"/layers/{NOM_COUCHE}/databases", "database"):
            api.delete(f"/layers/{NOM_COUCHE}")
            supprimes.append(NOM_COUCHE)
        principal = principal_agent(ctx)
        if principal:
            # Ce rôle seulement : Audit Reader, sur le même locataire, appartient à l'étape application.
            n, note = desaffecter(ctx, principal[1], "tenant", ctx.cfg.tenant, role=ROLE_CATALOG_READER)
            if n:
                supprimes.append(f"Catalog Reader de agent-mcp ({n}) {note}".rstrip())
        return Etat.ok(f"supprimés : {supprimes}") if supprimes else Etat.absent("déjà absent")


# ── 9. DAG pré-construit à 80 % ───────────────────────────────────────────────────────────────────
# Types de colonne du moteur low-code (`SparkTypes` : int32, int64, str, bool, double — pas de date,
# ni de décimal). Une date Parquet se déclare `str` : la structure ne sert qu'au schéma propagé.
_TYPE_MOTEUR = {"string": "str", "date32[day]": "str", "double": "double", "int64": "int64"}


def structure_moteur(schema: list[tuple[str, str, bool, str]]) -> str:
    """`code_insee_region:str, …` — le paramètre `structure` d'une lecture S3 de l'éditeur.

    Sans lui, « Exporter » refuse le DAG de démo (« une lecture en amont n'a pas de structure »,
    mesuré sur dev le 2026-10-06) : la jointure et le filtre ont besoin du schéma de leurs sources."""
    return ", ".join(f"{nom}:{_TYPE_MOTEUR[type_]}" for nom, type_, _nullable, _doc in schema)


def flow_demo(bucket: str) -> dict:
    """Le graphe tel que la console le range (`metadata.flow`, `web/apps/console/src/features/editor`) :
    deux lectures S3, une jointure et un filtre. Il MANQUE l'agrégation et l'écriture Parquet vers
    `curated/` : c'est ce que l'acte 3 pose devant le public."""
    return {
        "nodes": [
            {
                "id": "readS3",
                "type": "readS3",
                "kind": "source",
                "label": "éCO2mix (raw)",
                "position": {"x": 40, "y": 40},
                "params": {
                    "path": f"s3://{bucket}/raw/eco2mix/",
                    "format": "parquet",
                    "structure": structure_moteur(d.SCHEMA_ECO2MIX_JOUR),
                },
            },
            {
                "id": "readS3-2",
                "type": "readS3",
                "kind": "source",
                "label": "Températures (raw)",
                "position": {"x": 40, "y": 240},
                "params": {
                    "path": f"s3://{bucket}/raw/temperature/",
                    "format": "parquet",
                    "structure": structure_moteur(d.SCHEMA_TEMPERATURE),
                },
            },
            {
                "id": "join",
                "type": "join",
                "kind": "transform",
                "label": "Jointure région × jour",
                "position": {"x": 360, "y": 140},
                "params": {"on": "code_insee_region, date", "how": "inner"},
            },
            {
                "id": "filter",
                "type": "filter",
                "kind": "transform",
                "label": "Jours complets",
                "position": {"x": 680, "y": 140},
                "params": {"condition": "nb_mesures >= 46 and tmoy is not null"},
            },
        ],
        "edges": [
            {"id": "e-eco-join", "source": "readS3", "target": "join"},
            {"id": "e-temp-join", "source": "readS3-2", "target": "join"},
            {"id": "e-join-filter", "source": "join", "target": "filter"},
        ],
    }


def _lecture_sans_structure(noeud: dict) -> bool:
    return noeud.get("type") == "readS3" and not noeud.get("params", {}).get("structure")


class EtapeGraphe(Etape):
    nom = "DAG previsions-conso-temperature (80 % : lectures, jointure, filtre)"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver("/graphs", "graph", {"size": 200}, name=NOM_GRAPHE)

    def verifier(self, ctx: Contexte) -> Etat:
        graphe = self._trouver(ctx)
        if not graphe:
            return Etat.absent("graphe absent de GET /graphs")
        ctx.ids["graphe"] = graphe["id"]
        liste = graphe.get("metadata", {}).get("flow", {}).get("nodes", [])
        if len(liste) != 4:
            return Etat.absent(f"{len(liste)} nœuds au lieu de 4")
        sans = [n["id"] for n in liste if _lecture_sans_structure(n)]
        if sans:
            return Etat.absent(f"lecture(s) sans `structure` : {sans} — l'export de l'acte 3 serait refusé")
        return Etat.ok(f"{graphe['id']}, {len(liste)} nœuds, lectures typées")

    def appliquer(self, ctx: Contexte) -> Etat:
        graphe = self._trouver(ctx)
        if graphe:
            ctx.ids["graphe"] = graphe["id"]
            noeuds = graphe.get("metadata", {}).get("flow", {}).get("nodes", [])
            if len(noeuds) == 4 and any(_lecture_sans_structure(n) for n in noeuds):
                # Graphe seedé avant la `structure` : on la pose, sans toucher au reste (JSON Patch).
                voulus = {n["id"]: n for n in flow_demo(ctx.cfg.bucket)["nodes"]}
                for n in noeuds:
                    if _lecture_sans_structure(n) and n["id"] in voulus:
                        n["params"]["structure"] = voulus[n["id"]]["params"]["structure"]
                ctx.api_user.patch(
                    f"/graphs/{graphe['id']}",
                    "graph",
                    [{"op": "replace", "path": "/metadata/flow/nodes", "value": noeuds}],
                )
                return Etat.ok(f"réparé : {graphe['id']} (`structure` posée sur les lectures)")
            return Etat.ok(f"déjà là : {graphe['id']}")
        graphe = ctx.api_user.post(
            "/graphs",
            "graph",
            {
                "name": NOM_GRAPHE,
                "description": (
                    "Consommation régionale × température — jointure et filtre posés, "
                    f"agrégation et écriture à faire — {MARQUE}"
                ),
                "type": "lowcode",
                "version": "0.1",
                "labels": LABELS,
                "metadata": {
                    "flow": flow_demo(ctx.cfg.bucket),
                    "compatible_framework": {"pyspark": True, "pandas": True},
                },
            },
        )
        noter(ctx, "graphs", graphe)
        ctx.ids["graphe"] = graphe["id"]
        return Etat.ok(f"créé : {graphe['id']} (4 nœuds, 3 arêtes)")

    def supprimer(self, ctx: Contexte) -> Etat:
        graphe = self._trouver(ctx)
        if not graphe:
            return Etat.absent("déjà absent")
        if not est_a_nous(ctx, "graphs", graphe):
            return epargne(f"graphe {graphe['id']}", "DAG de démo")
        code = ctx.api_user.delete(f"/graphs/{graphe['id']}")
        oublier(ctx, "graphs", graphe)
        return Etat.ok(f"DELETE /graphs/{graphe['id']} → {code}")


# ── 10. job python ────────────────────────────────────────────────────────────────────────────────
class EtapeJob(Etape):
    nom = (
        "job job_conso_temp (python, code = jobs/job_conso_temp.py, identifiants S3 par le coffre)"
    )
    # Lue par le serveur MCP (`web/apps/mcp/src/config.ts`) : l'identité de `create_job`.
    CLE_ENV_IDENTITE = "GRAAL_MCP_IDENTITY_ID"

    # Dette 28 (backend/CLAUDE.md) : ces deux clés ne doivent plus atterrir dans `options.env`
    # (donc dans une ConfigMap de `graal-run`), mais dans `job.secrets` — le coffre du locataire
    # (ADR 0015, scellé AES-256-GCM en base). Le job les lit dans le fichier que dépose
    # l'init-container `pull-secrets-and-files` (voir `dev/seed/jobs/job_conso_temp.py`).
    NOMS_SECRETS = ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")
    PERMISSION_LECTURE_SECRET = "/secret/read"
    PERMISSION_LECTURE_JOB = "/job/read"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver(
            f"/projects/{ctx.ids['projet']}/jobs", "job", {"size": 200}, name=NOM_JOB
        )

    @staticmethod
    def _identite(ctx: Contexte, creer: bool) -> dict | None:
        """L'identité (client Keycloak du realm) sous laquelle le job tourne : `job.identity_id`.

        Mesuré le 2026-09-25 : sans `identity_id`, `POST /projects/{id}/jobs` rend 500
        (`Value for parameter identity_id must not be null` — l'adaptateur R2DBC ne fait pas de bindNull) ;
        avec une identité créée par `POST /identities`, 201. Le scheduler la résout à chaque run."""
        identite = ctx.api_user.trouver("/identities", "identity", name=NOM_IDENTITE)
        if identite or not creer:
            return identite
        return ctx.api_user.post(
            "/identities",
            "identity",
            {
                "name": NOM_IDENTITE,
                "description": f"Identité d'exécution du job de la démo — {MARQUE}",
            },
        )

    @staticmethod
    def _valeur_secret(ctx: Contexte, nom: str) -> str:
        return {
            "AWS_ACCESS_KEY_ID": ctx.cfg.s3_access_key,
            "AWS_SECRET_ACCESS_KEY": ctx.cfg.s3_secret_key,
        }[nom]

    @classmethod
    def _secret(cls, ctx: Contexte, nom: str, creer: bool) -> dict | None:
        """Le secret plateforme (`POST /secrets`) qui porte UNE clé S3. Le coffre du contexte
        `graal` est ouvert depuis le 2026-09-26 (`SecretManager` : « Ce qui a change » — plus de
        501 `tenant-secret-store`), il n'y avait qu'à s'en servir."""
        secret = ctx.api_user.trouver("/secrets", "secret", name=nom)
        if secret or not creer:
            return secret
        return ctx.api_user.post(
            "/secrets",
            "secret",
            {
                "name": nom,
                "data": cls._valeur_secret(ctx, nom),
                "description": (
                    f"Identifiant S3 du job de démo, lu par pull-secrets-and-files — {MARQUE}"
                ),
                "labels": LABELS,
            },
        )

    @classmethod
    def _secrets_et_droits(
        cls, ctx: Contexte, identite: dict | None, creer: bool
    ) -> tuple[list[dict], list[str]]:
        """Les secrets (créés si `creer`), et `Secret Reader` posé pour l'IDENTITÉ du job sur
        chacun — PAS son propriétaire.

        ⚠️ Ce n'est PAS le même principal qu'une Application (`EtapeBucket._principal_agent`) :
        le client Keycloak d'une Identité ne porte QUE le mappeur `tenant`
        (`KeycloakRemoteIdentityRegistryAdapter.mapToClientRepresentation`, pas de mappeur `user`).
        Son jeton reste donc `AuthenticationType.CLIENT` (`TenantBasedReactiveAuthenticationManagerResolver`),
        et le RBAC vérifie SON PROPRE id (`principal_type=client, principal_id=identite['id']`) —
        c'est elle qui appelle `GET /jobs/{id}/runs/{id}/files/unseal.properties` au démarrage du
        pod (`pull-secrets-and-files.yaml.ftl`), pas claire. `affecter_si_permission_manquante`,
        pas `affecter` : une identité neuve n'a normalement AUCUNE permission ailleurs, mais rien
        n'empêche qu'une permission non liée traîne déjà sur cette ressource précise."""
        notes = []
        secrets = []
        for nom in cls.NOMS_SECRETS:
            secret = cls._secret(ctx, nom, creer)
            if not secret:
                notes.append(f"secret {nom} absent")
                continue
            if creer:
                noter(ctx, "secrets", secret)
            secrets.append(secret)
            if identite:
                posee = affecter_si_permission_manquante(
                    ctx,
                    ROLE_SECRET_READER,
                    "client",
                    identite["id"],
                    "secret",
                    secret["id"],
                    cls.PERMISSION_LECTURE_SECRET,
                )
                notes.append(
                    f"Secret Reader ({nom}) {'posé' if posee else 'déjà là'} pour l'identité"
                )
        return secrets, notes

    def verifier(self, ctx: Contexte) -> Etat:
        if "projet" not in ctx.ids:
            return Etat.absent("projet absent")
        job = self._trouver(ctx)
        if not job:
            return Etat.absent("job absent de GET /projects/{id}/jobs")
        ctx.ids["job"] = job["id"]
        libs = len(job.get("libraries") or [])
        identite = self._identite(ctx, creer=False)
        secrets, _ = self._secrets_et_droits(ctx, identite, creer=False)
        if len(secrets) < len(self.NOMS_SECRETS):
            manquants = set(self.NOMS_SECRETS) - {s["name"] for s in secrets}
            return Etat.absent(
                f"{job['id']} : secret(s) absent(s) (dette 28) : {sorted(manquants)}"
            )
        ids_attendus = {s["id"] for s in secrets}
        ids_job = set(job.get("secrets") or [])
        if not ids_attendus <= ids_job:
            return Etat.absent(
                f"{job['id']} : job.secrets ({sorted(ids_job)}) ne référence pas les "
                f"{len(ids_attendus)} secret(s) attendu(s) (dette 28)"
            )
        env_identite = "" if ctx.options.sans_env else env_get(self.CLE_ENV_IDENTITE, ctx.cfg.env_file)
        if identite and not ctx.options.sans_env and env_identite != identite["id"]:
            return Etat.absent(
                f"{job['id']} : dev/.env ne porte pas {self.CLE_ENV_IDENTITE}={identite['id']} "
                "(create_job du MCP en dépend)"
            )
        env = (job.get("options") or {}).get("env") or {}
        fuites = [c for c in self.NOMS_SECRETS if c in env]
        if fuites:
            return Etat.absent(
                f"{job['id']} : {fuites} encore dans options.env (dette 28 pas fermée)"
            )
        if identite:
            sans_droit = [
                s["name"]
                for s in secrets
                if not _permission_couverte(
                    permissions(ctx, "secret", s["id"], "client", identite["id"]),
                    self.PERMISSION_LECTURE_SECRET,
                )
            ]
            if sans_droit:
                return Etat.absent(f"{job['id']} : identité sans Secret Reader sur {sans_droit}")
            if not _permission_couverte(
                permissions(ctx, "job", job["id"], "client", identite["id"]), self.PERMISSION_LECTURE_JOB
            ):
                return Etat.absent(
                    f"{job['id']} : identité sans /job/read sur le job (unseal.properties rendrait 400)"
                )
        return Etat.ok(
            f"{job['id']} (options.type={job.get('options', {}).get('type')}, {libs} bibliothèque(s), "
            f"identifiants S3 par le coffre : {list(self.NOMS_SECRETS)})"
        )

    def appliquer(self, ctx: Contexte) -> Etat:
        job = self._trouver(ctx)
        notes = []
        identite = self._identite(ctx, creer=True)
        assert identite is not None
        ctx.ids["identite"] = identite["id"]
        # R2.1 (revue du 2026-09-29, point 7) : l'identité de `create_job` pour agent-mcp est
        # DONNÉE par la configuration du serveur MCP, pas découverte par `GET /identities`.
        # Moindre droit : aucun rôle de lecture d'identité n'est accordé à l'Application (un tel
        # rôle lui ouvrirait les identités du locataire, secrets scellés compris dans la vue
        # Internal) ; une seule valeur, dans dev/.env (gitignoré), qu'aucun RBAC ne pourra rendre vide.
        if not ctx.options.sans_env and env_get(self.CLE_ENV_IDENTITE, ctx.cfg.env_file) != identite["id"]:
            garde_env(ctx)
            env_set(self.CLE_ENV_IDENTITE, identite["id"], ctx.cfg.env_file)
            notes.append(f"{self.CLE_ENV_IDENTITE}={identite['id']} écrit dans dev/.env")
        # Revue de sécurité du 2026-10-02 : poser une identité sur un job exige `/identity/use` sur
        # elle. L'agent reçoit ce droit sur CETTE identité seulement — celle que sa configuration lui
        # donne —, jamais sur les autres identités du locataire.
        # Une Application n'est listée que pour son propriétaire (claire) : le seed lancé sous un
        # autre utilisateur (admin-demo) ne la voyait pas et ne posait rien (mesuré sur dev le
        # 2026-10-02). À défaut, l'id configuré de l'agent (GRAAL_MCP_CLIENT_ID, écrit par l'étape 6).
        application = EtapeBucket()._application(ctx)
        if not application and _env_agent(ctx, "GRAAL_MCP_CLIENT_ID"):
            application = {"id": _env_agent(ctx, "GRAAL_MCP_CLIENT_ID")}
        if application:
            principal = EtapeBucket._principal_agent(application)
            posee = affecter_si_permission_manquante(
                ctx, ROLE_IDENTITY_USER, *principal, "identity", identite["id"], "/identity/use"
            )
            notes.append(f"Identity User pour agent-mcp {'posé' if posee else 'déjà là'} sur l'identité du job")
        secrets, notes_secrets = self._secrets_et_droits(ctx, identite, creer=True)
        notes.extend(notes_secrets)
        if len(secrets) < len(self.NOMS_SECRETS):
            return Etat.echec("secret(s) S3 non créé(s) (dette 28) : " + " ; ".join(notes))
        ids_secrets = [s["id"] for s in secrets]
        if not job:
            code_source = (SEED_DIR / "jobs" / FICHIER_JOB).read_bytes()
            bibliotheques: list[dict] = []
            # Le code arrive par une bibliothèque `file` (POST /libraries → clé S3, copiée dans /workspace
            # par le scheduler). Mesuré, pas supposé : si l'envoi échoue, le job est créé sans, et on le dit.
            code_http, corps = _post_fichier_mesure(
                ctx.api_user, "/libraries", "blobmetadata", FICHIER_JOB, code_source
            )
            if (
                code_http in (200, 201)
                and isinstance(corps, list)
                and corps
                and corps[0].get("key")
            ):
                bibliotheques = [{"type": "file", "key": corps[0]["key"]}]
                ctx.ids["bibliotheque"] = corps[0]["key"]
                notes.append(
                    f"POST /libraries → {code_http} (clé {corps[0]['key']}, md5 {md5_hex(code_source)[:8]})"
                )
            elif code_http == 400 and "TENANT_CONFIGURATION" in str(corps):
                # Métadonnées `libraries-blob-storage-*` absentes du locataire : c'est le provisionnement
                # du locataire (chantier 11) qui les pose. Le job est créé sans son code, et on le dit.
                notes.append(
                    "POST /libraries → 400 TENANT_CONFIGURATION_ERROR : job créé SANS bibliothèque [bloqué par 11]"
                )
            else:
                notes.append(
                    f"POST /libraries → {code_http} {str(corps)[:120]} : job créé SANS bibliothèque"
                )
            job = ctx.api_user.post(
                f"/projects/{ctx.ids['projet']}/jobs",
                "job",
                {
                    "name": NOM_JOB,
                    "description": (
                        f"Lit raw/, joint, agrège, écrit curated/ en Parquet — {MARQUE}"
                    ),
                    "identity_id": identite["id"],
                    "labels": LABELS,
                    "timeout_seconds": 900,
                    "max_retries": 0,
                    "libraries": bibliotheques,
                    "secrets": ids_secrets,
                    "options": {
                        "type": "python",
                        "file": FICHIER_JOB,
                        "instance_type": "Standard_Development_D1_v1",
                        # Dette 28 FERMÉE : les identifiants S3 ne sont PLUS dans l'environnement du
                        # job (donc plus dans une ConfigMap de `graal-run`, lisible par quiconque a
                        # accès au namespace). Ils arrivent par `job.secrets` ci-dessus, portés en
                        # base sous forme scellée (ADR 0015) ; l'init-container
                        # `pull-secrets-and-files` rappelle l'API avec l'IDENTITÉ du job et dépose
                        # `/workspace/secrets/unseal.properties` (name=data, une ligne par secret),
                        # que le code du job lit désormais en repli (voir `jobs/job_conso_temp.py`).
                        "env": {
                            "GRAAL_BUCKET": ctx.cfg.bucket,
                            "GRAAL_S3_ENDPOINT": ctx.cfg.s3_endpoint_interne,
                        },
                    },
                },
            )
            noter(ctx, "jobs", job)
            notes.insert(
                0, f"créé : {job['id']} (secrets par le coffre : {list(self.NOMS_SECRETS)})"
            )
        else:
            notes.append(f"déjà là : {job['id']}")
            # Auto-réparation dette 28 : un job créé AVANT ce correctif portait les deux clés en
            # clair dans `options.env`. On les migre vers `job.secrets` et on les retire de
            # `options.env`, en une seule fois — JSON Patch RFC 6902 (règle 5 de `web/CLAUDE.md`,
            # même contrat côté seed).
            patch: list[dict] = []
            ids_job = set(job.get("secrets") or [])
            if not set(ids_secrets) <= ids_job:
                patch.append(
                    {"op": "add", "path": "/secrets", "value": sorted(ids_job | set(ids_secrets))}
                )
            env = dict((job.get("options") or {}).get("env") or {})
            fuites = [c for c in self.NOMS_SECRETS if c in env]
            for cle in fuites:
                patch.append({"op": "remove", "path": f"/options/env/{cle}"})
            # Le CODE d'un job déjà là peut dater d'avant le repli de lecture du coffre
            # (`jobs/job_conso_temp.py`, dette 28). On compare d'abord le contenu ACTUELLEMENT
            # référencé (`GET /libraries/{key}` télécharge le blob tel quel) au fichier local, et on
            # ne renvoie (`POST /libraries`, une NOUVELLE clé à chaque appel) que s'il diffère —
            # sinon chaque `apply` laisserait un blob orphelin de plus dans le stockage objet.
            code_source = (SEED_DIR / "jobs" / FICHIER_JOB).read_bytes()
            cles_actuelles = [b.get("key") for b in (job.get("libraries") or []) if b.get("key")]
            code_identique = False
            if cles_actuelles:
                reponse_dl = ctx.api_user.requete("GET", f"/libraries/{cles_actuelles[0]}")
                code_identique = reponse_dl.status_code == 200 and reponse_dl.content == code_source
            if not code_identique:
                code_http, corps = _post_fichier_mesure(
                    ctx.api_user, "/libraries", "blobmetadata", FICHIER_JOB, code_source
                )
                if (
                    code_http in (200, 201)
                    and isinstance(corps, list)
                    and corps
                    and corps[0].get("key")
                ):
                    nouvelle_cle = corps[0]["key"]
                    patch.append(
                        {
                            "op": "add",
                            "path": "/libraries",
                            "value": [{"type": "file", "key": nouvelle_cle}],
                        }
                    )
                    notes.append(f"code rechargé (dette 28) → bibliothèque {nouvelle_cle}")
                else:
                    notes.append(
                        f"POST /libraries (réparation code) → {code_http} : code NON rechargé"
                    )
            if patch:
                job = ctx.api_user.patch(f"/jobs/{job['id']}", "job", patch)
                notes.append(
                    f"PATCH /jobs/{{id}} (dette 28) : secrets référencés, {fuites} retiré(s) de options.env"
                )
        ctx.ids["job"] = job["id"]
        # L'identité lit ses secrets PAR le job : `GET /jobs/{id}/runs/{id}/files/unseal.properties`
        # exige `/job/read` sur CE job avant même de regarder les secrets. Sans lui, mesuré le
        # 2026-09-28 : 400 `[UNAUTHORIZED] … /project/read on project …, /job/read on job …`, le
        # fichier n'est jamais déposé et le job sort en `AWS Error ACCESS_DENIED`.
        posee = affecter_si_permission_manquante(
            ctx, ROLE_JOB_READER, "client", identite["id"], "job", job["id"], self.PERMISSION_LECTURE_JOB
        )
        notes.append(f"Job Reader {'posé' if posee else 'déjà là'} pour l'identité")
        if ctx.options.mesurer_run:
            # ⚠️ `infrastructure_id` EST OBLIGATOIRE, et cette mesure ne le passait pas.
            #
            # Le commentaire d'origine disait « Need at least an infrastructure or a device […] tant
            # que le chantier 12 n'a pas fixé la forme de l'infrastructure ». Ce chantier est arrivé :
            # `createRunForJob` refuse desormais proprement, et la mesure rendait donc
            #   400 {'code': 'MISSING_PARAMETER', 'message': 'Parameter infrastructure_id is mandatory'}
            # (relevé le 2026-09-27) — un échec de la mesure de l'ACTE 4 de la démonstration, affiché
            # dans une ligne verte parce que la mesure est informative et que le DETAIL est tronqué à
            # 100 caractères. On passe donc l'infrastructure, et quand il n'y en a pas on le DIT au
            # lieu de tirer un POST dont on connaît déjà la réponse.
            #
            # `EtapeInfrastructure` passe APRÈS celle-ci : au premier jeu du seed il n'y a encore
            # aucune infrastructure, et c'est normal. À la relecture — le cas de la démo — elle est là.
            infra = ctx.api_user.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
            if not infra:
                notes.append(
                    "POST /jobs/{id}/runs non mesuré : aucune infrastructure « "
                    + NOM_INFRA
                    + " » (elle est créée par l'étape suivante — relancer --mesurer-run après)"
                )
                return Etat.ok(" ; ".join(notes))
            code_http, corps = ctx.api_user.statut(
                "POST",
                f"/jobs/{job['id']}/runs",
                "jobrun",
                {
                    "name": "mesure seed",
                    "description": "createRunForJob mesuré par dev/seed",
                    "infrastructure_id": infra["id"],
                },
            )
            notes.append(f"POST /jobs/{{id}}/runs → {code_http} {str(corps)[:100]}")
            if code_http in (200, 201) and isinstance(corps, dict) and corps.get("id"):
                code_del = ctx.api_user.requete(
                    "DELETE", f"/jobs/{job['id']}/runs/{corps['id']}"
                ).status_code
                notes.append(f"run {corps['id']} supprimé → {code_del}")
        return Etat.ok(" ; ".join(notes))

    def supprimer(self, ctx: Contexte) -> Etat:
        job = self._trouver(ctx) if "projet" in ctx.ids else None
        notes = []
        if job and not est_a_nous(ctx, "jobs", job):
            return epargne(f"job {job['id']}", "job job_conso_temp")
        if job:
            notes.append(f"DELETE /jobs/{job['id']} → {ctx.api_user.delete(f'/jobs/{job["id"]}')}")
        identite = self._identite(ctx, creer=False)
        for nom in self.NOMS_SECRETS:
            secret = ctx.api_user.trouver("/secrets", "secret", name=nom)
            if not secret:
                continue
            if not est_a_nous(ctx, "secrets", secret):
                notes.append(f"secret {nom} conservé (non créé par le seed)")
                continue
            if identite:
                desaffecter(ctx, identite["id"], "secret", secret["id"])
            code = ctx.api_user.delete(f"/secrets/{secret['id']}")
            oublier(ctx, "secrets", secret)
            notes.append(f"DELETE /secrets/{secret['id']} ({nom}) → {code}")
        if identite and not est_a_nous(ctx, "identities", identite):
            notes.append(f"identité {identite['id']} conservée (non créée par le seed)")
            identite = None
        if identite:
            notes.append(
                f"DELETE /identities/{identite['id']} → {ctx.api_user.delete(f'/identities/{identite["id"]}')}"
            )
            if not ctx.options.sans_env and env_get(self.CLE_ENV_IDENTITE, ctx.cfg.env_file):
                garde_env(ctx)
            if not ctx.options.sans_env and env_unset(self.CLE_ENV_IDENTITE, ctx.cfg.env_file):
                notes.append(f"{self.CLE_ENV_IDENTITE} retiré de dev/.env")
        return Etat.ok(" ; ".join(notes)) if notes else Etat.absent("déjà absent")


def _post_fichier_mesure(
    api: Api, chemin: str, type_: str, nom: str, contenu: bytes
) -> tuple[int, Any]:
    reponse = api.requete(
        "POST", chemin, type_, fichiers={"filename": (nom, contenu, "application/octet-stream")}
    )
    try:
        corps = reponse.json() if reponse.content else None
    except ValueError:
        corps = reponse.text
    return reponse.status_code, corps


# ── 10 bis. low-code S3 : le bucket désigné pour le projet, l'identité du job autorisée ─────────────────
class EtapeLowCodeS3(Etape):
    """Un run low-code ne reçoit les clés d'un bucket que si (a) le bucket porte le label
    `graal.systems/project` = le projet du job, et (b) l'IDENTITÉ du job a `/bucket/read`, plus
    `/bucket/edit` pour écrire (backend : `LowCodeS3Credentials`, revue de contrôle du 2026-09-30).
    Sans cette étape, un seed propre fait échouer tout run low-code S3 de la démo en
    400 `LOWCODE_S3_BUCKET`. Mesuré sur dev le 2026-09-30 : avec les deux, run 907d6f04 `complete`,
    lecture de `raw/eco2mix` et écriture Parquet.

    Le label se pose sous le compte admin de la démo : il exige `/project/edit` sur le projet visé.
    `Bucket Contributor` est vérifié permission par permission (`_permission_couverte`) : un rôle
    tenant-wide ferait croire l'identité déjà pourvue."""

    nom = "low-code S3 (label de projet du bucket, Bucket Contributor de l'identité du job)"
    PERMISSIONS = ("/bucket/read", "/bucket/edit")

    def _objets(self, ctx: Contexte) -> tuple[dict | None, dict | None]:
        bucket = ctx.api_admin_user.trouver("/buckets", "bucket", name=ctx.cfg.bucket)
        identite = ctx.api_user.trouver("/identities", "identity", name=NOM_IDENTITE)
        return bucket, identite

    def _manques(self, ctx: Contexte, bucket: dict, identite: dict) -> list[str]:
        manques = []
        if (bucket.get("labels") or {}).get(LABEL_PROJET) != ctx.ids.get("projet"):
            manques.append(f"label {LABEL_PROJET}")
        droits = permissions(ctx, "bucket", bucket["id"], "client", identite["id"])
        manques += [p for p in self.PERMISSIONS if not _permission_couverte(droits, p)]
        return manques

    def verifier(self, ctx: Contexte) -> Etat:
        bucket, identite = self._objets(ctx)
        if not bucket or not identite or not ctx.ids.get("projet"):
            return Etat.absent("bucket, identité du job ou projet absent")
        manques = self._manques(ctx, bucket, identite)
        if manques:
            return Etat.absent("manque : " + ", ".join(manques))
        return Etat.ok(f"bucket {bucket['id']} → projet {ctx.ids['projet']}, identité {identite['id']} lit et écrit")

    def appliquer(self, ctx: Contexte) -> Etat:
        bucket, identite = self._objets(ctx)
        if not bucket or not identite or not ctx.ids.get("projet"):
            return Etat.bloque("bucket / job", "bucket, identité du job ou projet absent")
        notes = []
        labels = bucket.get("labels") or {}
        if labels.get(LABEL_PROJET) != ctx.ids["projet"]:
            chemin = "/labels/" + LABEL_PROJET.replace("~", "~0").replace("/", "~1")
            operations = (
                [{"op": "add", "path": chemin, "value": ctx.ids["projet"]}]
                if bucket.get("labels") is not None
                else [{"op": "add", "path": "/labels", "value": {LABEL_PROJET: ctx.ids["projet"]}}]
            )
            ctx.api_admin_user.patch(f"/buckets/{bucket['id']}", "bucket", operations)
            notes.append(f"label {LABEL_PROJET} posé")
        posee = affecter_si_permission_manquante(
            ctx, ROLE_BUCKET_CONTRIBUTOR, "client", identite["id"], "bucket", bucket["id"], "/bucket/edit"
        )
        notes.append(f"Bucket Contributor {'posé' if posee else 'déjà là'}")
        return Etat.ok(" ; ".join(notes))

    def supprimer(self, ctx: Contexte) -> Etat:
        bucket, identite = self._objets(ctx)
        if not bucket:
            return Etat.absent("bucket déjà absent")
        notes = []
        label = (bucket.get("labels") or {}).get(LABEL_PROJET)
        if label and label == ctx.ids.get("projet"):
            chemin = "/labels/" + LABEL_PROJET.replace("~", "~0").replace("/", "~1")
            ctx.api_admin_user.patch(f"/buckets/{bucket['id']}", "bucket", [{"op": "remove", "path": chemin}])
            notes.append(f"label {LABEL_PROJET} retiré")
        if identite:
            n, note = desaffecter(ctx, identite["id"], "bucket", bucket["id"])
            notes.append(f"{n} affectation(s) de l'identité retirée(s){' — ' + note if note else ''}")
        return Etat.ok(" ; ".join(notes) or "rien à retirer")


# ── 11. expérience MLflow (sacrifiable) ───────────────────────────────────────────────────────────
class EtapeExperience(Etape):
    nom = "expérience previsions-conso + 2 runs (façade MLflow, si elle répond)"

    RUNS = (
        (
            "regression-lineaire",
            {"modele": "LinearRegression", "features": "tmoy"},
            {"rmse": 412.7, "r2": 0.81},
        ),
        (
            "gradient-boosting",
            {"modele": "GradientBoosting", "features": "tmoy,tmin,tmax"},
            {"rmse": 358.2, "r2": 0.86},
        ),
    )

    def _chemin(self, ctx: Contexte) -> str:
        return f"/projects/{ctx.ids['projet']}/experiments"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver(
            self._chemin(ctx), "experiment", {"size": 200}, name=NOM_EXPERIENCE
        )

    def verifier(self, ctx: Contexte) -> Etat:
        if "projet" not in ctx.ids:
            return Etat.absent("projet absent")
        code, corps = ctx.api_user.statut("GET", self._chemin(ctx), "experiment")
        if code == 501:
            return Etat.bloque("façade", f"GET …/experiments → 501 {str(corps)[:80]}")
        experience = self._trouver(ctx)
        if not experience:
            return Etat.absent("expérience absente")
        ctx.ids["experience"] = experience["id"]
        runs = ctx.api_user.liste(
            f"{self._chemin(ctx)}/{experience['id']}/runs", "experimentrun", {"size": 200}
        )
        return (
            Etat.ok(f"{experience['id']}, {len(runs)} run(s)")
            if len(runs) >= 2
            else Etat.absent(f"{len(runs)} run(s) sur 2")
        )

    def appliquer(self, ctx: Contexte) -> Etat:
        if "projet" not in ctx.ids:
            return Etat.echec("projet absent")
        try:
            experience = self._trouver(ctx)
        except FonctionCoupee as e:
            return Etat.bloque("façade", f"{e.message} — acte 6 sacrifié")
        notes = []
        if not experience:
            experience = ctx.api_user.post(
                self._chemin(ctx),
                "experiment",
                {
                    "name": NOM_EXPERIENCE,
                    "description": f"Consommation ~ température, deux modèles comparés — {MARQUE}",
                    "labels": LABELS,
                },
            )
            noter(ctx, "experiments", experience)
            notes.append(f"créée : {experience['id']}")
        ctx.ids["experience"] = experience["id"]
        base = f"{self._chemin(ctx)}/{experience['id']}/runs"
        existants = {
            r.get("name"): r for r in ctx.api_user.liste(base, "experimentrun", {"size": 200})
        }
        for nom, params, metriques in self.RUNS:
            if nom in existants:
                continue
            run = ctx.api_user.post(
                base,
                "experimentrun",
                {"name": nom, "description": f"Run seedé : {params['modele']}"},
            )
            codes = []
            # Pas de `POST …/params` : mesuré 500 le 2026-09-25 (la requête SQL des params exige `step` et
            # `timestamp`, que la route n'a pas — défaut backend). Les paramètres vont dans la description.
            for cle, valeur in metriques.items():
                codes.append(
                    ctx.api_user.requete(
                        "POST",
                        f"{base}/{run['id']}/metrics",
                        params={
                            "key": cle,
                            "value": valeur,
                            "step": 0,
                            "timestamp": int(time.time() * 1000),
                        },
                    ).status_code
                )
            notes.append(f"run {nom} : {run['id']} (metrics → {codes})")
        return Etat.ok(" ; ".join(notes) or f"déjà là : {experience['id']}, {len(existants)} runs")

    def supprimer(self, ctx: Contexte) -> Etat:
        if "projet" not in ctx.ids:
            return Etat.absent("projet absent")
        try:
            experience = self._trouver(ctx)
        except FonctionCoupee:
            return Etat.saute("façade coupée")
        if not experience:
            return Etat.absent("déjà absente")
        if not est_a_nous(ctx, "experiments", experience):
            return epargne(f"expérience {experience['id']}", "expérience previsions-conso")
        base = f"{self._chemin(ctx)}/{experience['id']}"
        for run in ctx.api_user.liste(f"{base}/runs", "experimentrun", {"size": 200}):
            ctx.api_user.requete("DELETE", f"{base}/runs/{run['id']}")
        code = ctx.api_user.delete(base)
        oublier(ctx, "experiments", experience)
        return Etat.ok(f"DELETE {base} → {code}")


# ── 12. infrastructure « ce cluster » ─────────────────────────────────────────────────────────────
def _jeton_du_kubeconfig(valeur: str | None) -> str | None:
    """Le jeton porté par un kubeconfig `base64:<yaml>` — ou None si on ne sait pas le lire.

    Sert à répondre à UNE question : le jeton stocké est-il encore celui du ServiceAccount ?
    Comparer les kubeconfigs entiers ne répond pas à celle-là (en-tête de commentaires réécrit à
    chaque génération, base64 possiblement réencodé côté API).

    Deux `None` sont égaux : si l'on n'arrive à lire ni l'un ni l'autre, on ne PATCHE pas — on ne
    réécrit pas la prod d'une démo sur une comparaison qu'on n'a pas su faire.
    """
    if not valeur:
        return None
    contenu = valeur
    if contenu.startswith("base64:"):
        try:
            contenu = base64.b64decode(contenu[len("base64:") :]).decode("utf-8", "replace")
        except Exception:  # noqa: BLE001 — une valeur illisible n'est pas une raison de tomber
            return None
    for ligne in contenu.splitlines():
        depouillee = ligne.strip()
        if depouillee.startswith("token:"):
            return depouillee[len("token:") :].strip()
    return None


def _kubeconfig_pour_api(ctx: Contexte) -> str:
    """Le kubeconfig tel que `graal-api` doit le recevoir : `base64:<contenu>`, serveur réécrit.

    Deux pièges, tous deux mesurés le 2026-09-26 :

    1. **`withStaticKubeconfigAsYaml` n'accepte PAS le YAML en clair.** Sans le préfixe
       `base64:`, la chaîne est traitée comme un **emplacement de ressource Spring** et le
       `POST /jobs/{id}/runs` sort en 500 :
       `FileNotFoundException: ReactiveWebContext resource [# Généré par dev/k3d/up.sh …`.
       C'est-à-dire : tout le kubeconfig affiché comme un nom de fichier introuvable.
    2. **Le serveur du kubeconfig est vu depuis `graal-api`, pas depuis l'hôte.**
       `dev/k3d/graal-api.kubeconfig` pointe sur `127.0.0.1:<port hôte>` ; quand l'API tourne
       dans un conteneur attaché au réseau `k3d-graal` (`dev/api-image.sh`), c'est
       `https://k3d-graal-serverlb:6443`. Même règle et même valeur par défaut que
       `run_kubeconfig_b64` de `dev/smoke/smoke.sh` ; surcharge par `GRAAL_RUN_K3D_SERVER`.
    """
    contenu = ctx.options.kubeconfig.read_text(encoding="utf-8")
    serveur = env_get("GRAAL_RUN_K3D_SERVER") or "https://k3d-graal-serverlb:6443"
    contenu = re.sub(
        r"^(\s*server: ).*$", lambda m: m.group(1) + serveur, contenu, flags=re.MULTILINE
    )
    return "base64:" + base64.b64encode(contenu.encode("utf-8")).decode("ascii")


class EtapeInfrastructure(Etape):
    nom = "infrastructure ce-cluster (requise par createRunForJob)"

    def _trouver(self, ctx: Contexte) -> dict | None:
        return ctx.api_user.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)

    # L'identité du job lit `unseal.properties` au démarrage de chaque pod, et `getFile` résout
    # l'infrastructure du run PAR le port applicatif, donc sous RBAC : sans `/infrastructure/read`,
    # mesuré le 2026-09-28, 400 `[UNAUTHORIZED] … /infrastructure/read on infrastructure …` — le
    # troisième verrou après `/job/read` et `/secret/read`, et le job sort en ACCESS_DENIED S3.
    PERMISSION_LECTURE = "/infrastructure/read"

    def _droit_identite(self, ctx: Contexte, infra: dict, poser: bool) -> str | None:
        """Rend None si l'identité du job peut lire l'infrastructure (après l'avoir posé si `poser`),
        sinon la raison. Pas d'identité (job pas encore créé) : rien à exiger."""
        identite = EtapeJob._identite(ctx, creer=False)
        if not identite:
            return None
        if poser:
            affecter_si_permission_manquante(
                ctx, ROLE_INFRASTRUCTURE_READER, "client", identite["id"],
                "infrastructure", infra["id"], self.PERMISSION_LECTURE,
            )
        if _permission_couverte(
            permissions(ctx, "infrastructure", infra["id"], "client", identite["id"]), self.PERMISSION_LECTURE
        ):
            return None
        return "identité du job sans /infrastructure/read (unseal.properties rendrait 400)"

    def _droit_agent(self, ctx: Contexte, infra: dict, poser: bool) -> str | None:
        """R2.1 : l'Application `agent-mcp` n'hérite plus de claire. `run_job` du MCP liste
        `/infrastructures` (filtré par `/infrastructure/read`) puis `createRunForJob` exige
        `/infrastructure/read` sur la cible : sans Infrastructure Reader, l'acte 7 sort en 400.
        Pas d'application (étape pas encore jouée) : rien à exiger."""
        application = ctx.api_user.trouver("/applications", "application", name=NOM_APPLICATION)
        if not application:
            return None
        if poser:
            affecter_si_permission_manquante(
                ctx, ROLE_INFRASTRUCTURE_READER, "client", application["id"],
                "infrastructure", infra["id"], self.PERMISSION_LECTURE,
            )
        if _permission_couverte(
            permissions(ctx, "infrastructure", infra["id"], "client", application["id"]), self.PERMISSION_LECTURE
        ):
            return None
        return "application agent-mcp sans /infrastructure/read (run_job rendrait 400)"

    def verifier(self, ctx: Contexte) -> Etat:
        infra = self._trouver(ctx)
        if infra:
            ctx.ids["infrastructure"] = infra["id"]
            manque = self._droit_identite(ctx, infra, poser=False) or self._droit_agent(ctx, infra, poser=False)
            if manque:
                return Etat.absent(f"{infra['id']} : {manque}")
            return Etat.ok(f"{infra['id']} ({infra.get('type')}), Infrastructure Reader pour l'identité du job")
        if not ctx.options.kubeconfig and not ctx.options.in_cluster:
            return Etat.bloque(
                "12",
                "--kubeconfig (graal-api hors du cluster) ou --in-cluster (graal-api dans le cluster)",
            )
        return Etat.absent("infrastructure absente")

    def appliquer(self, ctx: Contexte) -> Etat:
        etat = self._appliquer(ctx)
        infra = self._trouver(ctx) if etat.statut == "ok" else None
        if infra:
            manque = self._droit_identite(ctx, infra, poser=True) or self._droit_agent(ctx, infra, poser=True)
            if manque:
                return Etat.echec(f"{infra['id']} : {manque} après affectation")
        return etat

    def _appliquer(self, ctx: Contexte) -> Etat:
        etat = self.verifier(ctx)
        if etat.statut == "absent" and self._trouver(ctx):
            # Seul le droit de l'identité manque : `appliquer` le pose, l'infrastructure est là.
            etat = Etat.ok("Infrastructure Reader posé pour l'identité du job")
        if etat.statut == "ok" and ctx.options.kubeconfig is not None:
            # ⚠️ IDEMPOTENT NE VEUT PAS DIRE « NE RIEN FAIRE ».
            #
            # L'infrastructure porte une COPIE du kubeconfig du ServiceAccount `graal-api`. Un
            # `helm uninstall` recrée ce SA avec un autre uid et périme le jeton stocké : le prochain
            # `POST /jobs/{id}/runs` sort alors en 500, c'est-à-dire l'acte 4 de la démonstration.
            # `dev/k3d/platform/up.sh` avertit de « la recréer » et renvoie vers cette étape — qui
            # rendait ✔ sans rien regarder.
            #
            # ⚠️ ET LE PATCH N'A COMMENCÉ À MARCHER QUE LE 2026-09-27. Avant,
            # `updateInfrastructure` n'écrivait que 8 des 16 colonnes de la création — ni `location`,
            # ni `country`, ni `labels`, ni `target` — tout en rendant 200 avec la valeur demandée.
            # Un PATCH du kubeconfig affichait donc « rafraîchi » sans rien rafraîchir. Corrigé dans
            # le même souffle que cette étape ; le contrôle **A11** du smoke le garde.
            #
            # ⚠️ On compare LE JETON, pas le fichier : le kubeconfig porte un en-tête de commentaires
            # réécrit à chaque génération, et l'API peut réencoder le base64 — comparer les chaînes
            # rendrait « différent » à tous les coups, donc un PATCH à chaque passage du seed.
            #
            # On lit le GET UNITAIRE, par prudence et non parce que la liste mentirait : une première
            # mesure du 2026-09-27 avait conclu que la liste rendait un `target` différent, et
            # c'était FAUX — les deux commandes portaient sur deux infrastructures différentes
            # (`ce-cluster` et `k3d (smoke)`, l'ordre de la liste n'étant pas stable). Contrôlé
            # ensuite id par id : `target` est identique, et les deux lectures partagent le même
            # mapper. Le GET unitaire reste le bon réflexe ici : il épingle l'identifiant.
            infra = self._trouver(ctx)
            if infra:
                unitaire = (
                    ctx.api_seed.get(f"/infrastructures/{infra['id']}", "infrastructure") or infra
                )
                attendu = _kubeconfig_pour_api(ctx)
                if _jeton_du_kubeconfig(
                    (unitaire.get("target") or {}).get("kubeconfig")
                ) != _jeton_du_kubeconfig(attendu):
                    ctx.api_seed.patch(
                        f"/infrastructures/{infra['id']}",
                        "infrastructure",
                        [{"op": "replace", "path": "/target/kubeconfig", "value": attendu}],
                    )
                    relu = (
                        ctx.api_seed.get(f"/infrastructures/{infra['id']}", "infrastructure") or {}
                    )
                    if _jeton_du_kubeconfig(
                        (relu.get("target") or {}).get("kubeconfig")
                    ) != _jeton_du_kubeconfig(attendu):
                        # On ne dit pas « rafraîchi » sans l'avoir relu. C'est toute la leçon du jour.
                        return Etat.echec(
                            f"{infra['id']} : le PATCH du kubeconfig a rendu 200 et la relecture "
                            "montre encore l'ancien jeton — supprimer puis recréer "
                            "(seed.py --etapes infrastructure --reset, puis un nouveau passage)"
                        )
                    return Etat.ok(
                        f"{infra['id']} ({infra.get('type')}) — kubeconfig RAFRAÎCHI et RELU "
                        "(le ServiceAccount avait changé)"
                    )
            return etat
        if etat.statut != "absent":
            return etat
        if ctx.options.in_cluster:
            # graal-api tourne DANS le cluster (dev, prod) : jeton de son SA, Role `graal-scheduler`
            # sur `graal-run`. Aucun kubeconfig stocké en base, donc rien à rafraîchir ni à fuiter
            # (revue RT-02) — la forme que crée aussi le formulaire de la console.
            cible: dict = {"type": "kubernetes", "mode": "in-cluster"}
            lieu, drapeau = "le cluster qui héberge graal (in-cluster, graal-run)", "--in-cluster"
        else:
            assert ctx.options.kubeconfig is not None
            cible = {
                "type": "kubernetes",
                "kubeconfig": _kubeconfig_pour_api(ctx),
                "context": ctx.options.contexte_k8s,
                # `kubeconfig`, PAS `namespace` : voir `DefaultKubernetesClientFactory.getConfig`
                # (modes `kubeconfig`, `in-cluster`, `frompod` ; tout autre → 500 au premier run).
                "mode": "kubeconfig",
            }
            lieu, drapeau = "poste local (k3d)", "--kubeconfig"
        infra = ctx.api_seed.post(
            "/infrastructures",
            "infrastructure",
            {
                "name": NOM_INFRA,
                "type": "kubernetes",
                # `country` et `location` sont NOT NULL en base et facultatifs au contrat : les
                # omettre rend un 500 anonyme (mesuré le 2026-09-26, `null value in column
                # "location"`). Même famille que tenant.type/sku. On les renseigne — ils décrivent
                # un vrai endroit, et l'acte 1 de la démo parle justement de « votre » cluster.
                "country": "fr",
                "location": lieu,
                "description": f"Le cluster qui héberge graal (démo) — {MARQUE} {drapeau}",
                "target": cible,
                "allowed_instance_types": [
                    "Standard_Development_D0_v1",
                    "Standard_Development_D1_v1",
                    "Standard_Development_D2_v1",
                ],
            },
        )
        noter(ctx, "infrastructures", infra)
        ctx.ids["infrastructure"] = infra["id"]
        return Etat.ok(f"créée : {infra['id']}")

    def supprimer(self, ctx: Contexte) -> Etat:
        infra = self._trouver(ctx)
        if not infra:
            return Etat.absent("déjà absente")
        if not est_a_nous(ctx, "infrastructures", infra):
            return epargne(f"infrastructure {infra['id']}", "infrastructure ce-cluster")
        # `api_seed`, pas `api_user` : l'infrastructure est créée par le jeton plateforme
        # (`appliquer` ci-dessus), et `assignForCurrentUser` donne donc le rôle
        # `Infrastructure Owner` à CE principal. claire n'a pas `/infrastructure/delete` — mesuré
        # le 2026-09-26 : `--reset` sortait sur `UNAUTHORIZED (400 jusqu’à la dette 13 du backend, 403 depuis le 2026-10-02)`, et l'infrastructure survivait
        # à la remise à zéro. Supprimer avec l'identité qui a créé, toujours.
        code = ctx.api_seed.delete(f"/infrastructures/{infra['id']}")
        return Etat.ok(f"DELETE /infrastructures/{infra['id']} → {code}")


# ── 13. prix (coûts non nuls) ─────────────────────────────────────────────────────────────────────
class EtapePrix(Etape):
    """Les prix des types d'instance, sans lesquels `/costs` rend 0,00 € (dette 27) :
    `init-data-price.csv` du contexte `graal` n'a que son en-tête. Les valeurs sont celles du
    contexte `local` du même changelog (legacy, 2021) — des prix de DÉMONSTRATION, pas un tarif.

    Les prix sont GLOBAUX (aucune colonne `tenant_id`, appariement par (type, référence) dans
    `CostManager`) et réservés à l'admin plateforme : on passe donc par `api_seed`. `DELETE
    /prices/{id}` n'est pas implémenté côté API : `--reset` les laisse en place, et le dit."""

    nom = "prix des types d'instance (coûts non nuls)"
    depend_du_locataire = False
    # Cherché, pas codé en dur : la fusion des modules (C8) l'a déplacé une fois déjà, et un chemin
    # figé faisait tomber tout le seed (FileNotFoundError, 2026-09-29).
    CSV_GLOB = "**/db/changelog/data/local/init-data-price.csv"

    @classmethod
    def _csv(cls) -> Path:
        backend = SEED_DIR.parent.parent / "backend"
        trouves = [c for c in backend.glob(cls.CSV_GLOB) if "target" not in c.parts]
        if len(trouves) != 1:
            raise FileNotFoundError(f"{cls.CSV_GLOB} sous {backend} : {len(trouves)} fichier(s) trouvé(s), 1 attendu")
        return trouves[0]

    @classmethod
    def _attendus(cls) -> list[dict]:
        lignes = cls._csv().read_text(encoding="utf-8").splitlines()[1:]
        prix = []
        for ligne in lignes:
            champs = ligne.split(";")
            if len(champs) >= 5 and champs[2]:
                prix.append({"product_type": champs[1].upper(), "product_reference": champs[2],
                             "amount": champs[3], "currency": champs[4]})
        return prix

    @staticmethod
    def _cle(p: dict) -> tuple[str, str]:
        return (str(p.get("product_type", "")).upper(), str(p.get("product_reference", "")))

    def _manquants(self, ctx: Contexte) -> list[dict]:
        presents = {self._cle(p) for p in ctx.api_seed.liste("/prices", "price")}
        return [p for p in self._attendus() if self._cle(p) not in presents]

    def verifier(self, ctx: Contexte) -> Etat:
        manquants = self._manquants(ctx)
        if manquants:
            return Etat.absent(f"{len(manquants)} prix manquant(s) sur {len(self._attendus())}")
        return Etat.ok(f"{len(self._attendus())} prix de types d'instance (legacy, contexte local)")

    def appliquer(self, ctx: Contexte) -> Etat:
        manquants = self._manquants(ctx)
        for p in manquants:
            code, corps = ctx.api_seed.statut(
                "POST", "/prices", "price",
                {"product_type": p["product_type"], "product_reference": p["product_reference"],
                 "amount": {"amount": p["amount"], "currency": p["currency"]}},
            )
            if code == 404:
                return Etat.bloque("27", "POST /prices → 404 : image graal-api antérieure au correctif de la route")
            if code not in (200, 201):
                return Etat.echec(f"POST /prices {p['product_reference']} → {code} {str(corps)[:150]}")
        etat = self.verifier(ctx)
        if etat.statut == "ok" and manquants:
            return Etat.ok(f"{len(manquants)} prix créé(s) ; {etat.detail}")
        return etat

    def supprimer(self, ctx: Contexte) -> Etat:
        return Etat.ok("prix globaux conservés (DELETE /prices/{id} non implémenté, et partagés par tous les locataires)")


ETAPES: list[Etape] = [
    EtapeDonnees(),
    EtapeLocataire(),
    EtapeStockageEssai(),
    EtapeUtilisateurs(),
    EtapeProjet(),
    EtapeGroupe(),
    EtapeApplication(),
    EtapeBucket(),
    EtapeCatalogue(),
    EtapeGraphe(),
    EtapeJob(),
    EtapeLowCodeS3(),
    EtapeExperience(),
    EtapeInfrastructure(),
    EtapePrix(),
]


def executer(
    ctx: Contexte, action: str, etapes: list[Etape] | None = None
) -> list[tuple[Etape, Etat, float]]:
    """Joue `action` (appliquer | verifier | supprimer) sur chaque étape, dans l'ordre (inverse pour supprimer).

    Dès que le locataire manque ou est bloqué, tout ce qui en dépend est marqué bloqué sans être tenté :
    un rouge qui n'apporte rien de plus qu'un autre rouge n'est que du bruit (smoke A9)."""
    etapes = list(etapes or ETAPES)
    if action == "supprimer":
        etapes.reverse()
        # Le locataire et le projet, s'ils existent, doivent être connus AVANT de supprimer ce qu'ils
        # contiennent : à l'envers, job et expérience passent avant le projet. Première version : « projet
        # absent » sur ces deux étapes, puis le projet supprimé — job et expérience orphelins.
        if EtapeLocataire().verifier(ctx).statut == "ok" and (
            ctx.cfg.mode_essai or _jouer(ctx, EtapeUtilisateurs(), "verifier")
        ):
            _jouer(ctx, EtapeProjet(), "verifier")
    resultats: list[tuple[Etape, Etat, float]] = []
    bloque_par = ""
    for etape in etapes:
        t0 = time.monotonic()
        if bloque_par and etape.depend_du_locataire:
            etat = Etat.bloque(bloque_par, "sans locataire")
        else:
            etat = _jouer(ctx, etape, action)
        if isinstance(etape, EtapeLocataire) and etat.statut in ("bloque", "absent", "echec"):
            bloque_par = etat.bloque_par or "11"
        resultats.append((etape, etat, time.monotonic() - t0))
        ctx.journal(_ligne(etape, etat, time.monotonic() - t0))
    return resultats


def _jouer(ctx: Contexte, etape: Etape, action: str) -> Etat:
    try:
        return getattr(etape, action)(ctx)
    except FonctionCoupee as e:
        return Etat.bloque("11" if "tenant" in e.message else "?", f"501 {e.code} : {e.message}")
    except ApiError as e:
        return Etat.echec(str(e))
    except (EchecEtape, JetonRefuse, d.Piege) as e:
        return Etat.echec(str(e))
    except KeyError as e:
        return Etat.echec(f"dépendance absente : {e} (une étape précédente n'a pas abouti)")


SYMBOLES = {"ok": "✔", "absent": "✘", "bloque": "○", "echec": "✘", "saute": "·"}


def _ligne(etape: Etape, etat: Etat, duree: float) -> str:
    par = f" [bloqué par {etat.bloque_par}]" if etat.bloque_par else ""
    return f"{SYMBOLES[etat.statut]} {etape.nom:<70} {duree:5.1f}s  {etat.detail}{par}"
