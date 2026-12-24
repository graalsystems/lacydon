#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/airgap/install.sh — OFFLINE installation from a bundle of bundle.sh (registry F9.4).
#
# Two steps, separable because the workstation that reaches the registry is not always the one that
# reaches the Kubernetes API:
#   push     checks SHA256SUMS, pushes each image of the bundle into YOUR registry (`crane push`),
#            reads back the pushed digest (`crane digest`) and writes generated/graal-airgap.yaml and
#            generated/keycloak-airgap.yaml: `global.imageRegistry`, then the tag AND the digest
#            ACTUALLY present in your registry for each component (a Harbor digest is worth
#            nothing if the image was repackaged), and the repository of the Keycloak image;
#   helm     installs graal-keycloak then graal from charts/ with your values, then these overlays.
#
#   deploy/airgap/install.sh --bundle <dir> --push-registry localhost:5000 --registry registry.local:5000 \
#     [--insecure] [--step push|helm|all] [-n graal] \
#     [--values-graal <f>]… [--values-keycloak <f>]… [--set-graal k=v]…
#
#   --push-registry  the registry address AS SEEN FROM THE WORKSTATION that pushes;
#   --registry       the prefix that the cluster NODES pull (often the same) — it is the one that
#                    goes into `global.imageRegistry` and into the rendered references.
# No outbound access is needed: neither Harbor, nor Docker Hub, nor quay.io, nor a chart repository.
set -euo pipefail

BUNDLE="" PUSH="" PULL="" STEP=all NS=graal INSECURE=()
VG=() VK=() SG=()
while [ $# -gt 0 ]; do
  case "$1" in
    --bundle) BUNDLE=$2; shift 2 ;;
    --push-registry) PUSH=$2; shift 2 ;;
    --registry) PULL=$2; shift 2 ;;
    --insecure) INSECURE=(--insecure); shift ;;
    --step) STEP=$2; shift 2 ;;
    -n|--namespace) NS=$2; shift 2 ;;
    --values-graal) VG+=(-f "$2"); shift 2 ;;
    --values-keycloak) VK+=(-f "$2"); shift 2 ;;
    --set-graal) SG+=(--set-string "$2"); shift 2 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -d "$BUNDLE" ] || { echo "usage: $0 --bundle <dir> --registry <prefix> [--push-registry <address>] …" >&2; exit 2; }
BUNDLE="$(cd "$BUNDLE" && pwd)"
PUSH="${PUSH:-$PULL}"
log() { printf '[install] %s\n' "$*" >&2; }
# Path of a reference in YOUR registry: the source registry host removed (first segment with `.`
# or `:`, or `localhost` — Docker's rule), the rest kept. It is the RELATIVE path that the chart
# prefixes with `global.imageRegistry` (DP-1, 2026-11-12: no more operator registry written here).
file_or_url_path() {
  local r=$1 first=${1%%/*}
  case "$r" in
    */*) if [[ "$first" == *.* || "$first" == *:* || "$first" == localhost ]]; then printf '%s' "${r#*/}"; else printf '%s' "$r"; fi ;;
    *) printf '%s' "$r" ;;
  esac
}

