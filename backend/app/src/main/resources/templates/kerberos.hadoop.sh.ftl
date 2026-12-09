<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Banc K0 (ADR 0114, 2026-11-08) : un client Hadoop de la JVM (Spark, la commande hdfs) lit la méthode
     d'authentification dans le core-site.xml de HADOOP_CONF_DIR au démarrage de l'UGI, AVANT la conf `spark.hadoop.*`
     du job ; sans lui, il reste en authentification simple face à un HDFS kerbérisé (« Client cannot authenticate
     via:[TOKEN, KERBEROS] », 3 fois sur 3). Quand le run porte un ticket, on copie la configuration de l'image dans un
     dossier temporaire et on y pose `hadoop.security.authentication=kerberos` : un core-site.xml de l'image est
     complété, jamais remplacé. Aucune valeur du job ici.
     Lot K1, seconde partie (2026-11-23) : le même dossier sert à TOUS les moteurs (Spark local et réparti — driver,
     workers et leurs executors —, hive, sqoop, flink — client, JobManager, TaskManagers —, jvm, beam Java, hadoop jar,
     compare, iceberg-migration) ; il porte aussi `dfs.namenode.kerberos.principal` (le principal UNIQUE des connexions
     hdfs kerbérisées citées, KerberosConnections), sauf si la configuration de l'image le fixe déjà (core-site.xml ou
     hdfs-site.xml) : sans lui, « Failed to specify server's Kerberos principal name ». GRAAL_HADOOP_CONF_DIR désigne
     ce dossier (le classpath d'un run jvm). -->
<#if kerberos??>
graal_hadoop_conf="${r"${TMPDIR:-/tmp}"}/graal-krb5-hadoop-conf"
mkdir -p "$graal_hadoop_conf"
if [ -n "${r"${HADOOP_CONF_DIR:-}"}" ] && [ -d "$HADOOP_CONF_DIR" ] && [ "$HADOOP_CONF_DIR" != "$graal_hadoop_conf" ]; then
  cp -R "$HADOOP_CONF_DIR"/. "$graal_hadoop_conf"/ 2>/dev/null || true
fi
<#-- Un <configuration/> vide se rouvre : sans balise fermante, les ajouts ci-dessous n'auraient rien remplacé. -->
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
  echo "Kerberos : la configuration Hadoop (image ou run) fixe déjà hadoop.security.authentication, gardée telle quelle" >&2
fi
<#if !((kerberos.delegationTokens)!false)>
<#-- Banc de nuit du 2026-11-28 (ADR 0114, précision du 2026-12-04) : l'UGI connectée par le cache (KRB5CCNAME) lance
     son « TGT Renewer » (UserGroupInformation.TicketCacheRenewalRunnable, Hadoop 3.4.2 de Spark, 3.4.3 de Flink et de
     l'image hadoop) qui joue `<hadoop.kerberos.kinit.command> -R` à 80 % de la vie du ticket ; le cache est en LECTURE
     SEULE dans le conteneur du run (_kerberos.ftl) : « kinit: Internal credentials cache error … when initializing
     cache », un WARN « Exception encountered while running the renewal command » par essai (9 dans un run de 10 h).
     Sans effet — le sidecar krb5-renew renouvelle seul, au tiers restant, donc toujours AVANT les 80 % de Hadoop —,
     mais trompeur. Aucune propriété de ces versions ne coupe ce fil pour un cache (hadoop.kerberos.keytab.login.
     autorenewal.enabled ne vise que la keytab) : la commande devient /bin/true (présent dans toutes les images), qui
     réussit sans rien écrire ; le fil fait alors ce qu'il fait après un `kinit -R` réussi, reloginFromTicketCache() —
     il RELIT le cache que le sidecar vient de renouveler. Gardée telle quelle si l'image (ou le run) la fixe. -->
if grep -qs 'hadoop.kerberos.kinit.command<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos : la configuration Hadoop (image ou run) fixe déjà hadoop.kerberos.kinit.command, gardée telle quelle" >&2
else
  sed -i 's#</configuration>#  <property><name>hadoop.kerberos.kinit.command</name><value>/bin/true</value></property>\n</configuration>#' \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
<#if kerberos.namenodePrincipal??>
if grep -qs 'dfs.namenode.kerberos.principal<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos : la configuration Hadoop (image ou run) fixe déjà dfs.namenode.kerberos.principal, gardée telle quelle" >&2
else
  graal_nn_principal=${shq(kerberos.namenodePrincipal)}
  sed -i "s#</configuration>#  <property><name>dfs.namenode.kerberos.principal</name><value>$graal_nn_principal</value></property>\n</configuration>#" \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
<#if (kerberos.namenodes![])?has_content>
<#-- Banc du 2026-11-23 (compare sur un HDFS kerbérisé : « Connection reset » au premier bloc) : un datanode kerbérisé sur
     un port non privilégié exige le SASL du transfert de blocs, que le client n'engage que si dfs.data.transfer.protection
     est posée ; sans elle, ni lecture ni écriture de bloc. Le client accepte les trois niveaux, le plus fort D'ABORD :
     en SASL, c'est le client qui choisit, dans son ordre, parmi ceux que le serveur accepte — un serveur qui accepte
     « privacy » l'obtient, un serveur en « authentication » seule est toujours servi (contre-revue sécurité du
     2026-11-23, n° 3) ; un datanode sur un port privilégié n'engage pas de SASL. Gardé tel quel si l'image (ou le run) le
     fixe. -->
for graal_qop in dfs.data.transfer.protection hadoop.rpc.protection; do
  if ! grep -qs "$graal_qop<" "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
    sed -i "s#</configuration>#  <property><name>$graal_qop</name><value>privacy,integrity,authentication</value></property>\n</configuration>#" \
      "$graal_hadoop_conf/core-site.xml"
  fi
done
<#if (jobType!"") == "beam">
<#-- Banc K0 du 2026-11-27 (Beam sous jetons de délégation) : le système de fichiers HDFS de Beam 2.76
     (HadoopFileSystemRegistrar) n'enregistre QUE le schéma de fs.defaultFS (et ceux de dfs.nameservices) de la
     configuration de HadoopFileSystemOptions — lue de HADOOP_CONF_DIR ; sans fs.defaultFS, aucun schéma : « No
     filesystem found for scheme hdfs » sur tout chemin hdfs:// (mesuré, DirectRunner et FlinkRunner). Pour Beam seul (un
     fs.defaultFS changerait le système de fichiers PAR DÉFAUT des autres moteurs : entrepôt et journaux de Spark), le
     premier namenode cité, sauf si l'image (ou le run) le fixe déjà. Il ne borne rien : un chemin hdfs://autre-nn/… passe
     par le même schéma. -->
if grep -qs -e 'fs.defaultFS<' -e 'fs.default.name<' "$graal_hadoop_conf/core-site.xml" "$graal_hadoop_conf/hdfs-site.xml"; then
  echo "Kerberos : la configuration Hadoop (image ou run) fixe déjà fs.defaultFS, gardée telle quelle" >&2
else
  graal_default_fs=${shq(kerberos.namenodes[0])}
  sed -i "s#</configuration>#  <property><name>fs.defaultFS</name><value>$graal_default_fs</value></property>\n</configuration>#" \
    "$graal_hadoop_conf/core-site.xml"
fi
</#if>
</#if>
export HADOOP_CONF_DIR="$graal_hadoop_conf" GRAAL_HADOOP_CONF_DIR="$graal_hadoop_conf"
echo "Kerberos : client Hadoop en authentification kerberos ($GRAAL_KRB5_PRINCIPAL)"
</#if>
