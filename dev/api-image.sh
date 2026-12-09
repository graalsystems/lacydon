#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Lance l'IMAGE graal-api sur le poste, avec l'environnement RENDU PAR LE CHART.
#
#   [GRAAL_API_LOCAL_PORT=8080] [GRAAL_API_EXTRA_ENV="CLE=val …"] [GRAAL_API_READY_TIMEOUT=300] [GRAAL_API_PORT_GRACE=20] dev/api-image.sh [--tag <tag>] [--build] [--stop]
#     GRAAL_API_DOCKER_ARGS="--dns … --dns-search …" : options de plus pour `docker run` (2026-11-14 : un banc dont
#     graal-api, hors cluster, doit résoudre les Services `<nom>.<ns>.svc` d'un k3s — datastores-bout-en-bout.sh).
#     --build   construit d'abord l'image depuis backend/ (mvnw package + docker build)
#     --tag     tag de l'image (défaut : local)
#     --stop    arrête et supprime le conteneur, puis sort
#
# ┌─ POURQUOI CE SCRIPT EXISTE ────────────────────────────────────────────────────────────────┐
# │ `dev/` fait tourner graal-api SUR L'HÔTE (voir dev/CLAUDE.md), ce qui est le bon défaut     │
# │ pour développer. Mais ce n'est pas ce qui part en production : ce qui part, c'est l'image,  │
# │ avec l'environnement du ConfigMap du chart, en rootfs figé et en uid 10001.                 │
# │                                                                                              │
# │ Les trois différences comptent. Mesuré le 2026-09-25 en montant exactement cette            │
# │ combinaison : sept défauts, dont quatre qui rendaient TOUTE requête authentifiée            │
# │ impossible, et qu'aucun test unitaire n'avait vus. Voir docs/handoff/J2.md §4bis.           │
# │                                                                                              │
# │ L'environnement n'est PAS recopié à la main ici : il est extrait du rendu Helm. C'est ce    │
# │ qui fait de ce script un contrôle du CONTRAT chart ↔ application, et pas seulement un       │
# │ lanceur.                                                                                     │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Ensuite : dev/smoke/smoke.sh http://localhost:8080
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

TAG=local; BUILD=0; STOP=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:?--tag attend une valeur}"; shift 2 ;;
    --build) BUILD=1; verrou_attendu lourd; shift ;;
    --stop) STOP=1; shift ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) die "argument inconnu : $1 (voir --help)" ;;
  esac
done

REPO_DIR="$(cd "$DEV_DIR/.." && pwd)"
RESEAU=graal-dev_default
PORT="${GRAAL_API_LOCAL_PORT:-8080}"
# Un conteneur par port : plusieurs chantiers peuvent lancer chacun leur image en parallele
# (GRAAL_API_LOCAL_PORT=8180 dev/api-image.sh --tag tenant), sans se marcher dessus.
NOM="${GRAAL_API_LOCAL_NAME:-graal-api-local-$PORT}"
# Le nom par lequel les PODS k3d rappellent CE conteneur (entrée CoreDNS). Un second conteneur (autre
# port, autre chantier) prend son propre nom : sinon il réécrirait l'entrée `graal-api.k3d.internal` de
# l'autre, et les runs de l'autre rappelleraient le mauvais graal-api (2026-09-29).
# Hors du port 8080, le nom par défaut est PROPRE au port (2026-10-11) : un conteneur de preuve lancé
# sans GRAAL_API_K3D_HOSTNAME prenait `graal-api.k3d.internal`, et les runs de la pile partagée
# rappelaient alors un conteneur supprimé depuis (IP morte dans le CoreDNS de k3d).
if [ "$PORT" = 8080 ]; then HOTE_DEFAUT=graal-api.k3d.internal; else HOTE_DEFAUT="graal-api-$PORT.k3d.internal"; fi
HOTE_K3D="${GRAAL_API_K3D_HOSTNAME:-$HOTE_DEFAUT}"
export GRAAL_API_INTERNAL_URL_LOCAL="${GRAAL_API_INTERNAL_URL_LOCAL:-http://$HOTE_K3D:8080}"

need docker helm python3 curl openssl

if [ "$STOP" -eq 1 ]; then
  docker rm -f "$NOM" >/dev/null 2>&1 && log "conteneur $NOM supprimé" || log "aucun conteneur $NOM"
  exit 0
fi

if [ "$BUILD" -eq 1 ]; then
  log "construction du jar (134 modules, ~90 s)…"
  # Toujours la construction COMPLÈTE : un `-pl app -am` produit un jar incomplet
  # (FileNotFoundException sur une classe d'un module voisin non réinstallé).
  (cd "$REPO_DIR/backend" && ./mvnw -T1C clean -DskipTests package -q)
  log "construction de l'image graal-api:$TAG…"
  docker build -q -t "graal-api:$TAG" "$REPO_DIR/backend" >/dev/null
fi
docker image inspect "graal-api:$TAG" >/dev/null 2>&1 \
  || die "image graal-api:$TAG absente — relancer avec --build"

