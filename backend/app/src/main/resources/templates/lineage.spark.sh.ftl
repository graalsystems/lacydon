<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- OpenLineage lineage of a Spark run (local and distributed spark, hive, apachesqoop, compare, iceberg-migration;
     ADR 0105 lot H9, ADR 0072). The image's `openlineage-spark` listener writes its events to a FILE
     (/tmp, emptyDir: `file` transport), never to the network; at the end, the script reprints the
     COMPLETE/FAIL events that carry input or output datasets, prefixed with `GRAAL_OPENLINEAGE `, which the
     platform reads back from the log (RunArtifacts: 20 at most, 1 MiB each). No route, no token, no egress.
     Image without the jar (not yet rebuilt): no listener set, nothing else changes — a
     spark.extraListeners pointing to a missing class would make the SparkContext fail.
     The user's listeners (spark.extraListeners of their conf) are MERGED into a single --conf: otherwise theirs
     would override the one of the properties file (spark-submit rule). This template only uses bash
     builtins (ShellInjectionTemplatesTest runs the scripts without PATH). Requires catalog.spark.sh.ftl
     (GRAAL_SPARK_PROPERTIES). Two macros: `lineageSetup` before submission (sets the LINEAGE array),
     `lineageReprint` after. -->
<#macro lineageSetup listeners="">
GRAAL_LINEAGE_EVENTS=/tmp/graal-lineage/events.jsonl
LINEAGE=()
<#if lowcodeImage??>
<#-- Low-code (pyspark translated to spark by preLowCode, which sets lowcodeImage): the engine already emits ITS
     event; a second naming of the same datasets would create duplicate nodes. Only the user's listeners. -->
<#if listeners?has_content>
LINEAGE=(--conf ${shq("spark.extraListeners=" + listeners)})
</#if>
<#else>
if compgen -G '/opt/spark/jars/openlineage-spark_*.jar' > /dev/null; then
  mkdir -p /tmp/graal-lineage
  : > "$GRAAL_LINEAGE_EVENTS"
  printf '%s\n' spark.openlineage.transport.type=file \
    "spark.openlineage.transport.location=$GRAAL_LINEAGE_EVENTS" \
    ${shq("spark.openlineage.namespace=" + "graal://" + tenant.id)} \
    spark.openlineage.facets.spark.logicalPlan.disabled=true \
    spark.openlineage.facets.debug.disabled=true \
    spark.openlineage.facets.spark_unknown.disabled=true \
    >> "$GRAAL_SPARK_PROPERTIES"
<#if listeners?has_content>
  LINEAGE=(--conf ${shq("spark.extraListeners=" + listeners + ",io.openlineage.spark.agent.OpenLineageSparkListener")})
<#else>
  LINEAGE=(--conf spark.extraListeners=io.openlineage.spark.agent.OpenLineageSparkListener)
</#if>
  echo "OpenLineage lineage: events written to $GRAAL_LINEAGE_EVENTS, reprinted at the end of the run"
<#if listeners?has_content>
else
  LINEAGE=(--conf ${shq("spark.extraListeners=" + listeners)})
</#if>
fi
</#if>
</#macro>
<#macro lineageReprint>
<#if !(lowcodeImage??)>
if [ -s "$GRAAL_LINEAGE_EVENTS" ]; then
  (
    LC_ALL=C
    printed=0
    while IFS= read -r event || [ -n "$event" ]; do
      [ "$printed" -ge 20 ] && break
      [ "${r"${#event}"}" -gt 1048000 ] && continue
      case "$event" in
        '{'*'"eventType":"COMPLETE"'*|'{'*'"eventType":"FAIL"'*) ;;
        *) continue ;;
      esac
      case "$event" in
        *'"inputs":[{'*|*'"outputs":[{'*) printf 'GRAAL_OPENLINEAGE %s\n' "$event"; printed=$((printed + 1)) ;;
      esac
    done < "$GRAAL_LINEAGE_EVENTS"
    echo "OpenLineage lineage: $printed event(s) reprinted"
  )
fi
</#if>
</#macro>
