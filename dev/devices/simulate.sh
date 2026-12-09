#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SIMULE un device sur la boucle locale (ADR 0027), de l'enrôlement au run terminé :
#
#   dev/devices/simulate.sh [API_URL] [--garder]
#     API_URL   défaut http://localhost:8080 (dev/api-image.sh)
#     --garder  ne supprime ni le device, ni le projet, ni le job à la fin (pour la console)
#
# Le « device » est le cluster k3d de la boucle : son kubeconfig est celui du SA graal-api
# (dev/k3d/graal-api.kubeconfig, Role graal-scheduler borné à graal-run), lu sans être affiché.
#
#   1. POST /enrollments (jeton platform-admin, locataire graal-admin) → certificat d'enrôlement ;
#   2. un certificat FORGÉ par openssl (mêmes extensions 2.5.4.97 / 2.5.4.45, autre clé) → refusé ;
#   3. l'AGENT du dépôt (devices/agent/graal-device-agent.sh) s'enrôle (POST /devices, public) et
#      pose son kubeconfig (PATCH signé, format v2) ; le même certificat reposté est refusé ;
#   4. la même requête signée, REJOUÉE → refusée (anti-rejeu) ; GET signé → 200 ;
#   5. un projet, un job python, un run avec device_id → attendu `complete`, logs relus ;
#   6. un run AVEC identité : refusé tant que le device n'est pas fiable (DEVICE_NOT_TRUSTED), puis
#      l'administrateur de la plateforme le marque `trusted` ; le Secret du run (ADR 0025) est alors
#      créé sur le cluster du device, possédé par son Job, sans clé RGW → `complete` ;
#   7. ménage (sauf --garder).
#
# Code de sortie 0 si tout est vert. Tout ce qui est secret (jeton, kubeconfig, clé du device) reste
# dans un répertoire temporaire 0700, supprimé à la fin.
set -uo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

API_URL="http://localhost:8080"; GARDER=0
for a in "$@"; do
  case "$a" in
    --garder) GARDER=1 ;;
    http*) API_URL="${a%/}" ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) die "argument inconnu : $a" ;;
  esac
done
need curl jq openssl base64 sed docker
AGENT="$REPO_ROOT/devices/agent/graal-device-agent.sh"
SA_KUBECONFIG="$DEV_DIR/k3d/graal-api.kubeconfig"
TENANT="$(setting GRAAL_DEVICES_TENANT graal-admin)"
V="application/vnd.graal.systems.v1"
[ -x "$AGENT" ] || die "agent introuvable : $AGENT"
[ -f "$SA_KUBECONFIG" ] || die "kubeconfig graal-api absent : $SA_KUBECONFIG → dev/k3d/up.sh"

W="$(mktemp -d "${TMPDIR:-/tmp}/graal-device-sim.XXXXXX")"; chmod 700 "$W"
DEVICE_ID=""; PROJECT=""; JOB=""; JOB2=""; ENROLLMENT=""; RUN=""; IDENTITE=""; AFFECTATIONS=()
ECHECS=0
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
ko() { printf '%s\n' "${C_RED}✘${C_OFF} $*"; ECHECS=$((ECHECS + 1)); }

JETON="$(user_token admin graal-ui platform-admin "$(env_get PLATFORM_ADMIN_PASSWORD)")"
[ -n "$JETON" ] || die "pas de jeton platform-admin (PLATFORM_ADMIN_PASSWORD dans dev/.env, grant password ouvert)"

# call <méthode> <chemin> <accept> [corps] [content-type] → code HTTP ; corps dans $W/body
call() {
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $JETON"
              -H "X-Tenant: $TENANT" -H "Accept: $3")
  [ -z "${4:-}" ] || args+=(-H "Content-Type: ${5:-$3}" --data-binary "$4")
  curl "${args[@]}" "$API_URL$2" 2>/dev/null || printf '000'
}
body() { cat "$W/body" 2>/dev/null; }
err()  { jq -r '(.code // "") + " " + (.message // "")' "$W/body" 2>/dev/null | head -c 240; }

