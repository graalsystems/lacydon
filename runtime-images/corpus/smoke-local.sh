#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke-local.sh — rejoue HORS IMAGE les étapes de smoke.sh qui ne dépendent pas du conteneur, dans un
# venv où le verrou a été installé comme le fait le Dockerfile. Ce n'est PAS un test de l'image : il
# ne vérifie ni l'utilisateur 10001, ni tini en PID 1, ni le rootfs en lecture seule, ni le réseau
# coupé, ni les paquets Debian ; Tesseract n'est contrôlé que s'il est installé sur la machine.
# Usage : runtime-images/corpus/smoke-local.sh [venv]     (défaut : /opt/venvs/corpus-lock)
# Préparation du venv (voir README, ligne de l'image corpus) :
#   uv venv -p 3.12 /opt/venvs/corpus-lock
#   uv pip install --python /opt/venvs/corpus-lock/bin/python pip
#   /opt/venvs/corpus-lock/bin/python -m pip install --no-deps --require-hashes --only-binary=:all: \
#       -r runtime-images/corpus/requirements.lock && /opt/venvs/corpus-lock/bin/python -m pip check
# Le code Python des étapes est celui de smoke.sh (fichiers smoke_*.py partagés).
set -euo pipefail
VENV=${1:-/opt/venvs/corpus-lock}
PY="$VENV/bin/python"
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
[ -x "$PY" ] || die "venv absent : $VENV"
# L'étape dlt écrit dans /tmp/out (chemin de smoke.sh) : on refuse d'y toucher s'il existe déjà.
[ ! -e /tmp/out ] || die "/tmp/out existe déjà, rien n'est écrasé"
DLT_DATA_DIR=$(mktemp -d)
export DLT_DATA_DIR RUNTIME__DLTHUB_TELEMETRY=false PYTHONDONTWRITEBYTECODE=1
trap 'rm -rf /tmp/out "$DLT_DATA_DIR"' EXIT

step "pip check"
"$PY" -m pip check || die "pip check"
ok "pip check"

step "bibliothèques du pipeline"
"$PY" - < "$HERE/smoke_imports.py" || die "imports"
ok "imports"

step "conversion réelle (html)"
out=$("$PY" - < "$HERE/smoke_convert.py") || die "conversion"
echo "$out" | grep -q '^convert ok$' || die "sortie : $out"
ok "html converti"

step "tesseract, langues fra et eng"
if command -v tesseract >/dev/null 2>&1; then
  langs=$(tesseract --list-langs)
  echo "$langs" | grep -qx fra || die "langue fra absente"
  echo "$langs" | grep -qx eng || die "langue eng absente"
  ok "tesseract + fra + eng"
else
  echo "   SAUTÉ  tesseract n'est pas installé : cette étape reste à l'image"
fi

step "pipeline dlt réel vers un système de fichiers local (Parquet)"
out=$("$PY" - < "$HERE/smoke_pipeline.py") || die "pipeline dlt"
echo "$out" | grep -q '^rows 50$' || die "lignes chargées : $out"
ok "50 lignes chargées en Parquet"

printf '\nSMOKE-LOCAL corpus OK (hors image : voir l'"'"'en-tête pour ce qui n'"'"'est pas contrôlé)\n'
