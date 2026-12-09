<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Attendre le cluster Flink STANDALONE du run (RunFlinkCluster) : le REST du JobManager, puis le nombre
     de TaskManagers attendu. Créé APRÈS le Job : au démarrage du pod, il peut ne pas encore exister.
     Délai borné ; au-delà, le run échoue en le disant (pas d'attente infinie). -->
FLINK_REST=${shq("http://" + flinkCluster.restAddress)}
echo "Cluster Flink du run : $FLINK_REST, ${flinkCluster.taskManagers?c} TaskManager(s) attendu(s)"
<#-- Builtins de bash seulement pour lire la réponse (lecture par $(<…), expression régulière de [[ ]]). -->
flink_ready() {
  curl -sf "$FLINK_REST/overview" -o /tmp/graal-tmp/flink-overview.json || return 1
  local overview
  overview=$(< /tmp/graal-tmp/flink-overview.json)
  [[ $overview =~ \"taskmanagers\":([0-9]+) ]] && [ "${r"${BASH_REMATCH[1]}"}" -ge ${flinkCluster.taskManagers?c} ]
}
DEADLINE=$((SECONDS + 600))
until flink_ready; do
  if [ $SECONDS -ge $DEADLINE ]; then
    echo "Cluster Flink injoignable ou incomplet après 600 s" >&2
    exit 4
  fi
  sleep 3
done
echo "Cluster Flink prêt : $(< /tmp/graal-tmp/flink-overview.json)"
