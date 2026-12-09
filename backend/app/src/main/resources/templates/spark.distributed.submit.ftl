<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Spark DISTRIBUÉ (ADR 0047) : ce que spark.run.sh, hive.run.sh et sqoop.run.sh partagent quand le run a son
     cluster standalone (`sparkDistributed`) — l'attente bornée du master, le secret de spark.authenticate AJOUTÉ au
     fichier de propriétés 0600 du catalogue (jamais en ligne de commande), et les options du driver en mode client.
     Des builtins bash seulement pour l'attente (ShellInjectionTemplatesTest exécute les scripts sans PATH). -->
<#macro sparkWaitMaster sd>
echo "Waiting for the Spark master on port ${sd.masterPort?c}..."
for i in $(seq 1 120); do
  if (exec 3<>/dev/tcp/${shq(sd.masterHost)}/${sd.masterPort?c}) 2>/dev/null; then echo "Spark master is up"; break; fi
  if [ "$i" = 120 ]; then echo "Spark master unreachable after 240 s" >&2; exit 1; fi
  sleep 2
done
(umask 077; printf 'spark.authenticate.secret %s\n' "$_SPARK_AUTH_SECRET" >> "$GRAAL_SPARK_PROPERTIES")
</#macro>
<#macro sparkDistributedConf sd>
  --conf spark.authenticate=true \
  --conf spark.network.crypto.enabled=true \
  --conf "spark.driver.host=$POD_IP" \
  --conf spark.driver.bindAddress=0.0.0.0 \
  --conf spark.driver.port=${sd.driverPort?c} \
  --conf spark.blockManager.port=${sd.blockManagerPort?c} \
  --conf spark.executor.cores=${sd.workerCores?c} \
  --conf spark.executor.memory=${sd.executorMemoryMb?c}m \
  --conf spark.cores.max=${sd.coresMax?c} \
  --conf spark.scheduler.minRegisteredResourcesRatio=1.0 \
  --conf spark.scheduler.maxRegisteredResourcesWaitingTime=300s \
</#macro>
