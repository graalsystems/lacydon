#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image corpus, sous contrainte PSA restricted simulée (toutes capacités retirées,
# no-new-privileges), rootfs en lecture seule, SANS --user, sans réseau.
# Usage : runtime-images/corpus/smoke.sh [image]     (défaut : graal-rt-test/corpus:1.0.0)
set -euo pipefail
IMG=${1:-graal-rt-test/corpus:1.0.0}
# Le code Python des étapes est dans smoke_*.py (partagé avec smoke-local.sh), lu sur l'entrée standard.
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}" --network none)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770
    --tmpfs /home/graal:rw,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl et git présents"
"${RUN[@]}" "$IMG" sh -c 'set -e; [ "$(cat /proc/1/comm)" = tini ] || exit 1
  /usr/bin/tini --version; curl --version | head -1; git --version' || die "tini/curl/git"
ok "PID 1 = tini"

step "bibliothèques du pipeline"
"${RUN[@]}" "$IMG" python - < "$HERE/smoke_imports.py" || die "imports"
ok "imports"

step "conversion réelle (html, docx) en rootfs lecture seule, sans réseau"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_convert.py") || die "conversion"
echo "$out" | grep -q '^convert ok$' || die "sortie : $out"
ok "html converti"

step "tesseract, langues fra et eng"
langs=$("${RUN[@]}" "$IMG" tesseract --list-langs) || die "tesseract"
echo "$langs" | grep -qx fra || die "langue fra absente"
echo "$langs" | grep -qx eng || die "langue eng absente"
ok "tesseract + fra + eng"

step "OCR réel (PNG et TIFF, fra+eng) en rootfs lecture seule, sans réseau"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_ocr.py") || die "OCR"
echo "$out" | grep -q '^ocr ok$' || die "sortie : $out"
ok "texte relu à l'identique"

step "pipeline dlt réel vers un système de fichiers local (Parquet), rootfs en lecture seule"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_pipeline.py") || die "pipeline dlt"
echo "$out" | grep -q '^rows 50$' || die "lignes chargées : $out"
ok "50 lignes chargées en Parquet"

printf '\nSMOKE corpus OK\n'
