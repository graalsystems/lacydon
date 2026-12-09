# ADR 0045 — Les types JVM, flux et Hadoop : un pod de l'image existante, une façade Sqoop sur Spark

**Date** : 2026-10-10 · **Statut** : proposée · **Portée** : `JvmOptions` et ses sept types, `HiveOptions`,
`SqoopOptions`, `JvmRuntimeMode`, les gabarits `jvm.run.sh`, `hadoop.jar.run.sh`, `pulsar.run.sh`,
`hive.run.sh`, `sqoop.run.sh` (+ `sqoop.facade.py`), `DockerOptions` en job ponctuel, les modes low-code
`java`, `flink` et `beam`

## Contexte

Le registre des types (`docs/porting/registre-types-de-job.md` §0) demande que chaque type soit créable,
lançable et `complete` sur k3d sous PSA restricted, sans CRD, sans SA ni RoleBinding (ADR 0018), chaque run
derrière sa NetworkPolicy (ADR 0019). Neuf types n'avaient aucun schéma au contrat (`hive`, `apachesqoop`,
`apachehadoop`, `apachemapreduce`, `beam`, `spring-batch`, `spring-cloud-data-flow`, `akka-data-pipeline`,
`pulsar`) ; `docker` répondait 501 (aucune image « docker » à résoudre) ; les modes low-code `java`,
`flink` et `beam` répondaient 501 `lowcode-mode/<mode>` (dette 54). Toutes les images nécessaires
existent dans `runtime-images/` et sont publiées au SHA 9ff29ca0 (`jvm`, `beam-java`, `beam-python`,
`hadoop`, `pulsar`, `flink`), sauf deux : `jvm-builder` (jamais publiée — 8 CRITICAL dans son dépôt Maven
hors ligne, Trivy du 2026-10-10) et Sqoop, absent de `hadoop` parce que Sqoop 1.4.7 ne tourne pas sur
Hadoop 3.4 (commons-cli 1.2 contre 1.9, mesuré le 2026-09-28, en tête de `runtime-images/hadoop/Dockerfile`).

## Décision

1. **Un pod, l'image du type, un script fixe.** Chaque type est un Job mono-pod dans une image existante,
   dimensionné par `instance_type` (`JvmRuntimeMode` : `-Xmx` à 70 %, jamais les cœurs du nœud), rootfs en
   lecture seule, script `run.sh` FIXE où chaque valeur de l'utilisateur est un mot inerte (`shq`, SEC-5),
   secrets du job exposés en variables d'environnement (`unseal.properties`, comme dbt) :
   - `spring-batch`, `spring-cloud-data-flow` (`task_name` → `spring.cloud.task.name`, sans serveur SCDF),
     `akka-data-pipeline` (Apache Pekko : Akka est passé en BSL) : image `jvm`, `java -jar` sans classe, ou
     `-cp … <classe>` ;
   - `beam` : image `beam-java`, DirectRunner dans le pod, ou FlinkRunner sur le cluster Flink du run
     (ADR 0044, mise à jour du 2026-10-10) ; le runner Spark n'est pas dans l'image : 400 ;
   - `apachehadoop`, `apachemapreduce` : image `hadoop`, `hadoop jar` en MapReduce LOCAL, `properties` en
     options génériques `-D` (ToolRunner) ;
   - `pulsar` : image `pulsar` ; graal démarre un **Pulsar standalone dans le pod** (données sous `/tmp`),
     crée les `topics`, lance le jar avec `PULSAR_SERVICE_URL`, arrête le broker. Rien ne survit au run ;
   - `hive` : image `spark`, `spark-sql` en local sur le catalogue Iceberg `graal` — celui du locataire par
     la façade REST (ADR 0029, jeton du run) quand le run en reçoit un, sinon un catalogue éphémère nommé
     dans le journal. Pas de metastore Thrift (ADR 0020).
2. **`apachesqoop` = une façade Sqoop sur Spark JDBC** (option « façade » du dossier du bridge YARN, Q8),
   pas Sqoop 1.4.7 : `import`, `export`, `eval`, `list-tables`, `list-databases`, et les options courantes
   (`--connect`, `--table`/`--query $CONDITIONS`, `--columns`, `--where`, `--split-by`/`-m`, `--target-dir`,
   `--warehouse-dir`, `--delete-target-dir`, `--append`, `--as-textfile`/`--as-parquetfile`, séparateurs,
   `-D` génériques vers `spark.hadoop.*`, `--hive-import --hive-table` vers une table Iceberg). Une option
   hors de cette liste est refusée à la création (400, `SqoopCommand`), comme un mot de passe sur la ligne
   (`--password`, `-P`, `--password-file`) : `password_env` nomme le secret du job. Image `spark`.
