#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh: corpus image, under a simulated PSA restricted constraint (all capabilities dropped,
# no-new-privileges), read-only rootfs, WITHOUT --user, without network.
# Usage: runtime-images/corpus/smoke.sh [image]     (default: graal-rt-test/corpus:1.0.0)
set -euo pipefail
IMG=${1:-graal-rt-test/corpus:1.0.0}
# The Python code of the steps is in smoke_*.py (shared with smoke-local.sh), read from standard input.
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}" --network none)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770
    --tmpfs /home/graal:rw,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   FAILED  %s\n' "$*" >&2; exit 1; }

step "default identity (without --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, expected 10001:10001"
ok "uid:gid = $ids"

step "tini as PID 1, curl and git present"
"${RUN[@]}" "$IMG" sh -c 'set -e; [ "$(cat /proc/1/comm)" = tini ] || exit 1
  /usr/bin/tini --version; curl --version | head -1; git --version' || die "tini/curl/git"
ok "PID 1 = tini"

step "pipeline libraries"
"${RUN[@]}" "$IMG" python - < "$HERE/smoke_imports.py" || die "imports"
ok "imports"

step "real conversion (html, docx) in a read-only rootfs, without network"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_convert.py") || die "conversion"
echo "$out" | grep -q '^convert ok$' || die "output: $out"
ok "html converti"

step "tesseract, fra and eng languages"
langs=$("${RUN[@]}" "$IMG" tesseract --list-langs) || die "tesseract"
echo "$langs" | grep -qx fra || die "fra language missing"
echo "$langs" | grep -qx eng || die "eng language missing"
ok "tesseract + fra + eng"

step "real OCR (PNG and TIFF, fra+eng) in a read-only rootfs, without network"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_ocr.py") || die "OCR"
echo "$out" | grep -q '^ocr ok$' || die "output: $out"
ok "text read back identically"

step "real dlt pipeline to a local file system (Parquet), read-only rootfs"
out=$("${RO[@]}" "$IMG" python - < "$HERE/smoke_pipeline.py") || die "pipeline dlt"
echo "$out" | grep -q '^rows 50$' || die "rows loaded: $out"
ok "50 rows loaded into Parquet"

printf '\nSMOKE corpus OK\n'