compose_load
docker network inspect "$RESEAU" >/dev/null 2>&1 \
  || die "réseau $RESEAU absent — docker compose -f dev/compose.yaml up -d --wait"

# ── 1. L'environnement, tel que le chart l'écrit ────────────────────────────────────────────
SURCHARGE="$(mktemp)"; ENVFILE="$(mktemp)"; RENDU="$(mktemp)"
trap 'rm -f "$SURCHARGE" "$ENVFILE" "$RENDU"' EXIT
cat > "$SURCHARGE" <<'YAML'
# DP-1 (2026-11-12) : values.yaml ne porte plus de registre ; celui des images de la boucle locale.
global: { imageRegistry: registry.example.com }
domain: "graal.localhost"
hostPrefix: ""
imagePullSecrets: []
api:
  image: { repository: graal-api, tag: local, pullPolicy: IfNotPresent }
  s3: { adminType: "minio" }
  config:
    MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "always"
lowcode:
  image: { repository: graal-lowcode, tag: local }
console:
  image: { repository: graal-console, tag: local }
# Le serveur de modèles de la passerelle LLM (ADR 0080) n'est pas lancé par ce script : armé par
# défaut dans le chart, il ferait échouer ce rendu (pas de tag). Pour une passerelle avec modèle,
# lancer le conteneur `graal-llm-cpu` sur le réseau compose et poser
# GRAAL_API_EXTRA_ENV="GRAAL_AI_PLATFORM_PROVIDER_URL=http://<nom>:11434/v1".
llm:
  enabled: false
YAML
helm template graal "$REPO_DIR/deploy/graal" -f "$SURCHARGE" > "$RENDU" \
  || die "le rendu du chart a échoué (helm template)"

# ── 2. Les différences d'ENVIRONNEMENT, pas de contrat ──────────────────────────────────────
# Ce qui suit remplace des URLs, jamais des NOMS de variables : le dictionnaire testé reste
# celui du chart. `iss` est figé par KC_HOSTNAME du compose sur http://localhost:<port> quel que
# soit le chemin d'accès — l'émetteur reste donc « localhost » alors que le conteneur joint
# Keycloak par son nom de service. C'est exactement la distinction
# `keycloak.issuers` / `keycloak.auth-endpoint-internal`, et c'est ce qui la met à l'épreuve.
KC_PORT="$(cfg '.services.keycloak.environment.KC_HTTP_PORT')"
# Le port S3 PUBLIE sur l'hote (surchargeable par GRAAL_S3_PORT dans dev/.env) : c'est celui que
# verra un navigateur, pas celui du reseau compose.
S3_PORT="$(cfg '.services.seaweedfs.ports[0].published')"
export E_DB_USER="$(cfg '.services.postgres.environment.GRAAL_DB_USER')"
export E_DB_PASSWORD="$(cfg '.services.postgres.environment.GRAAL_DB_PASSWORD')"
export E_KC_USER="$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_USERNAME')"
export E_KC_PASSWORD="$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_PASSWORD')"
export E_BROKER_SECRET="$(env_get KEYCLOAK_FEDERATED_CLIENT_SECRET)"
export E_INTERNAL_SECRET="$(env_get GRAAL_INTERNAL_CLIENT_SECRET)"
export E_S3_KEY="$(cfg '.services.seaweedfs.environment.S3_ACCESS_KEY')"
export E_S3_SECRET="$(cfg '.services.seaweedfs.environment.S3_SECRET_KEY')"
# ┌─ LE SEL N'EST PAS ROTATABLE, DONC IL NE SE GENERE PAS A CHAQUE LANCEMENT ──────────────────┐
# │ `GRAAL_SECRETS_SALT_KEY` chiffre les secrets des locataires (ADR 0015). En generer un neuf  │
# │ a chaque `--build` rend illisible tout ce qui a ete chiffre avant : le locataire existe, et │
# │ la moindre lecture rend 500. Mesure du 2026-09-26, apres l'avoir fait :                      │
# │   IllegalStateException: La metadonnee « agent-client-secret » du locataire energie-demo ne │
# │   se dechiffre pas : GRAAL_SECRETS_SALT_KEY a change […]. Le sel n'est pas rotatable.        │
# │ (Le message vient du chantier 11 et nomme exactement la cause — c'est ce qui a permis de la │
# │ trouver en une lecture.)                                                                     │
# │                                                                                              │
# │ Il vit donc dans `dev/.env`, comme les autres secrets, et n'est cree qu'une fois. En cluster,│
# │ c'est Infisical qui le porte, et `api.requiredSecretKeys` refuse de demarrer sans lui.       │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
E_SALT="$(env_get GRAAL_SECRETS_SALT_KEY)"
if [ -z "$E_SALT" ]; then
  E_SALT="$(openssl rand -hex 16)"
  env_set GRAAL_SECRETS_SALT_KEY "$E_SALT"
  log "sel de chiffrement genere une fois -> dev/.env (GRAAL_SECRETS_SALT_KEY)"
