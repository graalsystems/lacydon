<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le catalogue Iceberg `graal` d'un run Spark (spark local et distribué, hive, apachesqoop ; lot 0,
     volet moteurs) : les options GÉNÉRÉES par l'init-container pull-secrets-and-files dans
     /workspace/secrets/catalog/spark.conf, depuis la source unique iceberg.json (façade REST de
     graal-api, ADR 0029 : jeton DU RUN, signature S3 déportée, aucune clé dans le pod). Ce gabarit ne
     connaît ni l'adresse ni l'authentification du catalogue. Pose le tableau CATALOG (options de
     spark-submit / spark-sql ; les --conf de l'utilisateur gagnent), GRAAL_SPARK_PROPERTIES et GRAAL_ICEBERG_NS
     (le namespace par défaut). `spark.table("t")` lit graal.<namespace du locataire>.t.
     Sans jeton (façade coupée, identité sans droit) : aucune option de catalogue, sauf si le gabarit appelant pose
     `icebergEphemeral` (hive, sqoop, qui ont besoin d'un catalogue) — alors un catalogue ÉPHÉMÈRE
     sous /tmp, nommé dans le journal. -->
export GRAAL_CATALOG_CONFIG=/workspace/secrets/iceberg.json
<#-- Les options du catalogue (dont le jeton du run) vont dans un FICHIER DE PROPRIÉTÉS 0600 sous /tmp
     (emptyDir), jamais sur la ligne de commande : /proc/<pid>/cmdline de spark-submit et de sa JVM est
     lisible par tout processus du pod. CATALOG ne porte que `--properties-file <fichier>` ; un --conf de
     l'utilisateur l'emporte toujours sur ce fichier (règle de spark-submit). spark-submit ne lit qu'UN
     fichier de propriétés : le gabarit appelant y AJOUTE ses propres secrets (spark.authenticate.secret du
     mode distribué). Format de java.util.Properties : chaque `\` est doublé, sinon il serait lu comme un
     échappement ; les clés (spark.sql.catalog.graal.<propriété Iceberg>) n'ont ni `=`, ni `:`, ni blanc. -->
GRAAL_SPARK_PROPERTIES=/tmp/graal-catalog/spark.properties
mkdir -p /tmp/graal-catalog
(umask 077; : > "$GRAAL_SPARK_PROPERTIES")
CATALOG=(--properties-file "$GRAAL_SPARK_PROPERTIES")
if [ -s /workspace/secrets/catalog/spark.conf ]; then
  sed -e 's/\\/\\\\/g' /workspace/secrets/catalog/spark.conf >> "$GRAAL_SPARK_PROPERTIES"
  GRAAL_ICEBERG_NS=$(sed -n -e 's/^spark[.]sql[.]catalog[.]graal[.]default-namespace=//p' /workspace/secrets/catalog/spark.conf)
  echo "Catalogue Iceberg graal du locataire (namespace $GRAAL_ICEBERG_NS) : les tables se lisent par leur nom"
<#if icebergEphemeral!false>
else
  mkdir -p /tmp/graal-iceberg
  GRAAL_ICEBERG_NS=default
  printf '%s\n' spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions \
    spark.sql.catalog.graal=org.apache.iceberg.spark.SparkCatalog spark.sql.defaultCatalog=graal \
    spark.sql.catalog.graal.type=hadoop spark.sql.catalog.graal.warehouse=/tmp/graal-iceberg/warehouse \
    >> "$GRAAL_SPARK_PROPERTIES"
  echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg éphémère /tmp/graal-iceberg/warehouse (rien ne survit au run)"
<#else>
else
  GRAAL_ICEBERG_NS=
  echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
</#if>
fi
export GRAAL_ICEBERG_NS
