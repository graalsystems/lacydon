<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- kafka-mirror (ADR 0105, lot H10): MirrorMaker 2 in DEDICATED mode in the platform's `kafka` image, from one Kafka
     flow to another, for duration_seconds (`timeout`: when it elapses, the run ends in success). The
     configuration comes from graal-api as already validated lines, each an inert word (`shq`). The SASL passwords
     are JOB secrets, exposed by the prelude (unseal.properties): the JAAS configuration is written HERE from
     the environment, in /tmp (read-only rootfs), never in a ConfigMap; a password containing a
     quote, a backslash or a line break is rejected (it would break the JAAS configuration). -->
<#assign jr = jvmRuntime>
<#assign km = kafkaMirror>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
umask 077
mkdir -p /tmp/graal-mirror /tmp/kafka/logs
cp -r /opt/kafka/config.dist /tmp/kafka/config 2>/dev/null || true
export LOG_DIR=/tmp/kafka/logs
export KAFKA_HEAP_OPTS="-Xmx${jr.heapMb?c}m"
printf '%s\n' \
<#list km.lines as line>
  ${shq(line)} \
</#list>
  > /tmp/graal-mirror/mm2.properties
graal_jaas() {
  local alias="$1" mechanism="$2" user="$3" env="$4" module password
  password="${r"${!env-}"}"
  if [ -z "$password" ]; then
    echo "kafka-mirror: the job secret $env (SASL password of cluster $alias) is missing" >&2
    exit 2
  fi
  case "$password" in *\"*|*\\*|*$'\n'*)
    echo "kafka-mirror: the SASL password of cluster $alias contains a quote, a backslash or a line break" >&2
    exit 2 ;;
  esac
  module=org.apache.kafka.common.security.scram.ScramLoginModule
  [ "$mechanism" = PLAIN ] && module=org.apache.kafka.common.security.plain.PlainLoginModule
  printf '%s.sasl.jaas.config=%s required username="%s" password="%s";\n' "$alias" "$module" "$user" "$password" \
    >> /tmp/graal-mirror/mm2.properties
}
<#list km.sasl as s>
graal_jaas ${shq(s.alias)} ${shq(s.mechanism)} ${shq(s.username)} ${shq(s.passwordEnv)}
</#list>
echo "Running (MirrorMaker 2, ${km.durationSeconds?c} s, heap ${jr.heapMb?c}m)..."
timeout ${km.durationSeconds?c} /opt/kafka/bin/connect-mirror-maker.sh /tmp/graal-mirror/mm2.properties
EXIT_CODE=$?
# 124: coreutils `timeout`; 143: the busybox one (Alpine image), which returns the status of the killed program.
if [ "$EXIT_CODE" -eq 124 ] || [ "$EXIT_CODE" -eq 143 ]; then
  echo "kafka-mirror: replication window elapsed (${km.durationSeconds?c} s)"
  EXIT_CODE=0
fi
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