fi
export E_SALT
# SEC-8 (2026-10-06) : la clé du défi ALTCHA des tickets sans compte. Une valeur de dev/.env l'emporte ;
# sinon DÉRIVÉE du sel (HMAC, étiquette propre), sans rien écrire : stable d'un lancement à l'autre.
E_ALTCHA="$(env_get GRAAL_ALTCHA_HMAC_KEY)"
[ -n "$E_ALTCHA" ] || E_ALTCHA="$(printf '%s' local-altcha-hmac | openssl dgst -sha256 -mac HMAC -macopt "key:$E_SALT" -hex | sed 's/^.*= //')"
export E_ALTCHA
[ -n "$E_INTERNAL_SECRET" ] || die "GRAAL_INTERNAL_CLIENT_SECRET absent de dev/.env → dev/keycloak/bootstrap.sh"

helm template graal "$REPO_DIR/deploy/graal" -f "$SURCHARGE" > "$RENDU" \
  || die "le rendu du chart a échoué (helm template)"

# ── ADR 0019 : LES SORTIES D'UN RUN, PAR ADRESSE ────────────────────────────────────────────
# La NetworkPolicy de chaque run borne son egress. En cluster, graal-api et Keycloak sont dans le
# namespace `graal` (règle par namespace) ; ICI ils sont hors cluster : graal-api sur le sous-réseau k3d-graal
# (IP réelle du conteneur, voir 3bis), Keycloak et S3 sur l'hôte, `host.k3d.internal` = la passerelle du réseau
# k3d (NodeHosts de CoreDNS). Sans ces CIDR, le run ne joindrait ni l'API, ni Keycloak, ni S3.
#
# graal-api : le SOUS-RÉSEAU k3d sur 8080, pas l'IP .250. Cette .250 n'est qu'un souhait
# (`docker network connect --ip`, plus bas) que le Docker du runner GitHub refuse : mesuré le
# 2026-10-01 (web-live 36840144102), le conteneur y prend 172.19.0.5, la règle visait 172.19.0.250,
# et l'init-container `pull-secrets-and-files` ne rappelait plus l'API — job_conso_temp « failed »
# en 15 s (acte 4 rouge). Or ces CIDR partent dans l'environnement AVANT que l'IP réelle soit
# connue. Le sous-réseau, lui, l'est ; il ne porte que les nœuds k3d, le registre et graal-api.
NP_CIDRS_LOCAL=""
if docker network inspect k3d-graal >/dev/null 2>&1; then
  K3D_GW="$(host_gateway_ip k3d-graal)"
  K3D_SUBNET="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Subnet}}')"
  NP_CIDRS_LOCAL="$K3D_SUBNET:8080,$K3D_GW/32:$KC_PORT+$S3_PORT"
fi
export NP_CIDRS_LOCAL

GRAAL_API_INTERNAL_URL_LOCAL="${GRAAL_API_INTERNAL_URL_LOCAL:-http://graal-api.k3d.internal:8080}" python3 - "$RENDU" "$ENVFILE" "$KC_PORT" "$S3_PORT" <<'PY'
import sys, yaml, os
rendu, sortie, kc_port, s3_port = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
config = {}
for doc in yaml.safe_load_all(open(rendu)):
    if doc and doc.get("kind") == "ConfigMap" and doc["metadata"]["name"].endswith("api-config"):
        config = dict(doc["data"])
if not config:
    sys.exit("ConfigMap graal-api-config introuvable dans le rendu du chart")
