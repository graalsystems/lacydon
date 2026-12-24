<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- LOCAL Hadoop (lot L04): the image's configuration (/opt/hadoop/etc/hadoop, no YARN), local
     MapReduce (mapreduce.framework.name=local by default), everything that is written under /tmp.
     fs.defaultFS stays file:/// (relative paths and local working directories): S3 is named with s3a://.
     S3A (2026-10-19): if the job or its run names an s3a://<bucket> that its identity can read and write
     (HadoopS3Access, low-code rules), the image's configuration is copied under /tmp (read-only
     root) and its core-site.xml receives endpoint, region, path style and the credentials provider from
     the ENVIRONMENT: the keys come from the run's Secret by secretKeyRef (AWS_*, job.yaml.ftl, ADR 0025),
     never from this file or the ConfigMap. Each name and value is an inert word (`shq`), validated in Java. -->
export HADOOP_CONF_DIR=/opt/hadoop/etc/hadoop
export HADOOP_LOG_DIR=/tmp/hadoop-log
export HADOOP_HEAPSIZE_MAX=${jvmRuntime.heapMb?c}m
export HADOOP_OPTS="-Djava.io.tmpdir=/tmp/graal-tmp -XX:ActiveProcessorCount=${jvmRuntime.cpus?c}"
mkdir -p /tmp/hadoop-log
<#-- hadoopConf (ADR 0105, H3): HDFS client properties computed in Java from a VALIDATED connection
     (Kerberos authentication, namenode principal), added to the same core-site.xml. -->
<#if hadoopS3?? || (hadoopConf!{})?has_content>
mkdir -p /tmp/graal-hadoop-conf
cp -R /opt/hadoop/etc/hadoop/. /tmp/graal-hadoop-conf/
{
  printf '%s\n' '<?xml version="1.0"?>' '<!-- Rendered by graal: S3A settings of the run, without credentials (Secret of the run, environment). -->' '<configuration>'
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
  echo "S3A: credentials of the run's bucket present (run's Secret), endpoint "${shq(hadoopS3['fs.s3a.endpoint']!'AWS')}
else
  echo "S3A: bucket credentials ABSENT from the environment — s3a:// paths will be refused" >&2
fi
</#if>
<#-- ADR 0114, K1 (2026-11-23): with a ticket, the configuration above (image, S3A, hadoopConf) is completed with
     hadoop.security.authentication=kerberos and the namenode principal, without replacing anything
     (kerberos.hadoop.sh.ftl). `hadoop jar` puts HADOOP_CONF_DIR on its classpath. -->
<#include "kerberos.hadoop.sh.ftl">
