<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0114, lot K1, second part (2026-11-23): the HDFS delegation tokens of a distributed Spark WORKER.
     A standalone Spark executor runs under a REMOTE user (SparkHadoopUtil#createSparkUser:
     createRemoteUser, SIMPLE auth) that only receives the Credentials of the login user, never its ticket;
     and this mode has no token manager on the driver side (StandaloneSchedulerBackend#createTokenManager: none).
     Without a token, the executor fails against a kerberized HDFS ("Client cannot authenticate via:[TOKEN, KERBEROS]").
     The worker therefore obtains ITSELF, from its own ticket (kinit + krb5-renew of THIS pod), one token per listed
     namenode (empty renewer: nobody extends it, it expires after the namenode's renew-interval, 24 h by default),
     writes them 0600 into an IN-MEMORY volume of this pod, and HADOOP_TOKEN_FILE_LOCATION has them loaded by the UGI of
     each executor (copied into the remote user). Nothing goes through the driver or the master. Namenodes:
     KerberosConnections#namenodes (checked hdfs://host:port), one inert word each (`shq`). The JVM is that of
     PySpark (py4j of the spark image), 256m, stopped as soon as the tokens are written. -->
<#-- Lot K3b: tokens supplied by the customer (HADOOP_TOKEN_FILE_LOCATION of the pod, inherited by executors): the worker obtains none. -->
<#if kerberos?? && !((kerberos.delegationTokens)!false) && (kerberos.namenodes![])?has_content>
graal_tokens=/var/run/graal-hadoop-tokens/hdfs.tokens
graal_tokens_b64=""
<#-- When the worker stops (end of the run: RunEventWatcher deletes the members, SIGTERM; terminationGracePeriodSeconds 60)
     the tokens are CANCELED at the namenode, under this pod's ticket (the kubelet stops the sidecars AFTER the
     main container), within at most 20 s. BEST EFFORT (security review of 2026-11-23, no. 3): the user's code runs
     in this container under the same UID; it can copy the tokens (as it can read the ticket cache) and a copy
     lives until cancellation, otherwise until the namenode's renew-interval (24 h by default). Cancellation uses a copy
     held by THIS shell (non-exported variable): emptying or erasing the file does not prevent it. -->
graal_cancel_hadoop_tokens() {
  [ -n "$graal_tokens_b64" ] || return 0
  (umask 077; printf '%s' "$graal_tokens_b64" | base64 -d > "$graal_tokens.cancel") 2>/dev/null || return 0
  PYSPARK_SUBMIT_ARGS="--driver-memory 256m pyspark-shell" timeout 20 python3 -I - "$graal_tokens.cancel" <<'GRAAL_HADOOP_TOKENS_CANCEL' || echo "Kerberos: HDFS delegation tokens not canceled (they will expire on their own)" >&2
import glob, sys
sys.path[:0] = sorted(glob.glob("/opt/spark/python/lib/*.zip"))
from pyspark.java_gateway import launch_gateway
gateway = launch_gateway()
try:
    hadoop = gateway.jvm.org.apache.hadoop
    conf = hadoop.conf.Configuration()
    credentials = hadoop.security.Credentials.readTokenStorageFile(hadoop.fs.Path("file://" + sys.argv[1]), conf)
    annules = 0
    for token in credentials.getAllTokens().toArray():
        token.cancel(conf)
        annules += 1
    print("Kerberos: %d HDFS delegation token(s) canceled when the worker stopped" % annules, flush=True)
finally:
    gateway.shutdown()
GRAAL_HADOOP_TOKENS_CANCEL
  rm -f "$graal_tokens" "$graal_tokens.cancel"
  graal_tokens_b64=""
}
<#-- A SIGTERM after the tokens are obtained and before the worker starts (whose loop sets its own trap) cancels
     the tokens. WHILE they are being obtained, bash only runs the trap at the end of the subshell: tokens
     obtained but not yet written are not canceled — no user code has run in this pod, they disappear with
     its in-memory volume (security counter-review of 2026-11-23, no. 6). -->
trap 'graal_cancel_hadoop_tokens; exit 143' TERM INT
<#-- Bounded (review no. 4): a namenode that does not answer does not hold the worker until the run deadline. -->
if ! (umask 077; PYSPARK_SUBMIT_ARGS="--driver-memory 256m pyspark-shell" timeout 120 python3 -I - "$graal_tokens"<#list kerberos.namenodes as nn> ${shq(nn)}</#list> <<'GRAAL_HADOOP_TOKENS'
import glob, sys
sys.path[:0] = sorted(glob.glob("/opt/spark/python/lib/*.zip"))
from pyspark.java_gateway import launch_gateway
out, namenodes = sys.argv[1], sys.argv[2:]
gateway = launch_gateway()
try:
    jvm = gateway.jvm
    hadoop = jvm.org.apache.hadoop
    conf = hadoop.conf.Configuration()
    ugi = hadoop.security.UserGroupInformation.getCurrentUser()
    credentials = hadoop.security.Credentials()
    for namenode in namenodes:
        fs = hadoop.fs.FileSystem.newInstance(jvm.java.net.URI.create(namenode), conf)
        try:
            fs.addDelegationTokens(None, credentials)
        finally:
            fs.close()
    if credentials.numberOfTokens() < 1:
        raise SystemExit("Kerberos: no HDFS delegation token returned (%s, %s)" % (ugi.getUserName(), ugi.getAuthenticationMethod().toString()))
    # A Java stream under the shell's umask 077: 0600 and no .crc. writeTokenStorageFile went through Hadoop's local
    # file system, which sets ITS permission (0644, measured on the test bench on 2026-11-23).
    flux = jvm.java.io.DataOutputStream(jvm.java.io.FileOutputStream(out))
    try:
        credentials.writeTokenStorageToStream(flux)
    finally:
        flux.close()
    print("Kerberos: %d HDFS delegation token(s) obtained by %s (%s) for the executors of this worker: %s"
          % (credentials.numberOfTokens(), ugi.getUserName(), ugi.getAuthenticationMethod().toString(), ", ".join(namenodes)),
          flush=True)
finally:
    gateway.shutdown()
GRAAL_HADOOP_TOKENS
); then
  graal_tokens_b64="$(base64 -w0 < "$graal_tokens" 2>/dev/null || true)"
  graal_cancel_hadoop_tokens
  echo "Kerberos: HDFS delegation tokens not obtained by this worker (ticket, namenode, network, 120 s): its executors would not read HDFS" >&2
  exit 5
fi
chmod 600 "$graal_tokens"
graal_tokens_b64="$(base64 -w0 < "$graal_tokens")"
export HADOOP_TOKEN_FILE_LOCATION="$graal_tokens"
</#if>
