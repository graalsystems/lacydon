# SPDX-License-Identifier: Apache-2.0
"""Polaris 1.8.0 dans la configuration que le chart rendra (ADR 0087) — on MESURE :

    dev/k3d/catalogue-alternatives/sonde.sh polaris-prod

- persistance PostgreSQL (`relational-jdbc`), schéma créé d'avance, amorce par l'outil d'administration ;
- authentification EXTERNE SEULE : aucun secret de Polaris nulle part, graal-api l'administre sous le
  principal `root` avec un jeton qu'il signe lui-même (émetteur imité par emetteur.py) ;
- la projection du RBAC de graal telle que graal-api l'écrira : par locataire, trois rôles de catalogue
  (lecture, édition, suppression) sur `t_<locataire>`, trois rôles de principal, des principaux
  `<locataire>~<id>` qui reçoivent les rôles de leurs droits ;
- le principal de plateforme `trino-catalog`.
Chaque ligne dit ce qui est OBSERVÉ.
"""
import os, time, uuid

import requests

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
ISS_HOST = "http://127.0.0.1:18555"
CAT = "graal"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
PRIVILEGES = {
    "read": ["NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA", "VIEW_READ_PROPERTIES"],
    "edit": ["NAMESPACE_CREATE", "TABLE_CREATE", "TABLE_WRITE_DATA", "VIEW_CREATE", "VIEW_WRITE_PROPERTIES"],
    "delete": ["TABLE_DROP", "VIEW_DROP"],
}
ETAPE = os.environ.get("PROBE_STEP", "1")


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def court(r):
    return f"{r.status_code} {r.text[:200]}"


def jeton(sub):
    return requests.get(f"{ISS_HOST}/mint/{sub}", params={"aud": "polaris", "roles": "PRINCIPAL_ROLE:ALL"}).json()["access_token"]


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json"}


root = jeton("root")
M, C = f"{PO}/api/management/v1", f"{PO}/api/catalog/v1/{CAT}"

if ETAPE == "2":
    # Après redémarrage du conteneur Polaris : l'état est dans PostgreSQL.
    dire("après redémarrage : catalogue graal", requests.get(f"{M}/catalogs/{CAT}", headers=H(root)).status_code)
    dire("après redémarrage : tables de t_energie_demo (jeton de A)",
         court(requests.get(f"{C}/namespaces/t_energie_demo/tables", headers=H(jeton("energie-demo~u-a")))))
    dire("jeton interne de root (client_credentials) en mode external", court(requests.post(
        f"{PO}/api/catalog/v1/oauth/tokens", data={"grant_type": "client_credentials", "client_id": "root", "client_secret": "x", "scope": "PRINCIPAL_ROLE:ALL"})))
    raise SystemExit(0)

dire("jeton OIDC de graal-api sous le principal root (amorcé par l'outil) : liste des catalogues",
     court(requests.get(f"{M}/catalogs", headers=H(root))))
storage = {"storageType": "S3", "allowedLocations": ["s3://graal-iceberg/"], "roleArn": "arn:aws:iam:::role/graal-iceberg-tenant",
           "region": "us-east-1", "endpoint": "http://127.0.0.1:7480", "endpointInternal": "http://10.231.77.10:7480",
           "stsEndpoint": "http://10.231.77.10:7480", "pathStyleAccess": True, "kmsUnavailable": True}
r = requests.post(f"{M}/catalogs", headers=H(root), json={"catalog": {
    "name": CAT, "type": "INTERNAL",
    "properties": {"default-base-location": "s3://graal-iceberg/", "polaris.config.drop-with-purge.enabled": "true"},
    "storageConfigInfo": storage}})
dire("catalogue graal, base s3://graal-iceberg/ (les namespaces tombent sur t_<locataire>/)", court(r))
dire("rôles de catalogue créés d'office", [x["name"] for x in requests.get(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root)).json().get("roles", [])])


def locataire(loc):
    ns = f"t_{loc.replace('-', '_')}"
    requests.post(f"{C}/namespaces", headers=H(root), json={"namespace": [ns], "properties": {"graal.tenant": loc}})
    for right, privs in PRIVILEGES.items():
        cr, pr = f"{ns}__{right}", f"{ns}__{right}"
        requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root), json={"catalogRole": {"name": cr}})
        for p in privs:
            requests.put(f"{M}/catalogs/{CAT}/catalog-roles/{cr}/grants", headers=H(root),
                         json={"grant": {"type": "namespace", "namespace": [ns], "privilege": p}})
        requests.post(f"{M}/principal-roles", headers=H(root), json={"principalRole": {"name": pr}})
        requests.put(f"{M}/principal-roles/{pr}/catalog-roles/{CAT}", headers=H(root), json={"catalogRole": {"name": cr}})
    return ns


def membre(loc, user, rights):
    ns, sub = f"t_{loc.replace('-', '_')}", f"{loc}~{user}"
    requests.post(f"{M}/principals", headers=H(root), json={"principal": {"name": sub}})
    for right in rights:
        requests.put(f"{M}/principals/{sub}/principal-roles", headers=H(root), json={"principalRole": {"name": f"{ns}__{right}"}})
    return sub