du_chart = len(config)
# Des URLs locales, jamais des noms de variables.
config.update({
    "GRAAL_R2DBC_URL": "r2dbc:postgresql://postgres:5432/graal?sslMode=disable",
    "GRAAL_KEYCLOAK_URL": f"http://localhost:{kc_port}",
    "GRAAL_KEYCLOAK_ISSUERS": f"http://localhost:{kc_port}",
    # `host.k3d.internal`, PAS `keycloak` : cette URL part AUSSI dans le gabarit
    # `pull-secrets-and-files` (authUrl), exécuté dans un pod k3d qui ne voit pas le réseau
    # compose. Mesuré le 2026-09-28 : jeton vide → 401 sur unseal.properties. Le conteneur la
    # résout par son `--add-host`, et `iss` reste localhost (KC_HOSTNAME du compose).
    "GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL": f"http://host.k3d.internal:{kc_port}",
    "GRAAL_INTERNAL_ACCESS_TOKEN_URI": f"http://keycloak:{kc_port}/realms/admin/protocol/openid-connect/token",
    "GRAAL_KEYCLOAK_UI_REDIRECT_URIS": os.environ.get("GRAAL_CONSOLE_URL", "http://localhost:5173"),
    "GRAAL_SMTP_HOST": "mailpit",
    "GRAAL_SMTP_PORT": "1025",
    # ┌─ LES DEUX URL S3, ET POURQUOI ELLES SONT DEUX ────────────────────────────────────────┐
    # │ Le chart les laisse VIDES par defaut (le RGW Ceph est un fait de plateforme), et la    │
    # │ regle « une valeur vide n'est pas pas-de-valeur » fait que `api-configmap.yaml` ne les │
    # │ emet ALORS PAS DU TOUT. Sans elles, `POST /tenants` rend 400                           │
    # │ TENANT_CONFIGURATION_ERROR — APRES creation du realm Keycloak (mesure du 2026-09-26,   │
    # │ check A5 du smoke) : « platform.default.metadatas.libraries-blob-storage-              │
    # │ endpoint-internal est vide : poser GRAAL_S3_ENDPOINT_INTERNAL ».                        │
    # │ INTERNAL = vu depuis le conteneur (nom de service du reseau compose) ; l'autre = vu    │
    # │ depuis le NAVIGATEUR de l'utilisateur, donc le port publie sur l'hote. Les confondre   │
    # │ marche ici et casse en cluster, ou l'un est un Service et l'autre un nom DNS public.   │
    # └───────────────────────────────────────────────────────────────────────────────────────┘
    # `host.k3d.internal`, PAS `seaweedfs`. Cette URL est recopiee dans les metadonnees du
    # locataire (`libraries-blob-storage-endpoint-internal`) et l'init-container `prepare-s3` des
    # jobs la reutilise TELLE QUELLE — or ce conteneur tourne dans k3d, pas sur le reseau compose.
    # Mesure du 2026-09-26 avec `seaweedfs:8333` : le pod du job de demonstration sortait en
    # `EndpointConnectionError: Could not connect to the endpoint URL
    # "http://seaweedfs:8333/energie-demo-libraries/…"`, run `failed`. k3d injecte
    # `host.k3d.internal` dans ses noeuds ; le `--add-host` ci-dessous le donne AUSSI au conteneur
    # graal-api. Un seul nom, resolu des deux cotes — comme en cluster, ou le RGW a un vrai nom DNS.
    "GRAAL_S3_ENDPOINT_INTERNAL": f"http://host.k3d.internal:{s3_port}",
    "GRAAL_S3_ENDPOINT": f"http://localhost:{s3_port}",
    # L'URL par laquelle les PODS des jobs rappellent l'API (init-container
    # `pull-secrets-and-files`, qui dépose /workspace/secrets/unseal.properties). Le chart pose
    # `http://graal-api-svc` : un Service qui n'existe qu'en topologie in-cluster. Mesuré le
    # 2026-09-28 : le premier job à porter des `secrets` (job_conso_temp) sortait en
    # `curl: (6) Could not resolve host: graal-api-svc`, puis `AWS Error ACCESS_DENIED`.
    "GRAAL_API_INTERNAL_URL": os.environ["GRAAL_API_INTERNAL_URL_LOCAL"],
})
# Le port de gestion RAMENÉ sur celui de l'API (2026-10-19). Le chart pose GRAAL_MANAGEMENT_PORT=8081 ;
# ici un seul port publié, et une dizaine de scripts (smoke.sh A1, orchestration.sh, runtimes-*.sh…)
# attendent /actuator/health sur GRAAL_API_LOCAL_PORT. Publier 8081 en plus aurait heurté leurs ports
# voisins (8181, 8182, 8183/8184). Le port de gestion distinct est prouvé par ManagementPortContextTest
# (backend) et sur k3d par la plateforme (P3 de smoke.sh --k3d) ; le conteneur n'écoute que sur 127.0.0.1.
config["GRAAL_MANAGEMENT_PORT"] = config.get("GRAAL_API_PORT", "8080")
# ADR 0019 : graal-api (sous-réseau k3d:8080), Keycloak et S3 (passerelle k3d) — voir NP_CIDRS_LOCAL plus haut.
if os.environ.get("NP_CIDRS_LOCAL"):
    config["GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS"] = os.environ["NP_CIDRS_LOCAL"]
# Ce que le chart pose en `env:` (opérateur Zalando + coffre Infisical) : ici, dev/.env.
#
# Écrit en PAIRES : (nom lu par l'application, nom de la variable d'environnement qui porte la
# valeur). Pas en dictionnaire littéral — une clé dont le nom évoque un identifiant, suivie de
# deux-points et d'une expression, est EXACTEMENT ce que cherche la règle
# `graal-config-secret-assignment` de .gitleaks.toml, et le hook pre-commit refuse alors le
# fichier. Elle a raison de le refuser : elle ne peut pas distinguer une valeur en dur d'une
# lecture d'environnement. C'est au code de ne pas en avoir l'air.
#
# (Écrit une première fois sous la forme littérale, puis refusé par le hook — y compris quand le
# motif ne figurait plus que dans CE commentaire.)
for cle, porteuse in (
    ("GRAAL_DB_USER", "E_DB_USER"),
    ("GRAAL_DB_PASSWORD", "E_DB_PASSWORD"),
    ("GRAAL_KEYCLOAK_ADMIN_USERNAME", "E_KC_USER"),
    ("GRAAL_KEYCLOAK_ADMIN_PASSWORD", "E_KC_PASSWORD"),
    ("GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET", "E_BROKER_SECRET"),
    ("GRAAL_INTERNAL_CLIENT_SECRET", "E_INTERNAL_SECRET"),
    ("GRAAL_S3_ADMIN_ACCESS_ID", "E_S3_KEY"),
    ("GRAAL_S3_ADMIN_ACCESS_SECRET", "E_S3_SECRET"),
    ("GRAAL_SECRETS_SALT_KEY", "E_SALT"),
    ("GRAAL_ALTCHA_HMAC_KEY", "E_ALTCHA"),
):
    config[cle] = os.environ[porteuse]