push() {
  [ -n "$PULL" ] || { echo "--registry is required for the push step" >&2; exit 2; }
  command -v crane >/dev/null || { echo "required: crane (go-containerregistry)" >&2; exit 1; }
  ( cd "$BUNDLE" && sha256sum --quiet -c SHA256SUMS ) || { echo "SHA256SUMS: the bundle has been altered" >&2; exit 1; }
  log "SHA256SUMS verified ($(wc -l < "$BUNDLE/SHA256SUMS") files)"
  mkdir -p "$BUNDLE/generated"
  : > "$BUNDLE/generated/pushed.tsv"
  local target file_path type expected_value bundle keys dst d
  while IFS=$'\t' read -r target file_path type expected_value bundle keys; do
    [ "${target:0:1}" = "#" ] && continue
    dst="$PUSH/$(file_or_url_path "$target")"
    if [ "$type" = oci ]; then
      crane push "${INSECURE[@]}" --index=false "$BUNDLE/$file_path" "$dst" >/dev/null 2>&1 \
        || crane push "${INSECURE[@]}" --index "$BUNDLE/$file_path" "$dst" >/dev/null
    else
      crane push "${INSECURE[@]}" "$BUNDLE/$file_path" "$dst" >/dev/null
    fi
    d="$(crane digest "${INSECURE[@]}" "$dst")"
    printf '%s\t%s\t%s\t%s\n' "$target" "$(file_or_url_path "$target")" "$d" "$keys" >> "$BUNDLE/generated/pushed.tsv"
    log "pushed $dst  $d$( [ "$expected_value" != - ] && [ "$expected_value" != "$d" ] && printf '  (source digest: %s)' "${expected_value:7:12}…")"
  done < "$BUNDLE/manifest.tsv"
  python3 - "$BUNDLE/generated/pushed.tsv" "$PULL" "$BUNDLE/generated" <<'PY'
import sys, os
pushed, pull, out = sys.argv[1:]
# graal chart component ← repository (registry-relative path) of its image.
COMPONENTS = {"graal/graal-api": "api", "graal/graal-lowcode": "lowcode", "graal/graal-console": "console",
              "graal/graal-site": "site", "graal/graal-mcp": "mcp", "graal-runtime/mlflow": "mlflow",
              "graal-runtime/trino": "trino"}
g = {"global": {"imageRegistry": pull}}
kc = {}
for line in open(pushed):
    target, path, digest, keys = line.rstrip("\n").split("\t")
    depot, tag = path.rsplit(":", 1)
    if depot in COMPONENTS:
        g.setdefault(COMPONENTS[depot], {})["image"] = {"tag": tag, "digest": digest}
    elif depot.endswith("keycloak/keycloak"):
        kc = {"keycloakx": {"image": {"repository": f"{pull}/{depot}", "tag": tag}}}
    if keys not in ("", "-"):
        # Runtime image: the RELATIVE reference (the chart prefixes it with `pull`, global.imageRegistry),
        # pinned to the PUSHED digest — the only one that exists in your registry.
        for key in keys.split(","):
            g.setdefault("api", {}).setdefault("runtimeImages", {})[key] = f"{path}@{digest}"
import json
# JSON is valid YAML: no dependency on PyYAML on the installation workstation.
open(os.path.join(out, "graal-airgap.yaml"), "w").write(json.dumps(g, indent=2) + "\n")
open(os.path.join(out, "keycloak-airgap.yaml"), "w").write(json.dumps(kc, indent=2) + "\n")
PY
  log "overlays written: generated/graal-airgap.yaml, generated/keycloak-airgap.yaml"
}

helm_install() {
  command -v helm >/dev/null || { echo "required: helm" >&2; exit 1; }
  local gc kcc
  gc="$(ls "$BUNDLE"/charts/graal-[0-9]*.tgz)"; kcc="$(ls "$BUNDLE"/charts/graal-keycloak-*.tgz)"
  [ -f "$BUNDLE/generated/graal-airgap.yaml" ] || { echo "run --step push first" >&2; exit 1; }
  helm upgrade --install graal-keycloak "$kcc" -n "$NS" "${VK[@]}" -f "$BUNDLE/generated/keycloak-airgap.yaml" >/dev/null
  log "graal-keycloak installed ($kcc)"
  helm upgrade --install graal "$gc" -n "$NS" "${VG[@]}" "${SG[@]}" -f "$BUNDLE/generated/graal-airgap.yaml" >/dev/null
  log "graal installed ($gc)"
}

case "$STEP" in
  push) push ;;
  helm) helm_install ;;
  all) push; helm_install ;;
  *) echo "--step: push | helm | all" >&2; exit 2 ;;
esac
