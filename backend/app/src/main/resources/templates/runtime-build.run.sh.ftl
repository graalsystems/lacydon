<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 — the PUSH container of a runtime image build (the platform tool,
 runtime-images/image-builder: toolbox + crane). It is the ONLY one that mounts the push credential
 (DOCKER_CONFIG, the GRAAL_REGISTRY_AUTH key of the run's Secret). It only reads DATA from /layer:
 the archived path is recomputed here from the base image configuration (HOME, PYTHONUSERBASE),
 never read from what the installation wrote. No daemon, no root, no privilege:
 `crane append` adds ONE layer to the base and pushes, `crane mutate` sets the provenance labels.
 Last line: GRAAL_RUN_RESULTS with the digest, read back by the platform (RunResults) and pinned
 in the runtime version.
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
echo "[graal] target : $GRAAL_BUILD_TARGET"
BASE_DIGEST=$(crane digest "${flags[@]}" "$GRAAL_BUILD_BASE")
# The user site of the base image, according to ITS configuration: PYTHONUSERBASE, otherwise $HOME/.local.
CONFIG=$(crane config "${flags[@]}" "$GRAAL_BUILD_BASE")
envof() { printf '%s' "$CONFIG" | jq -r --arg k "$1" '(.config.Env // [])[] | select(startswith($k + "=")) | sub("^[^=]*="; "")' | tail -n1; }
USERBASE=$(envof PYTHONUSERBASE)
if [ -z "$USERBASE" ]; then
  BASE_HOME=$(envof HOME)
  USERBASE="${BASE_HOME:-/root}/.local"
fi
REL="${USERBASE#/}"
if ! [[ "$REL" =~ ^[A-Za-z0-9._/-]+$ ]] || [[ "$REL" == *..* ]]; then
  echo "[graal] unreadable user site of the base: $USERBASE" >&2
  exit 3
fi
if [ ! -d "/layer/root/$REL" ] || [ -z "$(ls -A "/layer/root/$REL" 2>/dev/null)" ]; then
  echo "[graal] no dependency installed under /$REL: nothing to add to the base" >&2
  exit 4
fi
# The only files of the layer: the user site, numeric owner and permissions preserved.
tar -C /layer/root -cf /tmp/layer.tar "$REL"
echo "[graal] layer: /$REL ($(du -h /tmp/layer.tar | cut -f1))"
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
