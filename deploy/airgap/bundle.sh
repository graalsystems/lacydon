#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/airgap/bundle.sh — the BUNDLE of an offline installation (registry F9.4, 2026-10-10).
#
# Produces, in a directory to be carried to the site without outbound access:
#   charts/        the three packaged charts (`helm package`) — the keycloakx subchart is vendored
#   images/        each image the charts RENDER (containers, init containers) and each runtime image
#                  that graal-api passes to jobs (GRAAL_RUNTIME_IMAGE_*), plus `--image`:
#                  in OCI layout (`crane pull --format=oci`, DIGEST PRESERVED) from a registry,
#                  or as a `docker save` archive from the local daemon (`--from-docker`)
#   manifest.tsv   one line per image: target reference, file, type, expected digest, bundle digest
#   SHA256SUMS     the fingerprint of each file of the bundle (`sha256sum -c SHA256SUMS` on the site)
#   values/        the values files used for the rendering (to replay the installation)
#
#   deploy/airgap/bundle.sh --output /path/to/bundle \
#     --values-graal deploy/graal/values-vanilla.example.yaml --set-graal api.image.tag=<SHA> … \
#     --values-keycloak deploy/keycloak/values-vanilla.example.yaml \
#     [--image postgres:16-alpine]… [--from-docker table.tsv] [--without-runtime] [--runtime python,toolbox]
#
# `--from-docker <table>`: lines "<rendered reference without digest> <docker daemon image>" —
# to ship a locally built image under its registry name (k3d proof, workstation without
# access to Harbor). Without an entry in the table, the image is pulled from its registry (access is then
# needed, and `crane auth login` credentials for Harbor).
# The installation: deploy/airgap/install.sh (README.md next to it).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$HERE/../.." && pwd)"
OUTPUT="" TABLE="" WITHOUT_RUNTIME=0 RUNTIME=""
VG=() VK=() SG=() EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --output) OUTPUT=$2; shift 2 ;;
    --values-graal) VG+=(-f "$2"); shift 2 ;;
    --values-keycloak) VK+=(-f "$2"); shift 2 ;;
    --set-graal) SG+=(--set-string "$2"); shift 2 ;;
    --image) EXTRA+=("$2"); shift 2 ;;
    --from-docker) TABLE=$2; shift 2 ;;
    --without-runtime) WITHOUT_RUNTIME=1; shift ;;
    --runtime) RUNTIME=$2; shift 2 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -n "$OUTPUT" ] || { echo "usage: $0 --output <dir> --values-graal <f>… [--values-keycloak <f>…]" >&2; exit 2; }
for c in helm python3 sha256sum; do command -v "$c" >/dev/null || { echo "required: $c" >&2; exit 1; }; done
mkdir -p "$OUTPUT"/{charts,images,values}
OUTPUT="$(cd "$OUTPUT" && pwd)"
log() { printf '[bundle] %s\n' "$*" >&2; }

# ── 1. the charts ──────────────────────────────────────────────────────────────────────────────
for c in graal keycloak postgres; do
  helm package "$ROOT_DIR/deploy/$c" -d "$OUTPUT/charts" >/dev/null
done
log "charts : $(cd "$OUTPUT/charts" && ls | tr '\n' ' ')"
for a in "${VG[@]}" "${VK[@]}"; do [ "$a" = -f ] || cp "$a" "$OUTPUT/values/"; done

# ── 2. the rendered images ─────────────────────────────────────────────────────────────────────
{ helm template graal "$ROOT_DIR/deploy/graal" --namespace graal "${VG[@]}" "${SG[@]}"
  echo '---'
  helm template graal-keycloak "$ROOT_DIR/deploy/keycloak" --namespace graal "${VK[@]}"; } > "$OUTPUT/render.yaml"
python3 - "$OUTPUT/render.yaml" "$WITHOUT_RUNTIME" "$RUNTIME" "${EXTRA[@]}" > "$OUTPUT/images.txt" <<'PY'
import sys, yaml
rendered_output, without_runtime, runtime, *extra = sys.argv[1:]
keep = set(filter(None, runtime.split(",")))
refs = {}
def add(ref, key_name=""):
    refs.setdefault(ref, key_name)
