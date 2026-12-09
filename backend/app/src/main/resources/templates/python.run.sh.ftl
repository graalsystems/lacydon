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
#!/bin/bash
<#include "debug.sh.ftl">
<#-- SEC-5 (2026-10-06) : module, fichier et paramètres sont des valeurs de l'utilisateur, posés
     chacun en UN mot shell inerte par `shq` (FreemarkerRenderer) — jamais interprétés par bash. -->

<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
<#include "catalog.python.sh.ftl">
echo "Using ${workspaceDir!"/workspace"}, containing:"
ls ${workspaceDir!"/workspace"}

<#if job.options.module?has_content>
echo "Installing libraries"
ls ${workspaceDir!"/workspace"}/*.whl >/dev/null 2>&1 && pip3 install ${workspaceDir!"/workspace"}/*.whl
ls ${workspaceDir!"/workspace"}/*.tar.gz >/dev/null 2>&1 && pip3 install ${workspaceDir!"/workspace"}/*.tar.gz
echo "Module execution"
python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
</#if>
<#if job.options.file?has_content>
<#-- requirements.txt d'abord HORS LIGNE : l'image de runtime porte deja l'essentiel, et graal-run n'a
     pas de sortie reseau (les connexions y sont abandonnees, pas refusees). Un pip qui part sur le
     reseau y attendait son delai a chaque essai : ~400 s perdus par run low-code, mesure sur dev le
     2026-10-01. Le reseau ne sert plus qu'a une dependance vraiment absente, borne (1 essai, 10 s).
     Non bloquant, comme avant : le code tourne ensuite et dit lui-meme ce qui lui manque. -->
if [ -f ${workspaceDir!"/workspace"}/requirements.txt ]; then
  if ! pip3 install --no-index -r ${workspaceDir!"/workspace"}/requirements.txt >/dev/null 2>&1; then
    echo "requirements.txt : dependances absentes de l'image, essai par le reseau (borne)"
    pip3 install --retries 1 --timeout 10 -r ${workspaceDir!"/workspace"}/requirements.txt
  fi
fi
python3 ${workspaceDir!"/workspace"}/${shq(job.options.file)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
</#if>
