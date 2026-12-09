#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Pousse les images de graal dans Harbor SANS la CI — le pont de secours pour un déploiement
# sur `dev` quand la CI ne tourne pas.
#
#   HARBOR_PUSHER_SECRET=… dev/push-images.sh --tag <tag> [--app] [--runtime] [--dry-run]
#     --tag       tag des images APPLICATIVES (graal-api, graal-lowcode, graal-console, graal-site). Par
#                 convention Tekton : le SHA court du commit construit (`git rev-parse --short HEAD`).
#     --app       construit et pousse les quatre images applicatives (projet Harbor `graal`, privé)
#     --runtime   construit et pousse les onze images d'exécution (projet `graal-runtime`, public),
#                 avec LEURS tags (runtime-images/README.md), jamais le tag applicatif
#     --dry-run   construit et étiquette, n'exécute ni `docker login` ni `docker push`
#
# ┌─ CE QUE CE SCRIPT N'EST PAS ───────────────────────────────────────────────────────────────┐
# │ Pas la chaîne cible. La chaîne cible, c'est la CI (Tekton + Kaniko), déclenchée              │
# │ par le webhook GitHub, avec le robot `graal-pusher` monté depuis Infisical. Ce script sert   │
# │ le week-end où cette chaîne n'existe pas encore : il fait la MÊME chose, depuis un poste,    │
# │ avec le MÊME robot (`robot$graal-pusher`, secret `HARBOR_PUSHER_SECRET` du coffre `/ci`).  │
# │ Le jour où le premier PipelineRun est vert, ce script n'a plus de raison d'être appelé.     │
# │                                                                                              │
# │ Il ne touche ni à git ni aux values : il IMPRIME les lignes à coller dans values-dev.yaml   │
# │ (dépôt de déploiement de l'exploitant : $GRAAL_EXPLOITANT_DIR, dev/lib/common.sh).         │
# │ Le tag écrit dans git reste un geste humain, relu (ADR 0004).                               │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

REGISTRE="${GRAAL_HARBOR:-registry.example.com}"
ROBOT='robot$graal-pusher'
TAG=""; APP=0; RUNTIME=0; DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:?--tag attend une valeur}"; shift 2 ;;
    --app) APP=1; shift ;;
    --runtime) RUNTIME=1; shift ;;
    --dry-run) DRY=1; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) die "argument inconnu : $1 (voir --help)" ;;
  esac
done
[ "$APP" -eq 1 ] || [ "$RUNTIME" -eq 1 ] || die "rien à faire : passer --app et/ou --runtime"
[ "$APP" -eq 0 ] || [ -n "$TAG" ] || die "--app exige --tag (SHA court du commit : git rev-parse --short HEAD)"
need docker git

REPO_DIR="$(cd "$DEV_DIR/.." && pwd)"
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

# ── Le robot, jamais dans la liste des processus ni dans l'historique ──────────────────────
login() {
  [ "$DRY" -eq 0 ] || { log "dry-run : pas de docker login"; return 0; }
  [ -n "${HARBOR_PUSHER_SECRET:-}" ] \
    || die "HARBOR_PUSHER_SECRET absent de l'environnement (coffre Infisical graal / prod / /ci — geste D1 de docs/handoff/infra-gestes-vincent.md). Le passer par \`infisical run\` ou \`read -rs\`, jamais en clair sur la ligne de commande."
  printf '%s' "$HARBOR_PUSHER_SECRET" | docker login "$REGISTRE" -u "$ROBOT" --password-stdin >/dev/null \
    || die "docker login $REGISTRE refusé pour $ROBOT (le robot existe-t-il ? geste D4 : 3 projets, 4 actions)"
  ok "connecté à $REGISTRE en tant que $ROBOT"
}

