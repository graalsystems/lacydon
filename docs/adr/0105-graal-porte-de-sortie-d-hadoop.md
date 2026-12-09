# ADR 0105 — graal est une porte de sortie d'Hadoop : cohabitation en lecture, copie et conversion en Iceberg, jobs repris par le pont YARN puis portés

**Date** : 2026-10-29 · **Statut** : proposée (demande de Vincent, 2026-10-29 : « je veux que Graal soit une porte de
sortie pour des clients sous Hadoop ») · **Portée** : connexions de données (Kerberos, métastore Hive), copie HDFS → S3,
conversion Hive → Iceberg, pont YARN ([ADR 0054](0054-pont-yarn-une-application-un-run.md)), workflows
([ADR 0046](0046-l-orchestration-vit-en-base-workflows-reprises-rattrapage-declencheurs.md)), outils d'évaluation et de traduction · **Précise** : [ADR 0020](0020-iceberg-catalogue-jdbc.md)
§6 (conversion Hive → Iceberg « procédure documentée, pas une fonction de v1 »), [ADR 0021](0021-decisions-de-conception-du-27-09.md)
D-O14 (jeton seul en v1) · **Dossier** : `docs/design/sortie-hadoop.md` (lots H0 à H12),
`docs/strategie/sortie-hadoop.md` (méthode client)

## Contexte

Cibles retenues par Vincent le 2026-10-29 : **Cloudera CDP/CDH** d'abord, puis **ODP et Apache Hadoop**. Mode de sortie :
**bascule progressive**. graal lit le parc existant pendant la cohabitation, puis les données sont copiées et converties
table par table, et le cluster est éteint en dernier.

Ce que graal fait déjà (inventaire du 2026-10-29, `main` @ `0acb56a`, lecture seule, rien rejoué) :

| Brique | Dans graal | État |
|---|---|---|
| Soumission YARN | Pont ADR 0054 : client Hadoop/Spark non modifié, `yarn jar`, `spark-submit --master yarn --deploy-mode cluster`, un conteneur = un pod, état persisté (`s_system.yarn_application_state`) | prouvé sur dev le 23/10 (registre F1.5) ; ≤ 8 conteneurs par application ; non exposé hors du cluster |
| MapReduce, Hive, Sqoop | Types `apachehadoop`/`apachemapreduce` (mode local), `hive` (spark-sql sur Iceberg), `apachesqoop` (façade Spark JDBC) — [ADR 0045](0045-types-jvm-flux-et-hadoop.md) | prouvés (k3d, dev le 24/10) ; un pod chacun |
| HDFS | Connexion `hdfs` (WebHDFS et RPC), lecture low-code — [ADR 0071](0071-connexions-de-donnees-d-un-projet.md) | prouvé sur k3d le 11/10, HDFS à un nœud, **sans Kerberos** |
| Orchestration | Workflows en base, cron avec rattrapage, backfill, capteur S3, `PUT /projects/{id}/apply/workflows/{name}` | prouvé sur k3d ; **aucun import Oozie** |
| Métastore Hive, copie HDFS → S3, Kerberos, Ranger, Atlas | — | **absents** |

Le site décrit déjà la cible (« HDFS et Hive kerbérisés », « reprendre un parc Hadoop par étapes » :
`web/apps/site/src/content/useCases/fr/platform-migration.md`, `comparisons/fr/cloudera.md`, `platform/fr/connectors.md`).
C'est permis par l'ADR 0023, à condition que chaque fonction ait sa ligne
au registre des écarts. Mais **aucune de ces fonctions ne peut entrer dans un appel d'offres**.

## Décision

1. **Iceberg sur S3 est la seule cible des données.** On ne maintient ni HDFS, ni le métastore Thrift dans graal
   (ADR 0020 inchangée). Le métastore Hive du client n'est **lu** que pendant la cohabitation.
2. **La cohabitation est en lecture seule.** graal lit HDFS et le métastore du client par des connexions de projet ;
   il n'écrit jamais dans le cluster. Les écritures vont aux buckets et au catalogue Iceberg de graal.
3. **Kerberos se fait côté connexions, pas côté pont.** graal s'authentifie auprès du KDC du client pour lire HDFS
   et Hive : keytab = secret de projet scellé ([ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)),
   `kinit` dans un init-container de la plateforme seulement, cache de tickets en `emptyDir` mémoire. Cela **amende la
   règle 9** de `backend/CLAUDE.md` (Secret de run, [ADR 0025](0025-un-secret-par-run-possede-par-son-job.md)) quand
   ce lot est livré. Le pont YARN, lui, garde les jetons graal de l'ADR 0054 : le client s'authentifie auprès de graal,
   pas du KDC.
