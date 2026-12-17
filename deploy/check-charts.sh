#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/check-charts.sh — le contrôle qui fait foi sur les charts de graal.
#
# Sept couches, et chacune attrape ce que les autres ne voient pas :
#   1. `helm lint`        — le chart est-il un chart ;
#   2. `kubeconform -strict` AVEC LE CATALOGUE DE SCHÉMAS CRD (deploy/schemas/)
#      — les objets sont-ils bien formés, CRD COMPRISES ;
#   3. `deploy/check-rendered.py` — les objets sont-ils ADMISSIBLES : aucun type
#      interdit, images Harbor seulement, PSA restricted, plafonds du LimitRange.
#   4. `deploy/check-env-contract.py` — les variables émises portent-elles les
#      noms que l'APPLICATION résout ? Les trois premières couches étaient
#      vertes pendant que 18 des 22 clés du ConfigMap n'étaient lues par
#      personne : un objet peut être bien formé, admissible, et ne configurer
#      rien du tout.
#   5. `web/tools/keycloak-theme/sync-to-chart.sh --check` (keycloak seulement)
#      — le thème de connexion livré en ConfigMap est-il la copie fidèle de
#      `web/tools/keycloak-theme` ;
#   6. `deploy/check-vault-keys.py` — le garde `preflight-secrets` couvre-t-il
#      TOUTES les clés Infisical obligatoires, y compris celles que consomme
#      `deploy/keycloak` ? La liste est dans un chart, les consommateurs sont
#      dans trois : deux clés y manquaient, et Keycloak importait le realm avec
#      la chaîne « <no value> » comme secret, pod vert.
#   7. `deploy/check-quota.py` — la SOMME des limites tient-elle dans le
#      ResourceQuota du namespace (8 CPU / 16Gi par défaut) ? La couche 3 borne
#      chaque conteneur ; aucune ne bornait le total. Mesuré : prod demandait
#      9,40 CPU pour un plafond de 8 — le dernier pod aurait été refusé à
#      l'admission, l'Application restant `Synced`.
#   8. `deploy/install/` — les manifestes d'ADMINISTRATEUR (hors chart) : bien
#      formés, et le Role de `graal-run` identique au rendu du chart générique
#      `deploy/graal-runtime` (qu'une plateforme hôte peut vendorer).
#  10. `deploy/check-rules.py` — les alertes (deploy/graal/observability/rules.yaml) et les
#      tableaux de bord (deploy/graal/dashboards/*.json) ne citent-ils que des séries
#      CONNUES ? Une `expr` sur une série mal nommée est bien formée, admissible, et morte :
#      elle s'évalue à vide et ne sonne jamais. Plus : labels et runbook de chaque règle,
#      `vmalert -dryRun` si l'image est sur le poste, et — avertissement — la copie des
#      groupes `graal-*` dans la plateforme (GRAAL_RULES_COPY_DIR). Et les rendus de dev et
#      prod de l'exploitant (ce que sync ArgoCD) ne portent AUCUN VMRule : vmalert les prendrait tous (`selectAllByDefault`).
#   9. `dev/k3d/platform/checks/secrets-k3d.py` — les Secrets (noms ET clés) que
#      citent les charts RENDUS POUR k3d (values-dev + values/<chart>-local.yaml)
#      existent-ils sur k3d ? Une clé de values-dev qui nomme un Secret de la
#      plateforme passait les huit couches et laissait le pod k3d en
#      CreateContainerConfigError : `graal-postgres-cluster-walg-dev` (37c9f60e),
#      vu seulement au `up.sh` suivant (2026-10-03).
#  11. le mode `trino.catalog.type: rest` (ADR 0084, Polaris : ADR 0087) : rendu, kubeconform,
#      admission, dictionnaire, coffre (`--trino-rest`), plus aucune clé S3 dans Trino, contrôle
#      d'accès de fichier, et le port de gestion de Polaris ni publié ni ouvert aux runs.
#  12. le pont YARN exposé par TransportServer (ADR 0105, H11) : rendu, kubeconform avec le schéma
#      TransportServer, admission, RM 8032 et historique 10020 seulement.
#  13. le réglage Kerberos de deploy/keycloak (`global.graal.kerberos`, lot K7, ADR 0114) : vanilla +
#      values-kerberos.example.yaml, krb5.conf rendu puis fourni ; keytab et krb5.conf montés EN PLUS du realm et
#      du thème, aucun Secret rendu, gardes refusant un réglage incomplet.
#  14. les autorités de certification supplémentaires de deploy/keycloak (`global.graal.truststore`, ADR 0114, précision
#      du 2026-11-27 : l'autorité LDAPS d'un AD) : certificats rendus en ConfigMap, ConfigMap ou Secret de l'exploitant ;
#      montage en lecture seule EN PLUS du realm, du thème et de Kerberos, KC_TRUSTSTORE_PATHS exact, aucun Secret
#      rendu, treize refus nommés (deux sources, nom invalide, clé privée…).
#
# DEUX PROFILS, rendus et contrôlés chacun (audit 2026-09-28 §1.13, R3.3) :
#   - exploitant : `values-dev.yaml`, `values-prod.yaml` (VirtualServer,
#     cert-manager, Infisical, Zalando) — dans le dépôt de déploiement de
#     l'exploitant ; ABSENTS, leurs couches sont sautées et le contrôle le dit ;
#   - vanilla   : `values-vanilla.example.yaml` (Ingress standard, Secret TLS et
#     Secret applicatif fournis, PostgreSQL externe) — INSTALL.md.
#   Le profil vanilla passe par les MÊMES couches 1 à 7 : un client n'a pas
#   forcément Kyverno pour refuser un pod root, c'est donc ce contrôle
#   qui garde PSA `restricted`, les plafonds et le dictionnaire.
#
# ⚠️ LE PIÈGE QUE CE SCRIPT ÉVITE. Sans `-schema-location`, kubeconform ne
# connaît ni VirtualServer, ni InfisicalSecret, ni postgresql. Selon les options,
# il les compte en « Errors » ou — avec `-ignore-missing-schemas` — les SAUTE en
# affichant « Invalid: 0 ». Dans les deux cas il n'a rien vérifié : mesuré le
# 2026-09-24, un VirtualServer portant `hosttypo:` au lieu de `host:` passait.
# Avec le catalogue, le même rendu est refusé. Le catalogue se régénère par
# `deploy/gen-crd-schemas.py --context dev` (lecture seule du cluster).
#
#   deploy/check-charts.sh              # tout
#   deploy/check-charts.sh graal        # un seul chart
set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

K8S_VERSION="${K8S_VERSION:-1.31.1}"   # version SERVEUR du cluster dev (k3s)
SCHEMAS='deploy/schemas/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

# Les images ne sont pas encore construites (la CI du locataire n'est pas
# armée) et les tags sont `required` à dessein — un tag vide doit faire échouer
# le RENDU plutôt que produire `image: repo:`. On en pose donc un FAUX, visible
# comme tel, le temps du contrôle. Le jour où values-dev.yaml porte de vrais
# SHA, ces `--set` deviennent inutiles et peuvent partir.
FAKE_TAG="0000000000000000000000000000000000000000"
FAKE_DIGEST="sha256:0000000000000000000000000000000000000000000000000000000000000000"

