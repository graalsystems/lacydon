#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke-local.sh: replays OUTSIDE THE IMAGE the steps of smoke.sh that do not depend on the container, in a
# venv where the lock has been installed as the Dockerfile does. It is NOT a test of the image: it
# checks neither user 10001, nor tini as PID 1, nor the read-only rootfs, nor the cut
# network, nor the Debian packages; Tesseract is only checked if it is installed on the machine.
# Usage: runtime-images/corpus/smoke-local.sh [venv]     (default: /opt/venvs/corpus-lock)
# Preparing the venv (see README, line of the corpus image):
#   uv venv -p 3.12 /opt/venvs/corpus-lock
#   uv pip install --python /opt/venvs/corpus-lock/bin/python pip
#   /opt/venvs/corpus-lock/bin/python -m pip install --no-deps --require-hashes --only-binary=:all: \
#       -r runtime-images/corpus/requirements.lock && /opt/venvs/corpus-lock/bin/python -m pip check
# The Python code of the steps is that of smoke.sh (shared smoke_*.py files).
set -euo pipefail
VENV=${1:-/opt/venvs/corpus-lock}
PY="$VENV/bin/python"
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   FAILED  %s\n' "$*" >&2; exit 1; }
[ -x "$PY" ] || die "venv missing: $VENV"
# The dlt step writes to /tmp/out (path of smoke.sh): we refuse to touch it if it already exists.
[ ! -e /tmp/out ] || die "/tmp/out already exists, nothing is overwritten"
DLT_DATA_DIR=$(mktemp -d)
export DLT_DATA_DIR RUNTIME__DLTHUB_TELEMETRY=false PYTHONDONTWRITEBYTECODE=1
trap 'rm -rf /tmp/out "$DLT_DATA_DIR"' EXIT

step "pip check"
"$PY" -m pip check || die "pip check"
ok "pip check"

step "pipeline libraries"
"$PY" - < "$HERE/smoke_imports.py" || die "imports"
ok "imports"

step "real conversion (html)"
out=$("$PY" - < "$HERE/smoke_convert.py") || die "conversion"
echo "$out" | grep -q '^convert ok$' || die "output: $out"
ok "html converti"

step "tesseract, fra and eng languages"
if command -v tesseract >/dev/null 2>&1; then
  langs=$(tesseract --list-langs)
  echo "$langs" | grep -qx fra || die "fra language missing"
  echo "$langs" | grep -qx eng || die "eng language missing"
  ok "tesseract + fra + eng"
else
  echo "   SKIPPED  tesseract is not installed: this step is left to the image"
fi

step "real dlt pipeline to a local file system (Parquet)"
out=$("$PY" - < "$HERE/smoke_pipeline.py") || die "pipeline dlt"
echo "$out" | grep -q '^rows 50$' || die "rows loaded: $out"
ok "50 rows loaded into Parquet"

printf '\nSMOKE-LOCAL corpus OK (outside the image: see the header for what is not checked)\n'
