#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/airgap/bundle.sh — le BUNDLE d'une installation hors ligne (registre F9.4, 2026-10-10).
#
# Produit, dans un répertoire à transporter sur le site sans accès sortant :
#   charts/        les trois charts empaquetés (`helm package`) — le sous-chart keycloakx est vendoré
#   images/        chaque image que les charts RENDENT (conteneurs, init-containers) et chaque image
#                  de runtime que graal-api passe aux jobs (GRAAL_RUNTIME_IMAGE_*), plus `--image` :
#                  en disposition OCI (`crane pull --format=oci`, DIGEST CONSERVÉ) depuis un registre,
#                  ou en archive `docker save` depuis le démon local (`--depuis-docker`)
#   manifest.tsv   une ligne par image : référence cible, fichier, type, digest attendu, digest du bundle
#   SHA256SUMS     l'empreinte de chaque fichier du bundle (`sha256sum -c SHA256SUMS` sur le site)
#   values/        les fichiers de valeurs ayant servi au rendu (pour rejouer l'installation)
#
#   deploy/airgap/bundle.sh --sortie /chemin/bundle \
#     --valeurs-graal deploy/graal/values-vanilla.example.yaml --set-graal api.image.tag=<SHA> … \
#     --valeurs-keycloak deploy/keycloak/values-vanilla.example.yaml \
#     [--image postgres:16-alpine]… [--depuis-docker table.tsv] [--sans-runtime] [--runtime python,toolbox]
#
# `--depuis-docker <table>` : lignes « <référence rendue sans digest> <image du démon docker> » —
# pour embarquer une image construite localement sous son nom de registre (preuve k3d, poste sans
# accès à Harbor). Sans entrée dans la table, l'image est tirée de son registre (il faut alors un
# accès, et des identifiants `crane auth login` pour Harbor).
# L'installation : deploy/airgap/install.sh (README.md à côté).
set -euo pipefail

ICI="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RACINE="$(cd "$ICI/../.." && pwd)"
SORTIE="" TABLE="" SANS_RUNTIME=0 RUNTIME=""
VG=() VK=() SG=() EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --sortie) SORTIE=$2; shift 2 ;;
    --valeurs-graal) VG+=(-f "$2"); shift 2 ;;
    --valeurs-keycloak) VK+=(-f "$2"); shift 2 ;;
    --set-graal) SG+=(--set-string "$2"); shift 2 ;;
    --image) EXTRA+=("$2"); shift 2 ;;
    --depuis-docker) TABLE=$2; shift 2 ;;
    --sans-runtime) SANS_RUNTIME=1; shift ;;
    --runtime) RUNTIME=$2; shift 2 ;;
    *) echo "option inconnue : $1" >&2; exit 2 ;;
  esac
done
[ -n "$SORTIE" ] || { echo "usage : $0 --sortie <rép> --valeurs-graal <f>… [--valeurs-keycloak <f>…]" >&2; exit 2; }
for c in helm python3 sha256sum; do command -v "$c" >/dev/null || { echo "requis : $c" >&2; exit 1; }; done
mkdir -p "$SORTIE"/{charts,images,values}
SORTIE="$(cd "$SORTIE" && pwd)"
log() { printf '[bundle] %s\n' "$*" >&2; }

# ── 1. les charts ───────────────────────────────────────────────────────────────────────────────
for c in graal keycloak postgres; do
  helm package "$RACINE/deploy/$c" -d "$SORTIE/charts" >/dev/null
done
log "charts : $(cd "$SORTIE/charts" && ls | tr '\n' ' ')"
for a in "${VG[@]}" "${VK[@]}"; do [ "$a" = -f ] || cp "$a" "$SORTIE/values/"; done

# ── 2. les images rendues ───────────────────────────────────────────────────────────────────────
{ helm template graal "$RACINE/deploy/graal" --namespace graal "${VG[@]}" "${SG[@]}"
  echo '---'
  helm template graal-keycloak "$RACINE/deploy/keycloak" --namespace graal "${VK[@]}"; } > "$SORTIE/rendu.yaml"