nsA = locataire("energie-demo")
nsB = locataire("autre")
dire("namespace t_energie_demo : emplacement", requests.get(f"{C}/namespaces/{nsA}", headers=H(root)).json().get("properties", {}).get("location"))
lecteur = membre("energie-demo", "lecteur", ["read"])
editeur = membre("energie-demo", "u-a", ["read", "edit"])
proprio = membre("energie-demo", "owner", ["read", "edit", "delete"])
tL, tE, tP = jeton(lecteur), jeton(editeur), jeton(proprio)

dire("éditeur : création d'une table", court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tE), json={"name": "ventes", "schema": SCHEMA})))
dire("grants posés d'office sur la table créée (rôles de catalogue)", {
    x["name"]: [g for g in requests.get(f"{M}/catalogs/{CAT}/catalog-roles/{x['name']}/grants", headers=H(root)).json().get("grants", [])
                if g.get("type") == "table"]
    for x in requests.get(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root)).json().get("roles", [])})
dire("lecteur : liste des tables", court(requests.get(f"{C}/namespaces/{nsA}/tables", headers=H(tL))))
dire("lecteur : chargement de la table", requests.get(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tL)).status_code)
dire("lecteur : création d'une table (refus attendu)", requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tL), json={"name": "x", "schema": SCHEMA}).status_code)
dire("éditeur : DROP de la table (refus attendu)", requests.delete(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tE)).status_code)
dire("éditeur : propriété graal.tenant du namespace réécrite (refus attendu)", requests.post(
    f"{C}/namespaces/{nsA}/properties", headers=H(tE), json={"removals": [], "updates": {"graal.tenant": "autre"}}).status_code)
dire("éditeur : sous-namespace p_x", court(requests.post(f"{C}/namespaces", headers=H(tE), json={"namespace": [nsA, "p_x"], "properties": {}})))
dire("éditeur : table dans le sous-namespace", requests.post(f"{C}/namespaces/{nsA}%1Fp_x/tables", headers=H(tE), json={"name": "y", "schema": SCHEMA}).status_code)
dire("propriétaire : DROP de la table", requests.delete(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tP)).status_code)
dire("éditeur : liste des tables de t_autre (refus attendu)", requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(tE)).status_code)
dire("éditeur : liste des namespaces (filtrée ?)", court(requests.get(f"{C}/namespaces", headers=H(tE))))
dire("rôles de principal de l'éditeur", [x["name"] for x in requests.get(f"{M}/principals/{editeur}/principal-roles", headers=H(root)).json().get("roles", [])])
dire("principaux du rôle t_energie_demo__edit", court(requests.get(f"{M}/principal-roles/{nsA}__edit/principals", headers=H(root))))
r = requests.delete(f"{M}/principals/{editeur}/principal-roles/{nsA}__edit", headers=H(root))
dire("retrait du rôle d'édition à l'éditeur", r.status_code)
dire("éditeur, après retrait : création d'une table (refus attendu)",
     requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(jeton(editeur)), json={"name": "z", "schema": SCHEMA}).status_code)

# Trino : principal de plateforme.
requests.post(f"{M}/principals", headers=H(root), json={"principal": {"name": "trino-catalog"}})
requests.post(f"{M}/principal-roles", headers=H(root), json={"principalRole": {"name": "graal_trino"}})
requests.put(f"{M}/principals/trino-catalog/principal-roles", headers=H(root), json={"principalRole": {"name": "graal_trino"}})
requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root), json={"catalogRole": {"name": "graal_trino"}})
requests.put(f"{M}/principal-roles/graal_trino/catalog-roles/{CAT}", headers=H(root), json={"catalogRole": {"name": "graal_trino"}})
g = requests.put(f"{M}/catalogs/{CAT}/catalog-roles/graal_trino/grants", headers=H(root), json={"grant": {"type": "catalog", "privilege": "CATALOG_MANAGE_CONTENT"}})
dire("trino-catalog : CATALOG_MANAGE_CONTENT", g.status_code)
dire("trino-catalog : liste des namespaces", court(requests.get(f"{C}/namespaces", headers=H(jeton("trino-catalog")))))
dire("trino-catalog : création d'un principal (refus attendu)",
     requests.post(f"{M}/principals", headers=H(jeton("trino-catalog")), json={"principal": {"name": "pirate"}}).status_code)
dire("utilisateur : création d'un principal (refus attendu)",
     requests.post(f"{M}/principals", headers=H(tP), json={"principal": {"name": "pirate2"}}).status_code)
dire("utilisateur : s'ajoute un rôle (refus attendu)",
     requests.put(f"{M}/principals/{lecteur}/principal-roles", headers=H(tL), json={"principalRole": {"name": f"{nsA}__delete"}}).status_code)
print(f"== fin ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