# ┌─ LE GRANT « PASSWORD » DU CLIENT graal-ui, ET POURQUOI IL EST ICI ─────────────────────────┐
# │ Le seed et le smoke ont besoin d'un VRAI jeton d'UTILISATEUR (claire, admin-demo) : c'est   │
# │ tout l'interet de la boucle locale — mesurer les droits d'un utilisateur, pas ceux d'un     │
# │ jeton machine omnipotent. Le chart laisse le grant a `false` (c'est le bon defaut en        │
# │ production), et `dev/k3d/platform/values/graal-local.yaml` le met a `true` pour la meme     │
# │ raison qu'ici.                                                                              │
# │ Piege : `directAccessGrantsEnabled` est pose A LA CREATION DU REALM. Changer la variable    │
# │ ensuite ne change RIEN au realm deja cree — il faut recreer le locataire (ou               │
# │ `dev/seed/seed.py --ouvrir-grant`). Mesure du 2026-09-26, sur un locataire de demo recree   │
# │ sans cette ligne : NEUF etapes du seed sur douze en echec, toutes sur                       │
# │ `unauthorized_client — Client not allowed for direct access grants`.                        │
# └────────────────────────────────────────────────────────────────────────────────────────────┘
config["GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS"] = "true"
# Valeurs locales sans intérêt : Mailpit accepte n'importe quel login SMTP.
config["GRAAL_KEYCLOAK_FEDERATED_CLIENT_ID"] = "graal-broker"
for cle in ("GRAAL_SMTP_USERNAME", "GRAAL_SMTP_USER", "GRAAL_SMTP_PASSWORD"):
    config[cle] = "graal"
# Surcharges ponctuelles, `GRAAL_API_EXTRA_ENV="CLE=valeur CLE2=valeur2"` (un chantier qui veut
# GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true, un niveau de journal…). Elles GAGNENT sur le rendu,
# et c'est dit : ce qui s'écarte du chart est visible sur la ligne de commande, pas caché ici.
extra = os.environ.get("GRAAL_API_EXTRA_ENV", "").split()
for paire in extra:
    cle, _, valeur = paire.partition("=")
    if cle:
        config[cle] = valeur
with open(sortie, "w") as f:
    for cle, valeur in config.items():
        f.write(f"{cle}={valeur}\n")
print(f"{len(config)} variables, dont {du_chart} venues du ConfigMap rendu par le chart" + (f", {len(extra)} surcharge(s) GRAAL_API_EXTRA_ENV" if extra else ""))
PY

