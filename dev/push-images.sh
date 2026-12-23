#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Pushes the graal images to Harbor WITHOUT CI — the emergency bridge for a deployment
# on `dev` when CI is not running.
#
#   HARBOR_PUSHER_SECRET=… dev/push-images.sh --tag <tag> [--app] [--runtime] [--dry-run]
#     --tag       tag of the APPLICATION images (graal-api, graal-lowcode, graal-console, graal-site). By
#                 Tekton convention: the short SHA of the built commit (`git rev-parse --short HEAD`).
#     --app       builds and pushes the four application images (Harbor project `graal`, private)
#     --runtime   builds and pushes the eleven runtime images (project `graal-runtime`, public),
#                 with THEIR tags (runtime-images/README.md), never the application tag
#     --dry-run   builds and tags, runs neither `docker login` nor `docker push`
#
# ┌─ WHAT THIS SCRIPT IS NOT ────────────────────────────────────────────────────────────────────┐
# │ Not the target chain. The target chain is CI (Tekton + Kaniko), triggered by the GitHub      │
# │ webhook, with the `graal-pusher` robot mounted from Infisical. This script serves the        │
# │ weekend when that chain does not exist yet: it does the SAME thing, from a workstation,      │
# │ with the SAME robot (`robot$graal-pusher`, secret `HARBOR_PUSHER_SECRET` of the `/ci`        │
# │ vault). The day the first PipelineRun is green, this script has no reason to be called.      │
# │                                                                                              │
# │ It touches neither git nor the values: it PRINTS the lines to paste into values-dev.yaml     │
# │ (the operator's deployment repository: $GRAAL_OPERATOR_DIR, dev/lib/common.sh).            │
# │ The tag written into git remains a human gesture, reviewed (ADR 0004).                       │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

REGISTRY="${GRAAL_HARBOR:-registry.example.com}"
ROBOT='robot$graal-pusher'
TAG=""; APP=0; RUNTIME=0; DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:?--tag expects a value}"; shift 2 ;;
    --app) APP=1; shift ;;
    --runtime) RUNTIME=1; shift ;;
    --dry-run) DRY=1; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) die "unknown argument: $1 (see --help)" ;;
  esac
done
[ "$APP" -eq 1 ] || [ "$RUNTIME" -eq 1 ] || die "nothing to do: pass --app and/or --runtime"
[ "$APP" -eq 0 ] || [ -n "$TAG" ] || die "--app requires --tag (short SHA of the commit: git rev-parse --short HEAD)"
need docker git

REPO_DIR="$(cd "$DEV_DIR/.." && pwd)"
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

# ── The robot, never in the process list nor in the history ────────────────────────────────
login() {
  [ "$DRY" -eq 0 ] || { log "dry-run: no docker login"; return 0; }
  [ -n "${HARBOR_PUSHER_SECRET:-}" ] \
    || die "HARBOR_PUSHER_SECRET missing from the environment (Infisical vault graal / prod / /ci — gesture D1 of docs/handoff/infra-gestes-vincent.md). Pass it through \`infisical run\` or \`read -rs\`, never in cleartext on the command line."
  printf '%s' "$HARBOR_PUSHER_SECRET" | docker login "$REGISTRY" -u "$ROBOT" --password-stdin >/dev/null \
    || die "docker login $REGISTRY refused for $ROBOT (does the robot exist? gesture D4: 3 projects, 4 actions)"
  ok "logged in to $REGISTRY as $ROBOT"
}

push() { # <local image> <remote image>
  docker tag "$1" "$2"
  if [ "$DRY" -eq 1 ]; then log "dry-run : docker push $2"; return 0; fi
  docker push -q "$2" >/dev/null || die "push refused: $2
  Four causes, in the order in which they must be ruled out:
    1. the workstation's DOCKER CREDENTIAL HELPER gave up — it is the most
       frequent cause here, and the most misleading: the docker message is
       'error getting credentials - err: exit status 1, out: (empty)', Harbor is not
       at fault, and the symptom appears DURING execution (some images go through,
       then one fails) because the robot is the same. Workaround measured on
       2026-09-27, effective on the first try:
         export DOCKER_CONFIG=\$(mktemp -d)
         printf '%s' \"\$HARBOR_PUSHER_SECRET\" | docker login \$REGISTRY -u \"\$ROBOT\" --password-stdin
         docker push <image>
       On this workstation (WSL), the 'UtilAcceptVsock: accept4 failed 110' of the same log
       accompany the phenomenon;
    2. the Harbor project does not exist;
    3. the infra PR that creates it is not merged;
    4. the robot does not have the three projects."
  ok "$2"
}

# ── Application images: the SAME builds as dev/k3d/platform/build-images.sh ────────────────
if [ "$APP" -eq 1 ]; then
  log "application images, tag $TAG (local build, ~6 min the first time)"
  GRAAL_LOCAL_IMAGE_TAG="$TAG" "$DEV_DIR/k3d/platform/build-images.sh"
  login
  for n in graal-api graal-lowcode graal-console graal-site; do
    # graal-site only exists locally if GRAAL_SITE_DIR was set (the site has left this repository).
    docker image inspect "$n:$TAG" >/dev/null 2>&1 || { log "$n:$TAG missing, skipped"; continue; }
    push "$n:$TAG" "$REGISTRY/graal/$n:$TAG"
  done
fi

# ── Runtime images: their tags come from the README, not from the commit ───────────────────
if [ "$RUNTIME" -eq 1 ]; then
  # name → tag, taken from runtime-images/README.md ("Image" column). A tag that does not appear
  # in that table is not known to the backend (ImageResolver, workstream 12): update it
  # HERE AND THERE, otherwise a run will pull an image that does not exist.
  declare -A RUNTIME_TAGS=(
    [python]="3.11"
    [spark-py]="3.5.9"
    [toolbox]="3.21"
    [jupyter]="2026-09-21"
    [code-server]="4.141.0"
    # Lot L04 (2026-10-10): the images of the JVM, stream and Hadoop types (register §0). The backend pulls them
    # by default at the SHA published by CI (9ff29ca0); these readable tags only serve the emergency bridge.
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
    push "graal-runtime-$n:$t" "$REGISTRY/graal-runtime/$n:$t"
  done
fi

cat <<EOF

── To paste into $GRAAL_OPERATOR_DIR/deploy/graal/values-dev.yaml (operator's repository; then review, commit, let ArgoCD sync) ──
$( [ "$APP" -eq 1 ] && printf 'api:\n  image:\n    tag: "%s"\nlowcode:\n  image:\n    tag: "%s"\nconsole:\n  image:\n    tag: "%s"\n' "$TAG" "$TAG" "$TAG" )
$( [ "$RUNTIME" -eq 1 ] && printf '# runtime images: nothing to write, the backend resolves them through GRAAL_RUNTIME_IMAGE_* (defaults = these tags)\n' )
Proof of the ANONYMOUS pull of the runtime images (gesture D5):
  crane pull $REGISTRY/graal-runtime/python:3.11 /tmp/x.tar
EOF