# shellcheck disable=SC2329  # appelée par le trap EXIT
menage() {
  if [ "$GARDER" -eq 1 ]; then
    log "--garder : device $DEVICE_ID, projet $PROJECT, job $JOB laissés en place"
  else
    local a
    # `DELETE /assignments/{id}` supprime la ligne et répond 404 (dev/seed, etapes.py) : on ne lit pas le code.
    for a in "${AFFECTATIONS[@]}"; do [ -z "$a" ] || call DELETE "/api/v1/assignments/$a" "$V.assignment+json" >/dev/null; done
    [ -z "$JOB2" ] || call DELETE "/api/v1/jobs/$JOB2" "$V.job+json" >/dev/null
    [ -z "$JOB" ] || call DELETE "/api/v1/jobs/$JOB" "$V.job+json" >/dev/null
    [ -z "$IDENTITE" ] || call DELETE "/api/v1/identities/$IDENTITE" "$V.identity+json" >/dev/null
    [ -z "$PROJECT" ] || call DELETE "/api/v1/projects/$PROJECT" "$V.project+json" >/dev/null
    [ -z "$DEVICE_ID" ] || call DELETE "/api/v1/devices/$DEVICE_ID" "$V.device+json" >/dev/null
    # Un enrôlement consommé n'existe plus ; sinon (échec avant l'enrôlement) on le retire.
    [ -z "$ENROLLMENT" ] || call DELETE "/api/v1/enrollments/$ENROLLMENT" "$V.enrollment+json" >/dev/null
  fi
  rm -rf "$W"
}
trap menage EXIT

# Le conteneur graal-api doit VOIR le cluster k3d (même règle que smoke.sh --with-run).
port="${API_URL##*:}"; conteneur="graal-api-local-${port%%/*}"
if docker inspect "$conteneur" >/dev/null 2>&1 \
   && ! docker inspect "$conteneur" --format '{{json .NetworkSettings.Networks}}' | jq -e '."k3d-graal"' >/dev/null 2>&1; then
  docker network connect k3d-graal "$conteneur" >/dev/null 2>&1 && log "conteneur $conteneur attaché au réseau k3d-graal"
fi

# graal-api refuse tout apiserver de device hors de graal.devices.allowed-apiserver-cidrs (vide par
# défaut, ADR 0027 / revue du 2026-10-01 point 2). Sur la boucle, le « device » est k3d : la plage du
# réseau docker k3d-graal se déclare EXPLICITEMENT au lancement du conteneur.
cidr_k3d="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Subnet}}' 2>/dev/null)"
if docker inspect "$conteneur" >/dev/null 2>&1 \
   && ! docker inspect "$conteneur" --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -q '^GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS=.'; then
  die "le conteneur $conteneur ne déclare pas GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS : relancer l'API avec
  GRAAL_API_EXTRA_ENV=\"GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS=${cidr_k3d:-<sous-réseau de k3d-graal>}\" dev/api-image.sh"
fi

# --- 1. l'enrôlement -------------------------------------------------------------------------------
code="$(call POST /api/v1/enrollments "$V.enrollment+json" "{\"description\":\"device simulé $(date +%H%M%S)\"}")"
case "$code" in
  200|201) ENROLLMENT="$(body | jq -r '.id // empty')"; ok "1. POST /enrollments → $code, enrôlement $ENROLLMENT" ;;
  *) ko "1. POST /enrollments → $code $(err)"; exit 1 ;;
esac
# device_certificate = le PKCS#12 (alias « device », mot de passe vide), en base64 : ce que la
# console fait télécharger et que l'installateur dépose sur le device.
body | jq -r '.device_certificate' | base64 -d > "$W/device.p12"
openssl pkcs12 -in "$W/device.p12" -nokeys -passin pass: -out "$W/enrollment.pem" 2>/dev/null \
  || openssl pkcs12 -legacy -in "$W/device.p12" -nokeys -passin pass: -out "$W/enrollment.pem" 2>/dev/null \
  || { ko "1. certificat d'enrôlement illisible par openssl"; exit 1; }
ok "1. certificat lisible par openssl, échéance $(openssl x509 -in "$W/enrollment.pem" -noout -enddate | cut -d= -f2)"

# --- 2. un certificat FORGÉ : bonnes extensions, mauvaise clé ----------------------------------------
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 1 -subj "/O=GraalSystems/CN=forge" \
  -keyout "$W/forge.key" -out "$W/forge.pem" \
  -addext "2.5.4.97=ASN1:UTF8String:$TENANT" -addext "2.5.4.45=ASN1:UTF8String:$ENROLLMENT" 2>/dev/null
# `-legacy -caname device` : sans eux, OpenSSL 3 chiffre en AES/PBKDF2 (illisible par BouncyCastle
# avec un mot de passe vide) et n'attache pas l'alias `device` à un certificat sans clé — le refus
# viendrait alors du format, et ce contrôle ne prouverait rien sur la signature.
openssl pkcs12 -export -nokeys -legacy -caname device -in "$W/forge.pem" -passout pass: -out "$W/forge.p12" 2>/dev/null
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X POST -H "Accept: $V.device+json" -H "X-Tenant: $TENANT" \
  -F "certificate=@$W/forge.p12" "$API_URL/api/v1/devices")"
