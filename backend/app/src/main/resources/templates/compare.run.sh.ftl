<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Comparateur de double run (ADR 0105, lot H8) : le script FIXE de la plateforme (compare.py.ftl) lancé par
     spark-submit en mode LOCAL dans l'image `spark`. Un côté `graal:` lit le catalogue Iceberg du locataire
     (catalog.spark.sh.ftl, jeton du run ; pas de catalogue éphémère : une table absente est une erreur) ; un côté `hive:`
     le métastore du CLIENT (connexion `hive-metastore`, HiveMetastoreConnections ; Kerberos : ticket de l'init-container
     kinit) ; un côté `parquet:`/`orc:` le bucket du run en s3a:// (HadoopS3Access : endpoint et fournisseur
     d'identifiants de l'environnement, clés par le Secret du run). Le plan est un argument JSON (un mot inerte, `shq`),
     revalidé par le script. -->
<#assign jr = jvmRuntime>
<#assign cmp = compare>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23) : le client Hadoop kerbérisé du run (core-site.xml, principal du namenode). -->
<#include "kerberos.hadoop.sh.ftl">
mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse /tmp/graal-compare
cat > /tmp/graal-compare/compare.py <<'GRAAL_COMPARE'
<#include "compare.py.ftl">
GRAAL_COMPARE
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup/>
echo "Running (comparaison de double run, local[${jr.cores?c}], driver ${jr.driverMemoryMb?c}m)..."
/opt/spark/bin/spark-submit \
  --master local[${jr.cores?c}] \
  --deploy-mode client \
  --driver-memory ${jr.driverMemoryMb?c}m \
  --conf spark.driver.host=127.0.0.1 \
  --conf spark.driver.bindAddress=127.0.0.1 \
  --conf spark.local.dir=/tmp/spark-local \
  --conf spark.jars.ivy=/tmp/spark-ivy \
  --conf spark.sql.warehouse.dir=/tmp/spark-warehouse \
  --conf spark.ui.enabled=false \
  --conf spark.eventLog.enabled=false \
  --conf spark.app.id=${shq(run.id)} \
  <#list cmp.conf as name, value>
  --conf ${shq(name + "=" + value)} \
  </#list>
  <#if hadoopS3??>
  <#list hadoopS3 as name, value>
  --conf ${shq("spark.hadoop." + name + "=" + value)} \
  </#list>
  </#if>
  "${r"${CATALOG[@]}"}" \
  "${r"${LINEAGE[@]}"}" \
  /tmp/graal-compare/compare.py \
  ${shq(cmp.plan)}
EXIT_CODE=$?
<@lineageReprint/>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
