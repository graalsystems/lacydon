<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Prélude commun des runs LOCAUX dbt, dask et ray (D1, v1.1 ; LocalRuntimeMode).
     Le conteneur principal tourne en readOnlyRootFilesystem : seuls /tmp et /workspace (emptyDir)
     sont inscriptibles. HOME (/home/graal dans les images) ne l'est donc plus : on le déplace sous
     /tmp. Les roues déposées s'installent HORS LIGNE dans /tmp/graal-pylib (site-packages appartient
     à root dans ces images, runtime-images/README.md) ; requirements.txt d'abord hors ligne, puis
     un essai réseau borné — graal-run n'a pas de sortie réseau (même règle que python.run.sh). -->
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
mkdir -p "$HOME" /tmp/graal-pylib
export PYTHONPATH="/workspace:/workspace/files:/tmp/graal-pylib${r"${PYTHONPATH:+:$PYTHONPATH}"}"
export PYTHONDONTWRITEBYTECODE=1
cd /workspace
<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
<#include "catalog.python.sh.ftl">
echo "Using /workspace, containing:"
ls /workspace
WHEELS=$(ls /workspace/*.whl /workspace/files/*.whl 2>/dev/null || true)
if [ -n "$WHEELS" ]; then
  echo "Installing wheels (offline) into /tmp/graal-pylib"
  pip3 install --no-index --find-links /workspace --find-links /workspace/files --target /tmp/graal-pylib $WHEELS
fi
<#-- 2026-11-04 : `pip install --target` ignore ce que l'image porte déjà. Un requirements.txt satisfait par
     l'image partait donc sur le réseau (absent de graal-run : 10 s et une erreur pip à chaque run), et, avec du
     réseau, réinstallait dans /tmp/graal-pylib des versions qui MASQUAIENT celles de l'image (PYTHONPATH). Seules
     les lignes que l'image ne satisfait pas (paquet absent, ou version hors de la contrainte) partent à pip. -->
for REQ in /workspace/requirements.txt /workspace/files/requirements.txt; do
  if [ -f "$REQ" ]; then
    MISSING=/tmp/graal-requirements-missing.txt
    python3 - "$REQ" > "$MISSING" <<'GRAAL_REQUIREMENTS'
import sys
from importlib import metadata
try:
    from packaging.requirements import Requirement
except ImportError:
    from pip._vendor.packaging.requirements import Requirement
for raw in open(sys.argv[1], encoding="utf-8"):
    line = raw.split(" #", 1)[0].strip()
    if not line or line.startswith("#"):
        continue
    if line.startswith("-"):
        print(line)
        continue
    try:
        req = Requirement(line)
    except Exception:
        print(line)
        continue
    if req.marker is not None and not req.marker.evaluate():
        continue
    try:
        version = metadata.version(req.name)
    except metadata.PackageNotFoundError:
        print(line)
        continue
    if req.specifier and not req.specifier.contains(version, prereleases=True):
        print(line)
GRAAL_REQUIREMENTS
    if [ ! -s "$MISSING" ]; then
      echo "$REQ : toutes les dependances sont deja dans l'image"
    elif ! pip3 install --no-index --find-links /workspace --find-links /workspace/files --target /tmp/graal-pylib -r "$MISSING" >/dev/null 2>&1; then
      echo "$REQ : dependances absentes de l'image ($(tr '\n' ' ' < "$MISSING")), essai par le reseau (borne)"
      pip3 install --retries 1 --timeout 10 --target /tmp/graal-pylib -r "$MISSING"
    fi
  fi
done
