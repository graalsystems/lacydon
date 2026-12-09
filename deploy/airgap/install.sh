#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/airgap/install.sh — installation HORS LIGNE depuis un bundle de bundle.sh (registre F9.4).
#
# Deux étapes, séparables parce que le poste qui atteint le registre n'est pas toujours celui qui
# atteint l'API Kubernetes :
#   pousser  vérifie SHA256SUMS, pousse chaque image du bundle dans VOTRE registre (`crane push`),
#            relit le digest poussé (`crane digest`) et écrit generated/graal-airgap.yaml et
#            generated/keycloak-airgap.yaml : `global.imageRegistry`, puis le tag ET le digest
#            RÉELLEMENT présents dans votre registre pour chaque composant (un digest de Harbor ne
#            vaut plus rien si l'image a été réempaquetée), et le dépôt de l'image Keycloak ;
#   helm     installe graal-keycloak puis graal depuis charts/ avec vos valeurs, puis ces surcouches.
#
#   deploy/airgap/install.sh --bundle <rép> --registre-push localhost:5000 --registre registry.local:5000 \
#     [--insecure] [--etape pousser|helm|tout] [-n graal] \
#     [--valeurs-graal <f>]… [--valeurs-keycloak <f>]… [--set-graal k=v]…
#
#   --registre-push  l'adresse du registre VUE DU POSTE qui pousse ;
#   --registre       le préfixe que les NŒUDS du cluster tirent (souvent le même) — c'est lui qui
#                    entre dans `global.imageRegistry` et dans les références rendues.
# Aucun accès sortant n'est nécessaire : ni Harbor, ni Docker Hub, ni quay.io, ni dépôt de charts.
set -euo pipefail

BUNDLE="" PUSH="" PULL="" ETAPE=tout NS=graal INSECURE=()
VG=() VK=() SG=()
while [ $# -gt 0 ]; do
  case "$1" in
    --bundle) BUNDLE=$2; shift 2 ;;
    --registre-push) PUSH=$2; shift 2 ;;
    --registre) PULL=$2; shift 2 ;;
    --insecure) INSECURE=(--insecure); shift ;;
    --etape) ETAPE=$2; shift 2 ;;
    -n|--namespace) NS=$2; shift 2 ;;
    --valeurs-graal) VG+=(-f "$2"); shift 2 ;;
    --valeurs-keycloak) VK+=(-f "$2"); shift 2 ;;
    --set-graal) SG+=(--set-string "$2"); shift 2 ;;
    *) echo "option inconnue : $1" >&2; exit 2 ;;
  esac
done
[ -d "$BUNDLE" ] || { echo "usage : $0 --bundle <rép> --registre <préfixe> [--registre-push <adresse>] …" >&2; exit 2; }
BUNDLE="$(cd "$BUNDLE" && pwd)"
PUSH="${PUSH:-$PULL}"
log() { printf '[install] %s\n' "$*" >&2; }
# Chemin d'une référence DANS votre registre : l'hôte du registre source retiré (premier segment avec `.`
# ou `:`, ou `localhost` — la règle de Docker), le reste conservé. C'est le chemin RELATIF que le chart
# préfixe de `global.imageRegistry` (DP-1, 2026-11-12 : plus aucun registre d'exploitant écrit ici).
chemin() {
  local r=$1 premier=${1%%/*}
  case "$r" in
    */*) if [[ "$premier" == *.* || "$premier" == *:* || "$premier" == localhost ]]; then printf '%s' "${r#*/}"; else printf '%s' "$r"; fi ;;
    *) printf '%s' "$r" ;;
  esac
}

