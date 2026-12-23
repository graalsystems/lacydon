<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 — the `install` init container of a runtime image build: it runs IN the base image
 (same interpreter, same ABI as the jobs that will pull the image), as a non-root user, read-only
 rootfs, without Secret or token. It installs the packages declared by the version into the USER site of
 the image, moved under /layer/root: the push container only archives that directory.
 Wheels only (--only-binary=:all:): no setup.py is executed at installation. Index: the
 platform's one (for example an Artifact Keeper cache), passed through the environment, never by the tenant.
 No FreeMarker interpolation: everything comes from the container environment.
-->
<#noparse>
#!/bin/sh
set -eu
USERBASE=$(python3 -c 'import site; print(site.getuserbase())')
echo "[graal] base : $(python3 --version 2>&1), pip $(python3 -m pip --version | cut -d' ' -f2), site user $USERBASE"
mkdir -p /layer/root /tmp/cache
PYTHONUSERBASE="/layer/root$USERBASE"
export PYTHONUSERBASE
export TMPDIR=/tmp XDG_CACHE_HOME=/tmp/cache PIP_NO_CACHE_DIR=1 PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_NO_INPUT=1
set -- --index-url "$GRAAL_PIP_INDEX_URL"
if [ -n "$GRAAL_PIP_TRUSTED_HOST" ]; then
  set -- "$@" --trusted-host "$GRAAL_PIP_TRUSTED_HOST"
fi
echo "[graal] $(wc -l < /graal-build/scripts/requirements.txt) package(s) requested:"
cat /graal-build/scripts/requirements.txt
python3 -m pip install --user --no-warn-script-location --only-binary=:all: --progress-bar off "$@" \
  -r /graal-build/scripts/requirements.txt
# The complete environment (base + layer) must be consistent: a conflict with a base package fails HERE.
python3 -m pip check
echo "[graal] layer: $(du -sh /layer/root | cut -f1)"
</#noparse>