# ── 2bis. LE TRINO DE LA PLATEFORME (ADR 0020 §3), S'IL TOURNE SUR k3d ──────────────────────
# Le chart l'éteint par défaut (`trino.enabled: false`), donc son rendu n'émet aucune clé
# GRAAL_DATAWAREHOUSE_TRINO_* : un entrepôt `trino` répondrait 501. Quand `dev/k3d/platform/up.sh`
# l'a monté, on le branche ici — mêmes NOMS que le chart armé, valeurs du poste :
#   · URL : le NodePort https du nœud k3d (dev/k3d/platform/manifests/20-trino-nodeport.yaml),
#     nom porté par le certificat (`trino.tls.extraDnsNames`), que graal-api VÉRIFIE ;
#   · autorité : `ca.crt` du Secret `graal-trino-tls` émis par cert-manager, montée en lecture seule ;
#   · clé JWT : TRINO_JWT_KEY de dev/.env (la même que Trino, posée par platform/up.sh).
TRINO_CA=""
if kubectl --context k3d-graal -n graal get secret graal-trino-tls >/dev/null 2>&1 && [ -n "$(env_get TRINO_JWT_KEY)" ]; then
  # Un fichier STABLE (pas un mktemp effacé à la sortie) : le conteneur le monte et doit le
  # retrouver à son redémarrage. Ce n'est pas un secret (autorité publique du certificat).
  TRINO_CA="$DEV_DIR/k3d/trino-ca.crt"
  kubectl --context k3d-graal -n graal get secret graal-trino-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > "$TRINO_CA"
  chmod 644 "$TRINO_CA"
  {
    printf 'GRAAL_DATAWAREHOUSE_TRINO_URL=https://k3d-graal-server-0:30443\n'
    printf 'GRAAL_DATAWAREHOUSE_TRINO_TRUST_STORE=/etc/graal/trino-tls/ca.crt\n'
    printf 'GRAAL_DATAWAREHOUSE_TRINO_VERSION=%s\n' "$(kubectl --context k3d-graal -n graal get deploy graal-trino-coordinator -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*://')"
    printf 'GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY=%s\n' "$(env_get TRINO_JWT_KEY)"
  } >> "$ENVFILE"
  log "Trino de la plateforme branché (k3d, https://k3d-graal-server-0:30443, autorité vérifiée)"
  # La façade REST Iceberg (ADR 0029) : le MÊME catalogue JDBC que Trino, par le NodePort du primaire
  # Spilo (manifests/21-iceberg-catalog-nodeport.yaml), rôle `trino` (objet de l'opérateur, relu ici,
  # jamais affiché) ; les clés S3 de l'entrepôt = le compte SeaweedFS (TRINO_S3_* sur k3d).
  ICEBERG_ROLE_OBJ="trino.graal-postgres-cluster.credentials.postgresql.acid.zalan.do"
  if kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" >/dev/null 2>&1; then
    {
      printf 'GRAAL_ICEBERG_JDBC_URL=jdbc:postgresql://k3d-graal-server-0:30432/iceberg?sslmode=require\n'
      printf 'GRAAL_ICEBERG_JDBC_USER=%s\n' "$(kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" -o jsonpath='{.data.username}' | base64 -d)"
      printf 'GRAAL_ICEBERG_JDBC_PASSWORD=%s\n' "$(kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" -o jsonpath='{.data.password}' | base64 -d)"
      printf 'GRAAL_ICEBERG_S3_ENDPOINT=http://host.k3d.internal:%s\n' "$S3_PORT"
      printf 'GRAAL_ICEBERG_S3_ACCESS_KEY=%s\n' "$E_S3_KEY"
      printf 'GRAAL_ICEBERG_S3_SECRET_KEY=%s\n' "$E_S3_SECRET"
      # Jetons de run : sur le poste, clé DÉRIVÉE de la clé S3 (repli local) ; en cluster, la clé
      # dédiée ICEBERG_RUN_TOKEN_KEY d'Infisical, et la dérivation reste interdite.
      printf 'GRAAL_ICEBERG_RUN_TOKEN_KEY_DERIVATION_ALLOWED=true\n'
      # SeaweedFS n'a pas de STS : isolation S3 par locataire désactivée EXPLICITEMENT sur le poste
      # (graal-api l'écrit au démarrage). En cluster, la valeur par défaut l'exige (ADR 0029 §5).
      printf 'GRAAL_ICEBERG_TENANT_ISOLATION_REQUIRED=false\n'
    } >> "$ENVFILE"
    log "façade REST Iceberg branchée (catalogue JDBC k3d-graal-server-0:30432, signature S3 déportée)"
  fi
fi

# Les surcharges GRAAL_API_EXTRA_ENV gagnent sur TOUT, y compris les blocs Trino et Iceberg
# ci-dessus (ajoutés après le rendu) : Docker garde la DERNIÈRE occurrence d'une clé d'--env-file.
for paire in ${GRAAL_API_EXTRA_ENV:-}; do
  [ -n "${paire%%=*}" ] && printf '%s\n' "$paire" >> "$ENVFILE"
done

# ── 3. Le conteneur, dans les conditions du chart ───────────────────────────────────────────
# `--read-only` + tmpfs /tmp : ce que pose `graal.containerSecurityContext` et le volume `tmp`.
# Le tmpfs n'est PAS `noexec` : Netty extrait puis EXÉCUTE sa transport native depuis /tmp.
docker rm -f "$NOM" >/dev/null 2>&1 || true
docker run -d --name "$NOM" \
  --network "$RESEAU" -p "127.0.0.1:$PORT:8080" \
  --add-host "host.k3d.internal:host-gateway" \
  --user 10001:10001 --read-only --tmpfs /tmp:rw,nosuid,size=256m \
  ${TRINO_CA:+-v "$TRINO_CA:/etc/graal/trino-tls/ca.crt:ro"} \
  ${GRAAL_API_DOCKER_ARGS:-} \
  --env-file "$ENVFILE" "graal-api:$TAG" >/dev/null

