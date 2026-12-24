<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Wait for the run's STANDALONE Flink cluster (RunFlinkCluster): the JobManager's REST, then the expected number
     of TaskManagers. Created AFTER the Job: when the pod starts, it may not exist yet.
     Bounded timeout; beyond it, the run fails and says so (no infinite wait). -->
FLINK_REST=${shq("http://" + flinkCluster.restAddress)}
echo "Flink cluster of the run: $FLINK_REST, ${flinkCluster.taskManagers?c} TaskManager(s) expected"
<#-- Bash builtins only to read the response (read through $(<…), [[ ]] regular expression). -->
flink_ready() {
  curl -sf "$FLINK_REST/overview" -o /tmp/graal-tmp/flink-overview.json || return 1
  local overview
  overview=$(< /tmp/graal-tmp/flink-overview.json)
  [[ $overview =~ \"taskmanagers\":([0-9]+) ]] && [ "${r"${BASH_REMATCH[1]}"}" -ge ${flinkCluster.taskManagers?c} ]
}
DEADLINE=$((SECONDS + 600))
until flink_ready; do
  if [ $SECONDS -ge $DEADLINE ]; then
    echo "Flink cluster unreachable or incomplete after 600 s" >&2
    exit 4
  fi
  sleep 3
done
echo "Flink cluster ready: $(< /tmp/graal-tmp/flink-overview.json)"