4. **Par défaut, la copie massive est poussée depuis le cluster du client.** graal génère le plan et la commande
   `hadoop distcp` : clé S3 temporaire limitée au préfixe, `core-site` S3A, sommes de contrôle composites. Le client
   l'exécute sur sa propre capacité YARN, et graal vérifie le résultat. Le mode tiré par graal (distcp soumis au pont
   en mode réparti) est un second moteur, pour les petits parcs.
5. **La conversion Hive → Iceberg passe par les procédures d'Iceberg** (`snapshot`, `add_files`, `migrate`,
   `register_table`). C'est un type de job de graal, qui tourne sur Spark distribué
   ([ADR 0047](0047-spark-distribue-standalone-par-run-sans-operateur.md)). On n'écrit pas de convertisseur maison.
6. **Oozie est traduit, pas émulé.** Un import de graal-api (addition de contrat, avec un essai à blanc) transforme
   workflows, coordinators et bundles en jobs, workflows et déclencheurs, appliqués par le chemin idempotent de
   `ApplyManager` (F10.6). Ce qui ne se traduit pas apparaît dans un rapport ; jamais d'approximation silencieuse.
   **L'évaluation du parc et la traduction vivent dans graal** (API, console, outils MCP, et un run qui atteint le
   cluster par les connexions du projet), pas dans une CLI : le dépôt `graalsystems/graalctl` ne contient aucune
   source (un README et les binaires de 2022, relu le 2026-10-29).
7. **Les jobs existants passent d'abord par le pont YARN, sans recompilation**, dès que leurs entrées sont sur S3.
   Ils sont portés ensuite vers les types natifs, au rythme du client. Le pont n'est pas un état cible, c'est une
   passerelle.
8. **Aucun claim « compatible Cloudera » ou « compatible ODP » sans matrice de compatibilité testée** (lot H12),
   conformément à la règle 6 de `CLAUDE.md` et à `bridge-yarn.md` §0.4.

## Conséquences

- Treize lots (H0 à H12, en trois vagues V1 « Cohabitation », V2 « Migration », V3 « Décommission et échelle ») dans
  `docs/design/sortie-hadoop.md`. Chaque lot a sa preuve exigée et sa ligne au registre
  des écarts.