if [ "$code" = "400" ] && body | jq -e '.code == "ENROLLMENT_REFUSED"' >/dev/null 2>&1; then
  ok "2. certificat forgé (mêmes extensions, autre clé) → 400 $(err)"
else
  ko "2. certificat forgé → $code $(err) (attendu : 400 ENROLLMENT_REFUSED, refus opaque ; la raison « not issued » est dans le journal de graal-api)"
fi

# --- 3. l'agent s'enrôle et pose son kubeconfig ------------------------------------------------------
# Le serveur tel que graal-api (conteneur attaché à k3d-graal) le joint, par son ADRESSE : graal-api
# refuse un nom d'hôte pour l'apiserver d'un device (rebinding DNS, revue de contrôle N2). L'IP du
# répartiteur k3d figure dans le certificat de l'apiserver k3s (SAN).
lb_ip="$(docker inspect k3d-graal-serverlb --format '{{(index .NetworkSettings.Networks "k3d-graal").IPAddress}}' 2>/dev/null)"
[ -n "$lb_ip" ] || die "adresse de k3d-graal-serverlb introuvable (cluster k3d monté ?)"
server="$(setting GRAAL_DEVICE_K3D_SERVER "https://$lb_ip:6443")"
( umask 077; sed "s|^\( *server: \).*|\1$server|" "$SA_KUBECONFIG" > "$W/kubeconfig" )
NOM_DEVICE="device-simule-$(date +%H%M%S)"
export GRAAL_API="$API_URL" GRAAL_DEVICE_P12="$W/device.p12" GRAAL_DEVICE_STATE_DIR="$W/state" \
       GRAAL_DEVICE_KUBECONFIG="$W/kubeconfig" GRAAL_DEVICE_NAME="$NOM_DEVICE" \
       GRAAL_DEVICE_INSTANCE_TYPES="Standard_Development_D0_v1" \
       GRAAL_DEVICE_DUMP_REQUEST="$W/requete" GRAAL_DEVICE_KEEP_PATCH="$W/patch.json"
if "$AGENT" enroll 2>"$W/agent.log"; then
  DEVICE_ID="$(cat "$W/state/device.id")"; ENROLLMENT=""
  ok "3. agent : POST /devices (route publique) → device $DEVICE_ID, clé privée rangée en $(stat -c %a "$W/state/device.key")"
else
  ko "3. agent enroll : $(tail -n 1 "$W/agent.log")"; exit 1
fi
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X POST -H "Accept: $V.device+json" -H "X-Tenant: $TENANT" \
  -F "certificate=@$W/device.p12" "$API_URL/api/v1/devices")"
if [ "$code" = "400" ]; then ok "3. le même certificat, reposté → 400 $(err)"; else ko "3. certificat reposté → $code (attendu 400)"; fi
if "$AGENT" set-target 2>>"$W/agent.log"; then
  ok "3. agent : PATCH signé (v2) → kubeconfig, nom et types d'instance posés"
else
  ko "3. agent set-target : $(tail -n 1 "$W/agent.log")"; exit 1
fi

# --- 4. anti-rejeu, lecture signée ------------------------------------------------------------------
{ read -r sig; read -r tenant; read -r date; read -r nonce; read -r sha; } < "$W/requete"
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X PATCH \
  -H "Authorization: GRAAL-HMAC-SHA256 $sig" -H "X-Tenant: $tenant" -H "X-Graal-Date: $date" \
  -H "X-Graal-Nonce: $nonce" -H "X-Graal-Content-SHA256: $sha" -H "Accept: $V.device+json" \
  -H "Content-Type: application/json-patch+json;charset=UTF-8" --data-binary "@$W/patch.json" \
  "$API_URL/api/v1/devices/$DEVICE_ID")"
if [ "$code" = "400" ] && body | grep -q "replayed"; then
  ok "4. le même PATCH signé, REJOUÉ → 400 $(err)"
else
  ko "4. PATCH rejoué → $code $(err) (attendu : 400 INVALID_SIGNATURE replayed)"
fi
unset GRAAL_DEVICE_DUMP_REQUEST GRAAL_DEVICE_KEEP_PATCH
if "$AGENT" status >"$W/status.json" 2>>"$W/agent.log" && jq -e --arg id "$DEVICE_ID" '.id == $id' "$W/status.json" >/dev/null 2>&1; then
  ok "4. GET signé de sa fiche → 200 (« $(jq -r '.name' "$W/status.json") »)"
