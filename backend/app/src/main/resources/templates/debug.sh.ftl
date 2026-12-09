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
<#-- SEC-5 (2026-10-06) : le mode debug n'exécute plus AUCUNE commande venue du job. Il recopiait ligne à
     ligne la métadonnée `debugCommands` dans le script, que tout porteur de la métadonnée du job
     pouvait remplir. Il ne reste que des blocs FIXES, écrits ici, choisis par la métadonnée `debug`
     (liste séparée par des virgules : target, java, python, log4j, gpu, ou all) ; une entrée inconnue
     ne fait rien. -->
<#if job.metadata.any()['debug']??>
<#assign debugFlags = (job.metadata.any()['debug']?is_string)?then(job.metadata.any()['debug']?lower_case?split(","), ["all"])>
<#function debugOn entry><#return debugFlags?seq_contains(entry) || debugFlags?seq_contains("all")></#function>
echo "----------------------------------------------------------------------------------"
echo "DEBUG"
echo "----------------------------------------------------------------------------------"
echo "[*] Current dir:"
ls -all
<#if debugOn("target")>
echo "[*] Service account:"
ls -all /var/run/secrets/kubernetes.io/serviceaccount/
echo "[*] Kubernetes context:"
echo "    - node name: $NODE_NAME"
echo "    - pod name: $POD_NAME"
echo "    - pod namespace: $POD_NAMESPACE"
echo "    - pod ip: $POD_IP"
echo "    - labels: "
cat /etc/podinfo/labels
echo "    - annotations: "
cat /etc/podinfo/annotations
</#if>
<#if debugOn("java")>
echo "[*] Java:"
java -XshowSettings
</#if>
<#if debugOn("python")>
echo "[*] Python:"
python --version
echo "[*] Pip:"
pip --version
echo "[*] Modules:"
pip freeze
</#if>
<#if debugOn("log4j")>
echo "[*] Log4J:"
cat /opt/spark/conf/log4j.properties
</#if>
<#if debugOn("gpu")>
echo "[*] GPU name:"
nvidia-smi --query-gpu=gpu_name --format=csv,noheader
echo "[*] Driver version:"
nvidia-smi --query-gpu=driver_version --format=csv,noheader
echo "[*] CUDA version:"
nvcc --version
</#if>
echo "----------------------------------------------------------------------------------"
echo "/DEBUG"
echo "----------------------------------------------------------------------------------"
</#if>
