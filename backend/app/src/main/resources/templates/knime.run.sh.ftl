<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- KNIME en batch, un pod (fiche orchestrateur-runs.md §3.14, lot L05) : le workflow est l'ARCHIVE
     (.knwf, ou .zip d'UN workflow) déposée en bibliothèque, posée dans /workspace par l'init-container ;
     KNIME la lit directement (-workflowFile), rien n'est décompressé à la main. Rootfs en lecture seule :
     HOME, l'espace de travail KNIME (-data) et la zone OSGi (knime.ini de l'image) vivent sous /tmp.
     Le tas JVM vaut 70 % de la mémoire du type d'instance (jamais celle du nœud). Les préférences
     (clé Eclipse → valeur) vont dans un fichier .epf ; clés et valeurs sont des valeurs de
     l'utilisateur, posées en mots inertes (`shq`). -->
<#assign memoryMb = instanceTypes[job.options.instanceType].memory.toMegabytes()>
<#assign heapMb = statics["java.lang.Math"].max(256, (memoryMb * 0.7)?floor)>
#!/bin/bash
<#include "debug.sh.ftl">
# user.home de la JVM vient de /etc/passwd (/home/graal, rootfs en lecture seule) et non de $HOME :
# KNIME y écrivait ~/.knime (« Read-only file system », run de dev du 2026-12-06). -Duser.home ci-dessous.
export HOME=/tmp/knime-home
mkdir -p "$HOME" /tmp/knime-workspace
cd /workspace
echo "Using /workspace, containing:"
ls /workspace
WORKFLOW=${shq("/workspace/" + archive.name)}
if [ ! -f "$WORKFLOW" ]; then
  echo "knime : archive du workflow introuvable : $WORKFLOW" >&2
  exit 2
fi
PREFERENCES=()
<#if job.options.preferences?has_content>
: > /tmp/knime-preferences.epf
<#list job.options.preferences?keys as key>
printf '%s=%s\n' ${shq(key)} ${shq(job.options.preferences[key])} >> /tmp/knime-preferences.epf
</#list>
PREFERENCES=(-preferences=/tmp/knime-preferences.epf)
</#if>
echo "knime : batch de $WORKFLOW (tas ${heapMb?c} Mio)"
knime -nosplash -consoleLog -reset -nosave -data /tmp/knime-workspace \
  -application org.knime.product.KNIME_BATCH_APPLICATION \
  -workflowFile="$WORKFLOW" "${r"${PREFERENCES[@]}"}" -vmargs -Xmx${heapMb?c}m -Duser.home="$HOME"
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
