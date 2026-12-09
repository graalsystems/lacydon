<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- pulsar (registre §0, lot L04 ; JvmRuntimeMode) : graal démarre un Pulsar STANDALONE dans le pod du
     run (broker, BookKeeper, métadonnées : un processus, données sous /tmp — rien ne survit au run),
     attend qu'il réponde, crée les sujets demandés, lance le programme de l'utilisateur
     (PULSAR_SERVICE_URL, PULSAR_ADMIN_URL, classes clientes de /pulsar/lib), puis arrête le broker. Le
     broker et le programme se partagent la mémoire du pod (brokerHeapMb + brokerDirectMb + clientHeapMb
     ≤ 80 %). Valeurs utilisateur : un mot inerte chacune (`shq`, SEC-5). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
export PULSAR_DATA_DIR=/tmp/pulsar/data PULSAR_LOG_DIR=/tmp/pulsar/logs PULSAR_PID_DIR=/tmp/pulsar/logs PULSAR_GC_LOG_DIR=/tmp/pulsar
export PULSAR_MEM="-Xms${jr.brokerHeapMb?c}m -Xmx${jr.brokerHeapMb?c}m -XX:MaxDirectMemorySize=${jr.brokerDirectMb?c}m"
export PULSAR_GC="-XX:+UseG1GC -XX:ActiveProcessorCount=${jr.cpus?c}"
mkdir -p "$PULSAR_DATA_DIR" "$PULSAR_LOG_DIR"
export PULSAR_SERVICE_URL=pulsar://127.0.0.1:6650 PULSAR_ADMIN_URL=http://127.0.0.1:8080
echo "Pulsar standalone du run (broker ${jr.brokerHeapMb?c}m + ${jr.brokerDirectMb?c}m direct)..."
/usr/local/bin/graal-pulsar-start --advertised-address 127.0.0.1 --no-functions-worker --no-stream-storage \
  > /tmp/pulsar/logs/standalone.log 2>&1 &
PULSAR_PID=$!
stop_pulsar() {
  kill "$PULSAR_PID" 2>/dev/null || true
  wait "$PULSAR_PID" 2>/dev/null || true
}
trap stop_pulsar EXIT
DEADLINE=$((SECONDS + 300))
until curl -sf "$PULSAR_ADMIN_URL/admin/v2/brokers/health" >/dev/null; do
  if ! kill -0 "$PULSAR_PID" 2>/dev/null || [ $SECONDS -ge $DEADLINE ]; then
    echo "Pulsar standalone n'a pas démarré" >&2
    tail -50 /tmp/pulsar/logs/standalone.log >&2
    exit 4
  fi
  sleep 2
done
echo "Pulsar prêt : $PULSAR_SERVICE_URL"
<#list jr.topics as topic>
/pulsar/bin/pulsar-admin --admin-url "$PULSAR_ADMIN_URL" topics create ${shq(topic)} || exit 5
echo "Sujet créé : "${shq(topic)}
</#list>
CP=${shq("/workspace/" + main_file.name)}
<#list (libraries![]) as library>
<#if library.name?? && library.name?ends_with(".jar")>
CP="$CP:"${shq("/workspace/" + library.name)}
</#if>
</#list>
CP="$CP:/pulsar/lib/*"
echo "Running (pulsar, heap ${jr.clientHeapMb?c}m)..."
java -Xmx${jr.clientHeapMb?c}m -XX:ActiveProcessorCount=${jr.cpus?c} -Djava.io.tmpdir=/tmp/graal-tmp \
  -Dpulsar.serviceUrl=pulsar://127.0.0.1:6650 -Dpulsar.adminUrl=http://127.0.0.1:8080 \
  <#list jr.properties as key, value>
  ${shq("-D" + key + "=" + value)} \
  </#list>
  <#if jr.mainClass?has_content>
  -cp "$CP" ${shq(jr.mainClass)} \
  <#else>
  -jar ${shq("/workspace/" + main_file.name)} \
  </#if>
  <#list (job.parameters![]) + (run.parameters![]) as parameter>
  ${shq(parameter)} \
  </#list>
  ;
EXIT_CODE=$?
stop_pulsar
trap - EXIT
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