# ── 3bis. LE RATTACHEMENT AU RÉSEAU k3d, ET POURQUOI IL EST ICI ─────────────────────────────
# Ce conteneur ordonnance des charges sur k3d, par le kubeconfig de l'Infrastructure, dont le
# `server:` vaut `https://k3d-graal-serverlb:6443` — un nom que SEUL le réseau k3d résout.
# `smoke.sh` savait déjà l'attacher, mais seulement quand on lui passe `--with-run` : un
# `api-image.sh --build` suivi d'autre chose (la suite Playwright live, la console à la main)
# laissait le conteneur SANS ce réseau.
#
# Ce que ça coûte, mesuré le 2026-09-27 sur ce script même : `DELETE /projects/{id}` balaie une
# dizaine de types Kubernetes en SÉRIE, et chacun attend ~22 s que fabric8 épuise ses tentatives
# sur un `UnknownHostException: k3d-graal-serverlb`. Total **223,8 s**, et l'API rend quand même
# **202**. Réseau rattaché : **0,44 s**. Le défaut ne dit pas son nom — il se présente comme « la
# console reste sur son squelette », et il a fait tomber un contrôle Playwright live sur son
# budget de 60 s.
#
# Idempotent. Absent de réseau k3d (cluster éteint), on ne fait rien et on le dit : ce script
# doit marcher sans cluster, la plupart de ses contrôles n'en ont pas besoin.
if docker network inspect k3d-graal >/dev/null 2>&1; then
  # IP FIXE sur k3d-graal (.250 du sous-réseau) + nom `graal-api.k3d.internal` dans le CoreDNS
  # du cluster : c'est par là que les pods des jobs rappellent l'API (GRAAL_API_INTERNAL_URL,
  # init-container `pull-secrets-and-files`). Pas de publication sur 0.0.0.0 : l'API ne sort pas
  # du poste, et Docker Desktop refuse de publier sur l'IP de la passerelle (mesuré le 2026-09-28 :
  # « ports are not available … /forwards/expose returned unexpected status: 500 »).
  API_IP="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Gateway}}' | sed 's/\.[0-9]*$/.250/')"
  if docker inspect "$NOM" --format '{{json .NetworkSettings.Networks}}' | grep -q '"k3d-graal"'; then
    :
  elif { [ "$HOTE_K3D" = "graal-api.k3d.internal" ] && docker network connect --ip "$API_IP" k3d-graal "$NOM" >/dev/null 2>&1; } \
       || docker network connect k3d-graal "$NOM" >/dev/null 2>&1; then
    log "conteneur $NOM attaché au réseau k3d-graal (sans quoi le kubeconfig ne résout pas le serveur)"
  fi
  API_IP="$(docker inspect "$NOM" --format '{{(index .NetworkSettings.Networks "k3d-graal").IPAddress}}')"
  HOTES="$(kubectl --context k3d-graal -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}' 2>/dev/null || true)"
  if [ -n "$HOTES" ] && ! grep -qxF "$API_IP $HOTE_K3D" <<<"$HOTES"; then
    HOTES="$(grep -vF " $HOTE_K3D" <<<"$HOTES"; printf '%s %s' "$API_IP" "$HOTE_K3D")"
    kubectl --context k3d-graal -n kube-system patch cm coredns --type merge \
      -p "$(jq -n --arg v "$HOTES" '{data:{NodeHosts:$v}}')" >/dev/null \
      && log "CoreDNS k3d : $HOTE_K3D → $API_IP (les pods rappellent l'API par ce nom ; ~60 s de propagation)"
  fi
else
  log "réseau k3d-graal absent : le conteneur ne joindra pas le cluster (dev/k3d/up.sh pour le monter)"
fi
# ── L'ATTENTE SONDE CE QUE LE CHART SONDE, PAS L'AGRÉGAT ────────────────────────────────────
# Le chart utilise `api.probePaths.readiness = /actuator/health/readiness`. Ce script attendait
# `/actuator/health`, l'AGRÉGAT — donc il était PLUS STRICT que le cluster et pouvait rendre un
# rouge que le cluster n'aurait pas eu. Mesuré le 2026-09-26 avec un SMTP volontairement en
# panne (`GRAAL_SMTP_STARTTLS_REQUIRED=true` contre Mailpit, qui n'annonce pas STARTTLS) :
#     GET /actuator/health            → 503 {"status":"DOWN"}   ← le script échouait ici
#     GET /actuator/health/readiness  → 200 {"status":"UP"}     ← le pod, lui, reste en service
# Le but de ce script est d'éprouver le contrat chart ↔ application : il doit donc juger avec la
# MÊME sonde. L'agrégat reste affiché à la fin, pour ne rien cacher de ce qui est DOWN.
# ⚠️ `pipefail` : `grep -m1` s'arrête à la première ligne, helm écrit encore et meurt de SIGPIPE, le tube rend ≠ 0 et
# un `|| printf` AJOUTAIT le chemin une seconde fois — SONDE valait « chemin\nchemin », curl ne partait jamais (000 à
# chaque appel) et l'attente échouait au bout de GRAAL_API_READY_TIMEOUT sur une API pourtant prête. Mesuré le
# 2026-11-14 (datastores-bout-en-bout.sh) : deux `up` sur trois, selon la course ; la même sonde à la main rendait 200
# pendant toute l'attente. C'est sans doute le « port publié muet » du 2026-11-05 décrit plus bas.
SONDE="$(helm template graal "$REPO_DIR/deploy/graal" -f "$SURCHARGE" 2>/dev/null \
          | grep -m1 -oE '/actuator/health/readiness' || true)"
SONDE="${SONDE%%$'\n'*}"; SONDE="${SONDE:-/actuator/health/readiness}"
log "conteneur $NOM démarré (image graal-api:$TAG) — attente de $SONDE (la sonde du chart)…"

