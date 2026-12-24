<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Common prelude of the LOCAL dbt, dask and ray runs (D1, v1.1; LocalRuntimeMode).
     The main container runs with readOnlyRootFilesystem: only /tmp and /workspace (emptyDir)
     are writable. HOME (/home/graal in the images) therefore no longer is: it is moved under
     /tmp. Uploaded wheels are installed OFFLINE into /tmp/graal-pylib (site-packages belongs
     to root in these images, runtime-images/README.md); requirements.txt offline first, then
     one bounded network attempt — graal-run has no network egress (same rule as python.run.sh). -->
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
<#-- 2026-11-04: `pip install --target` ignores what the image already ships. So a requirements.txt satisfied by
     the image went to the network (absent from graal-run: 10 s and a pip error on every run), and, with a
     network, reinstalled into /tmp/graal-pylib versions that SHADOWED those of the image (PYTHONPATH). Only
     the lines the image does not satisfy (missing package, or version outside the constraint) go to pip. -->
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
      echo "$REQ: all dependencies are already in the image"
    elif ! pip3 install --no-index --find-links /workspace --find-links /workspace/files --target /tmp/graal-pylib -r "$MISSING" >/dev/null 2>&1; then
      echo "$REQ: dependencies missing from the image ($(tr '\n' ' ' < "$MISSING")), trying over the network (bounded)"
      pip3 install --retries 1 --timeout 10 --target /tmp/graal-pylib -r "$MISSING"
    fi
  fi
done