pousser() {
  [ -n "$PULL" ] || { echo "--registre est requis pour l'étape pousser" >&2; exit 2; }
  command -v crane >/dev/null || { echo "requis : crane (go-containerregistry)" >&2; exit 1; }
  ( cd "$BUNDLE" && sha256sum --quiet -c SHA256SUMS ) || { echo "SHA256SUMS : le bundle est altéré" >&2; exit 1; }
  log "SHA256SUMS vérifié ($(wc -l < "$BUNDLE/SHA256SUMS") fichiers)"
  mkdir -p "$BUNDLE/generated"
  : > "$BUNDLE/generated/pousse.tsv"
  local cible fichier type attendu bundle cles dst d
  while IFS=$'\t' read -r cible fichier type attendu bundle cles; do
    [ "${cible:0:1}" = "#" ] && continue
    dst="$PUSH/$(chemin "$cible")"
    if [ "$type" = oci ]; then
      crane push "${INSECURE[@]}" --index=false "$BUNDLE/$fichier" "$dst" >/dev/null 2>&1 \
        || crane push "${INSECURE[@]}" --index "$BUNDLE/$fichier" "$dst" >/dev/null
    else
      crane push "${INSECURE[@]}" "$BUNDLE/$fichier" "$dst" >/dev/null
    fi
    d="$(crane digest "${INSECURE[@]}" "$dst")"
    printf '%s\t%s\t%s\t%s\n' "$cible" "$(chemin "$cible")" "$d" "$cles" >> "$BUNDLE/generated/pousse.tsv"
    log "poussé $dst  $d$( [ "$attendu" != - ] && [ "$attendu" != "$d" ] && printf '  (digest de la source : %s)' "${attendu:7:12}…")"
  done < "$BUNDLE/manifest.tsv"
  python3 - "$BUNDLE/generated/pousse.tsv" "$PULL" "$BUNDLE/generated" <<'PY'
import sys, os
pousse, pull, out = sys.argv[1:]
# Composant du chart graal ← dépôt (chemin relatif au registre) de son image.
COMPOSANTS = {"graal/graal-api": "api", "graal/graal-lowcode": "lowcode", "graal/graal-console": "console",
              "graal/graal-site": "site", "graal/graal-mcp": "mcp", "graal-runtime/mlflow": "mlflow",
              "graal-runtime/trino": "trino"}
g = {"global": {"imageRegistry": pull}}
kc = {}
for ligne in open(pousse):
    cible, chemin, digest, cles = ligne.rstrip("\n").split("\t")
    depot, tag = chemin.rsplit(":", 1)
    if depot in COMPOSANTS:
        g.setdefault(COMPOSANTS[depot], {})["image"] = {"tag": tag, "digest": digest}
    elif depot.endswith("keycloak/keycloak"):
        kc = {"keycloakx": {"image": {"repository": f"{pull}/{depot}", "tag": tag}}}
    if cles not in ("", "-"):
        # Image de runtime : la référence RELATIVE (le chart la préfixe de `pull`, global.imageRegistry),
        # épinglée au digest POUSSÉ — le seul qui existe dans votre registre.
        for cle in cles.split(","):
            g.setdefault("api", {}).setdefault("runtimeImages", {})[cle] = f"{chemin}@{digest}"
import json
# JSON est du YAML valide : aucune dépendance à PyYAML sur le poste d'installation.
open(os.path.join(out, "graal-airgap.yaml"), "w").write(json.dumps(g, indent=2) + "\n")
open(os.path.join(out, "keycloak-airgap.yaml"), "w").write(json.dumps(kc, indent=2) + "\n")
PY
  log "surcouches écrites : generated/graal-airgap.yaml, generated/keycloak-airgap.yaml"
}

helm_install() {
  command -v helm >/dev/null || { echo "requis : helm" >&2; exit 1; }
  local gc kcc
  gc="$(ls "$BUNDLE"/charts/graal-[0-9]*.tgz)"; kcc="$(ls "$BUNDLE"/charts/graal-keycloak-*.tgz)"
  [ -f "$BUNDLE/generated/graal-airgap.yaml" ] || { echo "lancer d'abord --etape pousser" >&2; exit 1; }
  helm upgrade --install graal-keycloak "$kcc" -n "$NS" "${VK[@]}" -f "$BUNDLE/generated/keycloak-airgap.yaml" >/dev/null
  log "graal-keycloak installé ($kcc)"
  helm upgrade --install graal "$gc" -n "$NS" "${VG[@]}" "${SG[@]}" -f "$BUNDLE/generated/graal-airgap.yaml" >/dev/null
  log "graal installé ($gc)"
}

case "$ETAPE" in
  pousser) pousser ;;
  helm) helm_install ;;
  tout) pousser; helm_install ;;
  *) echo "--etape : pousser | helm | tout" >&2; exit 2 ;;
esac
