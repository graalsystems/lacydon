# SPDX-License-Identifier: Apache-2.0
"""La preuve 2 de l'ADR 0087 — le POC AVEC graal-api, refait pour Polaris — sur la pile montée par poc-k3d.sh.

    dev/verrou.sh pile-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py \
        [--api http://localhost:8195] [--attente 960] [--sans-run] [--garder-job]

Qui parle au nom du locataire `energie-demo` : `claire` (jeton d'UTILISATEUR, realm du locataire) si
GRAAL_DEMO_PASSWORD est dans l'environnement du shell — il n'est jamais lu ailleurs, ni affiché. Sinon un
utilisateur JETABLE du locataire, `poc-polaris-<hex>` (créé par le client du seed, mot de passe tiré en
mémoire, Tenant Privileged comme claire), SUPPRIMÉ à la fin avec ses affectations. Pourquoi pas l'agent
MCP du seed : un entrepôt exige un PROPRIÉTAIRE, et une application n'en est pas un (400 MISSING_OWNER,
mesuré le 2026-10-23) — et le locataire energie-demo de cette base n'a pas d'entrepôt (`entrepot-energie`
absent). L'entrepôt `entrepot-polaris-poc`, le job et ses affectations sont supprimés à la fin.

Témoin d'un autre locataire : `t_ml_demo` (locataire `ml-demo`, base d'un autre graal-api de la pile A), dont
les tables sont dans le JDBC partagé de k3d ; posé dans Polaris sous root pour que Trino PUISSE le lire.

Critères (chacun CONFORME / ÉCART + la mesure ; code de sortie 0 seulement si tout est conforme) :
  1. register : tables du JDBC de la pile A enregistrées dans Polaris sans copie (objets avant = après),
     rejeu → inchangées, ligne « Polaris : enregistrement depuis le catalogue JDBC » au journal ;
  2. rest : SELECT par graal-api → Trino rest → Polaris → identifiants vendus, même résultat qu'en jdbc ;
     fiche et historique de table du catalogue de graal lus dans Polaris ; refus d'une table d'un autre
     locataire (contrôle EXPLAIN, toujours actif) ;
  3. jeton Keycloak du realm du locataire présenté directement à Polaris → 401 ;
  4. run PyIceberg dans graal-run (jobs/job_polaris.py), jeton de run comme `credential`, bloc `catalog`
     de graal-api tel quel ; critère rouge (location sous t_graal_admin/, register et lecture d'un objet de t_ml_demo) refusé ;
  5. principaux et rôles projetés dans Polaris (API de gestion sous un jeton `root` signé par la clé de
     l'émetteur du POC) ;
  6. reverse : la table écrite par le run entre dans le JDBC (`registered`), puis la ligne est retirée ;
  7. empreinte (docker stats).
Rapport : dev/data/polaris-k3d/criteres-<date>.txt (gitignoré).
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

ICI = Path(__file__).resolve().parent
RACINE = ICI.parents[2]
sys.path.insert(0, str(RACINE / "dev" / "seed"))

import httpx  # noqa: E402

from graal_seed import config  # noqa: E402
from graal_seed.api import Api  # noqa: E402
from graal_seed.config import env_get  # noqa: E402
from graal_seed.etapes import (  # noqa: E402
    NOM_INFRA,
    NOM_JOB,
    ROLE_IDENTITY_USER,
    ROLE_TENANT_PRIVILEGED,
    Options,
    _permission_couverte,
    _post_fichier_mesure,
    construire,
    permissions,
    supprimer_affectation,
)
from graal_seed.keycloak import Fournisseur, jeton_utilisateur  # noqa: E402

DATA = RACINE / "dev" / "data" / "polaris-k3d"
LOCATAIRE = "energie-demo"
NS = "t_energie_demo"
TABLE = "temperature_quotidienne"
TABLE_RUN = "preuve_polaris_run"
# Un AUTRE locataire, présent dans le JDBC partagé de k3d (base d'un autre graal-api de la pile A) et sur le RGW.
AUTRE_NS = "t_ml_demo"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
# Job Contributor (/run/*) : le job du POC peut venir d'un passage interrompu, créé par un AUTRE utilisateur jetable
# (supprimé depuis) — le nouveau n'en est pas propriétaire (mesuré le 2026-10-23 : 403 « /run/create on job »).
JOB_CONTRIBUTOR = "0000-0000-0000-0009"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
resultats: list[tuple[str, bool, str]] = []
lignes: list[str] = []


def dire(texte: str) -> None:
    print(texte, flush=True)
    lignes.append(texte)


def critere(nom: str, ok: bool, detail: str = "") -> bool:
    resultats.append((nom, ok, detail))
    dire(("CONFORME " if ok else "ÉCART    ") + nom + (f" — {detail}" if detail else ""))
    return ok


def sh(*cmd: str) -> str:
    return subprocess.run(cmd, check=False, capture_output=True, text=True).stdout.strip()


def jdbc_k3d(requete: str) -> str:
    """Le catalogue JDBC de la pile A (base `iceberg` du cluster Zalando de k3d), par psql dans son pod."""
    return sh("kubectl", "--context", "k3d-graal", "-n", "graal", "exec", "graal-postgres-cluster-0", "--",
              "psql", "-U", "postgres", "-d", "iceberg", "-Atc", requete)


# ── graal-api ─────────────────────────────────────────────────────────────────────────────────────
RAPPORT = re.compile(r"Polaris : réconciliation( inverse)? — Report\[namespaces=(\d+), grantsRemoved=(\d+), registered=(\d+), "
                     r"updated=(\d+), unchanged=(\d+), failures=\[(.*)\]\]")
ECHEC = re.compile(r"(?:^|, )(t_[a-z0-9_]+(?:\.[A-Za-z0-9_]+)?) : ")


def api(mode: str) -> float:
    """graal-api dans un autre état de la bascule (drapeaux, poc-k3d.sh api) ; rend l'instant du redémarrage."""
    t = time.time()
    # Hors de l'environnement virtuel de uv : api-image.sh lance le python3 du système (PyYAML).
    env = {k: v for k, v in os.environ.items() if k not in ("VIRTUAL_ENV", "PYTHONHOME", "PYTHONPATH")}
    venv = os.environ.get("VIRTUAL_ENV")
    if venv:
        env["PATH"] = os.pathsep.join(p for p in env.get("PATH", "").split(os.pathsep) if not p.startswith(venv))
    r = subprocess.run([str(ICI / "poc-k3d.sh"), "api", mode], check=False, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SystemExit(f"poc-k3d.sh api {mode} : {r.stdout[-600:]} {r.stderr[-600:]}")
    dire(f"== graal-api en mode « {mode} » (drapeaux de la bascule)")
    return t


def journal(conteneur: str, depuis: float) -> str:
    r = subprocess.run(["docker", "logs", "--since", str(int(depuis)), conteneur], check=False, capture_output=True, text=True)
    return r.stdout + r.stderr


def rapport(conteneur: str, depuis: float, inverse: bool, apres: int = 0, delai: int = 300) -> dict:
    """Le rapport de la passe périodique (journal de graal-api), la n-ième APRÈS `depuis` (0 = la première)."""
    fin = time.time() + delai
    while time.time() < fin:
        vus = [m for m in RAPPORT.finditer(journal(conteneur, depuis)) if bool(m.group(1)) == inverse]
        if len(vus) > apres:
            m = vus[apres]
            texte = m.group(7)
            morceaux = ECHEC.split(texte)[1:]   # [nom, message, nom, message…]
            echecs = [f"{morceaux[k]} : {morceaux[k + 1].rstrip(', ')}" for k in range(0, len(morceaux) - 1, 2)]
            if not echecs and texte.strip():
                echecs = [texte]
            return {"namespaces": int(m.group(2)), "grantsRemoved": int(m.group(3)), "registered": int(m.group(4)),
                    "updated": int(m.group(5)), "unchanged": int(m.group(6)), "failures": echecs}
        time.sleep(5)
    raise SystemExit(f"aucun rapport de réconciliation{' inverse' if inverse else ''} dans le journal de {conteneur} en {delai} s")


def sql(qui: Api, entrepot: str, requete: str) -> tuple[int, object]:
    return qui.statut("POST", f"/datawarehouses/{entrepot}/queries", "query", {"sql": requete, "limit": 50})


def lignes_de(r: object) -> list:
    return (r.get("rows") or []) if isinstance(r, dict) else []


def objets_rgw() -> int:
    import boto3
    from botocore.config import Config
    cles = dict(ligne.split("=", 1) for ligne in (RACINE / "dev/data/rgw-poc/keys.env").read_text().split() if "=" in ligne)
    s3 = boto3.client("s3", endpoint_url="http://127.0.0.1:7480", region_name="us-east-1",
                      aws_access_key_id=cles["POC_S3_ACCESS_KEY"], aws_secret_access_key=cles["POC_S3_SECRET_KEY"],
                      config=Config(s3={"addressing_style": "path"}))
    n = 0
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"):
        n += len(page.get("Contents", []))
    return n


# ── Polaris, directement (port publié sur 127.0.0.1) ──────────────────────────────────────────────────
def polaris_url() -> str:
    return f"http://127.0.0.1:{os.environ.get('GRAAL_PL_PORT', '18281')}"


def b64url(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def der_vers_brut(der: bytes) -> bytes:
    """Signature ECDSA DER (openssl) → r||s de 64 octets (JWS ES256)."""
    assert der[0] == 0x30
    i = 2 if der[1] < 0x80 else 2 + (der[1] & 0x7F)
    out = b""
    for _ in range(2):
        assert der[i] == 0x02
        n = der[i + 1]
        v = der[i + 2:i + 2 + n].lstrip(b"\x00")
        out += v.rjust(32, b"\x00")
        i += 2 + n
    return out


def jeton_root(api_url: str) -> str:
    """Un JWT `root` signé par la clé de l'émetteur du POC (dev/data/polaris-k3d/signing.pem, openssl), avec le
    `kid` publié par graal-api : la forme EXACTE de ceux que graal-api signe pour administrer Polaris."""
    disco = httpx.get(f"{api_url}/iceberg/oidc/.well-known/openid-configuration", timeout=10).json()
    kid = httpx.get(f"{api_url}/iceberg/oidc/jwks", timeout=10).json()["keys"][0]["kid"]
    now = int(time.time())
    entete = b64url(json.dumps({"alg": "ES256", "kid": kid, "typ": "JWT"}).encode())
    corps = b64url(json.dumps({"iss": disco["issuer"], "sub": "root", "aud": "polaris", "iat": now, "nbf": now - 30,
                               "exp": now + 300, "jti": os.urandom(8).hex(), "scope": "polaris", "azp": "graal-api",
                               "roles": ["PRINCIPAL_ROLE:ALL"]}).encode())
    signe = subprocess.run(["openssl", "dgst", "-sha256", "-sign", str(DATA / "signing.pem")],
                           input=f"{entete}.{corps}".encode(), capture_output=True, check=True).stdout
    return f"{entete}.{corps}.{b64url(der_vers_brut(signe))}"


def polaris(methode: str, chemin: str, jeton: str, corps: dict | None = None) -> tuple[int, object]:
    r = httpx.request(methode, polaris_url() + chemin, headers={"Authorization": f"Bearer {jeton}", "Polaris-Realm": "POLARIS"},
                      json=corps, timeout=20)
    try:
        return r.status_code, r.json()
    except ValueError:
        return r.status_code, r.text[:200]


# ── Le catalogue de graal (fiche de table) ────────────────────────────────────────────────────────────
def fiche(qui: Api, menage: dict) -> dict:
    """La table TABLE telle que le catalogue de graal la sert : synchronisation à la demande de la couche `iceberg`
    (le catalogue technique : JDBC en mode jdbc, Polaris en mode rest), puis fiche et historique. La couche, si ce
    passage la crée, est supprimée à la fin."""
    avant, _ = qui.statut("GET", "/layers/iceberg", "layer")
    c0, s = qui.statut("POST", "/layers/iceberg/synchronization", "catalogsync")
    if avant == 404 and c0 in (200, 201, 202):
        lu, couche = qui.statut("GET", "/layers/iceberg", "layer")
        if lu == 200 and isinstance(couche, dict):
            menage["couche"] = couche.get("id")
    base = f"/layers/iceberg/databases/{NS}/tables/{TABLE}"
    c1, t = qui.statut("GET", base, "table")
    c2, snaps = qui.statut("GET", base + "/snapshots", "tablesnapshot")
    ids = sorted(str(x.get("snapshot_id")) for x in (snaps if isinstance(snaps, list) else []))
    champs = len((t or {}).get("columns") or (t or {}).get("fields") or []) if isinstance(t, dict) else 0
    return {"synchronisation": c0, "etat": (s or {}).get("status") if isinstance(s, dict) else str(s)[:160],
            "fiche": c1 if c1 == 200 else f"{c1} {str(t)[:200]}", "colonnes": champs,
            "historique": c2 if c2 == 200 else f"{c2} {str(snaps)[:300]}", "instantanes": len(ids), "ids": ids[-3:]}


def realm_locataire(cfg: config.Config, api_url: str) -> str:
    realm = env_get("GRAAL_MCP_REALM", cfg.env_file) if env_get("GRAAL_MCP_TENANT", cfg.env_file) in ("", LOCATAIRE) else ""
    if not realm:
        lu = httpx.get(f"{api_url}/tenants/{LOCATAIRE}", params={"attribute": "realm"}, timeout=10)
        realm = lu.text.strip().strip('"') if lu.status_code == 200 else LOCATAIRE
    return realm


def affecter(ctx, menage: dict, role: str, type_principal: str, principal: str, ressource: str, rid: str, permission: str) -> None:
    """Pose `role` si `permission` manque, et le note pour le retirer à la fin."""
    if _permission_couverte(permissions(ctx, ressource, rid, type_principal, principal), permission):
        return
    a = ctx.api_seed.post("/assignments", "assignment", {"role_id": role, "principal_type": type_principal, "principal_id": principal,
                                                          "resource_type": ressource, "resource_id": rid})
    menage["affectations"].append(a["id"])
    dire(f"   {type_principal} {principal} : rôle {role} posé sur {ressource} {rid} ({permission} manquait ; retiré à la fin)")


def principal_locataire(ctx, cfg: config.Config, api_url: str, menage: dict) -> tuple[str, Api, Fournisseur]:
    realm = realm_locataire(cfg, api_url)
    mot = os.environ.get("GRAAL_DEMO_PASSWORD", "")
    if mot:
        f = Fournisseur(lambda: jeton_utilisateur(cfg.kc_url, realm, "graal-ui", "claire", mot))
        return "claire (utilisatrice, GRAAL_DEMO_PASSWORD de l'environnement)", Api(api_url, LOCATAIRE, f), f
    nom = f"poc-polaris-{secrets.token_hex(3)}"
    mot_jetable = secrets.token_urlsafe(24) + "aA1-"
    cree = ctx.api_seed.post("/users", "user", {"username": nom, "firstname": "POC", "lastname": "Polaris",
                                                "email": f"{nom}@{LOCATAIRE}.test", "password": mot_jetable,
                                                "description": "preuve 2 ADR 0087 (dev/k3d/polaris/poc-k3d.py), supprimé à la fin"})
    menage["utilisateur"] = cree["id"]
    affecter(ctx, menage, ROLE_TENANT_PRIVILEGED, "user", cree["id"], "tenant", LOCATAIRE, "/datawarehouse/create")
    f = Fournisseur(lambda: jeton_utilisateur(cfg.kc_url, realm, "graal-ui", nom, mot_jetable))
    return f"{nom} (utilisateur JETABLE du locataire, realm {realm}, Tenant Privileged)", Api(api_url, LOCATAIRE, f), f


def ecartee(f: str) -> bool:
    """Un refus attendu de l'enregistrement : namespace sans locataire dans CETTE base, métadonnées absentes."""
    return "sans locataire" in f or bool(re.search(r"Location does not exist|NoSuchKey|NotFoundException", f))


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8195")
    p.add_argument("--attente", type=int, default=0, help="run long : attente avant la 2e écriture (960 = 16 min)")
    p.add_argument("--sans-run", action="store_true")
    p.add_argument("--garder-job", action="store_true", help="ne pas supprimer le job créé dans energie-demo")
    args = p.parse_args()
    DATA.mkdir(parents=True, exist_ok=True)
    mode = (DATA / "mode-api").read_text().strip() if (DATA / "mode-api").exists() else "?"
    if mode != "register":
        raise SystemExit(f"graal-api est en mode « {mode} » : remonter la pile (poc-k3d.sh down && up), le critère 1 part du mode register")
    cfg = config.charger(args.api, LOCATAIRE, None)
    ctx = construire(cfg, Options(sans_env=True), lambda _m: None)
    menage: dict = {"affectations": [], "utilisateur": None, "entrepot": None, "job": None, "couche": None}
    try:
        deroule(args, cfg, ctx, menage)
    except SystemExit as e:
        critere("passage complet", False, f"interrompu : {e}")
    except Exception as e:  # noqa: BLE001 — le rapport doit être écrit, et la pile A remise en l'état
        critere("passage complet", False, f"interrompu : {type(e).__name__} {str(e)[:400]}")
    finally:
        # ── Remise en l'état de la pile A ───────────────────────────────────────────────────────
        # DELETE /jobs balaie une dizaine de types Kubernetes en série (mesuré le 2026-10-23 : 7 à 8 min) : délai long.
        def geste(quoi: str, f) -> None:
            try:
                dire(f"== {quoi} : {f()}")
            except Exception as e:  # noqa: BLE001 — chaque geste de ménage est tenté
                dire(f"== {quoi} : ÉCHEC {type(e).__name__} {str(e)[:200]} — à refaire à la main")
        lui = menage.get("qui")
        if lui is not None:
            lui._http.timeout = httpx.Timeout(1500)
        if menage["job"] and lui is not None and not args.garder_job:
            geste(f"job {menage['job']['name']} supprimé (HTTP)", lambda: lui.delete("/jobs/" + menage["job"]["id"]))
        if menage["couche"] and lui is not None:
            geste("couche iceberg (créée par la synchronisation de ce passage) supprimée (HTTP)", lambda: lui.delete("/layers/" + menage["couche"]))
        if menage["entrepot"] and lui is not None:
            geste("entrepôt entrepot-polaris-poc supprimé (HTTP)", lambda: lui.delete("/datawarehouses/" + menage["entrepot"]))
        for aid in menage["affectations"]:
            geste(f"affectation {aid} retirée", lambda aid=aid: supprimer_affectation(ctx, aid))
        if menage["utilisateur"]:
            geste("utilisateur jetable supprimé (HTTP)", lambda: ctx.api_seed.delete("/users/" + menage["utilisateur"]))
    ko = [r for r in resultats if not r[1]]
    dire(f"== {len(resultats) - len(ko)}/{len(resultats)} conformes" + (" — ÉCARTS : " + "; ".join(r[0] for r in ko) if ko else ""))
    sortie = DATA / f"criteres-{datetime.now():%Y%m%d-%H%M%S}.txt"
    sortie.write_text("\n".join(lignes) + "\n")
    print(f"rapport : {sortie}")
    return 1 if ko else 0


def deroule(args, cfg, ctx, menage: dict) -> Api:
    port = args.api.rsplit(":", 1)[-1]
    conteneur = f"graal-api-local-{port}"
    pl_ip = (DATA / "polaris-ip").read_text().strip()
    qui_nom, qui, jeton_kc = principal_locataire(ctx, cfg, args.api, menage)
    menage["qui"] = qui
    dire(f"== preuve 2 de l'ADR 0087 avec graal-api ({args.api}, image {sh('docker', 'inspect', conteneur, '-f', '{{.Config.Image}}')}), "
         f"{datetime.now().isoformat(timespec='seconds')} — locataire {LOCATAIRE} : {qui_nom}")

    # ── Critère 1 : register ─────────────────────────────────────────────────────────────────────
    avant = int((DATA / "objets-avant").read_text().strip())
    debut = sh("docker", "inspect", conteneur, "-f", "{{.State.StartedAt}}")
    demarrage = datetime.fromisoformat(debut[:19] + "+00:00").timestamp()
    jdbc = jdbc_k3d("select table_namespace || '.' || table_name from iceberg_tables where catalog_name = 'graal' order by 1").splitlines()
    dire(f"   catalogue JDBC de k3d : {len(jdbc)} table(s) — {', '.join(jdbc)[:300]}")
    reg = rapport(conteneur, demarrage, inverse=False)
    apres = objets_rgw()
    ecartees = [f for f in reg["failures"] if ecartee(f)]
    vrais = [f for f in reg["failures"] if not ecartee(f)]
    critere("1. register : tables du JDBC de la pile A enregistrées dans Polaris", reg["registered"] + reg["unchanged"] > 0 and not vrais,
            f"{reg['registered']} enregistrée(s), {reg['updated']} mise(s) à jour, {reg['unchanged']} inchangée(s), "
            f"{len(ecartees)} écartée(s) (sans locataire dans CETTE base, ou métadonnées absentes du stockage), échecs {vrais}")
    for f in ecartees:
        dire("   écartée : " + f[:200])
    ligne = next((l for l in journal(conteneur, demarrage).splitlines() if "Polaris : enregistrement depuis le catalogue JDBC" in l), "")
    try:
        ligne = json.loads(ligne)["message"]
    except (ValueError, KeyError):
        pass
    critere("1. journal de graal-api : « Polaris : enregistrement depuis le catalogue JDBC »", bool(ligne), ligne[:160])
    critere("1. aucune copie : objets du bucket avant graal-api = après la passe", avant == apres, f"{avant} → {apres}")
    deux = rapport(conteneur, demarrage, inverse=False, apres=1)
    critere("1. rejeu : tout inchangé (même metadata_location des deux côtés)",
            deux["registered"] == 0 and deux["updated"] == 0 and not [f for f in deux["failures"] if not ecartee(f)],
            f"{deux['unchanged']} inchangée(s), échecs {[f[:300] for f in deux['failures'] if not ecartee(f)]}")

    autre_meta = jdbc_k3d(f"select metadata_location from iceberg_tables where table_namespace = '{AUTRE_NS}' "
                          f"and table_name = '{TABLE}'")
    if not autre_meta:
        raise SystemExit(f"{AUTRE_NS}.{TABLE} absente du JDBC de k3d : le témoin d'un autre locataire manque")

    # La référence en mode jdbc (Trino de la plateforme k3d, catalogue JDBC) : ce que le mode rest doit rendre.
    # L'entrepôt du POC : en mode jdbc, sa création joue `CREATE SCHEMA IF NOT EXISTS iceberg.t_energie_demo` sur le
    # Trino de la plateforme — le schéma existe déjà dans le JDBC de k3d (iceberg_namespace_properties) : rien ne change.
    ent = qui.trouver("/datawarehouses", "datawarehouse", name="entrepot-polaris-poc")
    if not ent:
        ent = qui.post("/datawarehouses", "datawarehouse", {"name": "entrepot-polaris-poc", "type": "managed", "options": {"type": "trino"},
                                                            "description": "preuve 2 ADR 0087 (dev/k3d/polaris/poc-k3d.py), supprimé à la fin"})
        menage["entrepot"] = ent["id"]
    requetes = {"count": f"SELECT count(*) FROM {TABLE}",
                "echantillon": f"SELECT * FROM {TABLE} ORDER BY 1, 2 LIMIT 5"}
    ref = {k: sql(qui, ent["id"], q) for k, q in requetes.items()}
    for k, (c, r) in ref.items():
        dire(f"   mode jdbc, {k} : {c} {str(lignes_de(r))[:160] if c == 200 else str(r)[:200]}")
    fiche_jdbc = fiche(qui, menage)
    dire(f"   mode jdbc, fiche du catalogue de graal : {fiche_jdbc}")

    # Le TÉMOIN d'un autre locataire dans Polaris : le namespace de `ml-demo` (locataire d'une AUTRE base de la
    # pile A, dont les tables sont dans le JDBC partagé de k3d) posé sous root avec une de ses tables
    # enregistrée — Trino (principal `trino`, CATALOG_MANAGE_CONTENT) peut la lire ; seul le contrôle EXPLAIN de
    # graal-api doit refuser au locataire de la lire. Base de Polaris jetable : rien n'est posé hors du POC.
    root = jeton_root(args.api)
    c1, _ = polaris("POST", "/api/catalog/v1/graal/namespaces", root, {"namespace": [AUTRE_NS]})
    c2, r2 = polaris("POST", f"/api/catalog/v1/graal/namespaces/{AUTRE_NS}/register", root,
                     {"name": TABLE, "metadata-location": autre_meta})
    dire(f"   témoin {AUTRE_NS}.{TABLE} posé sous root dans Polaris : namespace {c1}, register {c2} {'' if c2 == 200 else str(r2)[:200]}")

    # ── Critère 2 : mode rest ────────────────────────────────────────────────────────────────────
    api("rest")
    vu = {k: sql(qui, ent["id"], q) for k, q in requetes.items()}
    for k in requetes:
        (c0, r0), (c1, r1) = ref[k], vu[k]
        critere(f"2. rest : « {requetes[k]} » par graal-api → Trino rest → Polaris → identifiants vendus, comme en jdbc",
                c1 == 200 and c0 == 200 and lignes_de(r1) == lignes_de(r0),
                f"rest {c1} {str(lignes_de(r1) if c1 == 200 else r1)[:160]} ; jdbc {c0}")
    c, r = sql(qui, ent["id"], f"SELECT count(*) FROM iceberg.{AUTRE_NS}.{TABLE}")
    critere(f"2. rest : la table {AUTRE_NS}.{TABLE}, lisible par Trino, est refusée au locataire (contrôle EXPLAIN, toujours actif)",
            c in (400, 403), f"{c} {str(r)[:200]}")
    c, r = sql(qui, ent["id"], "SELECT schema_name FROM iceberg.information_schema.schemata")
    dire(f"   rest, schémas vus par le locataire (information_schema) : {c} {[x[0] for x in lignes_de(r)] if c == 200 else str(r)[:200]}")
    c, r = sql(qui, ent["id"], "SELECT current_user")
    dire(f"   rest, current_user (Trino) : {c} {lignes_de(r)[:1] if c == 200 else str(r)[:160]}")
    fiche_rest = fiche(qui, menage)
    critere("2. rest : fiche et historique de table du catalogue de graal lus dans Polaris, comme en jdbc",
            fiche_rest.get("fiche") == 200 and fiche_rest.get("historique") == 200 and fiche_rest.get("instantanes", 0) > 0
            and fiche_rest.get("ids") == fiche_jdbc.get("ids") and fiche_rest.get("colonnes") == fiche_jdbc.get("colonnes"),
            f"rest {fiche_rest} ; jdbc {fiche_jdbc}")

    # ── Critère 3 : un jeton Keycloak présenté directement à Polaris ─────────────────────────────
    kc = jeton_kc()
    c1, _ = polaris("GET", "/api/catalog/v1/config?warehouse=graal", kc)
    c2, _ = polaris("GET", "/api/management/v1/principals", kc)
    critere("3. Polaris refuse un jeton Keycloak du realm du locataire présenté directement", c1 == 401 and c2 == 401,
            f"catalogue {c1}, gestion {c2}")

    # ── Critère 4 : un run PyIceberg dans graal-run, jeton de run comme credential ────────────────
    run_ok = None
    identite = None
    if not args.sans_run:
        modele = qui.trouver("/jobs", "job", name=NOM_JOB) or next(
            (j for j in (qui.liste("/jobs", "job") or []) if j.get("identity_id")), None)
        if not modele:
            raise SystemExit("aucun job dans energie-demo : lancer le seed (dev/seed) d'abord")
        infra = qui.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
        identite = modele["identity_id"]
        affecter(ctx, menage, CATALOG_CONTRIBUTOR, "client", identite, "tenant", LOCATAIRE, "/catalog/edit")
        if menage["utilisateur"]:
            affecter(ctx, menage, ROLE_IDENTITY_USER, "user", menage["utilisateur"], "identity", identite, "/identity/use")
        env = {"PL_ATTENTE_S": str(args.attente), "PL_TABLE": TABLE_RUN, "PL_AUTRE_NS": AUTRE_NS, "PL_VOL_NS": "t_graal_admin",
               "PL_AUTRE_METADATA": autre_meta, "PL_GESTION_URL": f"http://{pl_ip}:8182/q/health"}
        script = (ICI / "jobs" / "job_polaris.py").read_bytes()
        empreinte = hashlib.sha256(script + json.dumps(env, sort_keys=True).encode()).hexdigest()[:8]
        nom = f"job_polaris_{args.attente}_{empreinte}"
        job = qui.trouver("/jobs", "job", name=nom)
        if not job:
            code, corps = _post_fichier_mesure(qui, "/libraries", "blobmetadata", "job_polaris.py", script)
            if code not in (200, 201):
                raise SystemExit(f"POST /libraries : {code} {str(corps)[:300]}")
            job = qui.post(f"/projects/{modele['project_id']}/jobs", "job", {
                "name": nom, "description": "preuve 2 ADR 0087 : PyIceberg sur Polaris, jeton de run comme credential",
                "identity_id": identite, "timeout_seconds": max(900, args.attente + 900), "max_retries": 0,
                "libraries": [{"type": "file", "key": corps[0]["key"]}], "secrets": [],
                "options": {"type": "python", "file": "job_polaris.py", "instance_type": "Standard_Development_D1_v1", "env": env},
            })
            menage["job"] = job
        if menage["utilisateur"]:
            affecter(ctx, menage, JOB_CONTRIBUTOR, "user", menage["utilisateur"], "job", job["id"], "/run/create")
        code, run = qui.statut("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "preuve 2 ADR 0087", "infrastructure_id": infra["id"]})
        if code not in (200, 201, 202):
            raise SystemExit(f"POST /jobs/{job['id']}/runs : {code} {str(run)[:300]}")
        t0, etat = time.monotonic(), "?"
        while time.monotonic() - t0 < args.attente + 900:
            lu = qui.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
            etat = str(lu.get("status") or "?").lower()
            if etat in FINAUX:
                break
            time.sleep(10)
        log_run = sh("kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run['id']}",
                     "--all-containers", "--tail", "300")
        preuves = [l for l in log_run.splitlines() if l.startswith("PREUVE")]
        for l in preuves:
            dire("   " + l)
        if not preuves:
            dire("   (aucune ligne PREUVE dans le journal du run ; fin du journal) " + log_run[-800:])
        run_ok = critere(f"4. run PyIceberg de graal-run (attente {args.attente} s) « {etat} »",
                         etat in ("complete", "completed") and bool(preuves) and not any("ÉCHEC" in l for l in preuves),
                         f"{time.monotonic() - t0:.0f} s, run {run['id']}")
        rouge = [l for l in preuves if "ROUGE" in l]
        critere("4. critère ROUGE fermé par Polaris (location sous t_graal_admin/, register et lecture d'un objet de t_ml_demo)",
                bool(rouge) and all(l.startswith("PREUVE ok") for l in rouge), f"{len(rouge)} tentative(s)")

    # ── Critère 5 : principaux et rôles projetés ─────────────────────────────────────────────────
    root = jeton_root(args.api)   # un jeton de 5 min : re-signé ici
    c, corps = polaris("GET", "/api/management/v1/principals", root)
    noms = [x.get("name") for x in (corps or {}).get("principals", [])] if isinstance(corps, dict) else []
    dire(f"   principaux de Polaris ({c}) : {noms}")
    projetes = {}
    for n in noms:
        if n.startswith(f"{LOCATAIRE}~"):
            c2, r2 = polaris("GET", f"/api/management/v1/principals/{n}/principal-roles", root)
            projetes[n] = sorted(x.get("name") for x in (r2 or {}).get("roles", [])) if isinstance(r2, dict) else [c2]
    dire(f"   rôles de principal des principaux de {LOCATAIRE} : {projetes}")
    c3, r3 = polaris("GET", f"/api/management/v1/catalogs/graal/catalog-roles/{NS}__edit/grants", root)
    dire(f"   grants du rôle de catalogue {NS}__edit ({c3}) : {json.dumps(r3)[:400]}")
    attendu = f"{LOCATAIRE}~{identite}" if identite else None
    ok5 = c == 200 and (attendu in projetes if attendu else bool(projetes)) and any(
        f"{NS}__edit" in r for r in projetes.values()) and c3 == 200
    critere("5. principal du run et rôles projetés dans Polaris (GET …/principals/<t>~<id>/principal-roles sous root)", ok5,
            f"{attendu} → {projetes.get(attendu) if attendu else projetes}")

    # Trino a pu voir son jeton (10 min) expirer pendant le run : il redemande par client_credentials.
    c, r = sql(qui, ent["id"], requetes["count"])
    critere("2. rest : Trino lit encore après le run (jeton du client trino-catalog renouvelé)", c == 200, f"{c} {str(lignes_de(r))[:80]}")

    # ── Critère 6 : retour arrière — réconciliation inverse vers le catalogue JDBC ────────────────
    if run_ok:
        t = api("reverse")
        inv = rapport(conteneur, t, inverse=True)
        critere("6. reverse : la table écrite par le run après la bascule entre dans le catalogue JDBC",
                (inv["registered"] + inv["updated"]) >= 1 and not [f for f in inv["failures"] if "sans locataire" not in f],
                json.dumps(inv, ensure_ascii=False))
        dans_jdbc = jdbc_k3d(f"select metadata_location from iceberg_tables where table_namespace = '{NS}' and table_name = '{TABLE_RUN}'")
        dire(f"   JDBC de k3d, {NS}.{TABLE_RUN} : {dans_jdbc or 'absente'}")
        # La ligne ajoutée au JDBC de k3d désigne le RGW du POC : retirée, le catalogue partagé reste propre — APRÈS
        # avoir sorti graal-api du mode reverse, sans quoi sa passe suivante la remet (mesuré le 2026-10-23 : ligne
        # supprimée, puis réécrite une minute plus tard). poc-k3d.sh down la retire aussi, graal-api arrêté.
        api("register")
        dire("== nettoyage du JDBC de k3d : " + jdbc_k3d(
            f"delete from iceberg_tables where table_namespace = '{NS}' and table_name in ('{TABLE_RUN}', 'vol_polaris_run', 'vol_polaris_register')"))
        critere("6. ligne du run retirée du JDBC de k3d", not jdbc_k3d(
            f"select 1 from iceberg_tables where table_namespace = '{NS}' and table_name = '{TABLE_RUN}'"))

    # ── Critère 7 : empreinte ───────────────────────────────────────────────────────────────────
    dire("== empreinte (docker stats) : " + sh("docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",
                                                "pl-k3d-polaris", "pl-k3d-pg", "pl-k3d-trino", conteneur).replace("\n", " | "))

    return qui


if __name__ == "__main__":
    raise SystemExit(main())
