#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Downloads the files of the demo SAS project (CDC, public domain) into dev/data/sas-nhanes/ (gitignored)
# and checks their fingerprint: a file changed at the CDC stops the script instead of skewing the demo.
set -euo pipefail
DEST="$(cd "$(dirname "$0")/../.." && pwd)/data/sas-nhanes"
mkdir -p "$DEST"
# file  URL  sha256 (read on 2026-10-19)
while read -r item_name url sha; do
  if [ ! -s "$DEST/$item_name" ] || ! echo "$sha  $DEST/$item_name" | sha256sum -c --status; then
    curl -fsSL -A "graal-demo-data/1.0 (+https://graal.systems)" -o "$DEST/$item_name.part" "$url"
    mv "$DEST/$item_name.part" "$DEST/$item_name"
  fi
  echo "$sha  $DEST/$item_name" | sha256sum -c --quiet || { echo "✘ $item_name: unexpected fingerprint (file changed at the source)" >&2; exit 1; }
  echo "✔ $item_name"
done <<'LIST'
DEMO_J.xpt https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/DEMO_J.xpt c0b46e0345ea19404928656277c8b0d10b0cca348a9b2fe4fc3c67e8b7ee73ec
BMX_J.xpt https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/BMX_J.xpt 8d675e42d8826ac98714b2c3dd4c5138a5e353fb4424f7eff5e6db4a01ce838a
cdc-source-code.sas https://www.cdc.gov/growth-chart-training/media/files/cdc-source-code.sas e0d313c48e057f361b0a51555b69e1223581eea4cf6bb173757063a367c3a14d
CDCref_d.csv https://www.cdc.gov/growth-chart-training/media/files/CDCref_d.csv b174439c6c000551f086590ba5950e345eee9228486b85893eca9d47700a9b71
LIST
echo "files in $DEST"