3. **`docker` ponctuel** : l'image du projet (`image`, d'un registre autorisé, `ImageRegistryAllowlist`),
   son entrée ou `command`, paramètres en arguments ; **UID imposé** (`runAsUser`/`runAsGroup` 10001) ;
   `credentials` refusé (400) — règle 9 : aucun Secret de registre par run, le secret de pull est celui de
   la plateforme.
4. **Low-code `java`, `flink`, `beam`** : le code généré est compilé dans le pod, sans Maven ni réseau,
   par le `javac` de l'image `spark` (JDK 17, la seule image de `runtime-images/` qui en porte un) :
   contre `/opt/spark/jars` pour `java` (puis `spark-submit --class SparkPipeline`), contre les jars de
   l'image `flink` copiés par un init-container pour `flink` (puis Flink local). `beam` : `src/code.py`
   (Beam Python) dans l'image `beam-python`, DirectRunner. `jvm-builder` n'est pas branchée.

## Conséquences

- Aucune image nouvelle, aucun changement d'infra ni de Role ; contrat additif (neuf schémas, `conf` de
  Flink). Les images branchées sont celles du SHA 9ff29ca0, publiées avant la signature obligatoire
  (ADR 0030) : elles seront republiées signées à la prochaine modification de leur dossier.
- La façade Sqoop n'est pas Sqoop : pas de `codegen`, `merge`, `job`, ni des options HBase, HCatalog,
  Accumulo ou incrémentales (`--incremental`, `--check-column`). Elles répondent 400 en le nommant.
- Un DAG low-code Flink qui utilise un connecteur absent de l'image `flink` (Parquet, JDBC) échoue à la
  compilation, en le nommant ; brancher `jvm-builder` (CRITICAL corrigés) lèverait la limite.
- Un Pulsar standalone par run coûte ~15 s de démarrage et partage la mémoire du pod avec le programme.

## Ce qui ferait changer d'avis

- Une demande d'exécution distribuée Hadoop : le bridge YARN (vague 5), pas ce modèle.
- Un client qui exige Sqoop d'origine (options hors façade) : un Sqoop corrigé pour Hadoop 3, en image
  à part, publiée et scannée.

## Mise à jour du 2026-10-19 — Hadoop et Sqoop « clé en main »

- **S3A sans configuration** (`apachehadoop`, `apachemapreduce`, `apachesqoop`) : un `s3a://<bucket>` nommé dans
  les paramètres du job ou du run, une propriété (`-D`) ou la ligne Sqoop désigne le bucket du run
  (`HadoopS3Access`). Mêmes règles que le low-code : label `graal.systems/project` du projet sur le bucket,
  `/bucket/read` ET `/bucket/edit` pour l'IDENTITÉ du job, un seul bucket, sinon 400 `LOWCODE_S3_BUCKET`. Les
  clés vont au Secret du run (ADR 0025, `secretKeyRef`) ; le `core-site.xml` du run (ou `spark.hadoop.fs.s3a.*`
  pour Sqoop) ne porte aucun identifiant (fournisseur `EnvironmentVariableCredentialsProvider`). `hive` n'est pas
  concerné : signature S3 déportée par la façade Iceberg (ADR 0029). `fs.defaultFS` reste `file:///`.
- **Résultats** : un run `apachehadoop`/`apachemapreduce` publie `GRAAL_RUN_RESULTS` (code de sortie, durée,
  chaque job MapReduce et ses compteurs principaux).
- **Sqoop par connexion** : `SqoopOptions.connection_id` (contrat additif) désigne une connexion de données du
  projet (ADR 0071, base postgresql, mysql, mariadb, sqlserver, oracle — les quatre pilotes sont dans `spark-py`,
  MySQL par le pilote MariaDB). graal construit `--connect` (réglages sûrs d'`ExternalJdbc` : délais, TLS selon
  `ssl_mode`, pas de LOCAL INFILE) et `--username`, remet le mot de passe aux règles des secrets low-code (secret
  lié au projet et à la destination, `/secret/read` de l'identité) par le Secret du run (`GRAAL_SQOOP_PASSWORD`,
  lu par `--password-env`), et ouvre l'egress du run vers la seule destination de la connexion. Avec
  `connection_id`, `--connect`, `--username` et `password_env` sont refusés (400) ; sans, `--connect` est requis.
  La syntaxe d'origine (`--connect` + `password_env`) reste ; si son `--connect` vise une destination déclarée
  par une connexion du projet, l'egress s'ouvre vers elle (ADR 0071 §4). `--password-file` reste REFUSÉ : un
  mot de passe dans un fichier du pod est un mot de passe en clair dans une bibliothèque.
- **Chaîne** : `--hive-import --hive-table` écrit dans le catalogue Iceberg du locataire (jeton de run de
  `pull-secrets-and-files`, identité avec droits sur le catalogue), que `hive` relit sans configuration et que
  Trino interroge. Démo rejouable : `dev/smoke/hadoop-demo.sh --scenario chaine`.