- La méthode client (six phases, de l'évaluation à la décommission) vit dans
  `docs/strategie/sortie-hadoop.md`. Elle ne vend aujourd'hui que le prouvé.
- **Dettes ouvertes par l'inventaire, traitées au lot H0** :
  - l'ancien type de job `hadoop` écrit `env` et le fichier de jetons dans le journal du run
    (`templates/hadoop.run.sh.ftl`, `KubernetesJobSchedulerAdapter.java:1829-1887`) ;
  - les gabarits `yarn-site.xml.ftl` et `mapred-site.xml.ftl` citent `GraalRecordFactoryPBImpl`, la bibliothèque
    cliente du legacy (`graal.systems:yarn-rpc`). Ce chemin est mort quand le pont est actif (`BridgeManager.enrich`) ;
  - `examples/hadoop-examples` dépend encore de `yarn-rpc`.
- **Dépôt `sdk`** : le pont de l'ADR 0054 n'a besoin ni de `yarn-rpc` ni de `sasl` (client stock, SASL de Hadoop).
  Leur retrait (commit `cfa51d8`, branche `claude/dreamy-planck-fauz82`, non fusionnée) est techniquement juste. Mais
  son motif, « le pont n'existe plus », est faux. Décision de Vincent : fusionner avec un message corrigé, ou abandonner.

## Avancement

| Lot | Statut | Ce qui est livré |
|---|---|---|
| H0 | fait (code), 2026-10-29 | type `hadoop` en 501 `job-type/hadoop`, ancien rendu des ponts retiré, `examples` sur le client stock |
| H1 | fait (code), 2026-10-29 | Kerberos des connexions `hdfs` : sonde SPNEGO (JAAS par appel), `kinit` en init-container, keytab jamais dans le conteneur de l'utilisateur (règle 9 amendée) ; non prouvé sur k3d |
| H2a | fait (code), 2026-10-29 | connexion `hive-metastore` et client Thrift minimal ([ADR 0106](0106-le-metastore-hive-est-lu-par-un-client-thrift-minimal.md)) ; sonde éprouvée contre un vrai Hive 4.0.1 |
| H2b | fait (code), 2026-10-29 | publication explicite (`catalog_sync`, `/catalog/create`) des tables d'un métastore dans la couche réservée `hive` du catalogue |
| H2c | fait (code), 2026-10-29 | catalogue `hive` en lecture seule dans le Trino dédié (`hive_catalog`, `/project/edit`), Kerberos, egress /32 ; formulaire de la console à faire |
| H2d | fait (code), 2026-10-29 | un job Spark lit le métastore du client par sa connexion ; ancien enrichisseur et jeton « GRAALSYSTEMS » en ConfigMap retirés |
| H6 | fait (code), 2026-10-29 | type de job `hadoop-assess` (image `runtime-images/hadoop-assess`, Python sans dépendance pip) : ResourceManager, JobHistory, Oozie, Ranger, WebHDFS en lecture ; classement selon la méthode §4 ; rapport partiel quand une source manque ; image non publiée (501 `runtime-image/hadoop-assess` jusqu'à la CI), non prouvé sur un vrai cluster ; **prouvé sur banc le 2026-11-05** (vrais services, run.sh de production dans l'image en conditions de pod : `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/types-de-job-bientot.md` §7) ; **prouvé en cluster par l'API le 2026-11-05** (k3s, graal-run PSA restricted, NetworkPolicy du run, façade Iceberg réelle : `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H11 | fait (code), 2026-10-29 ; **prouvé sur dev hors cluster le 2026-11-05** | TransportServer NGINX (RM, historique ; 8030 jamais exposé), clés S3 temporaires par le STS de l'exploitant (fermé sur échec), refus nommé de `yarn logs` ; côté plateforme hôte (listeners `graal-yarn-rm-tcp` 8032 et `graal-yarn-history-tcp` 10020, expositions VPN `graal-yarn-bridge` et `graal-rgw-s3`) et #616 (`yarnBridge.exposure` de dev, `yarn.dev.graal.systems`) ; preuve : client Hadoop 3.4.3 stock d'un poste joint par le VPN, `yarn jar` wordcount en s3a **SUCCEEDED** (code 0, sortie relue), `mapred job -status` SUCCEEDED par l'historique, client sans jeton refusé par un message nommé ; métadonnée du pont `s3_endpoint: http://<rgw>:7480`. Trouvé en chemin et corrigé : l'image du job d'un pont était figée à sa création (#621, réalignement prouvé sur dev). **Prod exposée le 2026-11-06** : client 3.4.3 d'un poste → RM de prod, refus nommé sans jeton ; aucun `yarn jar` prouvé en prod (aucun pont de locataire de prod). **Sécurité (2026-11-06)** : le pont de dev remettait les clés de `graal-app-dev` (caps RGW `users=*`, `buckets=*`) ; exposition RGW retirée, garde « jamais la clé S3 d'administration » (#642), bucket de démo servi par un utilisateur RGW dédié (`graal-dev-energie-demo`, sans caps, `max-buckets -1`, politique du seul bucket), exposition rouverte. **STS armé le 2026-11-07 (dev et prod)** : AssumeRole du rôle RGW `graal-bridge` par `graal-sts`, politique de session bornée au seul bucket du pont (#649, #651 ; ADR 0101, addendum du 2026-11-06) — GetSessionToken, refusé par le RGW, n'est plus utilisé ; `yarn jar` wordcount SUCCEEDED sur dev avec les clés temporaires (`AWS_SESSION_TOKEN`). Clé de `graal-app-dev` tournée (coffre, Secret, graal-api ; ancienne supprimée). Seul `energie-demo` appartenait à un compte d'administration RGW (dev et prod relus) |
| H3 | fait (code), 2026-10-29 | type de job `hdfs-copy` (distcp local de l'image `hadoop`, Kerberos H1, clés du bucket du run, vérification fichiers et octets, rapport par répertoire) ; aucune copie réelle prouvée ; **prouvé sur banc le 2026-11-05** (vrais services, run.sh de production dans l'image en conditions de pod : `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/types-de-job-bientot.md` §7) ; **prouvé en cluster par l'API le 2026-11-05** (k3s, graal-run PSA restricted, NetworkPolicy du run, façade Iceberg réelle : `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H4 | fait (code), 2026-10-29 | type de job `iceberg-migration` (copy, snapshot, add_files ; migrate sous `allow_migrate`), script Spark de la plateforme, rapport par table ; aucun run Spark réel ; **prouvé sur banc le 2026-11-05** (vrais services, run.sh de production dans l'image en conditions de pod : `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/types-de-job-bientot.md` §7) ; **prouvé en cluster par l'API le 2026-11-05** (k3s, graal-run PSA restricted, NetworkPolicy du run, façade Iceberg réelle : `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H12 | fait (code et banc local), 2026-10-29 | banc `runtime-images/yarn-bridge/compat/compat.sh` : clients Hadoop 3.1.1, 3.3.6, 3.4.3 → 7/7 contrôles du RM émulé chacun (JDK 21) ; page « Compatibilité HiveQL » FR/EN ; banc étendu le 2026-11-04 (SeaweedFS, faux graal-api fidèle) : `yarn jar` de bout en bout et historique OK en 3.1.1 et 3.4.3, KO en 3.3.6 (défaut S3A du client), ViewFS prouvé en 3.4.3 (`hdfs_mounts`), soumission Spark 3.5.3 en mode cluster OK ; clients Java 8/11 (3.1.1, 3.4.3) OK et Spark 2.4.8 sur JDK 8 (soumission) OK ; Spark en mode client exclu (décision du 2026-11-01) ; builds des distributions (CDP, ODP) et banc k3d à faire |
| H10 | fait (code), 2026-10-29 | flux Kafka externe raccordé (`external-kafka` : brokers, TLS, SASL), type de job `kafka-mirror` (MirrorMaker 2 dédié, image `kafka`, mots de passe SASL par les secrets du job, egress des seuls brokers) ; multi-brokers géré reste en 501 `stream.multi-node` ; aucun run réel ; **prouvé sur banc le 2026-11-05** (vrais services, run.sh de production dans l'image en conditions de pod : `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/types-de-job-bientot.md` §7) ; **prouvé en cluster par l'API le 2026-11-05** (k3s, graal-run PSA restricted, NetworkPolicy du run, façade Iceberg réelle : `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H9 | fait (code), 2026-10-29 | import Ranger (propositions d'affectations, essai à blanc seulement), import Atlas (termes du glossaire, classifications), `ParquetCryptoJobEnricher` retiré ; OpenLineage des jobs Spark (spark, hive, apachesqoop, compare, iceberg-migration) en transport `file` réimprimé, fait (code) le 2026-11-01 ; image `spark-py` reconstruite localement le 2026-11-04 (smoke tout PASS, événements réels relus par la plateforme) ; écrans console et outils MCP des imports à faire |
| H8 | fait (code), 2026-10-29 | type de job `compare` (comptes, statistiques par colonne, lignes divergentes par clé ou en multiensemble ; verdict `equal` aux résultats du run) ; aucun run Spark réel ; tableau de bascule à faire ; **prouvé sur banc le 2026-11-05** (vrais services, run.sh de production dans l'image en conditions de pod : `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/types-de-job-bientot.md` §7) ; **prouvé en cluster par l'API le 2026-11-05** (k3s, graal-run PSA restricted, NetworkPolicy du run, façade Iceberg réelle : `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H7 | fait (code), 2026-10-29 | Sqoop incrémental (`--incremental`, `--check-column`, `--merge-key` en `MERGE INTO` Iceberg ; dernière valeur relue du dernier run réussi) ; plafonds du pont par locataire (quotas `yarn.*`) ; conteneurs YARN réservés au quota des runs et facturés (H7a, 2026-11-01) ; `hive`/`apachesqoop` en Spark distribué par `number_executors` ≥ 2 (H7b, 2026-11-04) ; preuves k3d à faire |
| H5 | fait (code), 2026-10-29 | `POST /projects/{id}/imports/oozie` : XML durci (`XmlSafety`), traducteur pur, essai à blanc par défaut, application idempotente par `ApplyManager` ; console et MCP ; workflow traduit non joué sur k3d |

## Ce qui ferait changer d'avis

- Un client pilote dont le cluster ne peut fournir **aucune** capacité YARN pour la copie (cluster saturé ou déjà en
  fin de contrat) : le moteur tiré par graal deviendrait le moteur par défaut, et le lot H7 (plafonds du pont)
  passerait en V1.
- Un parc où HBase ou Impala pèsent plus que Hive et Spark : il faudrait un lot produit dédié, alors qu'aujourd'hui ce
  n'est qu'une fiche d'orientation de la méthode.
- Un client qui exige de garder ses tables au format Hive (pas d'Iceberg) : il faudrait rouvrir l'ADR 0020 et ajouter
  un catalogue `hive` en écriture.
