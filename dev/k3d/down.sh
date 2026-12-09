#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Supprime le cluster k3d « graal » (et, sauf --keep-registry, le registre k3d-graal-registry et ses images).
# Ne touche ni à la stack compose ni aux autres contextes kubectl.
# Usage : dev/k3d/down.sh [--keep-registry]
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

KEEP_REGISTRY=0
case "${1:-}" in
  "") ;;
  --keep-registry) KEEP_REGISTRY=1 ;;
  *) die "argument inconnu : $1 (usage : dev/k3d/down.sh [--keep-registry])" ;;
esac

need k3d jq

if k3d cluster list -o json | jq -e --arg n "$K3D_CLUSTER" '.[] | select(.name == $n)' >/dev/null; then
  k3d cluster delete "$K3D_CLUSTER"
else
  log "cluster $K3D_CLUSTER absent"
fi

if [ "$KEEP_REGISTRY" -eq 0 ]; then
  if k3d registry list -o json | jq -e '.[] | select(.name == "k3d-graal-registry")' >/dev/null; then
    k3d registry delete k3d-graal-registry
  else
    log "registre k3d-graal-registry absent"
  fi
fi

rm -f "$DEV_DIR/k3d/graal-api.kubeconfig"
log "terminé"
