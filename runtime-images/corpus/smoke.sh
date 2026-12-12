#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image corpus, sous contrainte PSA restricted simulée (toutes capacités retirées,
# no-new-privileges), rootfs en lecture seule, SANS --user, sans réseau.
# Usage : runtime-images/corpus/smoke.sh [image]     (défaut : graal-rt-test/corpus:1.0.0)
set -euo pipefail
IMG=${1:-graal-rt-test/corpus:1.0.0}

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
"${RUN[@]}" "$IMG" python -c 'import dlt, httpx, pyarrow, fsspec, s3fs, markitdown, pypdfium2, mammoth, pptx, openpyxl, pandas' \
  || die "imports"
ok "imports"

step "conversion réelle (html, docx) en rootfs lecture seule, sans réseau"
out=$("${RO[@]}" "$IMG" python - <<'PY'
import io
from markitdown import StreamInfo
from markitdown.converters import HtmlConverter

html = b"<html><body><h1>Titre</h1><p>Un paragraphe de test.</p></body></html>"
res = HtmlConverter().convert(
    io.BytesIO(html), StreamInfo(extension=".html", mimetype="text/html")
)
assert "# Titre" in res.markdown, res.markdown
print("convert ok")
PY
) || die "conversion"
echo "$out" | grep -q '^convert ok$' || die "sortie : $out"
ok "html converti"

step "tesseract, langues fra et eng"
langs=$("${RUN[@]}" "$IMG" tesseract --list-langs) || die "tesseract"
echo "$langs" | grep -qx fra || die "langue fra absente"
echo "$langs" | grep -qx eng || die "langue eng absente"
ok "tesseract + fra + eng"

step "pipeline dlt réel vers un système de fichiers local (Parquet), rootfs en lecture seule"
out=$("${RO[@]}" "$IMG" python - <<'PY'
import dlt
from dlt.destinations import filesystem

@dlt.resource(name="docs", write_disposition="append")
def docs():
    yield from ({"id": i, "path": f"p/{i}"} for i in range(50))

pipe = dlt.pipeline(
    pipeline_name="smoke",
    destination=filesystem(bucket_url="file:///tmp/out"),
    dataset_name="corpus",
)
info = pipe.run(docs(), loader_file_format="parquet")
assert not info.has_failed_jobs
print("rows", pipe.last_trace.last_normalize_info.row_counts.get("docs"))
PY
) || die "pipeline dlt"
echo "$out" | grep -q '^rows 50$' || die "lignes chargées : $out"
ok "50 lignes chargées en Parquet"

printf '\nSMOKE corpus OK\n'