# Le faux tag n'est pose QUE pour les composants dont l'overlay ne porte pas encore de vrai SHA.
# Un `--set` inconditionnel ECRASERAIT le tag commite : le controle validerait alors une valeur
# qu'il vient d'inventer, et une faute de frappe dans values-dev.yaml passerait en vert jusqu'a
# l'apply. Depuis le 2026-09-27, `values-dev.yaml` porte les quatre vrais tags ; `values-prod.yaml`
# n'en porte aucun. Il faut donc les deux comportements dans la meme execution.
graal_sets_for() { # <fichier de values>
  local vals="$1" comp
  local -a out=()
  for comp in api lowcode console site mcp mlflow llm; do
    if ! grep -qE "^${comp}:" "${vals}" || ! awk "/^${comp}:/{f=1;next} /^[a-z]/{f=0} f && /tag: \"[0-9a-f]+\"/{found=1} END{exit !found}" "${vals}"; then
      out+=(--set-string "${comp}.image.tag=${FAKE_TAG}")
    fi
    # Meme regle pour le DIGEST (obligatoire depuis le 2026-10-02, c'est lui qui est tire) :
    # le faux n'est pose que si l'overlay n'en porte pas un vrai, pour qu'un digest commite
    # mal forme fasse echouer le rendu au lieu d'etre ecrase.
    if ! grep -qE "^${comp}:" "${vals}" || ! awk "/^${comp}:/{f=1;next} /^[a-z]/{f=0} f && /digest: \"sha256:[0-9a-f]+\"/{found=1} END{exit !found}" "${vals}"; then
      out+=(--set-string "${comp}.image.digest=${FAKE_DIGEST}")
    fi
  done
  # Le site est `enabled: false` par defaut (values.yaml dit pourquoi : sans image dans Harbor, un
  # tag vide ferait tomber l'umbrella entier). Mais un controle qui ne rend pas les objets du site
  # ne les verifie pas, et le quota qu'il annonce serait celui d'un namespace ou le site n'existe
  # pas, donc faux le jour ou on l'arme. On le FORCE ici, et seulement ici.
  out+=(--set "site.enabled=true")
  # Meme raison pour le serveur MCP (`mcp.enabled: false` tant que graal/graal-mcp n'a pas
  # d'image) : ses trois objets et ses 200 m de CPU doivent etre verifies AVANT qu'on l'arme.
  out+=(--set "mcp.enabled=true")
  # Meme raison pour le Trino de la plateforme : son 1 CPU de limites est compte partout, prod
  # comprise depuis le 2026-10-05 (derogation de quota de l'exploitant ; le controle de quota
  # ci-dessous la recopie).
  out+=(--set "trino.enabled=true")
  # Le serveur de modèles de la passerelle LLM (ADR 0080) n'est PAS forcé : armé par défaut dans
  # values.yaml (ses objets sont donc rendus et vérifiés par le profil vanilla), il est désarmé dans
  # les overlays dev et prod, dont le quota (8 CPU en dev, 7,8 déjà comptés) ne porte pas ses 2 CPU :
  # l'armer y demande une dérogation de quota à la plateforme.
  # Profil vanilla : Trino forcé exige le S3 de SES tables, que l'exemple ne nomme pas (le
  # composant y est éteint). Adresse factice, visible comme telle.
  if [[ "${vals}" == *values-vanilla.example.yaml ]] && ! grep -qE '^\s+s3Endpoint: "?http' "${vals}"; then
    out+=(--set-string "trino.catalog.s3Endpoint=https://s3.example.invalid")
  fi
  # Le broker de l'edge (ADR 0085) : ARME par values-dev.yaml, DESARME par values-prod.yaml et
  # values.yaml — les deux rendus de l'exploitant couvrent deja `vrai` et `faux`. Le profil vanilla le
  # force : c'est le seul rendu de sa route `/mqtt` en Ingress standard. Pas en prod : son 0,5 CPU
  # y serait compte sans y tourner, et le quota annonce serait faux.
  if [[ "${vals}" == *values-vanilla.example.yaml ]]; then
    out+=(--set "edge.enabled=true")
  fi
  # Et pour MLflow (`mlflow.enabled: false` tant que l'image, la base et le bucket ne sont pas
  # prets) : Deployment, Service et 300 m de CPU verifies avant qu'on l'arme. Le bucket n'est
  # pose que si l'overlay n'en porte pas (meme logique que le faux tag).
  out+=(--set "mlflow.enabled=true")
  # L'observabilité facultative (monitoring.*, dashboards) : coupée par défaut, ses objets ne
  # seraient vérifiés par personne. On la FORCE ici, dans la saveur de chaque profil : VMRule
  # (opérateur VictoriaMetrics) pour l'exploitant, PrometheusRule + PodMonitor pour vanilla.
  # ⚠️ Ces lignes commencent par `--set monitoring.` / `--set dashboards.` : la couche 10 les
  # RETIRE pour vérifier le rendu réel de dev et prod (aucun VMRule).
  out+=(--set "monitoring.rules.enabled=true")
  out+=(--set "dashboards.enabled=true")
  if [[ "${vals}" == *values-vanilla.example.yaml ]]; then
    out+=(--set "monitoring.rules.kind=PrometheusRule")
    out+=(--set "monitoring.podMonitor.enabled=true")
  fi
  # Même raison pour le catalogue Iceberg REST (ADR 0084 ; Polaris, ADR 0087 — `polaris.enabled: false`
  # partout tant que la bascule n'est pas faite) : Polaris, son amorce, son garde et son 1 CPU sont
  # vérifiés AVANT qu'on l'arme. Le mode `trino.catalog.type: rest` a sa propre couche (11e).
  # Sauf pour la couche de quota des profils vanilla/openshift (`SANS_CATALOGUE_REST=1`) : leur plafond
  # par défaut (8 CPU, celui de la plateforme hôte) porte 7,80 CPU sans lui — l'installateur qui l'arme
  # relève son quota, comme pour le serveur de modèles (voir la couche 7).
  [[ "${SANS_CATALOGUE_REST:-0}" == "1" ]] || out+=(--set "polaris.enabled=true")
  if grep -qE '^\s+provider: external' "${vals}"; then
    # Nom d'objet factice (pas un secret) ; préfixe en variable pour ne pas élargir l'exception gitleaks.
    local faux="graal-db-"
    grep -qE '^\s+existing[S]ecret: .*polaris' "${vals}" || out+=(--set-string "polaris.database.existingSecret=${faux}polaris-check")
  fi
  if ! grep -qE '^\s+bucket: "[a-z0-9.-]+"' "${vals}"; then
    out+=(--set-string "mlflow.artifacts.bucket=graal-mlflow-check")
  fi
  # Profil à base EXTERNE (vanilla) : MLflow forcé exige le Secret de SON rôle, que
  # l'exemple ne nomme pas (le composant y est éteint). Nom factice, visible comme tel.
  if grep -qE '^\s+provider: external' "${vals}" && ! grep -qE '^\s+existing[S]ecret: .*mlflow' "${vals}"; then
    out+=(--set-string "mlflow.database.existingSecret=graal-db-mlflow-check")
  fi
  printf '%s\n' "${out[@]}"
}

# Profil → fichier de values. `vanilla` est l'EXEMPLE livré aux installateurs.
# `openshift` (registre F9.5, 2026-10-10) est une SURCOUCHE empilée sur `vanilla` (`base_for`) :
# runAsUser / runAsGroup / fsGroup omis (SCC `restricted-v2`), vérifié par
# `check-rendered.py --sans-identites`.
# Le profil de l'EXPLOITANT (values-dev.yaml, values-prod.yaml) vit dans SON dépôt de déploiement,
# pas dans celui-ci (2026-12-06) : `GRAAL_EXPLOITANT_DIR`, par défaut `../lacydon-deploy` à côté du
# clone, avec la même arborescence `deploy/<chart>/values-<env>.yaml`. Absent, ses rendus sont sautés
# et seuls vanilla et openshift sont contrôlés.
EXPLOITANT_DIR="${GRAAL_EXPLOITANT_DIR:-../lacydon-deploy}"
EXPLOITANT_DIR="$(cd "${EXPLOITANT_DIR}" 2>/dev/null && pwd || echo "${EXPLOITANT_DIR}")"
if [[ -f "${EXPLOITANT_DIR}/deploy/graal/values-dev.yaml" && -f "${EXPLOITANT_DIR}/deploy/graal/values-prod.yaml" ]]; then
  ENVS_EXPLOITANT=(dev prod)
  echo "ℹ profil de l'exploitant : ${EXPLOITANT_DIR}"
else
  ENVS_EXPLOITANT=()
  echo "ℹ profil de l'exploitant absent (${EXPLOITANT_DIR}/deploy/*/values-{dev,prod}.yaml ; GRAAL_EXPLOITANT_DIR) : ses rendus et couches sont sautés"
fi
export GRAAL_EXPLOITANT_DIR="${EXPLOITANT_DIR}"
ENVS=(${ENVS_EXPLOITANT[@]+"${ENVS_EXPLOITANT[@]}"} vanilla openshift)
values_for() { # <chart> <env>
  case "$2" in
    vanilla)   echo "deploy/$1/values-vanilla.example.yaml" ;;
    openshift) echo "deploy/$1/values-openshift.example.yaml" ;;
    *)         echo "${EXPLOITANT_DIR}/deploy/$1/values-$2.yaml" ;;
  esac
}
# Le fichier SOUS la surcouche (vide hors openshift), et celui que lisent les `--set` de graal.
base_for() { # <chart> <env>
  [[ "$2" == "openshift" ]] && printf '%s\n' -f "deploy/$1/values-vanilla.example.yaml"
  return 0
}
sets_source_for() { # <chart> <env>
  if [[ "$2" == "openshift" ]]; then echo "deploy/$1/values-vanilla.example.yaml"; else values_for "$1" "$2"; fi
}
# Le registre qu'exige l'admission d'un profil (DP-1, 2026-11-12) : le `global.imageRegistry` des
# valeurs de deploy/graal du profil — pour dev et prod celui de la plateforme de l'exploitant
# (règle d'admission), pour vanilla/openshift celui de l'exemple. Vaut pour les trois charts.
registre_for() { # <env>
  python3 -c 'import sys,yaml; print((((yaml.safe_load(open(sys.argv[1])) or {}).get("global") or {}).get("imageRegistry") or "").rstrip("/"))' \
    "$(sets_source_for graal "$1")"
}
# `helm lint` lit values.yaml SEUL, qui ne porte AUCUN registre ni dépôt Keycloak (DP-1) : on en pose
# un, visiblement factice, le temps du lint.
LINT_REGISTRE="registry.example.invalid"
# Le Secret applicatif que vise chaque profil (couche 6).
secret_for() { # <env>
  if [[ "$1" == "vanilla" ]]; then
    python3 -c 'import sys,yaml; print((yaml.safe_load(open(sys.argv[1])) or {}).get("existingSecret") or "graal-app-secrets")' deploy/graal/values-vanilla.example.yaml
  else echo graal-app-secrets; fi
}

CHARTS=("${@:-graal keycloak postgres}")
read -r -a CHARTS <<< "${CHARTS[*]}"

rc=0
fail() { echo "  ✗ $*" >&2; rc=1; }

