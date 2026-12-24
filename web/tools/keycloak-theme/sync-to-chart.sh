#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copies the theme into the chart (deploy/keycloak/theme/graal) — Helm does not read outside the chart.
#   web/tools/keycloak-theme/sync-to-chart.sh          # copy
#   web/tools/keycloak-theme/sync-to-chart.sh --check  # fails if the copy diverges (used by deploy/check-charts.sh)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC="$HERE/graal"; DST="$HERE/../../../deploy/keycloak/theme/graal"; VALUES="$HERE/../../../deploy/keycloak/values.yaml"
# Fingerprint of the theme (relative paths + contents): set as a pod annotation in values.yaml.
theme_sha() { (cd "$SRC" && find . -type f | LC_ALL=C sort | xargs sha256sum | sha256sum | cut -c1-16); }
SHA_LINE="    graal.systems/theme-sha: \"$(theme_sha)\""
if [ "${1:-}" = "--check" ]; then
  grep -qxF "$SHA_LINE" "$VALUES" || { echo "Keycloak theme: the graal.systems/theme-sha annotation of deploy/keycloak/values.yaml does not match the theme — run web/tools/keycloak-theme/sync-to-chart.sh" >&2; exit 1; }
  # is the theme the one graal-outputs generates (colors, logos, fonts)? (gen.mjs --check)
  # Tekton (graal-repo-checks) runs this check in a node step, then check-charts in an
  # image without node: KEYCLOAK_THEME_COLORS_CHECKED=1 says so. Without this variable, node is required.
  if command -v node >/dev/null 2>&1; then
    node "$HERE/gen.mjs" --check >/dev/null || exit 1
  elif [ "${KEYCLOAK_THEME_COLORS_CHECKED:-}" = "1" ]; then
    echo "Keycloak theme: colors already checked by the node step (KEYCLOAK_THEME_COLORS_CHECKED=1)"
  else
    echo "Keycloak theme: node missing — cannot check the generated theme (gen.mjs --check)" >&2; exit 1
  fi
  diff -r "$SRC" "$DST" >/dev/null || { echo "Keycloak theme: deploy/keycloak/theme/graal diverges from web/tools/keycloak-theme/graal — run web/tools/keycloak-theme/sync-to-chart.sh" >&2; exit 1; }
  # each file of the theme must be mounted by a `path:` of values.yaml
  missing=0
  while IFS= read -r f; do
    rel="${f#"$SRC/login/"}"
    grep -q "path: $rel\$" "$VALUES" || { echo "Keycloak theme: $rel is not mounted (items[].path in deploy/keycloak/values.yaml)" >&2; missing=$((missing+1)); }
  done < <(find "$SRC/login" -type f | sort)
  [ "$missing" -eq 0 ] || exit 1
  echo "Keycloak theme: chart copy up to date, $(find "$SRC/login" -type f | wc -l) files mounted"
  exit 0
fi
rm -rf "$DST" && mkdir -p "$(dirname "$DST")" && cp -r "$SRC" "$DST" && echo "theme copied into deploy/keycloak/theme/graal"
sed -i "s|^    graal.systems/theme-sha: .*|$SHA_LINE|" "$VALUES" && echo "theme fingerprint: $(theme_sha)"
