#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Recopie le thème dans le chart (deploy/keycloak/theme/graal) — Helm ne lit pas hors du chart.
#   web/tools/keycloak-theme/sync-to-chart.sh          # copie
#   web/tools/keycloak-theme/sync-to-chart.sh --check  # échoue si la copie diverge (utilisé par deploy/check-charts.sh)
set -euo pipefail
ICI="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC="$ICI/graal"; DST="$ICI/../../../deploy/keycloak/theme/graal"; VALUES="$ICI/../../../deploy/keycloak/values.yaml"
# Empreinte du thème (chemins relatifs + contenus) : posée en annotation du pod dans values.yaml.
theme_sha() { (cd "$SRC" && find . -type f | LC_ALL=C sort | xargs sha256sum | sha256sum | cut -c1-16); }
SHA_LINE="    graal.systems/theme-sha: \"$(theme_sha)\""
if [ "${1:-}" = "--check" ]; then
  grep -qxF "$SHA_LINE" "$VALUES" || { echo "thème Keycloak : l'annotation graal.systems/theme-sha de deploy/keycloak/values.yaml ne correspond pas au thème — lancer web/tools/keycloak-theme/sync-to-chart.sh" >&2; exit 1; }
  # les couleurs de graal.css sont-elles celles de tokens.css ? (bloc généré par gen-colors.mjs)
  # Tekton (graal-repo-checks) joue ce contrôle dans une étape node, puis check-charts dans une
  # image sans node : KEYCLOAK_THEME_COLORS_CHECKED=1 le dit. Sans cette variable, node est exigé.
  if command -v node >/dev/null 2>&1; then
    node "$ICI/gen-colors.mjs" --check >/dev/null || exit 1
  elif [ "${KEYCLOAK_THEME_COLORS_CHECKED:-}" = "1" ]; then
    echo "thème Keycloak : couleurs déjà vérifiées par l'étape node (KEYCLOAK_THEME_COLORS_CHECKED=1)"
  else
    echo "thème Keycloak : node absent — impossible de vérifier les couleurs (gen-colors.mjs --check)" >&2; exit 1
  fi
  diff -r "$SRC" "$DST" >/dev/null || { echo "thème Keycloak : deploy/keycloak/theme/graal diverge de web/tools/keycloak-theme/graal — lancer web/tools/keycloak-theme/sync-to-chart.sh" >&2; exit 1; }
  # chaque fichier du thème doit être monté par un `path:` de values.yaml
  manquants=0
  while IFS= read -r f; do
    rel="${f#"$SRC/login/"}"
    grep -q "path: $rel\$" "$VALUES" || { echo "thème Keycloak : $rel n'est pas monté (items[].path dans deploy/keycloak/values.yaml)" >&2; manquants=$((manquants+1)); }
  done < <(find "$SRC/login" -type f | sort)
  [ "$manquants" -eq 0 ] || exit 1
  echo "thème Keycloak : copie du chart à jour, $(find "$SRC/login" -type f | wc -l) fichiers montés"
  exit 0
fi
rm -rf "$DST" && mkdir -p "$(dirname "$DST")" && cp -r "$SRC" "$DST" && echo "thème recopié dans deploy/keycloak/theme/graal"
sed -i "s|^    graal.systems/theme-sha: .*|$SHA_LINE|" "$VALUES" && echo "empreinte du thème : $(theme_sha)"
