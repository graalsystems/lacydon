<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- dlt tiré de git (ADR 0110, DltRunModel). Le dépôt est DÉJÀ là : l'init-container `git-clone` de job.yaml.ftl
     (même image, seul porteur de GRAAL_GIT_PASSWORD) l'a cloné en profondeur 1 dans /workspace/repo (emptyDir).
     Ce conteneur ne voit ni le mot de passe ni d'URL qui en porte un.
     1. les secrets du job (/workspace/secrets/unseal.properties, déposé sous l'IDENTITÉ du job) et les connexions
        liées (ADR 0109, variables du conteneur) sont l'environnement du programme : dlt lit ses identifiants dans
        l'environnement (DESTINATION__POSTGRES__CREDENTIALS…) et dans le `.dlt/` du répertoire de travail ;
     2. cd <project_dir> (relatif au dépôt), PYTHONPATH = <dépôt>/<python_path>, précédé du dossier de la plateforme
        qui porte `sitecustomize.py` : il capte CHAQUE pipeline.run() par le crochet de suivi de dlt
        (TRACKING_MODULES) et écrit ses traces dans $GRAAL_DLT_TRACES, sans toucher au code du client ;
     3. `python -m <module> <paramètres>` ou `python <fichier> <paramètres>` (paramètres du job, puis du job et du
        run), chaque valeur passée par shq ;
     4. quel que soit son code : GRAAL_RUN_RESULTS, GRAAL_RUN_METRICS (ADR 0111 : dlt.rows_loaded, lignes par table,
        tables, paquets, tâches en échec, durée par phase) et GRAAL_RUN_REPORT (dlt_results.py), GRAAL_OPENLINEAGE
        (dlt_openlineage.py), lancés par `python3 -I` (ni PYTHONPATH du client, ni sitecustomize) et jamais
        bloquants. Un échec AVANT tout pipeline.run() a son rapport : une étape `program` en échec, avec la dernière
        ligne de l'exception relevée par le sitecustomize ($GRAAL_DLT_EXCEPTION), caviardée et tronquée ;
     5. le code de sortie est celui du programme du client.
     Rootfs en lecture seule : l'état de dlt sous DLT_DATA_DIR=/tmp/graal-dlt, HOME sous /tmp. Télémétrie coupée. -->
<#assign dlt = dltRun>
#!/bin/bash
<#include "debug.sh.ftl">
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
export DLT_DATA_DIR=/tmp/graal-dlt
export RUNTIME__DLTHUB_TELEMETRY=false
export PYTHONDONTWRITEBYTECODE=1
<#-- NORMALIZE__WORKERS reste au défaut de dlt (1) : au-delà, dlt lance un pool « spawn » qui RÉIMPORTE le module
     principal du client — un script sans garde `if __name__ == "__main__"` relancerait son pipeline. Les cœurs de
     l'instance sont dans OMP_NUM_THREADS et consorts (_cpu-env.ftl, posé par job.yaml.ftl). -->
export GRAAL_DLT_TRACES=/tmp/graal-dlt/graal/traces.jsonl
export GRAAL_DLT_EXCEPTION=/tmp/graal-dlt/graal/exception.json
<#if (dlt.pipelineName!"")?has_content>
export GRAAL_DLT_PIPELINE_NAME=${shq(dlt.pipelineName)}
</#if>
mkdir -p "$HOME" /tmp/graal-dlt/graal
rm -f "$GRAAL_DLT_TRACES" "$GRAAL_DLT_EXCEPTION"
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dlt : le dépôt n'a pas été cloné dans $REPO (voir le journal de l'init-container git-clone)" >&2
  exit 2
fi
<#include "secrets.env.sh.ftl">

cat > /tmp/graal-dlt/graal/sitecustomize.py <<'GRAAL_DLT_SITECUSTOMIZE'
<#include "dlt_sitecustomize.py" parse=false>
GRAAL_DLT_SITECUSTOMIZE
cat > /tmp/graal-dlt/graal-results.py <<'GRAAL_DLT_RESULTS'
<#include "dlt_results.py" parse=false>
GRAAL_DLT_RESULTS
cat > /tmp/graal-dlt/graal-openlineage.py <<'GRAAL_DLT_OPENLINEAGE'
<#include "dlt_openlineage.py" parse=false>
GRAAL_DLT_OPENLINEAGE

<#-- Chemins validés par DltPrograms (relatifs, [A-Za-z0-9._/-], sans segment ..), passés quand même par shq. -->
WORKDIR="$REPO"<#if (dlt.projectDir!"")?has_content>/${shq(dlt.projectDir)}</#if>
if ! cd "$WORKDIR"; then
  echo "dlt : répertoire de travail absent du dépôt : $WORKDIR (option project_dir)" >&2
  exit 2
fi
export PYTHONPATH="/tmp/graal-dlt/graal:$REPO<#if (dlt.pythonPath!"")?has_content>/"${shq(dlt.pythonPath)}"</#if>"
echo "dlt : dépôt $(cat /workspace/.graal-git-commit 2>/dev/null || echo '?'), répertoire $WORKDIR"
GRAAL_DLT_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
export GRAAL_DLT_STARTED
<#-- Le nom du programme pour le rapport (sans ses paramètres) : l'invocation d'un échec avant tout pipeline.run(). -->
<#if (dlt.module!"")?has_content>
export GRAAL_DLT_PROGRAM=${shq("python -m " + dlt.module)}
<#else>
export GRAAL_DLT_PROGRAM=${shq("python " + (dlt.file!""))}
</#if>
<#if (dlt.module!"")?has_content>
python -m ${shq(dlt.module)}<#list dlt.arguments as argument> ${shq(argument)}</#list>
<#else>
python ${shq(dlt.file)}<#list dlt.arguments as argument> ${shq(argument)}</#list>
</#if>
EXIT_CODE=$?
python3 -I /tmp/graal-dlt/graal-results.py "$EXIT_CODE" || echo "dlt : résultats non émis (sans effet sur le run)"
python3 -I /tmp/graal-dlt/graal-openlineage.py "$EXIT_CODE" || echo "dlt : lignage OpenLineage non émis (sans effet sur le run)"
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
