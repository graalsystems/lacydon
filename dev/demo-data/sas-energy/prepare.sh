#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Prepares the archive of the SAS project "regional electricity balance": downloads the year's ODRÉ extracts
# (semicolon CSV, Licence Ouverte v2.0), checks their line count, then zips project + data.
#
#   dev/demo-data/sas-energy/prepare.sh [YEAR] [DEST]      # default: 2024, dev/data/sas-energy (gitignored)
#
# Output: DEST/energy-project.zip (root energy-project/, data in energy-project/data/).
set -euo pipefail
YEAR="${1:-2024}"
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="${2:-$HERE/../../data/sas-energy}"
B=https://odre.opendatasoft.com/api/v2/catalog/datasets
UA="graal-demo-data/1.0 (+https://graal.systems)"
mkdir -p "$DEST"
DEST="$(cd "$DEST" && pwd)"
STAGE="$(mktemp -d)"
trap 'rm -r -- "$STAGE"' EXIT

eco="$DEST/eco2mix_$YEAR.csv"
tem="$DEST/temperatures_$YEAR.csv"
if [ ! -s "$eco" ]; then
  # date_heure is a UTC timestamp: the extract spills one hour into the following year, the program filters.
  curl -fsS -G -A "$UA" "$B/eco2mix-regional-cons-def/exports/csv" \
    --data-urlencode "where=date_heure >= \"$YEAR-01-01\" and date_heure < \"$((YEAR + 1))-01-01\"" \
    --data-urlencode 'select=code_insee_region,libelle_region,date,heure,consommation,thermique,nucleaire,eolien,solaire,hydraulique,bioenergies,ech_physiques' \
    --data-urlencode 'order_by=code_insee_region,date,heure' -o "$eco.part"
  mv "$eco.part" "$eco"
fi
if [ ! -s "$tem" ]; then
  curl -fsS -G -A "$UA" "$B/temperature-quotidienne-regionale/exports/csv" \
    --data-urlencode "where=date >= \"$YEAR-01-01\" and date < \"$((YEAR + 1))-01-01\"" \
    --data-urlencode 'order_by=code_insee_region,date' -o "$tem.part"
  mv "$tem.part" "$tem"
fi
n_eco=$(($(wc -l < "$eco") - 1)); n_tem=$(($(wc -l < "$tem") - 1))
# 12 regions × 48 half-hours × days of the year (± 2 for the UTC spill); temperatures: 13 regions, ~355 d published
[ "$n_eco" -gt 200000 ] || { echo "✘ éCO2mix $YEAR: only $n_eco lines" >&2; exit 1; }
[ "$n_tem" -gt 4000 ] || { echo "✘ temperatures $YEAR: only $n_tem lines" >&2; exit 1; }
echo "✔ éCO2mix $YEAR: $n_eco lines; temperatures: $n_tem lines"

mkdir -p "$STAGE/energy-project/data"
cp -r "$HERE/project/." "$STAGE/energy-project/"
cp "$eco" "$tem" "$STAGE/energy-project/data/"
rm -f "$DEST/energy-project.zip"
(cd "$STAGE" && python3 -c "
import os, sys, zipfile
z = zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED)
for d, _, fs in sorted(os.walk('energy-project')):
    for f in sorted(fs):
        z.write(os.path.join(d, f))
z.close()" "$DEST/energy-project.zip")
echo "✔ $DEST/energy-project.zip ($(du -h "$DEST/energy-project.zip" | cut -f1))"
