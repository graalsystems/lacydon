<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Double-run comparator (ADR 0105, lot H8): the platform's FIXED script (compare.py.ftl) launched by
     spark-submit in LOCAL mode in the `spark` image. A `graal:` side reads the tenant's Iceberg catalog
     (catalog.spark.sh.ftl, run token; no ephemeral catalog: an absent table is an error); a `hive:` side
     the CUSTOMER's metastore (`hive-metastore` connection, HiveMetastoreConnections; Kerberos: ticket of the
     kinit init container); a `parquet:`/`orc:` side the run's bucket via s3a:// (HadoopS3Access: endpoint and
     credentials provider from the environment, keys via the run's Secret). The plan is a JSON argument (an
     inert word, `shq`), revalidated by the script. -->
<#assign jr = jvmRuntime>
<#assign cmp = compare>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23): the run's kerberized Hadoop client (core-site.xml, namenode principal). -->
<#include "kerberos.hadoop.sh.ftl">
mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse /tmp/graal-compare
cat > /tmp/graal-compare/compare.py <<'GRAAL_COMPARE'
<#include "compare.py.ftl">
GRAAL_COMPARE
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup/>
echo "Running (double-run comparison, local[${jr.cores?c}], driver ${jr.driverMemoryMb?c}m)..."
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
