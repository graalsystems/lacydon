<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
#!/bin/bash
<#include "debug.sh.ftl">
set -o errexit
<#-- L12 (2026-10-10, ADR 0052) : graal-sas interprète le programme. graal-sas est la DERNIÈRE commande, sous
     errexit : son code (0 complet, 1 panne, 2 ERROR, 3 construction hors liste) est celui du script, donc du
     conteneur, que lit la podFailurePolicy du Job (tini relaie les signaux au groupe). Les paramètres du job et
     du run arrivent dans &SYSPARM, séparés par des blancs, comme une DONNÉE (shq) ; les variables d'environnement
     du job (options.env) sont celles du conteneur (SYSGET).
     Projet SAS (2026-10-19, SasRunModel) : le programme principal est un chemin DANS le projet (archive zip
     déposée par prepare-s3 dans /workspace, ou dépôt git cloné par graal-sas, mot de passe dans
     GRAAL_GIT_PASSWORD par le Secret du run) ; les lignes du job, s'il y en a, s'exécutent avant lui
     (--autoexec). --files /workspace : les bibliothèques du job y arrivent, et un chemin relatif s'y résout même
     depuis le projet. --publish : les sorties (listing, rapports ODS, exports) sont copiées en fin de run, succès
     ou échec, sous <output>/<nom du job>/<id du run> ; graal-sas les liste dans GRAAL_RUN_RESULTS (outputs).
     Chaque valeur passe par shq ; celles qui commencent par une valeur de l'utilisateur s'écrivent
     --option=valeur, qu'argparse ne relit jamais comme une option. -->
<#-- Sans modèle (rendu hors preSAS) : le programme en ligne, comme avant les projets. -->
<#assign sas = sasRun!{"inline": true, "program": "/etc/graal-sas/program.sas", "autoexec": false}>
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
mkdir -p "$HOME" /workspace/out
export GRAAL_SAS_SYSPARM=${shq(((job.parameters![]) + (run.parameters![]))?join(" "))}
cd /workspace
graal-sas run ${shq(sas.program)}<#if sas.autoexec> --autoexec /etc/graal-sas/program.sas</#if> --out /workspace/out --files /workspace --secrets /workspace/secrets/unseal.properties<#if sas.archive??> --project-zip ${shq("/workspace/" + sas.archive)} --project-dir /workspace/project</#if><#if sas.git??> --project-git ${shq(sas.git.url)}<#if sas.git.revision??> ${shq("--git-revision=" + sas.git.revision)}</#if><#if sas.git.path??> ${shq("--git-subdir=" + sas.git.path)}</#if><#if sas.git.username??> ${shq("--git-user=" + sas.git.username)}</#if> --project-dir /workspace/project</#if><#if sas.publish??> --publish ${shq(sas.publish)}</#if>