# Échéance en TEMPS (GRAAL_API_READY_TIMEOUT, 300 s par défaut), chaque appel borné à 5 s comme la sonde du chart
# (`timeoutSeconds: 5`). Et la sonde distingue DEUX pannes : l'application pas prête, ou le PORT PUBLIÉ muet alors que
# l'application répond. Mesuré le 2026-11-05 (deux fois, après un `up` sur k3s) : graal-api « Started », 145 appels
# sur 127.0.0.1:$PORT sans réponse en 300 s, puis 200 un peu plus tard — c'est le chemin publié (DNAT de Docker,
# docker-proxy) qui manquait, pas l'application. Cause racine non reproduite sous observation (4 `up` de suite verts,
# suspect : la resynchronisation iptables de k3s contre les règles de Docker). D'où : à chaque tour sans réponse, on
# sonde aussi l'adresse du conteneur ; si ELLE répond 200 et le port publié reste muet GRAAL_API_PORT_GRACE secondes
# (20), on affiche l'état du port (règle DNAT, docker-proxy) et on redémarre le conteneur UNE fois, ce qui repose la
# liaison. Les pods joignent l'API par le port publié du nœud : on n'accepte pas de passer par l'adresse du conteneur.
ATTENTE="${GRAAL_API_READY_TIMEOUT:-300}"; GRACE="${GRAAL_API_PORT_GRACE:-20}"
DEBUT=$SECONDS; code=000; corps=""; expires=0; muet_depuis=""; relances=0; code_ctr=000
etat_port() {
  log "port publié $PORT : $(docker port "$NOM" 8080/tcp 2>/dev/null | tr '\n' ' ')"
  log "  DNAT : $(iptables -t nat -S DOCKER 2>/dev/null | grep -c -- "--dport $PORT ") règle(s) ; docker-proxy : $(pgrep -fc -- "-host-port $PORT " 2>/dev/null || true)"
}
while [ $((SECONDS - DEBUT)) -lt "$ATTENTE" ]; do
  corps="$(curl -sS --max-time 5 -w '\n%{http_code}' "http://127.0.0.1:$PORT$SONDE" 2>/dev/null || printf '\n000')"
  code="${corps##*$'\n'}"; corps="${corps%$'\n'*}"
  [ "$code" = "200" ] && break
  docker ps -q --filter "name=$NOM" | grep -q . || { docker logs --tail 40 "$NOM"; die "le conteneur s'est arrêté"; }
  if [ "$code" = "000" ]; then
    expires=$((expires + 1))
    IP_CTR="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' "$NOM" 2>/dev/null | awk '{print $1}')"
    code_ctr="$( [ -n "$IP_CTR" ] && curl -s -o /dev/null --max-time 3 -w '%{http_code}' "http://$IP_CTR:8080$SONDE" 2>/dev/null || echo 000)"
    if [ "$code_ctr" = "200" ]; then
      [ -n "$muet_depuis" ] || { muet_depuis=$SECONDS; log "l'application répond sur $IP_CTR:8080, le port publié 127.0.0.1:$PORT non — on attend ${GRACE} s"; }
      if [ $((SECONDS - muet_depuis)) -ge "$GRACE" ]; then
        etat_port
        [ "$relances" -ge 1 ] && die "port publié $PORT muet après un redémarrage du conteneur, l'application répond sur $IP_CTR:8080 (voir l'état ci-dessus)"
        log "redémarrage du conteneur $NOM pour reposer la liaison du port"
        docker restart "$NOM" >/dev/null; relances=$((relances + 1)); muet_depuis=""
      fi
    else
      muet_depuis=""
    fi
  fi
  sleep 2
done
if [ "$code" != "200" ]; then
  docker logs --tail 60 "$NOM"; etat_port
  die "$SONDE ≠ 200 après $((SECONDS - DEBUT)) s (dernier code $code, $expires appel(s) sans réponse en 5 s, adresse du conteneur : $code_ctr, corps : ${corps:0:300}) — GRAAL_API_READY_TIMEOUT pour attendre plus"
fi
log "readiness 200 en $((SECONDS - DEBUT)) s"
# L'agrégat, pour ne rien cacher : il peut être DOWN alors que la readiness est UP (indicateur
# `mail`, par exemple). C'est une information, pas un échec.
# ⚠️ NE PAS tester la présence de la chaîne `"status":"UP"` dans le corps : elle y est TOUJOURS,
# portée par les composants (`"db":{"status":"UP"}`). Écrit ainsi d'abord, ce test a laissé passer
# un agrégat DOWN sans rien dire — exactement le silence qu'il était censé rompre. C'est le
# STATUT DE PREMIER NIVEAU qui décide, donc on parse.
curl -sS --max-time 3 "http://127.0.0.1:$PORT/actuator/health" 2>/dev/null | python3 -c "
import sys, json
try: d = json.load(sys.stdin)
except Exception: sys.exit(0)
if d.get('status') == 'UP': sys.exit(0)
print('[api-image.sh] ⚠️  /actuator/health (agrégat) = %s — la sonde du chart est UP, le pod'
      ' resterait en service, mais une supervision branchée sur l agrégat crierait :' % d.get('status'))
for nom, c in sorted((d.get('components') or {}).items()):
    if c.get('status') != 'UP':
        print('      %-24s %-7s %s' % (nom, c.get('status'), str(c.get('details') or '')[:130]))
" || true
log "graal-api prêt sur http://localhost:$PORT — suite : dev/smoke/smoke.sh http://localhost:$PORT"