for chart in "${CHARTS[@]}"; do
  echo "══ deploy/${chart}"
  sets=()
  # 5e couche, keycloak seulement : le thème de connexion livré en ConfigMap est une COPIE de
  # web/tools/keycloak-theme (Helm ne lit pas hors du chart). Une copie qui diverge, ou un fichier
  # du thème absent des `items[].path`, ne fait échouer ni le lint ni kubeconform : la page de
  # connexion perd juste sa marque, en silence. D'où ce contrôle.
  if [[ "${chart}" == "keycloak" ]]; then
    web/tools/keycloak-theme/sync-to-chart.sh --check 2>&1 | sed 's/^/  /' \
      || fail "keycloak : thème de connexion (web/tools/keycloak-theme/sync-to-chart.sh --check)"
  fi
  # Les `--set` du faux tag valent AUSSI pour le lint : sans eux, le `required`
  # de `graal.image` coupe le rendu au milieu et le lint signale une erreur de
  # syntaxe YAML qui n'existe pas. C'est le comportement voulu du `required`
  # (ADR 0004), pas un défaut du chart.
  [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "deploy/${chart}/values.yaml") \
    && sets+=(--set-string "global.imageRegistry=${LINT_REGISTRE}")
  [[ "${chart}" == "keycloak" ]] && sets=(--set-string "keycloakx.image.repository=${LINT_REGISTRE}/graal-runtime/keycloak")
  helm lint "deploy/${chart}" "${sets[@]+"${sets[@]}"}" >/tmp/graal-lint.$$ 2>&1 \
    || { cat /tmp/graal-lint.$$ >&2; fail "${chart} : helm lint"; }
  grep -E '^\[(ERROR|WARNING)\]' /tmp/graal-lint.$$ && fail "${chart} : helm lint a des remarques"
  rm -f /tmp/graal-lint.$$

  for env in "${ENVS[@]}"; do
    values="$(values_for "${chart}" "${env}")"
    [[ -f "${values}" ]] || { echo "  — pas de ${values}, ignoré"; continue; }
    sets=()
    [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "$(sets_source_for "${chart}" "${env}")")
    mapfile -t base < <(base_for "${chart}" "${env}")
    # Même logique que `site.enabled` / `mcp.enabled` pour graal : le CLONE de
    # restauration n'est lu par aucune Application, donc jamais rendu par un
    # contrôle qui ne le force pas — et c'est le jour de l'incident qu'on
    # découvrirait qu'il ne se rend pas. `values-restauration.yaml` porte le clone ;
    # son `timestamp` est vide à dessein (renseigné ce jour-là), on en pose un.
    # Le CR vivant n'y perd rien : le clone n'ajoute que `spec.clone` et des `CLONE_*`.
    [[ "${chart}" == "postgres" ]] && sets=(-f deploy/postgres/values-restauration.yaml
      --set-string clone.timestamp=2026-10-02T09:00:00+00:00 --set catalogueRest.enabled=true)

    # `--namespace graal` REPRODUIT ArgoCD : les objets d'un sous-chart (ici
    # keycloakx) prennent `.Release.Namespace`. Sans ce drapeau ils sortent en
    # `default`, et le contrôle de namespace crie sur un faux problème tout en
    # laissant passer le vrai.
    rendered="$(helm template "graal-${chart}" "deploy/${chart}" \
                  --namespace graal \
                  "${base[@]+"${base[@]}"}" -f "${values}" "${sets[@]+"${sets[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendered}" >&2; fail "${chart}/${env} : helm template"; continue
    fi

    out="$(printf '%s\n' "${rendered}" | kubeconform \
            -strict -summary -verbose \
            -kubernetes-version "${K8S_VERSION}" \
            -schema-location default \
            -schema-location "${SCHEMAS}" 2>&1)"
    kc=$?
    summary="$(printf '%s\n' "${out}" | tail -n 1)"
    printf '  %-14s %s\n' "${env}" "${summary}"
    [[ ${kc} -ne 0 ]] && { printf '%s\n' "${out}" | grep -v '^stdin - .* is valid' >&2; fail "${chart}/${env} : kubeconform"; }
    # Un « Skipped » non nul veut dire qu'un type n'a PAS été vérifié : c'est
    # précisément l'angle mort qu'on refuse.
    [[ "${summary}" =~ Skipped:\ ([1-9][0-9]*) ]] && fail "${chart}/${env} : ${BASH_REMATCH[1]} objet(s) SAUTÉ(s) par kubeconform — schéma CRD manquant dans deploy/schemas/"

    ident=()
    [[ "${env}" == "openshift" ]] && ident=(--sans-identites)
    printf '%s\n' "${rendered}" | python3 deploy/check-rendered.py --name "  ${chart}/${env}" --registre "$(registre_for "${env}")" "${ident[@]+"${ident[@]}"}" \
      || fail "${chart}/${env} : règles d'admission"

    # 4e couche, et la seule qui regarde HORS de deploy/ : les variables émises
    # portent-elles les noms que l'application résout vraiment ? Ni helm lint, ni
    # kubeconform, ni check-rendered.py ne peuvent le voir — un ConfigMap dont
    # aucune clé n'est lue est parfaitement bien formé et parfaitement
    # admissible. C'est pourtant l'état dans lequel la plateforme a démarré :
    # 4 clés lues sur 22.
    # Le chart `graal` seul : c'est lui qui porte graal-api.
    if [[ "${chart}" == "graal" ]]; then
      printf '%s\n' "${rendered}" | python3 deploy/check-env-contract.py --name "  ${chart}/${env}" \
        || fail "${chart}/${env} : dictionnaire chart ↔ application"
    fi
  done
done

# ── 6e couche : le garde de secrets couvre-t-il les TROIS charts ? ────────────
# `api.requiredSecretKeys` est une liste ÉCRITE À LA MAIN dans
# deploy/graal/values.yaml, alors que le Secret `graal-app-secrets` est consommé
# aussi par deploy/keycloak. Une clé ajoutée là-bas n'apparaît nulle part ici, et
# l'opérateur Infisical ne bronche pas : il matérialise « <no value> ».
# Relevé le 2026-09-26 : GRAAL_SEED_CLIENT_SECRET et PLATFORM_ADMIN_PASSWORD
# étaient dans ce cas — realm importé avec un secret littéralement faux, pod vert.
# Cette couche tourne UNE fois, sur le rendu des trois charts concaténé : c'est la
# seule façon de voir une liste qui vit dans un chart et des consommateurs qui
# vivent dans les autres.
if [[ ${#CHARTS[@]} -ge 3 ]]; then
  # Un passage PAR PROFIL : les deux profils ne visent pas le même Secret
  # (`graal-app-secrets` d'Infisical, ou le `existingSecret` de l'installateur).
  for profil in exploitant vanilla; do
    if [[ "${profil}" == "exploitant" ]]; then
      [[ ${#ENVS_EXPLOITANT[@]} -gt 0 ]] || { echo "══ clés du coffre (profil exploitant) : sauté, profil absent"; continue; }
      envs=("${ENVS_EXPLOITANT[@]}")
    else
      envs=(vanilla)
    fi
    echo "══ clés du coffre (les 3 charts, profil ${profil})"
    tous=""
    for chart in graal keycloak postgres; do
      for env in "${envs[@]}"; do
        values="$(values_for "${chart}" "${env}")"
        [[ -f "${values}" ]] || continue
        sets=()
        [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "${values}")
        tous+="$(helm template x "deploy/${chart}" --namespace graal \
                   -f "${values}" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"$'\n---\n'
      done
    done
    printf '%s\n' "${tous}" | python3 deploy/check-vault-keys.py --name "  coffre/${profil}" \
        --secret "$(secret_for "${envs[0]}")" \
      || fail "clés du coffre non gardées par le preflight, profil ${profil} (deploy/check-vault-keys.py)"
  done
else
  echo "══ clés du coffre : sauté (contrôle d'un seul chart ; il lui faut les trois)"
fi

# ── 7e couche : la SOMME des limites tient-elle dans le ResourceQuota ? ───────
# `check-rendered.py` borne chaque CONTENEUR (LimitRange : 2 CPU, 4Gi). Le
# ResourceQuota du namespace borne la SOMME (défauts de la plateforme hôte : 8 CPU,
# 16Gi de limites). Le dépasser ne casse ni le rendu, ni le sync : le DERNIER pod
# demandé est refusé à l'admission, l'Application reste `Synced`, et le pod
# n'apparaît jamais. Mesuré le 2026-09-26 : prod demandait 9,40 CPU pour 8.
# Comme la 6e, cette couche a besoin des trois charts à la fois — un seul chart ne
# dit rien d'une somme. Et elle a besoin de chaque ENVIRONNEMENT séparément : un
# namespace n'héberge qu'un environnement.
if [[ ${#CHARTS[@]} -ge 3 ]]; then
  echo "══ quota du namespace (les 3 charts, par environnement)"
  # `vanilla` aussi : un cluster client n'a pas forcément de ResourceQuota, mais
  # celui qui en pose un à 8 CPU / 16 Gi saura que graal y tient.
  for env in "${ENVS[@]}"; do
    rendu_env=""
    for chart in graal keycloak postgres; do
      values="$(values_for "${chart}" "${env}")"
      [[ -f "${values}" ]] || continue
      sets=()
      if [[ "${chart}" == "graal" ]]; then
        if [[ "${env}" == "vanilla" || "${env}" == "openshift" ]]; then
          mapfile -t sets < <(SANS_CATALOGUE_REST=1 graal_sets_for "$(sets_source_for "${chart}" "${env}")")
        else
          mapfile -t sets < <(graal_sets_for "$(sets_source_for "${chart}" "${env}")")
        fi
      fi
      mapfile -t base < <(base_for "${chart}" "${env}")
      rendu_env+="$(helm template x "deploy/${chart}" --namespace graal \
                      "${base[@]+"${base[@]}"}" -f "${values}" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"$'\n---\n'
    done
    quota=()
    # Les plafonds DEV et PROD sont la derogation de quota de l'exploitant (2026-10-19 : limits
    # 24 CPU / 48 Gi, requests la moitie). vanilla et openshift gardent les defauts courants
    # (8 / 16 Gi) : un client qui installe graal ailleurs n'a pas la derogation.
    [[ "${env}" == "prod" || "${env}" == "dev" ]] && quota=(--quota-cpu 24 --quota-memory 48)
    printf '%s\n' "${rendu_env}" | python3 deploy/check-quota.py --name "  graal/${env}" "${quota[@]+"${quota[@]}"}" \
      || fail "quota du namespace dépassé sur ${env} (deploy/check-quota.py)"
  done
else
  echo "══ quota du namespace : sauté (contrôle d'un seul chart ; il lui faut les trois)"
fi

# ── 8e couche : les manifestes d'administrateur, hors chart ──────────────────
# `deploy/install/graal-run-rbac.yaml` porte un Role et un RoleBinding : il n'est
# dans AUCUN chart (règle 4), aucune Application ArgoCD ne le vise, et il n'a
# donc rien à faire dans la boucle ci-dessus. Mais c'est une COPIE du chart
# chart `deploy/graal-runtime` : une copie qu'on ne compare pas
# dérive, et le client recevrait des verbes que le chart n'accorde plus.
echo "══ deploy/install (manifestes d'administrateur)"
for f in deploy/install/*.yaml; do
  out="$(kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" "${f}" 2>&1)" \
    || { echo "${out}" >&2; fail "${f} : kubeconform"; continue; }
  printf '  %-34s %s\n' "${f#deploy/install/}" "$(tail -n 1 <<<"${out}")"
done
# Le Role est rendu par le chart GENERIQUE `deploy/graal-runtime` (source unique, c1737) : le
# manifeste d'administrateur en est la copie rendue, et le chart doit lui-meme passer le lint.
CHART_RUNTIME="deploy/graal-runtime"
helm lint "${CHART_RUNTIME}" >/dev/null || fail "${CHART_RUNTIME} : helm lint"
sans_commentaires() { sed -e '/^[[:space:]]*#/d' -e '/^[[:space:]]*$/d'; }
if diff <(sans_commentaires < deploy/install/graal-run-rbac.yaml) \
        <(helm template graal-runtime "${CHART_RUNTIME}" | sed 's/managed-by: Helm/managed-by: graal-install/' | sans_commentaires) >/dev/null; then
  echo "  graal-run-rbac.yaml identique au rendu de ${CHART_RUNTIME}"
else
  fail "deploy/install/graal-run-rbac.yaml a DÉRIVÉ de ${CHART_RUNTIME} — le régénérer (INSTALL.md §3)"
fi
# Les trois options (kubeconfig, entrepots geres, moteurs SQL, clusters Zalando) se rendent et sont bien formees.
for opt in kubeconfigAccount.enabled=true managedDatabases=true managedSqlEngines=true managedZalandoClusters=true; do
  [[ "${opt}" == kubeconfigAccount.enabled=true ]] && extra=(--set platformNamespace=graal-run) || extra=()
  out="$(helm template graal-runtime "${CHART_RUNTIME}" --set "${opt}" "${extra[@]}" 2>&1 | kubeconform -strict -summary -ignore-missing-schemas -kubernetes-version "${K8S_VERSION}" 2>&1)" \
    || { echo "${out}" >&2; fail "${CHART_RUNTIME} --set ${opt} : rendu ou kubeconform"; continue; }
  printf '  %-34s %s\n' "--set ${opt}" "$(tail -n 1 <<<"${out}")"
done

# ── 10e couche : alertes et tableaux de bord ──────────────────────────────────
echo "══ alertes et tableaux de bord (deploy/check-rules.py)"
python3 deploy/check-rules.py --autotest >/dev/null \
  || fail "check-rules.py : son autotest échoue (le contrôle ne voit plus une série inconnue)"
python3 deploy/check-rules.py || fail "règles ou tableaux de bord : série inconnue, label ou runbook manquant"
# Le rendu RÉEL de dev et prod de l'exploitant (sans les `--set` d'observabilité forcés ci-dessus) :
# aucun VMRule. Son vmalert sélectionne tous les VMRule et deux VMRule dans un même périmètre font
# boucler l'opérateur — les règles vivent dans le monitoring de la plateforme.
for env in "${ENVS_EXPLOITANT[@]+"${ENVS_EXPLOITANT[@]}"}"; do
  mapfile -t sets < <(graal_sets_for "$(values_for graal "${env}")")
  # graal_sets_for émet des PAIRES (`--set`, `clé=valeur`) : on retire la paire entière.
  clean=(); for ((i=0; i<${#sets[@]}; i++)); do
    if [[ "${sets[i]}" == --set* && ( "${sets[i+1]:-}" == monitoring.* || "${sets[i+1]:-}" == dashboards.* ) ]]; then ((i++)); continue; fi
    clean+=("${sets[i]}")
  done
  # Un rendu qui ÉCHOUE compterait zéro règle et passerait : on l'exige réussi.
  if ! rendu="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal "${env}")" "${clean[@]}" 2>&1)"; then
    echo "${rendu}" >&2; fail "${env} : rendu synchronisé impossible"; continue
  fi
  n="$(grep -cE '^kind: (VMRule|PrometheusRule)$' <<<"${rendu}")"
  if [[ "${n}" == "0" ]]; then
    echo "  ${env} : aucun VMRule ni PrometheusRule dans le rendu synchronisé (règles dans la plateforme)"
  else
    fail "${env} : ${n} objet(s) de règles dans le rendu synchronisé — monitoring.rules.enabled doit rester false dans le profil de l'exploitant"
  fi
done

# ── 11e couche : le mode `trino.catalog.type: rest` (ADR 0084 ; Polaris, ADR 0087) ──
# Les profils ci-dessus rendent l'état VIVANT (catalogue JDBC), Polaris armé mais Trino et les runs
# encore en `jdbc`. Le mode REST — Trino sur Polaris, OAuth2, plus aucune clé S3, contrôle d'accès de
# fichier — n'est rendu par aucun overlay tant que la bascule n'est pas faite : sans cette couche, on
# découvrirait le jour J qu'il ne se rend pas. Mêmes contrôles (kubeconform, admission, dictionnaire,
# coffre), plus ce qu'un run peut joindre de Polaris.
if [[ " ${CHARTS[*]} " == *" graal "* && ${#ENVS_EXPLOITANT[@]} -eq 0 ]]; then
  echo "══ catalogue REST (ADR 0084, Polaris) : sauté, profil dev de l'exploitant absent"
elif [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ catalogue REST (ADR 0084, Polaris) : trino.catalog.type=rest, profil dev"
  mapfile -t sets < <(graal_sets_for "$(values_for graal dev)")
  rest_sets=("${sets[@]}" --set-string trino.catalog.type=rest)
  rendu_rest="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${rest_sets[@]}" 2>&1)"
  if [[ $? -ne 0 ]]; then
    echo "${rendu_rest}" >&2; fail "graal/rest : helm template"
  else
    out="$(printf '%s\n' "${rendu_rest}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/rest : kubeconform"; }
    printf '  %-14s %s\n' "rest" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendu_rest}" | python3 deploy/check-rendered.py --name "  graal/rest" --registre "$(registre_for dev)" || fail "graal/rest : règles d'admission"
    printf '%s\n' "${rendu_rest}" | python3 deploy/check-env-contract.py --name "  graal/rest" || fail "graal/rest : dictionnaire chart ↔ application"
    # Plus AUCUNE clé S3 statique dans Trino (ADR 0084 §4.5) : c'est l'objet même de la bascule. Et le
    # contrôle d'accès reste celui de fichier (ADR 0087 §5 : Polaris n'a pas de pont OPA).
    if printf '%s\n' "${rendu_rest}" | python3 -c '
import sys, yaml
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
err = []
for d in docs:
    if d.get("kind") == "Deployment" and d["metadata"]["name"].startswith("graal-trino"):
        for c in d["spec"]["template"]["spec"]["containers"]:
            for e in c.get("env") or []:
                k = ((e.get("valueFrom") or {}).get("secretKeyRef") or {}).get("key", "")
                if k.startswith("TRINO_S3_"):
                    err.append(f"Trino consomme encore {k}")
    if d.get("kind") == "ConfigMap" and "access-control.properties" in (d.get("data") or {}):
        ac = d["data"]["access-control.properties"]
        if "access-control.name=file" not in ac:
            err.append("Trino en mode rest sans access-control.name=file")
        cat = d["data"].get("catalog.properties") or ""
        if "polaris" not in cat:
            err.append("catalog.properties de Trino ne vise pas Polaris")
        # Revue de sécurité du lot Polaris, point 1 : tant que l isolation SQL est le contrôle EXPLAIN, une vue
        # redéfinie entre l EXPLAIN et l exécution ferait lire un autre locataire — Trino ne lit pas les vues REST.
        if "iceberg.rest-catalog.view-endpoints-enabled=false" not in cat:
            err.append("Trino en mode rest lit les vues REST (iceberg.rest-catalog.view-endpoints-enabled=false attendu)")
print("\n".join(err)); sys.exit(1 if err else 0)
'; then echo "  Trino en mode rest : aucune clé TRINO_S3_*, catalogue sur Polaris sans vues REST, règles de fichier"; else fail "graal/rest : Trino (clé S3 statique, contrôle d accès ou catalogue)"; fi
    # Ce qu'un run joint dans `graal` (filtrage par PORT, GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS) : le port
    # `http` de Polaris, JAMAIS son port de gestion (santé, métriques), que le Service ne publie pas non plus.
    # Deux rendus : avec le relais de graal-api (défaut : Polaris FERMÉ aux runs) et en accès direct
    # (`polaris.runRelay=false` : son port http, et lui seul, ouvert aux runs) — revue du relais, point 8.
    rendu_direct="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${rest_sets[@]}" --set polaris.runRelay=false 2>&1)"
    for variante in relais direct; do
    if [[ ${variante} == relais ]]; then rendu="${rendu_rest}"; else rendu="${rendu_direct}"; fi
    if printf '%s\n' "${rendu}" | python3 -c '
import sys, yaml
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
ports = set()
for d in docs:
    if d.get("kind") == "ConfigMap" and "GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS" in (d.get("data") or {}):
        ports = set(d["data"]["GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS"].split(","))
err = []
http = mgmt = None
for d in docs:
    if d.get("kind") == "Deployment" and d["metadata"]["name"].endswith("-polaris"):
        for c in d["spec"]["template"]["spec"]["containers"]:
            for p in c.get("ports") or []:
                if p["name"] == "http": http = str(p["containerPort"])
                if p["name"] == "management": mgmt = str(p["containerPort"])
if not http or not mgmt: err.append("Deployment Polaris sans ports http et management")
for d in docs:
    if d.get("kind") == "Service" and d["metadata"]["name"].endswith("-polaris"):
        sp = [(str(p.get("port")), str(p.get("targetPort"))) for p in d["spec"]["ports"]]
        if sp != [(http, "http")]: err.append(f"Service Polaris : ports {sp}, attendu le seul {http} → http")
relay = any(d.get("kind") == "ConfigMap" and (d.get("data") or {}).get("GRAAL_ICEBERG_POLARIS_RUN_RELAY") == "true" for d in docs)
if relay:
    # Par le relais de graal-api : Polaris reste FERMÉ aux runs.
    if http and http in ports: err.append(f"le port {http} de Polaris est ouvert aux runs alors que le relais est actif")
else:
    if not ports: err.append("GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS absent du rendu")
    if http and http not in ports: err.append(f"le port {http} de Polaris n est pas ouvert aux runs en mode rest")
if mgmt and mgmt in ports: err.append(f"le port de gestion {mgmt} de Polaris est ouvert aux runs")
print("\n".join(err)); sys.exit(1 if err else 0)
'; then echo "  runs → graal (${variante}) : Polaris fermé aux runs (relais) ou sur son port http seul (direct) ; port de gestion ni publié ni ouvert"; else fail "graal/rest (${variante}) : ports de Polaris (Service, runs)"; fi
    done
    if [[ ${#CHARTS[@]} -ge 3 ]]; then
      tous="${rendu_rest}"$'\n---\n'
      for chart in keycloak postgres; do
        tous+="$(helm template x "deploy/${chart}" --namespace graal -f "$(values_for "${chart}" dev)" 2>/dev/null)"$'\n---\n'
      done
      printf '%s\n' "${tous}" | python3 deploy/check-vault-keys.py --name "  coffre/rest" --trino-rest \
        || fail "clés du coffre non gardées par le preflight, mode rest (deploy/check-vault-keys.py --trino-rest)"
    fi
  fi
fi

# ── Connecteur claude.ai du serveur MCP (mcp.oauth) ──────────────────────────
# Dev et prod l'arment (origine publique + rappels de claude.ai sur le `graal-ui` des realms ; prod armée
# le 2026-10-28 sur le go de Vincent après sa validation sur dev). Le jeton d'agent (`/mcp`, REQUIRE_BEARER)
# reste figé partout, et `directAccessGrantsEnabled` de prod reste à "false".
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal : connecteur claude.ai (mcp.oauth)"
  [[ ${#ENVS_EXPLOITANT[@]} -gt 0 ]] || echo "  sauté : profil de l'exploitant absent"
  for env in "${ENVS_EXPLOITANT[@]+"${ENVS_EXPLOITANT[@]}"}"; do
    mapfile -t sets < <(graal_sets_for "$(sets_source_for graal "${env}")")
    mapfile -t base < <(base_for graal "${env}")
    rendu="$(helm template x deploy/graal --namespace graal "${base[@]+"${base[@]}"}" \
               -f "$(values_for graal "${env}")" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"
    grep -q 'GRAAL_MCP_REQUIRE_BEARER: "1"' <<<"${rendu}" || fail "mcp/${env} : GRAAL_MCP_REQUIRE_BEARER n'est plus figé à \"1\""
    if [[ "${env}" == "dev" ]]; then
      grep -q '^  GRAAL_MCP_PUBLIC_URL: "https://mcp\.dev\.graal\.systems"$' <<<"${rendu}" \
        || fail "mcp/dev : GRAAL_MCP_PUBLIC_URL absent ou différent de l'hôte mcp.dev"
      grep -q '^  GRAAL_KEYCLOAK_UI_EXTRA_REDIRECT_URIS: ".*https://claude\.ai/api/mcp/auth_callback' <<<"${rendu}" \
        || fail "mcp/dev : le rappel de claude.ai n'est pas posé sur graal-ui"
      grep -q '^  GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS: "true"$' <<<"${rendu}" \
        || fail "dev : uiDirectAccessGrants n'est plus à \"true\" (scripts et smoke de démo)"
    else
      grep -q '^  GRAAL_MCP_PUBLIC_URL: "https://mcp\.graal\.systems"$' <<<"${rendu}" \
        || fail "mcp/prod : GRAAL_MCP_PUBLIC_URL absent ou différent de l'hôte mcp.graal.systems"
      grep -q '^  GRAAL_KEYCLOAK_UI_EXTRA_REDIRECT_URIS: ".*https://claude\.ai/api/mcp/auth_callback' <<<"${rendu}" \
        || fail "mcp/prod : le rappel de claude.ai n'est pas posé sur graal-ui"
      grep -q '^  GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS: "false"$' <<<"${rendu}" \
        || fail "prod : uiDirectAccessGrants n'est plus à \"false\""
    fi
    # L'AS annoncé est Keycloak avec son vrai issuer : le MCP lit ses métadonnées en interne et le
    # VirtualServer d'identité lui confie ce SEUL chemin (sinon claude.ai refuse : issuer != iss).
    grep -q '^  GRAAL_KEYCLOAK_INTERNAL_URL: "http://graal-keycloak-http"$' <<<"${rendu}" \
      || fail "mcp/${env} : GRAAL_KEYCLOAK_INTERNAL_URL absent ou différent du Service interne de Keycloak"
  done
  for env in "${ENVS_EXPLOITANT[@]+"${ENVS_EXPLOITANT[@]}"}"; do
    hote="mcp.graal.systems"; [[ "${env}" == "dev" ]] && hote="mcp.dev.graal.systems"
    kc="$(helm template x deploy/keycloak --namespace graal -f "$(values_for keycloak "${env}")" 2>/dev/null)"
    grep -q "^    - path: '~ \^/\\\.well-known/oauth-authorization-server/realms/\[\^/\]+\$'$" <<<"${kc}" \
      || fail "keycloak/${env} : la route des métadonnées RFC 8414 vers le MCP est absente ou élargie"
    grep -q "value: \"${hote}\"" <<<"${kc}" \
      || fail "keycloak/${env} : l'en-tête Host de la route MCP n'est pas ${hote}"
    [[ "$(grep -c 'upstream: mcp$' <<<"${kc}")" == "1" ]] \
      || fail "keycloak/${env} : le MCP doit avoir UNE seule route sur l'hôte d'identité"
  done
  echo "  mcp.oauth : dev et prod armés, jeton d'agent figé, AS = Keycloak"
fi

# ── 12e couche : le pont YARN exposé par TransportServer (ADR 0105, lot H11) ──────────────
# Aucun overlay ne l'active (la GlobalConfiguration et ses listeners sont de l'infra) : sans cette couche, le
# premier rendu réel serait le jour de la bascule. kubeconform AVEC le schéma TransportServer, admission, et
# deux invariants : RM et historique seulement (jamais 8030/8031), vers le Service INTERNE du pont.
if [[ " ${CHARTS[*]} " == *" graal "* && ${#ENVS_EXPLOITANT[@]} -eq 0 ]]; then
  echo "══ pont YARN joignable (ADR 0105, H11) : sauté, profil dev de l'exploitant absent"
elif [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ pont YARN joignable (ADR 0105, H11) : yarnBridge.exposure.type=TransportServer, profil dev"
  mapfile -t sets < <(graal_sets_for "$(values_for graal dev)")
  ts_sets=("${sets[@]}" --set yarnBridge.enabled=true --set yarnBridge.exposure.type=TransportServer
           --set yarnBridge.exposure.transportServer.rmListener=yarn-rm
           --set yarnBridge.exposure.transportServer.historyListener=yarn-history)
  rendu_ts="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${ts_sets[@]}" 2>&1)"
  if [[ $? -ne 0 ]]; then
    echo "${rendu_ts}" >&2; fail "graal/yarn-transportserver : helm template"
  else
    out="$(printf '%s\n' "${rendu_ts}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/yarn-transportserver : kubeconform"; }
    printf '  %-14s %s\n' "transport" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendu_ts}" | python3 deploy/check-rendered.py --name "  graal/yarn-transportserver" --registre "$(registre_for dev)" \
      || fail "graal/yarn-transportserver : règles d'admission"
    printf '%s\n' "${rendu_ts}" | python3 -c '
import sys, yaml
ts = [d for d in yaml.safe_load_all(sys.stdin) if d and d.get("kind") == "TransportServer"]
ports = sorted(u["port"] for d in ts for u in d["spec"]["upstreams"])
services = {u["service"] for d in ts for u in d["spec"]["upstreams"]}
if ports != [8032, 10020] or services != {"graal-yarn-bridge"}:
    sys.exit(f"TransportServer : ports {ports}, services {sorted(services)} — attendu RM 8032 et historique 10020 vers graal-yarn-bridge")
' || fail "graal/yarn-transportserver : RM et historique seulement, vers le Service interne"
  fi
fi
# ── 13e couche : le réglage Kerberos de deploy/keycloak (lot K7, ADR 0114 décision 7) ─────────────
# Aucun overlay de dev ni de prod ne l'active (mono-locataire seulement) : sans cette couche, le premier rendu
# allumé serait chez un client. Profil vanilla + values-kerberos.example.yaml, puis la variante « ConfigMap
# fournie » : kubeconform, admission, et les invariants — la keytab et le krb5.conf montés EN PLUS du realm et
# du thème (jamais à leur place), aucun Secret rendu, la ConfigMap rendue seulement pour `krb5Conf`. Puis les
# gardes : sans Secret, sans krb5.conf, ou avec les deux sources, le rendu échoue.
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak : SSO SPNEGO (global.graal.kerberos), profil vanilla + values-kerberos.example.yaml"
  krb_base=(--namespace graal -f deploy/keycloak/values-vanilla.example.yaml -f deploy/keycloak/values-kerberos.example.yaml)
  for variante in rendue fournie; do
    krb_sets=()
    [[ "${variante}" == "fournie" ]] && krb_sets=(--set global.graal.kerberos.krb5Conf=
      --set-string global.graal.kerberos.krb5ConfigMapName=krb5-du-client --set-string global.graal.kerberos.krb5ConfigMapKey=krb5.ini)
    rendu_krb="$(helm template graal-keycloak deploy/keycloak "${krb_base[@]}" "${krb_sets[@]+"${krb_sets[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendu_krb}" >&2; fail "keycloak/kerberos-${variante} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendu_krb}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "keycloak/kerberos-${variante} : kubeconform"; }
    printf '  %-14s %s\n' "krb-${variante}" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendu_krb}" | python3 deploy/check-rendered.py --name "  keycloak/kerberos-${variante}" --registre "$(registre_for vanilla)" \
      || fail "keycloak/kerberos-${variante} : règles d'admission"
    printf '%s\n' "${rendu_krb}" | python3 -c '
import sys, yaml
variante = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
if any(d["kind"] == "Secret" for d in docs):
    sys.exit("un Secret est rendu : la keytab est le Secret de l exploitant, jamais celui du chart")
sts = [d for d in docs if d["kind"] == "StatefulSet"]
spec = sts[0]["spec"]["template"]["spec"]
vols = {v["name"]: v for v in spec["volumes"]}
mounts = {m["name"]: m for c in spec["containers"] for m in c.get("volumeMounts", [])}
for nom in ("realm-import", "graal-theme", "graal-kerberos-keytab", "graal-kerberos-krb5"):
    if nom not in vols or nom not in mounts:
        sys.exit(f"volume ou montage {nom} absent : la surcouche Kerberos doit S AJOUTER au realm et au thème")
kt = vols["graal-kerberos-keytab"]["secret"]
if kt["secretName"] != "graal-keycloak-kerberos" or kt["defaultMode"] != 0o440 or kt["items"] != [{"key": "http.keytab", "path": "http.keytab"}]:
    sys.exit(f"volume de la keytab inattendu : {kt}")
mkt, mkc = mounts["graal-kerberos-keytab"], mounts["graal-kerberos-krb5"]
if mkt != {"name": "graal-kerberos-keytab", "mountPath": "/opt/keycloak/kerberos", "readOnly": True}:
    sys.exit(f"montage de la keytab inattendu : {mkt}")
if mkc != {"name": "graal-kerberos-krb5", "mountPath": "/etc/krb5.conf", "subPath": "krb5.conf", "readOnly": True}:
    sys.exit(f"montage du krb5.conf inattendu : {mkc}")
cm = vols["graal-kerberos-krb5"]["configMap"]
rendues = [d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-keycloak-krb5"]
if variante == "rendue":
    if cm != {"name": "graal-keycloak-krb5", "items": [{"key": "krb5.conf", "path": "krb5.conf"}]} or len(rendues) != 1 \
            or "default_realm = CORP.EXAMPLE.COM" not in rendues[0]["data"]["krb5.conf"]:
        sys.exit(f"krb5.conf rendu : volume {cm}, {len(rendues)} ConfigMap graal-keycloak-krb5")
else:
    if cm != {"name": "krb5-du-client", "items": [{"key": "krb5.ini", "path": "krb5.conf"}]} or rendues:
        sys.exit(f"krb5.conf fourni : volume {cm}, {len(rendues)} ConfigMap rendue (attendu 0)")
' "${variante}" || fail "keycloak/kerberos-${variante} : montages Kerberos"
  done
  for garde in "global.graal.kerberos.keytabSecretName=" "global.graal.kerberos.krb5Conf=" \
               "global.graal.kerberos.krb5ConfigMapName=les-deux" "global.graal.kerberos.keytabSecretName=Mauvais_Nom"; do
    if helm template graal-keycloak deploy/keycloak "${krb_base[@]}" --set-string "${garde}" >/dev/null 2>&1; then
      fail "keycloak/kerberos : la garde laisse passer --set-string ${garde}"
    fi
  done
  echo "  gardes : Secret absent, krb5.conf absent, deux sources, nom invalide → rendu refusé"
fi

# ── 14e couche : les autorités de certification supplémentaires de deploy/keycloak (2026-11-28) ─────────────────
# `global.graal.truststore` (ADR 0114, précision du 2026-11-27 : l'autorité LDAPS d'un AD). Aucun overlay de dev ni de
# prod ne l'active. Trois variantes, une par source : `rendue` (vanilla + Kerberos + values-truststore.example.yaml :
# les deux réglages ensemble), `configmap` (vanilla, ConfigMap de l'exploitant à deux clés) et `secret` (OpenShift,
# Secret de l'exploitant, un chemin de plus). kubeconform, admission, puis les invariants : montage en lecture seule
# EN PLUS du realm, du thème (et de Kerberos), seules les clés citées projetées, UNE variable KC_TRUSTSTORE_PATHS qui
# cite exactement ces fichiers, aucun Secret rendu, la ConfigMap rendue seulement pour `certificates`. Puis les
# gardes, chacune reconnue à son message.
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak : autorités supplémentaires (global.graal.truststore), trois sources"
  K=deploy/keycloak
  for variante in rendue configmap secret; do
    case "${variante}" in
      rendue)    ts_args=(-f "${K}/values-vanilla.example.yaml" -f "${K}/values-kerberos.example.yaml" -f "${K}/values-truststore.example.yaml") ;;
      configmap) ts_args=(-f "${K}/values-vanilla.example.yaml" --set global.graal.truststore.enabled=true
                          --set-string global.graal.truststore.configMapName=bundle-entreprise
                          --set 'global.graal.truststore.keys={ca-bundle.pem,racine.crt}') ;;
      secret)    ts_args=(-f "${K}/values-vanilla.example.yaml" -f "${K}/values-openshift.example.yaml"
                          --set global.graal.truststore.enabled=true --set-string global.graal.truststore.secretName=autorite-ad
                          --set 'global.graal.truststore.keys={ca.crt}'
                          --set 'global.graal.truststore.additionalPaths={/opt/keycloak/conf/entreprise.p12}') ;;
    esac
    rendu_ts="$(helm template graal-keycloak "${K}" --namespace graal "${ts_args[@]}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendu_ts}" >&2; fail "keycloak/truststore-${variante} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendu_ts}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "keycloak/truststore-${variante} : kubeconform"; }
    printf '  %-14s %s\n' "ts-${variante}" "$(tail -n 1 <<<"${out}")"
    profil=vanilla; [[ "${variante}" == "secret" ]] && profil=openshift
    controle_ids=(); [[ "${profil}" == "openshift" ]] && controle_ids=(--sans-identites)
    printf '%s\n' "${rendu_ts}" | python3 deploy/check-rendered.py --name "  keycloak/truststore-${variante}" --registre "$(registre_for "${profil}")" \
        "${controle_ids[@]+"${controle_ids[@]}"}" \
      || fail "keycloak/truststore-${variante} : règles d'admission"
    printf '%s\n' "${rendu_ts}" | python3 -c '
import sys, yaml
variante = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
if any(d["kind"] == "Secret" for d in docs):
    sys.exit("un Secret est rendu : une autorité vient de certificates (ConfigMap) ou du Secret de l exploitant, jamais d un Secret du chart")
spec = [d for d in docs if d["kind"] == "StatefulSet"][0]["spec"]["template"]["spec"]
vols = {v["name"]: v for v in spec["volumes"]}
c = spec["containers"][0]
mounts = {m["name"]: m for m in c.get("volumeMounts", [])}
attendus = ["realm-import", "graal-theme", "graal-truststore"] + (["graal-kerberos-keytab", "graal-kerberos-krb5"] if variante == "rendue" else [])
for nom in attendus:
    if nom not in vols or nom not in mounts:
        sys.exit(f"volume ou montage {nom} absent : les autorités doivent S AJOUTER au realm, au thème et à Kerberos")
if mounts["graal-truststore"] != {"name": "graal-truststore", "mountPath": "/opt/keycloak/truststores", "readOnly": True}:
    sys.exit("montage des autorités inattendu : " + str(mounts["graal-truststore"]))
src = {k: v for k, v in vols["graal-truststore"].items() if k != "name"}
fichiers = {"rendue": ["ad-ca.pem"], "configmap": ["ca-bundle.pem", "racine.crt"], "secret": ["ca.crt"]}[variante]
items = [{"key": f, "path": f} for f in fichiers]
attendu = {"rendue": {"configMap": {"name": "graal-keycloak-truststore", "defaultMode": 0o444, "items": items}},
           "configmap": {"configMap": {"name": "bundle-entreprise", "defaultMode": 0o444, "items": items}},
           "secret": {"secret": {"secretName": "autorite-ad", "defaultMode": 0o444, "items": items}}}[variante]
if src != attendu:
    sys.exit(f"volume des autorités inattendu : {src}, attendu {attendu}")
env = [e for e in c.get("env", []) if e["name"] == "KC_TRUSTSTORE_PATHS"]
chemins = ",".join([f"/opt/keycloak/truststores/{f}" for f in fichiers] + (["/opt/keycloak/conf/entreprise.p12"] if variante == "secret" else []))
if env != [{"name": "KC_TRUSTSTORE_PATHS", "value": chemins}]:
    sys.exit(f"KC_TRUSTSTORE_PATHS : {env}, attendu UNE variable valant {chemins}")
rendues = [d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-keycloak-truststore"]
if variante == "rendue":
    if len(rendues) != 1 or sorted(rendues[0]["data"]) != ["ad-ca.pem"] or "-----BEGIN CERTIFICATE-----" not in rendues[0]["data"]["ad-ca.pem"]:
        sys.exit(f"ConfigMap graal-keycloak-truststore : {rendues}")
elif rendues:
    sys.exit("ConfigMap graal-keycloak-truststore rendue alors que la source est celle de l exploitant")
' "${variante}" || fail "keycloak/truststore-${variante} : montage et KC_TRUSTSTORE_PATHS"
  done
  # Chaque garde : le rendu doit ÉCHOUER, et en le disant (le motif est un morceau du message de templates/truststore.yaml).
  # Les deux PEM fautifs passent par --set-file : un fichier temporaire, supprimé aussitôt après.
  ts_tmp="$(mktemp -d)"
  printf -- '-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n-----BEGIN PRIVATE KEY-----\nMIIE\n-----END PRIVATE KEY-----\n' > "${ts_tmp}/avec-cle.pem"
  printf 'pas un certificat\n' > "${ts_tmp}/pas-pem.pem"
  ts_on=(--namespace graal -f "${K}/values-vanilla.example.yaml" --set global.graal.truststore.enabled=true)
  ts_ex=(-f "${K}/values-truststore.example.yaml")
  ts_gardes=(
    "une seule source|${ts_ex[*]} --set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={ca.crt}"
    "une seule source|--set-string global.graal.truststore.configMapName=bundle --set-string global.graal.truststore.secretName=autorite --set global.graal.truststore.keys={ca.crt}"
    "est requis quand truststore.enabled|"
    "RFC 1123|--set-string global.graal.truststore.configMapName=Mauvais_Nom --set global.graal.truststore.keys={ca.crt}"
    "RFC 1123|--set-string global.graal.truststore.secretName=Mauvais_Nom --set global.graal.truststore.keys={ca.crt}"
    "keys est requis|--set-string global.graal.truststore.secretName=autorite"
    "ressemble à une clé privée|--set-string global.graal.truststore.secretName=autorite --set global.graal.truststore.keys={ca.crt,tls.key}"
    "citée deux fois|--set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={ca.crt,ca.crt}"
    "pas une clé valide|--set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={../ca.crt}"
    "ne s'emploie qu'avec|${ts_ex[*]} --set global.graal.truststore.keys={ca.crt}"
    "CLÉ PRIVÉE|--set-file global.graal.truststore.certificates.ad-ca\\.pem=${ts_tmp}/avec-cle.pem"
    "n'est pas un certificat PEM|--set-file global.graal.truststore.certificates.ad-ca\\.pem=${ts_tmp}/pas-pem.pem"
    "chemin ABSOLU|${ts_ex[*]} --set global.graal.truststore.additionalPaths={relatif.p12}"
  )
  for g in "${ts_gardes[@]}"; do
    motif="${g%%|*}"; read -r -a extra <<<"${g#*|}"
    sortie="$(helm template graal-keycloak "${K}" "${ts_on[@]}" "${extra[@]+"${extra[@]}"}" 2>&1)" \
      && { fail "keycloak/truststore : la garde « ${motif} » laisse passer ${g#*|}"; continue; }
    grep -qF -- "${motif}" <<<"${sortie}" \
      || { printf '%s\n' "${sortie}" | tail -n 2 >&2; fail "keycloak/truststore : refus sans le motif « ${motif} » (${g#*|})"; }
  done
  rm -rf "${ts_tmp}"
  echo "  gardes : deux sources (×2), aucune source, nom invalide (ConfigMap, Secret), keys absentes, clé .key, clé en double, clé invalide, keys avec certificates, clé privée en PEM, PEM invalide, chemin relatif → ${#ts_gardes[@]} refus nommés"
fi

# ── 15e couche : changement d'hôte applicatif, hôte canonique et ALIAS (ADR 0128, 2026-12-17) ──────────────
# `api.ingress.tls.secretName` (certificat FOURNI de l'hôte canonique, sans cert-manager) et `api.ingress.aliases`
# (l'ancien hôte sert les chemins des machines et renvoie un navigateur en 301). Aucun overlay ne les pose avant la
# bascule : sans cette couche, leur premier rendu serait celui de la production. Profil vanilla passé en
# VirtualServer, cert-manager armé, edge et relais d'images armés (routes `=/mqtt` et `/v2/`). Invariants : l'hôte
# canonique sans bloc cert-manager ; l'alias avec cert-manager et le Secret de l'ancien hôte (pas de réémission) ;
# les MÊMES routes que l'hôte canonique sauf `/`, qui renvoie en 301 vers l'hôte canonique avec `${request_uri}` ;
# les URL de console admises par les realms = canonique puis alias ; le service de jeton du relais suit l'hôte.
# Puis sans les réglages : aucun alias, cert-manager comme avant. Puis les gardes. Et le realm admin de
# deploy/keycloak avec `urls.consoleAliases`.
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal : hôte canonique à certificat fourni et alias (api.ingress.tls.secretName, api.ingress.aliases)"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  alias_base=(--namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" --set ingress.kind=virtualserver
              --set-string ingress.tls.secretName= --set ingress.tls.certManager.enabled=true
              --set edge.enabled=true --set edge.registry.enabled=true --set-string edge.registry.upstream=harbor.example.invalid)
  alias_on=(--set-string api.ingress.host=data.client.example --set-string api.ingress.tls.secretName=graal-data-public-tls
            --set 'api.ingress.aliases={app.graal.example.com,ancien.graal.example.com}')
  for variante in alias defaut; do
    extra=(); [[ "${variante}" == "alias" ]] && extra=("${alias_on[@]}")
    rendu_alias="$(helm template graal deploy/graal "${alias_base[@]}" "${extra[@]+"${extra[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendu_alias}" >&2; fail "graal/${variante} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendu_alias}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/${variante} : kubeconform"; }
    printf '  %-14s %s\n' "hote-${variante}" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendu_alias}" | python3 deploy/check-rendered.py --name "  graal/hote-${variante}" --registre "$(registre_for vanilla)" \
      || fail "graal/hote-${variante} : règles d'admission"
    printf '%s\n' "${rendu_alias}" | python3 -c '
import sys, yaml
variante = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
vs = {d["spec"]["host"]: d for d in docs if d["kind"] == "VirtualServer" and d["metadata"]["labels"]["app"] == "graal-app"}
cm = [d["data"] for d in docs if d["kind"] == "ConfigMap" and "GRAAL_KEYCLOAK_UI_REDIRECT_URIS" in (d.get("data") or {})][0]
nginx = [d["data"]["nginx.conf"] for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-edge-registry-config"][0]
def routes(d):
    return {r["path"]: r["action"] for r in d["spec"]["routes"]}
if variante == "defaut":
    if sorted(vs) != ["app.graal.example.com"]:
        sys.exit(f"sans alias : VirtualServer applicatifs {sorted(vs)}, attendu le seul app.graal.example.com")
    tls = vs["app.graal.example.com"]["spec"]["tls"]
    if tls != {"secret": "graal-app-certificate-secret", "redirect": {"enable": True, "code": 301}, "cert-manager": {"issuer": "graal-issuer"}}:
        sys.exit(f"sans réglage : le TLS de l hôte applicatif a changé : {tls}")
    if cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"] != "https://app.graal.example.com" or "graal_registry_host" in nginx:
        sys.exit("sans alias : URL de console ou défi du relais changés")
    sys.exit(0)
if sorted(vs) != ["ancien.graal.example.com", "app.graal.example.com", "data.client.example"]:
    sys.exit(f"VirtualServer applicatifs {sorted(vs)}")
canon, alias, second = vs["data.client.example"]["spec"], vs["app.graal.example.com"]["spec"], vs["ancien.graal.example.com"]["spec"]
tc, ta, t2 = canon["tls"], alias["tls"], second["tls"]
if tc != {"secret": "graal-data-public-tls", "redirect": {"enable": True, "code": 301}}:
    sys.exit(f"hôte canonique : {tc} — attendu le Secret fourni, SANS cert-manager")
if ta != {"secret": "graal-app-certificate-secret", "redirect": {"enable": True, "code": 301}, "cert-manager": {"issuer": "graal-issuer"}}:
    sys.exit(f"premier alias : {ta} — attendu le Secret de l ancien hôte, par cert-manager")
if t2.get("secret") != "graal-app-alias-ancien-graal-example-com-certificate-secret" or "cert-manager" not in t2:
    sys.exit(f"second alias : {t2}")
rc, ra = routes(vs["data.client.example"]), routes(vs["app.graal.example.com"])
if list(rc) != list(ra):
    sys.exit(f"routes de l alias {list(ra)} ≠ routes de l hôte canonique {list(rc)}")
for path in rc:
    if path != "/" and rc[path] != ra[path]:
        sys.exit(f"route {path} : alias {ra[path]} ≠ canonique {rc[path]}")
for path in ("/api", "/mlflow", "=/push", "=/mqtt", "/v2/", "/iceberg", "/internal"):
    if path not in ra:
        sys.exit(f"l alias ne sert pas {path}")
racine_c, racine_a = rc["/"], ra["/"]
if racine_c != {"pass": "console"} or racine_a != {"redirect": {"url": "https://data.client.example${request_uri}", "code": 301}}:
    sys.exit(f"route / : canonique {racine_c}, alias {racine_a}")
if any(u["name"] == "console" for u in alias["upstreams"]):
    sys.exit("l alias déclare encore l upstream de la console")
if cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"] != "https://data.client.example,https://app.graal.example.com,https://ancien.graal.example.com":
    sys.exit("GRAAL_KEYCLOAK_UI_REDIRECT_URIS : " + cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"])
if cm["GRAAL_CONSOLE_URL"] != "https://data.client.example":
    sys.exit("GRAAL_CONSOLE_URL : " + cm["GRAAL_CONSOLE_URL"])
for ligne in ("default data.client.example;", "app.graal.example.com app.graal.example.com;", "realm=\"https://${graal_registry_host}/v2/_token\""):
    if ligne not in nginx:
        sys.exit("relais d images : il manque " + ligne)
' "${variante}" || fail "graal/hote-${variante} : hôte canonique, alias, routes ou URL de console"
  done
  # Chaque garde : le rendu doit ÉCHOUER, et en le disant.
  alias_gardes=(
    "est deja servi|--set-string api.ingress.host=data.client.example --set api.ingress.aliases={data.client.example}"
    "est deja servi|--set api.ingress.aliases={app.graal.example.com}"
    "est deja servi|--set api.ingress.aliases={ancien.example.com,ancien.example.com}"
    "n'est pas un nom d'hote|--set api.ingress.aliases={https://ancien.example.com}"
    "ne sont rendus qu'en VirtualServer|--set ingress.kind=ingress --set api.ingress.aliases={ancien.example.com}"
    "ne sont rendus qu'en VirtualServer|--set ingress.kind=ingress --set-string api.ingress.tls.secretName=fourni"
  )
  for g in "${alias_gardes[@]}"; do
    motif="${g%%|*}"; read -r -a extra <<<"${g#*|}"
    sortie="$(helm template graal deploy/graal "${alias_base[@]}" "${extra[@]}" 2>&1)" \
      && { fail "graal/hote : la garde « ${motif} » laisse passer ${g#*|}"; continue; }
    grep -qF -- "${motif}" <<<"${sortie}" \
      || { printf '%s\n' "${sortie}" | tail -n 2 >&2; fail "graal/hote : refus sans le motif « ${motif} » (${g#*|})"; }
  done
  echo "  gardes : alias = hôte canonique, alias = hôte par défaut, alias en double, URL au lieu d'un hôte, profil Ingress (×2) → ${#alias_gardes[@]} refus nommés"
fi
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak : URL de console supplémentaires du realm admin (urls.consoleAliases)"
  for variante in alias defaut; do
    extra=(--set-string urls.console=https://data.client.example)
    [[ "${variante}" == "alias" ]] && extra+=(--set 'urls.consoleAliases={https://app.graal.example.com}')
    rendu_kc="$(helm template x deploy/keycloak --namespace graal -f deploy/keycloak/values-vanilla.example.yaml "${extra[@]}" 2>&1)" \
      || { echo "${rendu_kc}" >&2; fail "keycloak/console-${variante} : helm template"; continue; }
    printf '%s\n' "${rendu_kc}" | python3 deploy/check-realm-export.py "keycloak/console-${variante}" \
      || fail "keycloak/console-${variante} : le realm admin rendu viole une règle de Keycloak"
    printf '%s\n' "${rendu_kc}" | python3 -c '
import json, sys, yaml
variante = sys.argv[1]
realm = [json.loads(v) for d in yaml.safe_load_all(sys.stdin) if d and d.get("kind") == "ConfigMap"
         for k, v in (d.get("data") or {}).items() if k.startswith("realm-export")][0]
ui = [c for c in realm["clients"] if c["clientId"] == "graal-ui"][0]
urls = ["https://data.client.example"] + (["https://app.graal.example.com"] if variante == "alias" else [])
attendu = ([u + "/*" for u in urls], urls, "##".join(u + "/*" for u in urls), "https://data.client.example", "https://data.client.example/")
vu = (ui["redirectUris"], ui["webOrigins"], ui["attributes"]["post.logout.redirect.uris"], ui["rootUrl"], ui["baseUrl"])
if vu != attendu:
    sys.exit(f"graal-ui : {vu}, attendu {attendu}")
' "${variante}" && echo "  console-${variante} : graal-ui admet $([[ ${variante} == alias ]] && echo 'l hôte canonique et l alias' || echo 'l hôte canonique seul')" \
      || fail "keycloak/console-${variante} : redirections, origines ou déconnexion de graal-ui"
  done
fi

echo "══ keycloak : realm admin rendu, règles de Keycloak (deploy/check-realm-export.py)"
python3 deploy/check-realm-export.py --autotest \
  || fail "check-realm-export.py : son contrôle négatif échoue (le vérificateur ne voit plus les défauts)"
for env in "${ENVS_EXPLOITANT[@]+"${ENVS_EXPLOITANT[@]}"}"; do
  helm template x deploy/keycloak --namespace graal -f "$(values_for keycloak "${env}")" 2>/dev/null \
    | python3 deploy/check-realm-export.py "keycloak/${env}" \
    || fail "keycloak/${env} : le realm admin rendu viole une règle de Keycloak (voir ci-dessus)"
done

echo "══ k3d : Secrets cités par les rendus (dev/k3d/platform/checks/secrets-k3d.py)"
python3 dev/k3d/platform/checks/secrets-k3d.py --autotest >/dev/null \
  || fail "secrets-k3d.py : son contrôle négatif échoue (le vérificateur ne voit plus un Secret absent)"
# Les rendus k3d empilent values-dev.yaml de l'exploitant : sans lui, rien à rendre.
if [[ ${#ENVS_EXPLOITANT[@]} -gt 0 ]]; then
  python3 dev/k3d/platform/checks/secrets-k3d.py \
    || fail "un chart rendu pour k3d cite un Secret (ou une clé) que k3d ne fournit pas"
else
  echo "  sauté : profil de l'exploitant absent (les rendus k3d partent de values-dev.yaml)"
fi

echo
if [[ ${rc} -eq 0 ]]; then
  echo "✅ charts conformes (k8s ${K8S_VERSION}, catalogue CRD deploy/schemas/)."
else
  echo "❌ au moins un contrôle a échoué." >&2
fi
exit ${rc}
