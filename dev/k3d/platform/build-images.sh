#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Construit les images de la plateforme (api, lowcode, console, site, mcp, mlflow) pour le cluster k3d local, en `:bringup`.
#
#   dev/k3d/platform/build-images.sh            # les trois
#   dev/k3d/platform/build-images.sh api        # une seule (api | lowcode | console | site | mcp | mlflow | llm)
#   dev/k3d/platform/build-images.sh runtime    # les images de runtime du lot L04 (jvm, flink, hadoop, beam-*, pulsar)
#
# RIEN N'EST POUSSÉ. Ni Harbor, ni le registre k3d : c'est `dev/k3d/platform/up.sh`
# qui fait `k3d image import`. Les images restent dans le démon docker du poste.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

TAG="${GRAAL_LOCAL_IMAGE_TAG:-bringup}"
need docker
verrou_attendu lourd
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

build_api() {
  # ⚠️ BUILD COMPLET, PAS `-pl app -am`. Un build partiel produit un
  # `app/target/graal-api.jar` incomplet : le Dockerfile le copie tel quel (il ne
  # recompile rien, contrat du pipeline CI), et l'image démarre puis échoue à
  # charger des classes de modules non reconstruits. Le piège est connu.
  log "backend : mvnw clean package (134 modules, ~5 min)"
  ( cd "$REPO_ROOT/backend" \
    && JAVA_HOME="${JAVA_HOME:-$HOME/.local/opt/jdk-25}" ./mvnw -T1C clean -DskipTests package -q )
  [ -f "$REPO_ROOT/backend/app/target/graal-api.jar" ] || die "app/target/graal-api.jar absent après le build"
  docker build -q -t "graal-api:$TAG" -f "$REPO_ROOT/backend/Dockerfile" "$REPO_ROOT/backend" >/dev/null
  ok "graal-api:$TAG"
}

# Le serveur de modèles de la passerelle LLM (ADR 0080) : runtime-images/llm-cpu, modèles cuits au build.
build_llm() {
  docker build -q -t "graal-llm-cpu:$TAG" "$REPO_ROOT/runtime-images/llm-cpu" >/dev/null
  ok "graal-llm-cpu:$TAG"
}

build_lowcode() {
  docker build -q -t "graal-lowcode:$TAG" -f "$REPO_ROOT/lowcode/Dockerfile" "$REPO_ROOT/lowcode" >/dev/null
  ok "graal-lowcode:$TAG"
}

build_console() {
  # Le Dockerfile de la console attend un `dist/` DÉJÀ construit : son contexte de
  # build est `web/apps/console`, et il ne sait pas compiler.
  log "console : pnpm build"
  ( cd "$REPO_ROOT/web" && pnpm install --frozen-lockfile >/dev/null && pnpm -C apps/console build >/dev/null )
  [ -d "$REPO_ROOT/web/apps/console/dist" ] || die "web/apps/console/dist absent après le build"
  docker build -q -t "graal-console:$TAG" -f "$REPO_ROOT/web/apps/console/docker/Dockerfile" \
    "$REPO_ROOT/web/apps/console" >/dev/null
  ok "graal-console:$TAG"
}

build_site() {
  # Le site graal.systems a quitte ce depot (c1737) : il vit dans graalsystems/graal-systems-website
  # (prive). Pour le construire en local, pointer GRAAL_SITE_DIR sur un clone de ce depot ; sans
  # lui l'etape est sautee, et `graal-site` n'est pas charge dans k3d.
  if [ -z "${GRAAL_SITE_DIR:-}" ] || [ ! -f "$GRAAL_SITE_DIR/docker/Dockerfile" ]; then
    log "site : saute (GRAAL_SITE_DIR non pose : clone de graalsystems/graal-systems-website)"
    return 0
  fi
  # Meme contrat que la console : le Dockerfile attend un `dist/` deja construit, et
  # `gen-docker-conf.mjs` doit tourner apres (empreintes CSP des scripts en ligne).
  log "site : pnpm build + fragments nginx ($GRAAL_SITE_DIR)"
  ( cd "$GRAAL_SITE_DIR" && pnpm install --frozen-lockfile >/dev/null && pnpm build >/dev/null && node scripts/gen-docker-conf.mjs >/dev/null )
  [ -f "$GRAAL_SITE_DIR/docker/graal/csp.conf" ] || die "docker/graal/csp.conf absent : gen-docker-conf.mjs n'a rien produit"
  docker build -q -t "graal-site:$TAG" -f "$GRAAL_SITE_DIR/docker/Dockerfile" "$GRAAL_SITE_DIR" >/dev/null
  ok "graal-site:$TAG"
}

build_mcp() {
  # Le Dockerfile attend `dist/` produit par la forme AUTONOME du build (tout inliné, sans node_modules).
  log "mcp : pnpm build:standalone"
  ( cd "$REPO_ROOT/web" && pnpm install --frozen-lockfile >/dev/null && pnpm -C apps/mcp build:standalone >/dev/null )
  [ -d "$REPO_ROOT/web/apps/mcp/dist" ] || die "web/apps/mcp/dist absent après le build"
  docker build -q -t "graal-mcp:$TAG" -f "$REPO_ROOT/web/apps/mcp/Dockerfile" "$REPO_ROOT/web/apps/mcp" >/dev/null
  ok "graal-mcp:$TAG"
}
# Lot L04 (2026-10-10) : les images de runtime des types JVM, flux et Hadoop, construites depuis
# runtime-images/ sous le nom de leurs smokes (`graal-rt-test/<nom>:<tag>`, runtime-images/README.md). Hors
# de `all` : elles sont publiées par la CI, et dev/smoke/types-jvm-flux.sh tire celles de Harbor.
build_runtime() {
  local n t
  for n in jvm:21 flink:1.20.5 hadoop:3.4.3 beam-java:2.76.0 beam-python:2.76.0 pulsar:4.0.14; do
    t="${n#*:}"; n="${n%%:*}"
    log "runtime $n:$t (runtime-images/$n)"
    docker build -q -t "graal-rt-test/$n:$t" "$REPO_ROOT/runtime-images/$n" >/dev/null
    ok "graal-rt-test/$n:$t"
  done
}
build_mlflow() {
  # Le serveur de suivi MLflow (ADR 0042 §3), runtime-images/mlflow : en cluster, l'image Harbor du
  # Trigger `graal-runtime-mlflow-trigger` ; ici la même, construite sur le poste (cache de couches).
  docker build -q -t "graal-mlflow:$TAG" "$REPO_ROOT/runtime-images/mlflow" >/dev/null
  ok "graal-mlflow:$TAG"
}

case "${1:-all}" in
  api) build_api ;;
  runtime) build_runtime ;;
  lowcode) build_lowcode ;;
  llm) build_llm ;;
  console) build_console ;;
  site) build_site ;;
  mcp) build_mcp ;;
  mlflow) build_mlflow ;;
  all) build_api; build_lowcode; build_console; build_site; build_mcp; build_mlflow; build_llm ;;
  *) die "cible inconnue : $1 (api | lowcode | console | site | mcp | mlflow | llm | runtime | all)" ;;
esac