python3 - "$SORTIE/rendu.yaml" "$SANS_RUNTIME" "$RUNTIME" "${EXTRA[@]}" > "$SORTIE/images.txt" <<'PY'
import sys, yaml
rendu, sans_runtime, runtime, *extra = sys.argv[1:]
garder = set(filter(None, runtime.split(",")))
refs = {}
def ajoute(ref, cle=""):
    refs.setdefault(ref, cle)
for d in yaml.safe_load_all(open(rendu)):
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
                ajoute(c["image"])
    if k == "ConfigMap" and sans_runtime != "1":
        for cle, v in (d.get("data") or {}).items():
            if cle.startswith("GRAAL_RUNTIME_IMAGE_") and v:
                nom = cle[len("GRAAL_RUNTIME_IMAGE_"):].lower().replace("_", "-")
                if not garder or nom in garder:
                    ajoute(v, nom)
for e in extra:
    ajoute(e)
# Une image de runtime peut servir plusieurs types (python-ml : tensorflow, pytorch, xgboost) :
# une ligne par référence, les clés jointes.
cles = {}
for d in yaml.safe_load_all(open(rendu)):
    if isinstance(d, dict) and d.get("kind") == "ConfigMap" and sans_runtime != "1":
        for cle, v in (d.get("data") or {}).items():
            if cle.startswith("GRAAL_RUNTIME_IMAGE_") and v in refs:
                cles.setdefault(v, set()).add(cle[len("GRAAL_RUNTIME_IMAGE_"):].lower().replace("_", "-"))
for ref in sorted(refs):
    print(ref, ",".join(sorted(cles.get(ref, ()))) or "-")
PY
log "$(wc -l < "$SORTIE/images.txt") images à embarquer"

# ── 3. export de chaque image ───────────────────────────────────────────────────────────────────
source_docker() { # <référence sans digest> → image du démon, ou vide
  [ -n "$TABLE" ] || return 0
  awk -v r="$1" '$1 == r {print $2; exit}' "$TABLE"
}
printf '# cible\tfichier\ttype\tdigest_attendu\tdigest_bundle\tcles_runtime\n' > "$SORTIE/manifest.tsv"
i=0
while read -r ref cles; do
  i=$((i + 1))
  sans="${ref%@*}"; attendu=""
  [ "$sans" != "$ref" ] && attendu="${ref#*@}"
  nom="$(printf '%03d-%s' "$i" "$(printf '%s' "$sans" | tr '/:@' '___' | cut -c1-80)")"
  loc="$(source_docker "$sans")"
  if [ -n "$loc" ]; then
    docker image inspect "$loc" >/dev/null 2>&1 || { echo "image locale absente : $loc (pour $sans)" >&2; exit 1; }
    docker save -o "$SORTIE/images/$nom.tar" "$loc"
    fichier="images/$nom.tar"; type=docker
    bundle="$(docker image inspect "$loc" --format '{{.Id}}')"   # digest de la CONFIG (le manifeste sera recalculé au push)
  else
    command -v crane >/dev/null || { echo "requis pour tirer $ref : crane" >&2; exit 1; }
    crane pull --format=oci "$ref" "$SORTIE/images/$nom" >/dev/null
    fichier="images/$nom"; type=oci
    bundle="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["manifests"][0]["digest"])' "$SORTIE/images/$nom/index.json")"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$sans" "$fichier" "$type" "${attendu:--}" "$bundle" "$cles" >> "$SORTIE/manifest.tsv"
  log "$type  $sans  ← ${loc:-$ref}"
done < "$SORTIE/images.txt"

( cd "$SORTIE" && find charts images values manifest.tsv rendu.yaml -type f -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS )
log "bundle prêt : $SORTIE ($(du -sh "$SORTIE" | cut -f1), $(wc -l < "$SORTIE/SHA256SUMS") fichiers dans SHA256SUMS)"