else
  ko "4. GET signé : $(tail -n 1 "$W/agent.log")"
fi
code="$(call GET /api/v1/devices "$V.device+json")"
if [ "$code" = "200" ] && body | jq -e --arg id "$DEVICE_ID" '.content | map(.id) | index($id) != null' >/dev/null 2>&1; then
  ok "4. GET /devices (jeton de la console) → le device est listé"
else
  ko "4. GET /devices → $code, device absent de la liste"
fi

# --- 5. un run python SUR le device ------------------------------------------------------------------
# Job `bash` sur l'IMAGE PYTHON de runtime (python3 -c …), comme R1 de smoke.sh : un job `python`
# prend son fichier dans le S3 du locataire, que graal-admin n'a pas.
code="$(call POST /api/v1/projects "$V.project+json" "{\"name\":\"device-sim-$(date +%s)\",\"description\":\"dev/devices/simulate.sh\"}")"
PROJECT="$(body | jq -r '.id // empty')"
[ -n "$PROJECT" ] || { ko "5. POST /projects → $code $(err)"; exit 1; }
img="$(setting GRAAL_RUNTIME_IMAGE_PYTHON "registry.example.com/graal-runtime/python:3.11")"
job="$(jq -n --arg img "$img" '{name: "device-python", description: "run sur device simulé (dev/devices)", timeout_seconds: 300, max_retries: 0,
  options: {type: "bash", docker_image: $img, instance_type: "Standard_Development_D0_v1",
            lines: ["python3 -c \"import platform, os; print(\\\"graal-device-ok python=\\\" + platform.python_version() + \\\" uid=\\\" + str(os.getuid()))\""]}}')"
code="$(call POST "/api/v1/projects/$PROJECT/jobs" "$V.job+json" "$job")"
JOB="$(body | jq -r '.id // empty')"
[ -n "$JOB" ] || { ko "5. POST /projects/{id}/jobs → $code $(err)"; exit 1; }
t0="$(now_ms)"
code="$(call POST "/api/v1/jobs/$JOB/runs" "$V.jobrun+json" "{\"name\":\"sur device\",\"device_id\":\"$DEVICE_ID\"}")"
RUN="$(body | jq -r '.id // empty')"
[ -n "$RUN" ] || { ko "5. POST /jobs/{id}/runs (device_id) → $code $(err)"; exit 1; }
if [ "$(body | jq -r '.device_id // empty')" = "$DEVICE_ID" ]; then
  ok "5. run $RUN créé avec device_id=$DEVICE_ID"
else
  ko "5. run $RUN créé SANS device_id"
fi
status="$(body | jq -r '.status // empty')"
while :; do
  case "$status" in complete|succeeded|failed) break ;; esac
  [ $(( $(now_ms) - t0 )) -lt 300000 ] || break
  sleep 5
  call GET "/api/v1/jobs/$JOB/runs/$RUN" "$V.jobrun+json" >/dev/null
  status="$(body | jq -r '.status // empty')"
done
dt=$(( ($(now_ms) - t0) / 1000 ))
if [ "$status" = "complete" ] || [ "$status" = "succeeded" ]; then
  ok "5. run sur device « $status » en $dt s"
else
  ko "5. run sur device « $status » après $dt s"
fi
code="$(call GET "/api/v1/jobs/$JOB/runs/$RUN/logs" "$V.log+json")"
if [ "$code" = "200" ] && body | jq -e '[.[].message] | join("\n") | test("graal-device-ok")' >/dev/null 2>&1; then
  ok "5. logs : « $(body | jq -r '[.[].message] | map(select(test("graal-device-ok")))[0]' | head -c 80) »"
else
  ko "5. logs → $code, sortie attendue absente"
fi

# --- 6. un run AVEC identité : le Secret du run (ADR 0025) va sur le cluster du device -----------------
# L'identité du job lit ses fichiers par l'API (`pull-secrets-and-files`) : il lui faut `/job/read`
# sur le job et `/device/read` sur le device (getTarget sous SON jeton — même règle que
# `Infrastructure Reader` pour une infrastructure, dette 28 de backend/CLAUDE.md).
code="$(call POST /api/v1/identities "$V.identity+json" "{\"name\":\"device-sim-$(date +%s)\",\"description\":\"dev/devices/simulate.sh\"}")"
IDENTITE="$(body | jq -r '.id // empty')"
if [ -z "$IDENTITE" ]; then
  ko "6. POST /identities → $code $(err)"
