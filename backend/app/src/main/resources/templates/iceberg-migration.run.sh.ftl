<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Hive → Iceberg conversion (ADR 0105, lot H4): the platform's FIXED script (iceberg.migration.py.ftl) started by
     spark-submit in LOCAL mode in the `spark` image. The session catalog reads the CUSTOMER's metastore (configuration
     of the `hive-metastore` connection, HiveMetastoreConnections; Kerberos: ticket from the kinit init container); the
     target is the tenant's `graal` Iceberg catalog (catalog.spark.sh.ftl, run token; without it, nothing is converted:
     no ephemeral catalog). The plan is a JSON argument (an inert word, `shq`), revalidated by the script. -->
<#assign jr = jvmRuntime>
<#assign im = icebergMigration>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23): the run's kerberized Hadoop client (core-site.xml, namenode principal). -->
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
