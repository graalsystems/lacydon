<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Hadoop en LOCAL (lot L04) : la configuration de l'image (/opt/hadoop/etc/hadoop, aucun YARN), le
     MapReduce local (mapreduce.framework.name=local par défaut), tout ce qui s'écrit sous /tmp.
     fs.defaultFS reste file:/// (chemins relatifs et répertoires de travail locaux) : S3 se nomme en s3a://.
     S3A (2026-10-19) : si le job ou son run nomme un s3a://<bucket> que son identité peut lire et écrire
     (HadoopS3Access, règles du low-code), la configuration de l'image est copiée sous /tmp (racine en lecture
     seule) et son core-site.xml reçoit endpoint, région, style de chemin et le fournisseur d'identifiants de
     l'ENVIRONNEMENT : les clés viennent du Secret du run par secretKeyRef (AWS_*, job.yaml.ftl, ADR 0025),
     jamais de ce fichier ni de la ConfigMap. Chaque nom et valeur est un mot inerte (`shq`), validé en Java. -->
export HADOOP_CONF_DIR=/opt/hadoop/etc/hadoop
export HADOOP_LOG_DIR=/tmp/hadoop-log
export HADOOP_HEAPSIZE_MAX=${jvmRuntime.heapMb?c}m
export HADOOP_OPTS="-Djava.io.tmpdir=/tmp/graal-tmp -XX:ActiveProcessorCount=${jvmRuntime.cpus?c}"
mkdir -p /tmp/hadoop-log
<#-- hadoopConf (ADR 0105, H3) : propriétés du client HDFS calculées en Java depuis une connexion VALIDÉE
     (authentification Kerberos, principal du namenode), ajoutées au même core-site.xml. -->
<#if hadoopS3?? || (hadoopConf!{})?has_content>
mkdir -p /tmp/graal-hadoop-conf
cp -R /opt/hadoop/etc/hadoop/. /tmp/graal-hadoop-conf/
{
  printf '%s\n' '<?xml version="1.0"?>' '<!-- Rendu par graal : S3A du run, sans identifiant (Secret du run, environnement). -->' '<configuration>'
<#list (hadoopS3!{}) as name, value>
  printf '  <property><name>%s</name><value>%s</value></property>\n' ${shq(name)} ${shq(value)}
</#list>
<#list (hadoopConf!{}) as name, value>
  printf '  <property><name>%s</name><value>%s</value></property>\n' ${shq(name)} ${shq(value)}
</#list>
  printf '%s\n' '</configuration>'
} > /tmp/graal-hadoop-conf/core-site.xml
export HADOOP_CONF_DIR=/tmp/graal-hadoop-conf
</#if>
<#if hadoopS3??>
if [ -n "${r"${AWS_ACCESS_KEY_ID:-}"}" ] && [ -n "${r"${AWS_SECRET_ACCESS_KEY:-}"}" ]; then
  echo "S3A : identifiants du bucket du run présents (Secret du run), endpoint "${shq(hadoopS3['fs.s3a.endpoint']!'AWS')}
else
  echo "S3A : identifiants du bucket ABSENTS de l'environnement — les chemins s3a:// seront refusés" >&2
fi
</#if>
<#-- ADR 0114, K1 (2026-11-23) : avec un ticket, la configuration ci-dessus (image, S3A, hadoopConf) est complétée par
     hadoop.security.authentication=kerberos et le principal du namenode, sans rien remplacer (kerberos.hadoop.sh.ftl).
     `hadoop jar` met HADOOP_CONF_DIR sur son classpath. -->
<#include "kerberos.hadoop.sh.ftl">
