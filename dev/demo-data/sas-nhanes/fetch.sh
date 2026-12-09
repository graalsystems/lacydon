#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Télécharge les fichiers du projet SAS de démo (CDC, domaine public) dans dev/data/sas-nhanes/ (gitignoré)
# et vérifie leur empreinte : un fichier changé chez le CDC arrête le script au lieu de fausser la démo.
set -euo pipefail
DEST="$(cd "$(dirname "$0")/../.." && pwd)/data/sas-nhanes"
mkdir -p "$DEST"
# fichier  URL  sha256 (relevé le 2026-10-19)
while read -r nom url sha; do
  if [ ! -s "$DEST/$nom" ] || ! echo "$sha  $DEST/$nom" | sha256sum -c --status; then
    curl -fsSL -A "graal-demo-data/1.0 (+https://graal.systems)" -o "$DEST/$nom.part" "$url"
    mv "$DEST/$nom.part" "$DEST/$nom"
  fi
  echo "$sha  $DEST/$nom" | sha256sum -c --quiet || { echo "✘ $nom : empreinte inattendue (fichier changé à la source)" >&2; exit 1; }
  echo "✔ $nom"
done <<'LISTE'
DEMO_J.xpt https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/DEMO_J.xpt c0b46e0345ea19404928656277c8b0d10b0cca348a9b2fe4fc3c67e8b7ee73ec
BMX_J.xpt https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/BMX_J.xpt 8d675e42d8826ac98714b2c3dd4c5138a5e353fb4424f7eff5e6db4a01ce838a
cdc-source-code.sas https://www.cdc.gov/growth-chart-training/media/files/cdc-source-code.sas e0d313c48e057f361b0a51555b69e1223581eea4cf6bb173757063a367c3a14d
CDCref_d.csv https://www.cdc.gov/growth-chart-training/media/files/CDCref_d.csv b174439c6c000551f086590ba5950e345eee9228486b85893eca9d47700a9b71
LISTE
echo "fichiers dans $DEST"
