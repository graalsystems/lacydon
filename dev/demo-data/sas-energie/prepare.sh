#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Prépare l'archive du projet SAS « bilan électrique régional » : télécharge les extraits ODRÉ de l'année
# (CSV au point-virgule, Licence Ouverte v2.0), vérifie leur nombre de lignes, puis zippe projet + données.
#
#   dev/demo-data/sas-energie/prepare.sh [ANNEE] [DEST]      # défaut : 2024, dev/data/sas-energie (gitignoré)
#
# Sortie : DEST/projet-energie.zip (racine projet-energie/, données dans projet-energie/donnees/).
set -euo pipefail
ANNEE="${1:-2024}"
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="${2:-$HERE/../../data/sas-energie}"
B=https://odre.opendatasoft.com/api/v2/catalog/datasets
UA="graal-demo-data/1.0 (+https://graal.systems)"
mkdir -p "$DEST"
DEST="$(cd "$DEST" && pwd)"
STAGE="$(mktemp -d)"
trap 'rm -r -- "$STAGE"' EXIT

eco="$DEST/eco2mix_$ANNEE.csv"
tem="$DEST/temperatures_$ANNEE.csv"
if [ ! -s "$eco" ]; then
  # date_heure est un horodatage UTC : l'extrait déborde d'une heure sur l'année suivante, le programme filtre.
  curl -fsS -G -A "$UA" "$B/eco2mix-regional-cons-def/exports/csv" \
    --data-urlencode "where=date_heure >= \"$ANNEE-01-01\" and date_heure < \"$((ANNEE + 1))-01-01\"" \
    --data-urlencode 'select=code_insee_region,libelle_region,date,heure,consommation,thermique,nucleaire,eolien,solaire,hydraulique,bioenergies,ech_physiques' \
    --data-urlencode 'order_by=code_insee_region,date,heure' -o "$eco.part"
  mv "$eco.part" "$eco"
fi
if [ ! -s "$tem" ]; then
  curl -fsS -G -A "$UA" "$B/temperature-quotidienne-regionale/exports/csv" \
    --data-urlencode "where=date >= \"$ANNEE-01-01\" and date < \"$((ANNEE + 1))-01-01\"" \
    --data-urlencode 'order_by=code_insee_region,date' -o "$tem.part"
  mv "$tem.part" "$tem"
fi
n_eco=$(($(wc -l < "$eco") - 1)); n_tem=$(($(wc -l < "$tem") - 1))
# 12 régions × 48 demi-heures × jours de l'année (± 2 pour le débord UTC) ; températures : 13 régions, ~355 j publiés
[ "$n_eco" -gt 200000 ] || { echo "✘ éCO2mix $ANNEE : $n_eco lignes seulement" >&2; exit 1; }
[ "$n_tem" -gt 4000 ] || { echo "✘ températures $ANNEE : $n_tem lignes seulement" >&2; exit 1; }
echo "✔ éCO2mix $ANNEE : $n_eco lignes ; températures : $n_tem lignes"

mkdir -p "$STAGE/projet-energie/donnees"
cp -r "$HERE/projet/." "$STAGE/projet-energie/"
cp "$eco" "$tem" "$STAGE/projet-energie/donnees/"
rm -f "$DEST/projet-energie.zip"
(cd "$STAGE" && python3 -c "
import os, sys, zipfile
z = zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED)
for d, _, fs in sorted(os.walk('projet-energie')):
    for f in sorted(fs):
        z.write(os.path.join(d, f))
z.close()" "$DEST/projet-energie.zip")
echo "✔ $DEST/projet-energie.zip ($(du -h "$DEST/projet-energie.zip" | cut -f1))"
