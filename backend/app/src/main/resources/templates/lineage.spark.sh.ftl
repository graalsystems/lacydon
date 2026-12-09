<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Lignage OpenLineage d'un run Spark (spark local et distribué, hive, apachesqoop, compare, iceberg-migration ;
     ADR 0105 lot H9, ADR 0072). L'écouteur `openlineage-spark` de l'image écrit ses événements dans un FICHIER
     (/tmp, emptyDir : transport `file`), jamais vers le réseau ; à la fin, le script en réimprime les
     événements COMPLETE/FAIL qui portent des jeux d'entrée ou de sortie, préfixés `GRAAL_OPENLINEAGE `, que la
     plateforme relit dans le journal (RunArtifacts : 20 au plus, 1 Mio chacun). Ni route, ni jeton, ni egress.
     Image sans le jar (pas encore reconstruite) : aucun écouteur posé, rien d'autre ne change — un
     spark.extraListeners vers une classe absente ferait échouer le SparkContext.
     Les écouteurs de l'utilisateur (spark.extraListeners de sa conf) sont FUSIONNÉS en un seul --conf : le sien
     écraserait sinon celui du fichier de propriétés (règle de spark-submit). Ce gabarit n'emploie que des
     builtins de bash (ShellInjectionTemplatesTest exécute les scripts sans PATH). Exige catalog.spark.sh.ftl
     (GRAAL_SPARK_PROPERTIES). Deux macros : `lineageSetup` avant la soumission (pose le tableau LINEAGE),
     `lineageReprint` après. -->
<#macro lineageSetup listeners="">
GRAAL_LINEAGE_EVENTS=/tmp/graal-lineage/events.jsonl
LINEAGE=()
<#if lowcodeImage??>
<#-- Low-code (pyspark traduit en spark par preLowCode, qui pose lowcodeImage) : le moteur émet déjà SON événement ;
     un second nommage des mêmes jeux créerait des nœuds en double. Seuls les écouteurs de l'utilisateur. -->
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
  echo "Lignage OpenLineage : événements écrits dans $GRAAL_LINEAGE_EVENTS, réimprimés en fin de run"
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
    echo "Lignage OpenLineage : $printed événement(s) réimprimé(s)"
  )
fi
</#if>
</#macro>