pousser() { # <image locale> <image distante>
  docker tag "$1" "$2"
  if [ "$DRY" -eq 1 ]; then log "dry-run : docker push $2"; return 0; fi
  docker push -q "$2" >/dev/null || die "push refusé : $2
  Quatre causes, dans l'ordre où il faut les écarter :
    1. l'AUXILIAIRE D'IDENTIFIANTS DOCKER du poste a lâché — c'est la cause la plus
       fréquente ici, et la plus trompeuse : le message de docker est
       « error getting credentials - err: exit status 1, out: (vide) », Harbor n'est pas
       en cause, et le symptôme apparaît EN COURS d'exécution (des images passent,
       puis une échoue) parce que le robot est le même. Contournement mesuré le
       2026-09-27, efficace du premier coup :
         export DOCKER_CONFIG=\$(mktemp -d)
         printf '%s' \"\$HARBOR_PUSHER_SECRET\" | docker login \$REGISTRE -u \"\$ROBOT\" --password-stdin
         docker push <image>
       Sur ce poste (WSL), les « UtilAcceptVsock: accept4 failed 110 » du même journal
       accompagnent le phénomène ;
    2. le projet Harbor n'existe pas ;
    3. la PR infra qui le crée n'est pas mergée ;
    4. le robot n'a pas les trois projets."
  ok "$2"
}

# ── Images applicatives : les MÊMES constructions que dev/k3d/platform/build-images.sh ────
if [ "$APP" -eq 1 ]; then
  log "images applicatives, tag $TAG (build local, ~6 min la première fois)"
  GRAAL_LOCAL_IMAGE_TAG="$TAG" "$DEV_DIR/k3d/platform/build-images.sh"
  login
  for n in graal-api graal-lowcode graal-console graal-site; do
    # graal-site n'existe en local que si GRAAL_SITE_DIR a ete pose (le site a quitte ce depot).
    docker image inspect "$n:$TAG" >/dev/null 2>&1 || { log "$n:$TAG absent, saute"; continue; }
    pousser "$n:$TAG" "$REGISTRE/graal/$n:$TAG"
  done
fi

# ── Images d'exécution : leurs tags viennent du README, pas du commit ──────────────────────
if [ "$RUNTIME" -eq 1 ]; then
  # nom → tag, relevé dans runtime-images/README.md (colonne « Image »). Un tag qui ne figure
  # pas dans ce tableau n'est pas connu du backend (ImageResolver, chantier 12) : le mettre à
  # jour ICI ET LÀ-BAS, sinon un run tirera une image qui n'existe pas.
  declare -A RUNTIME_TAGS=(
    [python]="3.11"
    [spark-py]="3.5.9"
    [toolbox]="3.21"
    [jupyter]="2026-09-21"
    [code-server]="4.141.0"
    # Lot L04 (2026-10-10) : les images des types JVM, flux et Hadoop (registre §0). Le backend les tire
    # par défaut au SHA publié par la CI (9ff29ca0) ; ces tags lisibles ne servent qu'au pont de secours.
    [jvm]="21"
    [flink]="1.20.5"
    [hadoop]="3.4.3"
    [beam-java]="2.76.0"
    [beam-python]="2.76.0"
    [pulsar]="4.0.14"
  )
  [ "$APP" -eq 1 ] || login
  for n in python spark-py toolbox jupyter code-server jvm flink hadoop beam-java beam-python pulsar; do
    t="${RUNTIME_TAGS[$n]}"
    log "runtime $n:$t (docker build runtime-images/$n)"
    docker build -q -t "graal-runtime-$n:$t" "$REPO_DIR/runtime-images/$n" >/dev/null
    pousser "graal-runtime-$n:$t" "$REGISTRE/graal-runtime/$n:$t"
  done
fi

cat <<EOF

── À coller dans $GRAAL_EXPLOITANT_DIR/deploy/graal/values-dev.yaml (dépôt de l'exploitant ; puis relire, commiter, laisser ArgoCD synchroniser) ──
$( [ "$APP" -eq 1 ] && printf 'api:\n  image:\n    tag: "%s"\nlowcode:\n  image:\n    tag: "%s"\nconsole:\n  image:\n    tag: "%s"\n' "$TAG" "$TAG" "$TAG" )
$( [ "$RUNTIME" -eq 1 ] && printf '# images d'"'"'exécution : rien à écrire, le backend les résout par GRAAL_RUNTIME_IMAGE_* (défauts = ces tags)\n' )
Preuve du pull ANONYME des images d'exécution (geste D5) :
  crane pull $REGISTRE/graal-runtime/python:3.11 /tmp/x.tar
EOF
