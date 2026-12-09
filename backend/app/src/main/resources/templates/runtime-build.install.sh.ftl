<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 — l'init-container `install` d'une construction d'image de runtime : il tourne DANS l'image de base
 (même interpréteur, même ABI que les jobs qui tireront l'image), en utilisateur non-root, rootfs en lecture
 seule, sans Secret ni jeton. Il installe les paquets déclarés par la version dans le site UTILISATEUR de
 l'image, déplacé sous /layer/root : le conteneur de poussée n'archive que ce répertoire.
 Roues seulement (--only-binary=:all:) : aucun setup.py n'est exécuté à l'installation. Index : celui de la
 plateforme (par exemple un cache Artifact Keeper), passé par l'environnement, jamais par le locataire.
 Aucune interpolation FreeMarker : tout vient de l'environnement du conteneur.
-->
<#noparse>
#!/bin/sh
set -eu
USERBASE=$(python3 -c 'import site; print(site.getuserbase())')
echo "[graal] base : $(python3 --version 2>&1), pip $(python3 -m pip --version | cut -d' ' -f2), site utilisateur $USERBASE"
mkdir -p /layer/root /tmp/cache
PYTHONUSERBASE="/layer/root$USERBASE"
export PYTHONUSERBASE
export TMPDIR=/tmp XDG_CACHE_HOME=/tmp/cache PIP_NO_CACHE_DIR=1 PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_NO_INPUT=1
set -- --index-url "$GRAAL_PIP_INDEX_URL"
if [ -n "$GRAAL_PIP_TRUSTED_HOST" ]; then
  set -- "$@" --trusted-host "$GRAAL_PIP_TRUSTED_HOST"
fi
echo "[graal] $(wc -l < /graal-build/scripts/requirements.txt) paquet(s) demandé(s) :"
cat /graal-build/scripts/requirements.txt
python3 -m pip install --user --no-warn-script-location --only-binary=:all: --progress-bar off "$@" \
  -r /graal-build/scripts/requirements.txt
# L'environnement complet (base + couche) doit être cohérent : un conflit avec un paquet de la base échoue ICI.
python3 -m pip check
echo "[graal] couche : $(du -sh /layer/root | cut -f1)"
</#noparse>
