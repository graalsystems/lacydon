# ADR 0047 — Spark distribué : un master et des workers standalone par run, sans opérateur

**Date** : 2026-10-10 · **Statut** : proposée · **Portée** : `scheduler/k8s` (`SparkDistributedMode`,
`KubernetesJobSchedulerAdapter`, `RunEventWatcher`), gabarits `spark.run.sh.ftl`, `job.yaml.ftl`,
`spark.distributed.yaml.ftl` ; amende la règle 9 de `backend/CLAUDE.md` (Secret du run, ADR 0025)

## Contexte

Depuis la décision D1 (2026-09-29), Spark tourne en mode **local**, un seul pod (`local[N]`). Le mode
distribué était écrit dans la fiche `docs/design/orchestrateur-runs.md` §3.3 (master + workers +
driver, ADR 0018 : pas d'opérateur, pas de CRD), sans code (registre F4.1). Deux questions restaient
ouvertes : comment le driver joint ses exécuteurs sans pod créé par un pod, et comment protéger le
master d'un run des autres runs du namespace partagé `graal-run`, où la politique de base de la
plateforme peut ouvrir l'intra-namespace.

## Décision

1. **`numberExecutors` ≥ 2 ⇒ mode distribué** (plafond 16). graal-api crée, APRÈS le Job du driver
   (celui de `job.yaml.ftl`, inchangé) et **possédés par lui** : un Service sans IP `r-<clé>`
   (`publishNotReadyAddresses`) qui nomme le master, le Job du master (`hostname: master`, taille fixe),
   le Job **indexé** des workers (`executorInstanceType`, à défaut `instanceType` ; un exécuteur par
   worker). Que des objets que le Role `graal-scheduler` accorde : Service, Job.
2. **Le driver** reste dans le pod du Job du run, en **mode client** : il attend le master (borné à
   240 s), s'annonce par son IP de pod, ports fixes 7078/7079. Fin du run = fin du driver.
3. **Cycle de vie** (`RunEventWatcher`) : la fin du driver supprime master, workers et Service par nom ;
   l'échec d'un master ou d'un worker fait échouer le run et supprime le driver (ses membres partent avec
   lui). L'arrêt d'un run supprime tout par labels, comme avant. Les membres portent
   `graal.systems/run-id` : la NetworkPolicy du run (ADR 0019), créée avant le driver, les isole.
4. **Authentification** : `spark.authenticate` et `spark.network.crypto.enabled` sur le master, les
   workers et le driver. Le secret est **tiré au hasard pour CE run** et rangé dans le Secret du run
   (`<clé>-run-credentials`, ADR 0025) sous `SPARK_AUTH_SECRET`. **Exception bornée à la règle 9** :
   les conteneurs principaux du driver, du master et des workers de ce run lisent cette seule clé
   (`secretKeyRef` → `_SPARK_AUTH_SECRET`, que les démons Spark lisent ; le driver la recopie dans un
   fichier de propriétés `0600` sous `/tmp`, jamais en ligne de commande). Ce secret ne protège rien
   d'autre que ce run, et les seuls pods qui le lisent sont ceux de ce run.
5. **Facturation** : les workers sont facturés à la taille de leur instance ; le master (fixe) non.

## Conséquences

- Mesuré en Docker le 2026-10-10 (master + 2 workers + driver, rootfs en lecture seule) : bon secret →
  2 exécuteurs, résultat juste ; mauvais secret → refusé. Preuve k3d : `dev/smoke/orchestration.sh`.
- Un job créé par la console (défaut `number_executors: 2`) passe en distribué : le mode local reste
  celui de `numberExecutors` ≤ 1.
- Le code de l'utilisateur, dans le driver, lit le secret de son propre run : sans conséquence (il
  pilote déjà ce run).
- **Mise à jour du 2026-11-04 (ADR 0105, lot H7b)** : `hive` et `apachesqoop` passent aussi en distribué, par un
  champ EXPLICITE `number_executors` (≥ 2 ; absent, 0 ou 1 : local, rétrocompatible ; `--num-mappers` ne change pas le
  mode — décision de Vincent du 2026-11-01) et `executor_instance_type` (contrat additif, `NON_EMPTY`). La console leur
  donne un champ « Exécuteurs Spark » à 0 par défaut : un job créé reste local tant qu'on ne demande rien (au
  contraire de `spark`, ci-dessus). Même cluster du run (`spark.distributed.yaml.ftl`), même amorce
  (`prepareSparkDistributed`, partagée avec `preSpark`), même soumission extraite dans `spark.distributed.submit.ftl`
  (`spark-sql --master spark://…` pour hive, `spark-submit` de la façade pour sqoop) ; les clés réservées du mode
  distribué sont filtrées de la conf de hive. `SparkClusterSpec` (spark, hive, sqoop) sert aussi le quota
  (`RunFootprint`, workers comptés) et la facturation (`EventManager.getInstanceTypes`).
  **Sqoop distribué exige `--hive-import`** (import vers une table Iceberg, signature S3 déportée par le jeton du run) :
  les workers n'ont aucune clé du bucket, un import vers `s3a://` y échouerait — refus 400 `INVALID_DEFINITION` qui
  le dit, tant que les clés ne vont qu'au driver. Le mot de passe JDBC part aux exécuteurs avec la tâche, chiffré
  sur le réseau du run (`spark.network.crypto.enabled`). Preuves : `SparkClusterSpecTest`,
  `DistributedHiveSqoopValidationTest`, goldens `hive-distribue` et `apachesqoop-distribue`, `TemplateComplianceTest`,
  injection shell (hive distribué). **Non vérifié** : un run réel sur k3d.
- Les journaux des exécuteurs restent dans le répertoire de travail des workers (non remontés au journal
  du run) : à faire si le besoin est confirmé.

## Ce qui ferait changer d'avis

- Un opérateur Spark accepté par la plateforme (CRD, ClusterRole) : la soumission `k8s://` redeviendrait
  possible, avec ses exécuteurs élastiques.
- Une politique réseau de plateforme qui ferme l'intra-namespace de `graal-run` : l'authentification
  resterait, mais ne serait plus la seule barrière.
