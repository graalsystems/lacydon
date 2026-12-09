# ADR 0106 — Le métastore Hive est lu par un client Thrift minimal de graal-api

**Date** : 2026-10-29 · **Statut** : proposée · **Lot** : H2 de l'[ADR 0105](0105-graal-porte-de-sortie-d-hadoop.md)
(`docs/design/sortie-hadoop.md` §H2)

## Contexte

Le lot H2 lit le métastore Hive du client (Cloudera CDP/CDH, ODP) : une connexion `hive-metastore`, une sonde qui liste
bases et tables, puis la récolte de ces tables dans le catalogue graal, un catalogue `hive` en lecture dans Trino et la
lecture des tables Hive par Spark. Ce que l'inventaire du 2026-10-29 a établi :

- **Aucune bibliothèque Thrift ni Hive** dans graal-api. `hive-standalone-metastore` tire `libthrift`, `datanucleus`,
  `hive-storage-api` et de nouveau des `hadoop-*` ; l'image a été élaguée de 286 à 194 Mo (dette 11 de
  `backend/CLAUDE.md`), et chaque CVE de ces jars deviendrait la nôtre.
- **Le métastore parle Thrift binaire**, non tramé, sur 9083 ; avec Kerberos, enveloppé dans SASL GSSAPI (RFC 4752,
  trame de `TSaslTransport` : un octet d'état, quatre de longueur, la charge).
- **Kerberos** : le lot H1 a fixé la règle — un `Subject` JAAS par appel, jamais `UserGroupInformation`, la configuration
  du JDK posée sous un verrou borné et le service nommé avec son realm ([ADR 0105](0105-graal-porte-de-sortie-d-hadoop.md),
  revue de sécurité de H1).
- **Le catalogue technique n'a qu'une source** (Iceberg de la plateforme, `CatalogSyncManager.LAYER = "iceberg"`,
  bail par `(locataire, couche)`), alors qu'une connexion est portée par un **projet**.

## Décision

1. **Un client Thrift minimal, écrit dans graal-api, sans dépendance** : protocole binaire, transport non tramé, et en
   mode Kerberos la négociation SASL GSSAPI de la RFC 4752 par la GSS-API du JDK (mécanisme Kerberos, principal de
   service complet `hive/<hôte>@REALM`, jamais résolu par la configuration). En lecture seulement :
   `get_all_databases`, `get_all_tables`, et la lecture d'une table par `get_table_req` (Hive 4 a retiré `get_table`,
   mesuré le 2026-10-29 : « Invalid method name »), repliée sur `get_table` si le métastore ne connaît pas la première
   (Hive 2.x). Toute autre méthode du métastore reste hors de portée : le client ne sait pas écrire.
2. **La connexion `hive-metastore`** suit le modèle `hdfs` : hôte, port (9083), `kerberos_principal`, `kerberos_kdcs`,
   `kerberos_service_principal` (défaut `hive/_HOST@REALM`, `_HOST` remplacé par l'hôte), keytab en secret du projet
   portant le label `graal.systems/kerberos-keytab`. Hôte et KDC passent la politique de destination avant toute
   connexion. Réponses bornées (taille d'un message, nombre de bases et de tables) : un métastore n'est pas une source
   de confiance.
3. **Découpage du lot**, chacun avec sa preuve :
   - **H2a** — type de connexion, sonde (liste des bases, tables d'une base), console, MCP ;
   - **H2b** — récolte dans la couche réservée `hive` du catalogue graal : une base graal par (connexion, base Hive),
     un bail par `(locataire, hive)`. Le catalogue est lisible par tout le locataire, une connexion appartient à un
     projet : la publication est donc un geste EXPLICITE (`catalog_sync` sur la connexion), qui exige
     `/catalog/create` sur le locataire en plus du droit d'écrire la connexion ;
   - **H2c** — catalogue `hive` en lecture seule dans le Trino dédié (ADR 0100) : fichier de catalogue, règles, egress
     explicite vers métastore, KDC et HDFS ;
   - **H2d** — un job Spark qui cite la connexion lit `spark_catalog` sur le métastore du client ; l'ancien
     `HiveMetastoreKubernetesJobEnricher` (métadonnée de locataire, signature propriétaire) est retiré.

## Conséquences

- Pas de jar Thrift ni Hive dans l'image ; le code du client est court, lu et testé ici, et sa surface est fermée par
  construction (trois méthodes en lecture).
- Le client ne suit pas les évolutions du protocole : il vise le binaire de Hive 2.x à 4.x (même encodage pour ces trois
  appels). Le transport tramé (`hive.metastore.thrift.framed.transport.enabled`) et TLS ne sont pas servis en H2a :
  refus nommé à la sonde.
- La récolte périodique d'un métastore kerbérisé repasse par le verrou de `KerberosSpnego` : un login par tour et par
  connexion, borné à 10 s d'attente. Au-delà de quelques dizaines de connexions par plateforme, ce verrou devient le
  goulot — voir ci-dessous.
- **Addendum du 2026-11-07 — les RUNS sur un métastore 4.x.** Ce client minimal sert la sonde, l'inspection et la
  récolte ; les runs Spark, eux, passent par le client Hive de Spark (2.3.9), qui appelle `get_table`, absent de Hive 4.
  La connexion porte donc sa version majeure (`hive_version`, additif) : à `4`, le catalogue de session de Spark charge
  un client Hive 3.1.3 ISOLÉ embarqué dans `spark-py` (`spark.sql.hive.metastore.jars=path`), jamais sur le classpath
  principal. `migrate` d'`iceberg-migration` reste refusé sur 4.x (le `HiveCatalog` d'Iceberg n'a que le client
  principal). Mesures et jeu de jars : `docs/handoff/types-de-job-bientot.md` §7.

## Ce qui ferait changer d'avis

- Un client qui demande le transport tramé, TLS ou un métastore Hive 1.x : on reconsidère `libthrift` seul, avec l'IDL
  vendu dans le dépôt.
- Une récolte à l'échelle (centaines de métastores) : la récolte passe dans un run éphémère, comme l'évaluation de H6,
  et graal-api ne garde que la sonde.
- Une vulnérabilité ou un écart de protocole trouvé contre un vrai métastore de distribution (H12).
