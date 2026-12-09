<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 — le conteneur de POUSSÉE d'une construction d'image de runtime (l'outil de la plateforme,
 runtime-images/image-builder : toolbox + crane). Il est le SEUL à monter l'identifiant de poussée
 (DOCKER_CONFIG, la clé GRAAL_REGISTRY_AUTH du Secret du run). Il ne lit dans /layer que des DONNÉES :
 le chemin archivé est recalculé ici depuis la configuration de l'image de base (HOME, PYTHONUSERBASE),
 jamais lu dans ce que l'installation a écrit. Pas de démon, pas de root, pas de privilège :
 `crane append` ajoute UNE couche à la base et pousse, `crane mutate` pose les labels de provenance.
 Dernière ligne : GRAAL_RUN_RESULTS avec le digest, relue par la plateforme (RunResults) et épinglée
 dans la version du runtime.
-->
<#noparse>
#!/bin/bash
set -euo pipefail
cd /tmp
flags=(--platform "$GRAAL_BUILD_PLATFORM")
if [ "$GRAAL_BUILD_INSECURE" = "true" ]; then
  flags+=(--insecure)
fi
echo "[graal] base : $GRAAL_BUILD_BASE"
echo "[graal] cible : $GRAAL_BUILD_TARGET"
BASE_DIGEST=$(crane digest "${flags[@]}" "$GRAAL_BUILD_BASE")
# Le site utilisateur de l'image de base, d'après SA configuration : PYTHONUSERBASE, sinon $HOME/.local.
CONFIG=$(crane config "${flags[@]}" "$GRAAL_BUILD_BASE")
envof() { printf '%s' "$CONFIG" | jq -r --arg k "$1" '(.config.Env // [])[] | select(startswith($k + "=")) | sub("^[^=]*="; "")' | tail -n1; }
USERBASE=$(envof PYTHONUSERBASE)
if [ -z "$USERBASE" ]; then
  BASE_HOME=$(envof HOME)
  USERBASE="${BASE_HOME:-/root}/.local"
fi
REL="${USERBASE#/}"
if ! [[ "$REL" =~ ^[A-Za-z0-9._/-]+$ ]] || [[ "$REL" == *..* ]]; then
  echo "[graal] site utilisateur de la base illisible : $USERBASE" >&2
  exit 3
fi
if [ ! -d "/layer/root/$REL" ] || [ -z "$(ls -A "/layer/root/$REL" 2>/dev/null)" ]; then
  echo "[graal] aucune dépendance installée sous /$REL : rien à ajouter à la base" >&2
  exit 4
fi
# Les seuls fichiers de la couche : le site utilisateur, propriétaire et droits numériques conservés.
tar -C /layer/root -cf /tmp/layer.tar "$REL"
echo "[graal] couche : /$REL ($(du -h /tmp/layer.tar | cut -f1))"
crane append "${flags[@]}" -b "$GRAAL_BUILD_BASE" -f /tmp/layer.tar -t "$GRAAL_BUILD_TARGET" >/dev/null
crane mutate "${flags[@]}" "$GRAAL_BUILD_TARGET" \
  --label "org.opencontainers.image.base.name=$GRAAL_BUILD_BASE" \
  --label "org.opencontainers.image.base.digest=$BASE_DIGEST" \
  --label "systems.graal.tenant=$GRAAL_TENANT" \
  --label "systems.graal.runtime=$GRAAL_RUNTIME" \
  --label "systems.graal.runtime-version=$GRAAL_RUNTIME_VERSION" \
  --label "systems.graal.build=$GRAAL_RUN" \
  -t "$GRAAL_BUILD_TARGET" >/dev/null
DIGEST=$(crane digest "${flags[@]}" "$GRAAL_BUILD_TARGET")
REPOSITORY=$(printf '%s' "$GRAAL_BUILD_TARGET" | sed 's/:[^:/]*$//')
echo "[graal] image : $REPOSITORY@$DIGEST"
rm -f /tmp/layer.tar
printf 'GRAAL_RUN_RESULTS {"image":"%s@%s","digest":"%s","base_digest":"%s"}\n' "$REPOSITORY" "$DIGEST" "$DIGEST" "$BASE_DIGEST"
</#noparse>
