<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- kafka-mirror (ADR 0105, lot H10) : MirrorMaker 2 en mode DÉDIÉ dans l'image `kafka` de la plateforme, d'un flux
     Kafka vers un autre, pendant duration_seconds (`timeout` : à son terme, le run se termine en succès). La
     configuration vient de graal-api en lignes déjà validées, chacune un mot inerte (`shq`). Les mots de passe SASL
     sont des secrets DU JOB, exposés par le prélude (unseal.properties) : la configuration JAAS est écrite ICI depuis
     l'environnement, dans /tmp (rootfs en lecture seule), jamais dans une ConfigMap ; un mot de passe portant un
     guillemet, une barre oblique inverse ou un saut de ligne est refusé (il casserait la configuration JAAS). -->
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
    echo "kafka-mirror : le secret du job $env (mot de passe SASL du cluster $alias) est absent" >&2
    exit 2
  fi
  case "$password" in *\"*|*\\*|*$'\n'*)
    echo "kafka-mirror : le mot de passe SASL du cluster $alias contient un guillemet, une barre oblique inverse ou un saut de ligne" >&2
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
# 124 : `timeout` de coreutils ; 143 : celui de busybox (image Alpine), qui rend le statut du programme tué.
if [ "$EXIT_CODE" -eq 124 ] || [ "$EXIT_CODE" -eq 143 ]; then
  echo "kafka-mirror : fenêtre de réplication écoulée (${km.durationSeconds?c} s)"
  EXIT_CODE=0
fi
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