else
  job2="$(jq -n --arg img "$img" --arg ident "$IDENTITE" '{name: "device-python-identite", description: "run sur device avec identité (dev/devices)",
    timeout_seconds: 300, max_retries: 0, identity_id: $ident,
    options: {type: "bash", docker_image: $img, instance_type: "Standard_Development_D0_v1",
              lines: ["test -f /workspace/secrets/unseal.properties && echo graal-device-secret-ok"]}}')"
  call POST "/api/v1/projects/$PROJECT/jobs" "$V.job+json" "$job2" >/dev/null
  JOB2="$(body | jq -r '.id // empty')"
  for affectation in "0000-0000-0000-0010 job $JOB2" "0000-0000-0000-0034 device $DEVICE_ID"; do
    read -r role type rid <<<"$affectation"
    call POST /api/v1/assignments "$V.assignment+json" \
      "{\"role_id\":\"$role\",\"principal_type\":\"client\",\"principal_id\":\"$IDENTITE\",\"resource_type\":\"$type\",\"resource_id\":\"$rid\"}" >/dev/null
    AFFECTATIONS+=("$(body | jq -r '.id // empty')")
  done
  # ADR 0025 « cluster externe » : l'identité du job ne part que vers un device FIABLE.
  code="$(call POST "/api/v1/jobs/$JOB2/runs" "$V.jobrun+json" "{\"name\":\"refusé\",\"device_id\":\"$DEVICE_ID\"}")"
  if [ "$code" = "400" ] && body | jq -e '.code == "DEVICE_NOT_TRUSTED"' >/dev/null 2>&1; then
    ok "6. run avec identité vers un device NON fiable → 400 DEVICE_NOT_TRUSTED"
  else
    ko "6. run avec identité vers un device non fiable → $code $(err) (attendu : 400 DEVICE_NOT_TRUSTED)"
  fi
  # Seul l'administrateur de la plateforme marque un device fiable (jeton platform-admin du realm admin).
  code="$(call PATCH "/api/v1/devices/$DEVICE_ID" "$V.device+json" '[{"op":"replace","path":"/trusted","value":true}]' 'application/json-patch+json;charset=UTF-8')"
  if [ "$code" = "200" ] && body | jq -e '.trusted == true' >/dev/null 2>&1; then
    ok "6. device marqué fiable par l'administrateur de la plateforme"
  else
    ko "6. PATCH trusted → $code $(err)"
  fi
  t0="$(now_ms)"
  call POST "/api/v1/jobs/$JOB2/runs" "$V.jobrun+json" "{\"name\":\"sur device, avec identité\",\"device_id\":\"$DEVICE_ID\"}" >/dev/null
  RUN2="$(body | jq -r '.id // empty')"
  status="$(body | jq -r '.status // empty')"
  while [ -n "$RUN2" ]; do
    case "$status" in complete|succeeded|failed) break ;; esac
    [ $(( $(now_ms) - t0 )) -lt 300000 ] || break
    sleep 5
    call GET "/api/v1/jobs/$JOB2/runs/$RUN2" "$V.jobrun+json" >/dev/null
    status="$(body | jq -r '.status // empty')"
  done
  # Le Job et son Secret, lus sur le cluster du device (ici k3d, par le contexte de l'hôte).
  kjob="$(kubectl --context k3d-graal -n graal-run get jobs -l "run_id=$RUN2" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  proprio="$(kubectl --context k3d-graal -n graal-run get secret "${kjob%-job}-run-credentials" \
    -o jsonpath='{.metadata.ownerReferences[0].kind}/{.metadata.ownerReferences[0].name}' 2>/dev/null)"
  call GET "/api/v1/jobs/$JOB2/runs/$RUN2/logs" "$V.log+json" >/dev/null
  if [ "$status" = "complete" ] && body | jq -e '[.[].message] | join("\n") | test("graal-device-secret-ok")' >/dev/null 2>&1 \
     && [ "$proprio" = "Job/$kjob" ]; then
    ok "6. run $RUN2 avec identité « $status » en $(( ($(now_ms) - t0) / 1000 )) s : Secret ${kjob%-job}-run-credentials sur le cluster du device, possédé par $proprio, unseal.properties déposé"
  else
    ko "6. run avec identité « $status », Secret du run : « ${proprio:-absent} » (Job ${kjob:-absent})"
  fi
fi

if [ "$ECHECS" -eq 0 ]; then
  printf '%s\n' "${C_GREEN}${C_BOLD}device simulé : tout est vert${C_OFF} (device $DEVICE_ID, run $RUN)"
  exit 0
fi
printf '%s\n' "${C_RED}${C_BOLD}device simulé : $ECHECS échec(s)${C_OFF}"
exit 1
