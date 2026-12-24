<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- K0 test bench (ADR 0114, 2026-11-08): a JVM Hadoop client (Spark, the hdfs command) reads the authentication
     method from the core-site.xml of HADOOP_CONF_DIR when the UGI starts, BEFORE the job's `spark.hadoop.*`
     conf; without it, it stays in simple authentication against a kerberized HDFS ("Client cannot
     authenticate via:[TOKEN, KERBEROS]", 3 times out of 3). When the run carries a ticket, the image
     configuration is copied into a temporary directory and `hadoop.security.authentication=kerberos` is set
     there: a core-site.xml from the image is completed, never replaced. No job value here.
     Lot K1, second part (2026-11-23): the same directory serves ALL engines (local and distributed Spark —
     driver, workers and their executors —, hive, sqoop, flink — client, JobManager, TaskManagers —, jvm,
     beam Java, hadoop jar, compare, iceberg-migration); it also carries `dfs.namenode.kerberos.principal`
     (the SINGLE principal of the listed kerberized hdfs connections, KerberosConnections), unless the image
     configuration already sets it (core-site.xml or hdfs-site.xml): without it, "Failed to specify server's
     Kerberos principal name". GRAAL_HADOOP_CONF_DIR points to this directory (the classpath of a jvm run). -->
<#if kerberos??>
graal_hadoop_conf="${r"${TMPDIR:-/tmp}"}/graal-krb5-hadoop-conf"
mkdir -p "$graal_hadoop_conf"
if [ -n "${r"${HADOOP_CONF_DIR:-}"}" ] && [ -d "$HADOOP_CONF_DIR" ] && [ "$HADOOP_CONF_DIR" != "$graal_hadoop_conf" ]; then
  cp -R "$HADOOP_CONF_DIR"/. "$graal_hadoop_conf"/ 2>/dev/null || true
fi
<#-- An empty <configuration/> is reopened: without a closing tag, the additions below would have replaced nothing. -->
if [ -f "$graal_hadoop_conf/core-site.xml" ]; then
  sed -i 's#<configuration[[:space:]]*/>#<configuration>\n</configuration>#' "$graal_hadoop_conf/core-site.xml"
fi
if [ ! -f "$graal_hadoop_conf/core-site.xml" ]; then
  printf '%s\n' '<?xml version="1.0"?>' '<configuration>' \
    '  <property><name>hadoop.security.authentication</name><value>kerberos</value></property>' \
    '</configuration>' > "$graal_hadoop_conf/core-site.xml"
elif ! grep -q 'hadoop.security.authentication' "$graal_hadoop_conf/core-site.xml"; then
  sed -i 's#</configuration>#  <property><name>hadoop.security.authentication</name><value>kerberos</value></property>\n</configuration>#' \
    "$graal_hadoop_conf/core-site.xml"
else
  echo "Kerberos: the Hadoop configuration (image or run) already sets hadoop.security.authentication, kept as is" >&2
fi
<#if !((kerberos.delegationTokens)!false)>
<#-- Night test bench of 2026-11-28 (ADR 0114, clarification of 2026-12-04): the UGI logged in from the cache (KRB5CCNAME)
     starts its "TGT Renewer" (UserGroupInformation.TicketCacheRenewalRunnable, Hadoop 3.4.2 of Spark, 3.4.3 of Flink
     and of the hadoop image), which runs `<hadoop.kerberos.kinit.command> -R` at 80% of the ticket life; the cache is
     READ-ONLY in the run container (_kerberos.ftl): "kinit: Internal credentials cache error … when initializing
     cache", one WARN "Exception encountered while running the renewal command" per attempt (9 in a 10 h run).
     No effect — the krb5-renew sidecar renews on its own, at the remaining third, so always BEFORE Hadoop's 80% —,
     but misleading. No property of these versions turns that thread off for a cache (hadoop.kerberos.keytab.login.
     autorenewal.enabled only concerns the keytab): the command becomes /bin/true (present in all images), which
     succeeds without writing anything; the thread then does what it does after a successful `kinit -R`,
     reloginFromTicketCache() — it REREADS the cache that the sidecar has just renewed. Kept as is if the image (or the
     run) sets it. -->
if grep -qs 'hadoop.kerberos.kinit.command<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos: the Hadoop configuration (image or run) already sets hadoop.kerberos.kinit.command, kept as is" >&2
else
  sed -i 's#</configuration>#  <property><name>hadoop.kerberos.kinit.command</name><value>/bin/true</value></property>\n</configuration>#' \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
<#if kerberos.namenodePrincipal??>
if grep -qs 'dfs.namenode.kerberos.principal<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos: the Hadoop configuration (image or run) already sets dfs.namenode.kerberos.principal, kept as is" >&2
else
  graal_nn_principal=${shq(kerberos.namenodePrincipal)}
  sed -i "s#</configuration>#  <property><name>dfs.namenode.kerberos.principal</name><value>$graal_nn_principal</value></property>\n</configuration>#" \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
<#if (kerberos.namenodes![])?has_content>
<#-- Test bench of 2026-11-23 (compare on a kerberized HDFS: "Connection reset" on the first block): a kerberized datanode
     on a non-privileged port requires SASL for block transfer, which the client only engages if
     dfs.data.transfer.protection is set; without it, neither block read nor write. The client accepts all three levels,
     the strongest FIRST: in SASL, the client chooses, in its own order, among those the server accepts — a server that
     accepts "privacy" gets it, a server in "authentication" only is still served (security counter-review of
     2026-11-23, no. 3); a datanode on a privileged port does not engage SASL. Kept as is if the image (or the run)
     sets it. -->
for graal_qop in dfs.data.transfer.protection hadoop.rpc.protection; do
  if ! grep -qs "$graal_qop<" "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
    sed -i "s#</configuration>#  <property><name>$graal_qop</name><value>privacy,integrity,authentication</value></property>\n</configuration>#" \
      "$graal_hadoop_conf/core-site.xml"
  fi
done
<#if (jobType!"") == "beam">
<#-- K0 test bench of 2026-11-27 (Beam under delegation tokens): the HDFS file system of Beam 2.76
     (HadoopFileSystemRegistrar) ONLY registers the scheme of fs.defaultFS (and those of dfs.nameservices) from the
     configuration of HadoopFileSystemOptions — read from HADOOP_CONF_DIR; without fs.defaultFS, no scheme: "No
     filesystem found for scheme hdfs" on any hdfs:// path (measured, DirectRunner and FlinkRunner). For Beam alone (an
     fs.defaultFS would change the DEFAULT file system of the other engines: Spark warehouse and logs), the
     first listed namenode, unless the image (or the run) already sets it. It bounds nothing: an hdfs://other-nn/… path
     goes through the same scheme. -->
if grep -qs -e 'fs.defaultFS<' -e 'fs.default.name<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos: the Hadoop configuration (image or run) already sets fs.defaultFS, kept as is" >&2
else
  graal_default_fs=${shq(kerberos.namenodes[0])}
  sed -i "s#</configuration>#  <property><name>fs.defaultFS</name><value>$graal_default_fs</value></property>\n</configuration>#" \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
</#if>
export HADOOP_CONF_DIR="$graal_hadoop_conf" GRAAL_HADOOP_CONF_DIR="$graal_hadoop_conf"
echo "Kerberos: Hadoop client using kerberos authentication ($GRAAL_KRB5_PRINCIPAL)"
</#if>
