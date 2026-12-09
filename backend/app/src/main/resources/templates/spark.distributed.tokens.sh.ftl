<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0114, lot K1, seconde partie (2026-11-23) : les jetons de délégation HDFS d'un WORKER de Spark réparti.
     Un executor de Spark standalone tourne sous un utilisateur DISTANT (SparkHadoopUtil#createSparkUser :
     createRemoteUser, auth SIMPLE) qui ne reçoit que les Credentials de l'utilisateur de connexion, jamais son ticket ;
     et ce mode n'a pas de gestionnaire de jetons côté driver (StandaloneSchedulerBackend#createTokenManager : aucun).
     Sans jeton, l'executor échoue face à un HDFS kerbérisé (« Client cannot authenticate via:[TOKEN, KERBEROS] »).
     Le worker obtient donc LUI-MÊME, de son propre ticket (kinit + krb5-renew de CE pod), un jeton par namenode cité
     (renouveleur vide : personne ne le prolonge, il expire au bout du renew-interval du namenode, 24 h par défaut),
     les écrit 0600 dans un volume EN MÉMOIRE de ce pod, et HADOOP_TOKEN_FILE_LOCATION les fait charger par l'UGI de
     chaque executor (recopiés dans l'utilisateur distant). Rien ne passe par le driver ni par le master. Namenodes :
     KerberosConnections#namenodes (hdfs://hôte:port contrôlés), un mot inerte chacun (`shq`). Le JVM est celui de
     PySpark (py4j de l'image spark), 256m, arrêté dès les jetons écrits. -->
<#-- Lot K3b : des jetons fournis par le client (HADOOP_TOKEN_FILE_LOCATION du pod, que les executors héritent) : le worker n'en obtient pas. -->
<#if kerberos?? && !((kerberos.delegationTokens)!false) && (kerberos.namenodes![])?has_content>
graal_tokens=/var/run/graal-hadoop-tokens/hdfs.tokens
graal_tokens_b64=""
<#-- À l'arrêt du worker (fin du run : RunEventWatcher supprime les membres, SIGTERM ; terminationGracePeriodSeconds 60)
     les jetons sont ANNULÉS auprès du namenode, sous le ticket de ce pod (le kubelet arrête les sidecars APRÈS le
     conteneur principal), au plus 20 s. AU MIEUX (revue sécurité du 2026-11-23, n° 3) : le code de l'utilisateur tourne
     dans ce conteneur sous le même UID ; il peut copier les jetons (comme il peut lire le cache du ticket) et une copie
     vit jusqu'à l'annulation, sinon jusqu'au renew-interval du namenode (24 h par défaut). L'annulation part d'une copie
     tenue par CE shell (variable non exportée) : vider ou effacer le fichier ne l'empêche pas. -->
graal_cancel_hadoop_tokens() {
  [ -n "$graal_tokens_b64" ] || return 0
  (umask 077; printf '%s' "$graal_tokens_b64" | base64 -d > "$graal_tokens.annuler") 2>/dev/null || return 0
  PYSPARK_SUBMIT_ARGS="--driver-memory 256m pyspark-shell" timeout 20 python3 -I - "$graal_tokens.annuler" <<'GRAAL_HADOOP_TOKENS_CANCEL' || echo "Kerberos : jetons de délégation HDFS non annulés (ils expireront d'eux-mêmes)" >&2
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
    print("Kerberos : %d jeton(s) de délégation HDFS annulé(s) à l'arrêt du worker" % annules, flush=True)
finally:
    gateway.shutdown()
GRAAL_HADOOP_TOKENS_CANCEL
  rm -f "$graal_tokens" "$graal_tokens.annuler"
  graal_tokens_b64=""
}
<#-- Un SIGTERM après l'obtention et avant le démarrage du worker (dont la boucle pose son propre piège) annule les jetons.
     PENDANT l'obtention, bash n'exécute le piège qu'à la fin du sous-shell : des jetons obtenus mais pas encore écrits ne
     sont pas annulés — aucun code d'utilisateur n'a tourné dans ce pod, ils disparaissent avec son volume en mémoire
     (contre-revue sécurité du 2026-11-23, n° 6). -->
trap 'graal_cancel_hadoop_tokens; exit 143' TERM INT
<#-- Borné (revue n° 4) : un namenode qui ne répond pas ne retient pas le worker jusqu'à l'échéance du run. -->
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
        raise SystemExit("Kerberos : aucun jeton de délégation HDFS rendu (%s, %s)" % (ugi.getUserName(), ugi.getAuthenticationMethod().toString()))
    # Un flux Java sous l'umask 077 du shell : 0600 et pas de .crc. writeTokenStorageFile passait par le système de
    # fichiers local de Hadoop, qui pose SA permission (0644, mesuré au banc le 2026-11-23).
    flux = jvm.java.io.DataOutputStream(jvm.java.io.FileOutputStream(out))
    try:
        credentials.writeTokenStorageToStream(flux)
    finally:
        flux.close()
    print("Kerberos : %d jeton(s) de délégation HDFS obtenus par %s (%s) pour les executors de ce worker : %s"
          % (credentials.numberOfTokens(), ugi.getUserName(), ugi.getAuthenticationMethod().toString(), ", ".join(namenodes)),
          flush=True)
finally:
    gateway.shutdown()
GRAAL_HADOOP_TOKENS
); then
  graal_tokens_b64="$(base64 -w0 < "$graal_tokens" 2>/dev/null || true)"
  graal_cancel_hadoop_tokens
  echo "Kerberos : jetons de délégation HDFS non obtenus par ce worker (ticket, namenode, réseau, 120 s) : ses executors ne liraient pas HDFS" >&2
  exit 5
fi
chmod 600 "$graal_tokens"
graal_tokens_b64="$(base64 -w0 < "$graal_tokens")"
export HADOOP_TOKEN_FILE_LOCATION="$graal_tokens"
</#if>
