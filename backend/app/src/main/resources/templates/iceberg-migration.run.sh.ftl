<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Conversion Hive → Iceberg (ADR 0105, lot H4) : le script FIXE de la plateforme (iceberg.migration.py.ftl) lancé par
     spark-submit en mode LOCAL dans l'image `spark`. Le catalogue de session lit le métastore du CLIENT (configuration
     de la connexion `hive-metastore`, HiveMetastoreConnections ; Kerberos : ticket de l'init-container kinit) ; la cible
     est le catalogue Iceberg `graal` du locataire (catalog.spark.sh.ftl, jeton du run ; sans lui, rien n'est converti :
     pas de catalogue éphémère). Le plan est un argument JSON (un mot inerte, `shq`), revalidé par le script. -->
<#assign jr = jvmRuntime>
<#assign im = icebergMigration>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23) : le client Hadoop kerbérisé du run (core-site.xml, principal du namenode). -->
<#include "kerberos.hadoop.sh.ftl">
mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse /tmp/graal-iceberg-migration
cat > /tmp/graal-iceberg-migration/iceberg_migration.py <<'GRAAL_ICEBERG_MIGRATION'
<#include "iceberg.migration.py.ftl">
GRAAL_ICEBERG_MIGRATION
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup/>
echo "Running (conversion Hive → Iceberg, local[${jr.cores?c}], driver ${jr.driverMemoryMb?c}m)..."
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
  <#list im.conf as name, value>
  --conf ${shq(name + "=" + value)} \
  </#list>
  "${r"${CATALOG[@]}"}" \
  "${r"${LINEAGE[@]}"}" \
  /tmp/graal-iceberg-migration/iceberg_migration.py \
  ${shq(im.plan)}
EXIT_CODE=$?
<@lineageReprint/>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
