#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the platform images (api, lowcode, console, site, mcp, mlflow) for the local k3d cluster, as `:bringup`.
#
#   dev/k3d/platform/build-images.sh            # the three
#   dev/k3d/platform/build-images.sh api        # a single one (api | lowcode | console | site | mcp | mlflow | llm)
#   dev/k3d/platform/build-images.sh runtime    # the runtime images of lot L04 (jvm, flink, hadoop, beam-*, pulsar)
#
# NOTHING IS PUSHED. Neither Harbor nor the k3d registry: `dev/k3d/platform/up.sh`
# does the `k3d image import`. The images stay in the workstation's docker daemon.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

TAG="${GRAAL_LOCAL_IMAGE_TAG:-bringup}"
need docker
wait_for_lock heavy
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

build_api() {
  # ⚠️ FULL BUILD, NOT `-pl app -am`. A partial build produces an incomplete
  # `app/target/graal-api.jar`: the Dockerfile copies it as is (it recompiles
  # nothing, CI pipeline contract), and the image starts then fails to
  # load classes of modules not rebuilt. The trap is known.
  log "backend : mvnw clean package (134 modules, ~5 min)"
  ( cd "$REPO_ROOT/backend" \
    && JAVA_HOME="${JAVA_HOME:-$HOME/.local/opt/jdk-25}" ./mvnw -T1C clean -DskipTests package -q )
  [ -f "$REPO_ROOT/backend/app/target/graal-api.jar" ] || die "app/target/graal-api.jar missing after the build"
  docker build -q -t "graal-api:$TAG" -f "$REPO_ROOT/backend/Dockerfile" "$REPO_ROOT/backend" >/dev/null
  ok "graal-api:$TAG"
}

# The LLM gateway's model server (ADR 0080): runtime-images/llm-cpu, models baked at build.
build_llm() {
  docker build -q -t "graal-llm-cpu:$TAG" "$REPO_ROOT/runtime-images/llm-cpu" >/dev/null
  ok "graal-llm-cpu:$TAG"
}

build_lowcode() {
  docker build -q -t "graal-lowcode:$TAG" -f "$REPO_ROOT/lowcode/Dockerfile" "$REPO_ROOT/lowcode" >/dev/null
  ok "graal-lowcode:$TAG"
}

build_console() {
  # The console's Dockerfile expects an ALREADY built `dist/`: its build
  # context is `web/apps/console`, and it cannot compile.
  log "console : pnpm build"
  ( cd "$REPO_ROOT/web" && pnpm install --frozen-lockfile >/dev/null && pnpm -C apps/console build >/dev/null )
  [ -d "$REPO_ROOT/web/apps/console/dist" ] || die "web/apps/console/dist missing after the build"
  docker build -q -t "graal-console:$TAG" -f "$REPO_ROOT/web/apps/console/docker/Dockerfile" \
    "$REPO_ROOT/web/apps/console" >/dev/null
  ok "graal-console:$TAG"
}

build_site() {
  # The graal.systems site has left this repository (c1737): it lives in graalsystems/website
  # (private). To build it locally, point GRAAL_SITE_DIR at a clone of that repository; without
  # it the step is skipped, and `graal-site` is not loaded into k3d.
  if [ -z "${GRAAL_SITE_DIR:-}" ] || [ ! -f "$GRAAL_SITE_DIR/docker/Dockerfile" ]; then
    log "site: skipped (GRAAL_SITE_DIR not set: clone of graalsystems/website)"
    return 0
  fi
  # Same contract as the console: the Dockerfile expects an already built `dist/`, and
  # `gen-docker-conf.mjs` must run afterwards (CSP digests of inline scripts).
  log "site : pnpm build + fragments nginx ($GRAAL_SITE_DIR)"
  ( cd "$GRAAL_SITE_DIR" && pnpm install --frozen-lockfile >/dev/null && pnpm build >/dev/null && node scripts/gen-docker-conf.mjs >/dev/null )
  [ -f "$GRAAL_SITE_DIR/docker/graal/csp.conf" ] || die "docker/graal/csp.conf missing: gen-docker-conf.mjs produced nothing"
  docker build -q -t "graal-site:$TAG" -f "$GRAAL_SITE_DIR/docker/Dockerfile" "$GRAAL_SITE_DIR" >/dev/null
  ok "graal-site:$TAG"
}

build_mcp() {
  # The Dockerfile expects the `dist/` produced by the STANDALONE form of the build (all inlined, no node_modules).
  log "mcp : pnpm build:standalone"
  ( cd "$REPO_ROOT/web" && pnpm install --frozen-lockfile >/dev/null && pnpm -C apps/mcp build:standalone >/dev/null )
  [ -d "$REPO_ROOT/web/apps/mcp/dist" ] || die "web/apps/mcp/dist missing after the build"
  docker build -q -t "graal-mcp:$TAG" -f "$REPO_ROOT/web/apps/mcp/Dockerfile" "$REPO_ROOT/web/apps/mcp" >/dev/null
  ok "graal-mcp:$TAG"
}
# Lot L04 (2026-10-10): the runtime images of the JVM, streaming and Hadoop types, built from
# runtime-images/ under the name of their smokes (`graal-rt-test/<name>:<tag>`, runtime-images/README.md). Outside
# `all`: they are published by CI, and dev/smoke/types-jvm-flux.sh pulls Harbor's.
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
  # The MLflow tracking server (ADR 0042 §3), runtime-images/mlflow: in a cluster, the Harbor image of the
  # `graal-runtime-mlflow-trigger` Trigger; here the same one, built on the workstation (layer cache).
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
  *) die "unknown target: $1 (api | lowcode | console | site | mcp | mlflow | llm | runtime | all)" ;;
esac