for d in yaml.safe_load_all(open(rendered_output)):
    if not isinstance(d, dict):
        continue
    k = d.get("kind")
    spec = None
    if k in ("Deployment", "StatefulSet", "DaemonSet", "Job"):
        spec = d["spec"]["template"]["spec"]
    elif k == "Pod":
        spec = d["spec"]
    if spec:
        for key in ("initContainers", "containers"):
            for c in spec.get(key) or []:
                add(c["image"])
    if k == "ConfigMap" and without_runtime != "1":
        for key_name, v in (d.get("data") or {}).items():
            if key_name.startswith("GRAAL_RUNTIME_IMAGE_") and v:
                item_name = key_name[len("GRAAL_RUNTIME_IMAGE_"):].lower().replace("_", "-")
                if not keep or item_name in keep:
                    add(v, item_name)
for e in extra:
    add(e)
# A runtime image may serve several types (python-ml: tensorflow, pytorch, xgboost):
# one line per reference, the keys joined.
keys = {}
for d in yaml.safe_load_all(open(rendered_output)):
    if isinstance(d, dict) and d.get("kind") == "ConfigMap" and without_runtime != "1":
        for key_name, v in (d.get("data") or {}).items():
            if key_name.startswith("GRAAL_RUNTIME_IMAGE_") and v in refs:
                keys.setdefault(v, set()).add(key_name[len("GRAAL_RUNTIME_IMAGE_"):].lower().replace("_", "-"))
for ref in sorted(refs):
    print(ref, ",".join(sorted(keys.get(ref, ()))) or "-")
PY
log "$(wc -l < "$OUTPUT/images.txt") images to ship"

# ── 3. export of each image ────────────────────────────────────────────────────────────────────
source_docker() { # <reference without digest> → daemon image, or empty
  [ -n "$TABLE" ] || return 0
  awk -v r="$1" '$1 == r {print $2; exit}' "$TABLE"
}
printf '# target\tfichier\ttype\tdigest_expected\tdigest_bundle\tcles_runtime\n' > "$OUTPUT/manifest.tsv"
i=0
while read -r ref keys; do
  i=$((i + 1))
  without="${ref%@*}"; expected_value=""
  [ "$without" != "$ref" ] && expected_value="${ref#*@}"
  item_name="$(printf '%03d-%s' "$i" "$(printf '%s' "$without" | tr '/:@' '___' | cut -c1-80)")"
  loc="$(source_docker "$without")"
  if [ -n "$loc" ]; then
    docker image inspect "$loc" >/dev/null 2>&1 || { echo "local image missing: $loc (for $without)" >&2; exit 1; }
    docker save -o "$OUTPUT/images/$item_name.tar" "$loc"
    file_path="images/$item_name.tar"; type=docker
    bundle="$(docker image inspect "$loc" --format '{{.Id}}')"   # digest of the CONFIG (the manifest is recomputed at push)
  else
    command -v crane >/dev/null || { echo "required to pull $ref: crane" >&2; exit 1; }
    crane pull --format=oci "$ref" "$OUTPUT/images/$item_name" >/dev/null
    file_path="images/$item_name"; type=oci
    bundle="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["manifests"][0]["digest"])' "$OUTPUT/images/$item_name/index.json")"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$without" "$file_path" "$type" "${expected_value:--}" "$bundle" "$keys" >> "$OUTPUT/manifest.tsv"
  log "$type  $without  ← ${loc:-$ref}"
done < "$OUTPUT/images.txt"

( cd "$OUTPUT" && find charts images values manifest.tsv render.yaml -type f -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS )
log "bundle ready: $OUTPUT ($(du -sh "$OUTPUT" | cut -f1), $(wc -l < "$OUTPUT/SHA256SUMS") files in SHA256SUMS)"
