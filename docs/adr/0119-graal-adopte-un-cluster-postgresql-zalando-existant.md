# ADR 0119 — graal adopte un cluster PostgreSQL Zalando existant comme entrepôt géré

**Date** : 2026-11-14 · **Statut** : acceptée (2026-11-15, rejeu réel sur dev et prod ; promotion non jouée) · **Portée** : backend (entrepôts gérés), infra (`graal-client360`) ·
**Complète** : [ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) (entrepôts gérés),
ADR 0108 (connexion de projet),
[ADR 0113](0113-le-trino-du-locataire-et-son-catalogue-iceberg.md) (rotation, gestes sur un entrepôt géré).

## Contexte

Décision de Vincent du 2026-11-14 : **adoption complète en géré** de `client360-pg` (opérateur Zalando, namespace
`client360`, locataire `exemple`, projet `client360`, dev et prod). Mesuré le même jour : PostgreSQL 17, 2 instances,
`local-path` (dev 10 Gi, prod 40 Gi), base `analytics` possédée par `migrator`, rôles du CR `dbt`, `dlt`, `migrator`, plus
`iris_loader`, `catalog_reader`, `ml_runner`, `mcp_audit_writer`, `feedback_writer`, `bi_*` ; archivage WAL-G vers S3
(Secret `client360-pg-walg-<env>`) ; TLS Spilo auto-signé ; services `-pg`, `-pg-repl` (LoadBalancer en prod, lus par la BI
externe) et six pgbouncer.

Contraintes : le **double run** est en cours, donc RIEN ne change dans le namespace `client360` (CR, CronJobs, base) ; le
cluster doit **apparaître dans graal AVANT la bascule** ; le stockage géré est sur Ceph (`csi-rbd-sc`), jamais `local-path`.

## Décision

1. **Un entrepôt géré de variante `zalando`**, créé par `POST /datawarehouses` (`type: postgresql`, `options.engine: zalando`,
   `options.adopt: {...}`), derrière le drapeau `graal.datawarehouse.managed.adopted-cluster.enabled` (faux par défaut, vrai en
   dev et prod une fois prouvé ; coupé : 501 `feature_disabled` `datawarehouse.adopted-cluster`).
   graal-api crée dans le namespace de l'infrastructure fiable (`graal-client360`) un CR `postgresql.acid.zalan.do` **nouveau**,
   `dw-<sig40>`, sur `csi-rbd-sc`, en **standby** de la source. La source n'est jamais lue ni écrite par graal-api.
2. **Mode de standby : `s3_wal_path`, pas `standby_host`.**

   | Critère | `s3_wal_path` (retenu) | `standby_host` |
   |---|---|---|
   | Identifiants | clés S3 de l'archive WAL-G (lecture) + mots de passe des rôles `postgres` et `standby` de la source | idem pour les rôles, plus le rôle de réplication, sans clés S3 |
   | Réseau | sortie du namespace vers RGW (déjà ouverte pour les sauvegardes) ; AUCUN chemin vers les pods de la source, la NetworkPolicy de `client360` ne bouge pas | exige un accès TCP 5432 du namespace `graal-client360` vers les pods (ou le LB) de la source : NetworkPolicy du namespace `client360` à modifier, interdit pendant le double run |
   | Charge sur la source | aucune (la source archive déjà) | un walsender de plus, et un slot de réplication qui retient du WAL sur la source si le standby est arrêté : risque pour un disque `local-path` de 10 Gi |
   | Retard (lag) | borné par `archive_timeout` + le temps de rejeu (de l'ordre de la minute) | quasi nul |
   | Charge Ceph/RGW | lecture des segments WAL, bornée par le rythme du rejeu, pas d'orage de clés temporaires (une seule paire fixe) | aucune |
   | Bascule | promotion = retrait de `spec.standby` ; la source n'est pas touchée | idem |

   **Correction (2026-11-14, fourche infra)** : `archive_timeout` vaut 1800 s sur la source ; le retard réel va donc jusqu'à
   **30 minutes**, pas « la minute ». Il est accepté : la bascule est planifiée et se fait après l'arrêt des écritures, en
   forçant un `pg_switch_wal()` sur la source (geste de Vincent, lecture seule exclue) puis en attendant le rattrapage.
   L'absence de toute modification du namespace de `client360` et de slot sur la source tranche.
   Paramètres connus de la source (infra) : point d'accès S3 `http://<rgw>:7480` (http clair, style chemin), région
   `fr-par`, chemin WAL `s3://<bucket>/spilo/client360-pg/wal/17` (**déduit, non vérifié**). Le nom du nouveau cluster
   diffère de `client360-pg` (préfixe `dw-`). Le point d'accès http est accepté par la validation (`http` ou `https`, sans
   identifiants dans l'URL).
3. **Mots de passe : repris, pas régénérés.** En standby, l'opérateur ne synchronise pas les rôles : le rejeu du WAL apporte
   le `pg_authid` de la source. Les Secrets `<rôle>.<cluster>.credentials.postgresql.acid.zalan.do` de `postgres` et `standby`
   doivent donc porter les mots de passe de la SOURCE. Le locataire les fournit UNE fois dans un secret de son coffre
   (`adopt.credentials_secret_id`, JSON : `s3_access_key`, `s3_secret_key`, `postgres_password`, `standby_password`,
   `read_only_user`, `read_only_password`) ; graal-api les écrit dans les Secrets Kubernetes du cluster adopté et ne les
   journalise jamais. Rotation : `rotate` (ADR 0113) ne couvre PAS un cluster adopté : le mot de passe de `postgres` reste celui connu du locataire jusqu'à ce que la bascule le change (geste du runbook, risque noté : les runs du locataire joignent le 5432) ; les
   mots de passe des rôles applicatifs (`dbt`, `dlt`, `migrator`, `bi_*`) restent ceux de la source jusqu'à ce que le locataire
   les change : ils font partie de la bascule, pas de l'adoption. L'ancien cluster, lui, garde ses mots de passe : c'est ce qui
   permet un retour arrière.
4. **Consommateurs de la bascule, hors périmètre de l'adoption** : les six pgbouncer (6432) et les LoadBalancers `172.16.1.20`
   et `.21` utilisés par la BI externe pointent sur `client360`. Ils ne sont ni dupliqués ni déplacés par cette décision ;
   leur redirection (ou leur recréation devant le cluster adopté) est un geste de la bascule, avec la remise des
   chaînes de connexion aux jobs et à la BI.
5. **Sauvegardes propres du cluster adopté : différées.** Tant qu'il est standby, il n'a rien à sauvegarder que la source
   n'archive déjà (même archive WAL-G) ; l'archiver d'un standby vers le MÊME préfixe S3 serait dangereux (deux écrivains de
   WAL pour une même timeline). Après la promotion, sa propre archive (préfixe neuf, nouvelle timeline) est un geste de la
   bascule, tracé dans le runbook `docs/runbooks/restauration-postgres.md`. Tant que cette archive n'existe pas, la protection
   des données reste celle de la source.
6. **Gestes sur l'entrepôt.** `stop` met `numberOfInstances` à 0 sur NOTRE CR, `start` à 1 (ou 2 après promotion) ; la source
   n'est jamais touchée. `DELETE` retire notre CR et ses volumes (sémantique de purge explicite des entrepôts gérés,
   ADR 0100) ; la source est hors de portée de graal-api (aucun droit sur `client360`, ses secrets ne sont jamais lus).
7. **Promotion** : `POST /datawarehouses/{id}/promote` (202 ; 409 `DATAWAREHOUSE_NOT_STANDBY` si le cluster n'est pas standby ;
   501 si le drapeau est coupé ; droit `/datawarehouse/edit`). graal-api retire `spec.standby` du CR ; Patroni promeut le
   leader. **Irréversible** (la timeline diverge de la source) et **à faire une fois, à la bascule**, après l'arrêt des écritures
   sur la source. Le pas est asynchrone : l'état se lit par `GET`.
8. **États.** `findStatus` : `starting` tant que le CR n'est pas `Running` ; `running` en standby (lecture seule) comme en
   primaire ; la ligne garde `options.standby` vrai jusqu'à la promotion. Explorable en lecture seule pendant le standby
   par le chemin lecture seule existant (compte `read_only_user` de la source, que le rejeu apporte).
9. **Connexion de projet** (ADR 0108) : la même que celle d'un entrepôt géré, hôte du Service du CR, `sslmode=require` (le
   certificat Spilo est auto-signé : le chiffrement est contrôlé, l'identité du serveur ne l'est pas).

10. **Réglages et immutabilité.** Drapeau `graal.datawarehouse.managed.adopted-cluster.enabled` (env
    `GRAAL_DATAWAREHOUSE_MANAGED_ADOPTED_CLUSTER_ENABLED`, clé de chart `api.adoptedCluster.enabled`) ; namespace de
    l'opérateur pour la NetworkPolicy d'entrée : `graal.datawarehouse.managed.zalando.operator-namespace` (env
    `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_OPERATOR_NAMESPACE`, clé `api.adoptedCluster.operatorNamespace`, défaut
    `postgres-operator`, **non confirmé** sur le cluster). Au `PATCH`, `options.engine` et `options.adopt` sont immutables
    (400 `DATAWAREHOUSE_INVALID`) et `options.standby` appartient au serveur (il ne passe à faux que par `promote`).

## Exceptions assumées et garde-fous (revue sécurité du 2026-11-14)

- `read_only_user` ne peut être ni `postgres`, ni `standby` (refus 400) : graal n'ouvre jamais l'entrepôt en superutilisateur.
- Le pod Spilo n'est pas un workload PSA restricted : jeton du compte de service pour Patroni, exemption Kyverno (PR infra), image
  choisie par l'opérateur (provenance Harbor à confirmer côté infra). Écart accepté, borné au namespace `graal-client360`.
- `s3_endpoint` : tout hôte `http`/`https` est accepté (risque SSRF borné par la NetworkPolicy du namespace) ; une liste blanche
  d'hôtes est à ajouter si l'adoption s'ouvre à d'autres locataires. Les clés S3 du coffre doivent être en lecture seule.
- Drapeau coupé en prod tant que la preuve n'est pas faite ; coupé, seuls la création et `promote` répondent 501.
- La NetworkPolicy est créée avant le CR.

## Conséquences

- Infrastructure de l'exploitant : verbes du Role `graal-scheduler` sur
  `postgresqls.acid.zalan.do` dans `graal-client360`, sortie vers RGW (<passerelle-rgw> en 80/443, <rgw> en 7480) et vers l'API
  Kubernetes pour Patroni, entrée de l'opérateur, exemption Kyverno, quotas ; les clés S3 en lecture sont copiées
  dans un Secret de `graal-client360`.
- Non prouvé à la date de l'ADR : le rejeu complet d'une archive réelle de `client360` (preuve k3d sur un cluster jetable
  seulement), le temps de rattrapage d'une archive de 40 Gi, la promotion sur dev et prod.
- La bascule reste à faire : arrêt des écritures sur la source, attente du rattrapage, `promote`, redirection des pgbouncer
  et des LoadBalancers, mots de passe, archive propre.

## Ce qui ferait changer d'avis

- Un rejeu d'archive réel qui échoue ou dépasse la fenêtre de bascule (retard de plus de 30 min après `pg_switch_wal()`) : repasser à `standby_host`, ce qui exige de rouvrir la NetworkPolicy de `client360` après le double run.
- Un opérateur Zalando qui ne rejoue pas une archive en http clair (point d'accès RGW) : exiger un point d'accès https.
- La fin du double run : l'adoption en place (CR existant repris par graal-api) redevient envisageable et évite la copie.

## Preuves (2026-11-14)

- Tests unitaires : `ZalandoAdoptedClusterTest` (CR en standby sur `csi-rbd-sc`, aucune valeur de secret dans le CR, Secrets nommés pour l'opérateur, correspondance des phases), `ManagedDatabaseManagerTest` (promote : 202 avec le cluster avant la ligne, 409, 400, 501 drapeau coupé, refus sans droit), `ContractStabilityTest` et `OpenApiContractCoverageTest` (0 opération en 404/405).
- Charts : `./deploy/check-charts.sh graal` vert (kubeconform strict, dev, prod).

## Preuves sur les clusters réels (2026-11-15)

| Env | Entrepôt adopté | CR / PVC | État mesuré |
|---|---|---|---|
| dev | `client360-pg` (ebfa0d6a…) | `graal-client360/dw-6bd5e5eb…`, `csi-rbd-sc` | Patroni « Standby Leader, in archive recovery » ; 414 tables, 12 schémas ; dernière transaction rejouée 2026-11-14 18:20 UTC |
| prod | `client360-pg` (5e3f8d59…) | `graal-client360/dw-074a8ab1…`, PVC 40 Gi `csi-rbd-sc` | « standby leader with the lock » ; 422 tables ; rejeu à 00:57 UTC mesuré à 01:32 UTC (≈ 35 min, `archive_timeout` 1800 s) |

Commande : `dev/smoke/client360/dev.py --env <env> --state <état> --adopter` (prod : client `graal-seed` allumé puis
éteint dans la même commande). Source `client360/client360-pg` jamais écrite : ses Secrets sont seulement LUS.
Chemin WAL relu sur les pods de la source (`WAL_BUCKET_SCOPE_PREFIX/SUFFIX` vides) : `s3://<bucket>/spilo/client360-pg/wal/17`.
Opérateur : `postgres-operator` (dev et prod).

Trois défauts trouvés par ce rejeu, corrigés avant la preuve :
- #874 : `options.adopt` sans mixin snake_case, `credentials_secret_id` ignoré (400) ;
- #877 : CR sans `dockerImage`, image de l'opérateur `ghcr.io` refusée par `tenant-guardrails` (CreateFailed) ;
  désormais `api.adoptedCluster.spiloImage` = l'image de la source par le proxy Harbor, même digest ;
- #878 : `dev.py` lisait `state` au lieu de `status`.

## Précision du 2026-12-04 : les réglages qu'un standby doit égaler

Relevé le 2026-11-29 sur dev et prod : la copie adoptée redémarrait PostgreSQL toutes les 30 min. Le CR ne portait que la
version ; la copie partait donc avec les défauts de l'opérateur (`max_connections` = 100), alors que la source en a 300 et
que `pg_controldata` d'un hot standby impose au moins la valeur du primaire. Patroni posait « pending restart » et
l'opérateur, à chaque synchro, appelait `/restart` (`Postgres server successfuly restarted`, journal de l'opérateur). La
réplication avançait (retard de 24 s en prod), mais l'exploration était coupée quelques secondes à chaque redémarrage.

Correctif : `options.adopt.parameters` (ajout au contrat), liste fermée `max_connections`, `max_worker_processes`,
`max_wal_senders`, `max_prepared_transactions`, `max_locks_per_transaction`, entiers seulement, recopiés dans
`spec.postgresql.parameters`. `dev.py --adopter` les lit sur le CR source (lecture seule). Aucun autre réglage ne passe de
la requête au CR.

Vérifié le 2026-12-08 (api 3f3eb33a) : les deux copies ont été recréées avec `spec.postgresql.parameters.max_connections: "300"`.
En dev (4efe3b68), aucun redémarrage en 31 min ; en prod (f62e1ab2), aucun en 30 min (un seul `postmaster pid=`, aucun
« Pending restart », aucun `/restart` de l'opérateur). Les deux sont standby leaders et voient les tables des marts (135 en dev,
134 en prod). Le retard de rejeu suit le rythme d'archivage de la source : 18 min en dev et 42 min en prod à 21:40 UTC, heure
creuse. La reprise est passée par un script qui lit les seuls Secrets Kubernetes d'client360 (session Infisical expirée) ;
`dev.py --adopter` reste la voie normale.

## Précision du 2026-12-10 : des namespaces clients nommés

À la bascule, les consommateurs de la source (pgbouncer, cube, MCP, application web) vivent dans un autre namespace du MÊME cluster Kubernetes : la NetworkPolicy du cluster adopté ne les admettait pas. Décision de Vincent : graal ouvre la copie adoptée à des namespaces **nommés**. `options.adopt.client_namespaces` (au plus 5 noms DNS-1123) ajoute, pour chacun, un pair `namespaceSelector kubernetes.io/metadata.name` (tous ses pods) sur le port 5432 seulement, jamais 8008. Refusés : `kube-*`, `default`, le namespace de la plateforme et celui des runs, les doublons. Modifiable après adoption par PATCH JSON de `/options/adopt/client_namespaces` (droit `/datawarehouse/edit`) : la NetworkPolicy est réécrite avant la ligne, le cluster n'est pas recréé ; rien d'autre d'`options.adopt` ne se patche. Le garde-fou de confiance existe déjà : l'adoption exige une infrastructure `trusted`, `private` et à namespace propre (`RelayedWorkloads.managedDatabaseRefusal`). Non vérifié : l'effet sur un CNI réel (k3d/prod).

## Rejouée le 2026-12-10, annulée le 2026-12-11

La bascule a été rejouée en dev puis en prod le 2026-12-10, puis annulée le 2026-12-11 sur décision de Vincent (double
run graal en lancement manuel seulement). Mesures et écarts : `DiametralGroup/lacydon-deploy`,
`docs/handoff/bascule-insights360.md`. Ce qui touche cette décision :

- **Promotion vérifiée** : rattrapage en moins de 20 s après `pg_switch_wal()`, `POST /promote` en 202, `standby: false`.
  En dev, `UpdateFailed` transitoire (~18 min) : l'opérateur tente `ALTER ROLE` pendant la seconde où la base est encore
  en lecture seule ; il repasse `Running` seul.
- **Sauvegardes** : un cluster promu n'archive rien sans identité S3 propre (l'opérateur fournit un bucket sans clés ;
  0 WAL archivé, ~2 000 échecs en une nuit). `options.adopt.backup_secret` (2026-12-11) branche le Secret
  `<cluster>-walg-<env>` du rôle `postgres-walg-bucket` de la plateforme, après avoir vérifié qu'il existe. Il doit être
  posé **avant** le `promote`.
- **Irréversible, confirmé** : une copie promue ne redevient pas standby. Les copies de la bascule annulée sont arrêtées,
  volumes gardés (`insights360-pg-bascule-2026-12-10`) ; la prochaine bascule repart d'une nouvelle adoption.

## Non vérifié

- ~~La promotion et le rattrapage après `pg_switch_wal()`~~ : vérifiés le 2026-12-10 (dev et prod).
- ~~L’exploration en lecture seule pendant le standby~~ : prouvée le 2026-11-16 (dev et prod, `/tables` et `/queries` en 200, `pg_is_in_recovery() = true`) ; compte `bi_groupe`, `catalog_reader` ne lisant aucune ligne.
- Le temps de rattrapage d'une interruption longue du rejeu.

## Ce qui reste pour la bascule

Arrêt des écritures sur la source, `pg_switch_wal()`, attente du rattrapage, `promote` ; redirection des pgbouncer et des LoadBalancers ; mots de passe applicatifs ; archive propre du cluster adopté.

## Addendum du 2026-12-16 — majeure par défaut et montée

- **La majeure d'un cluster adopté suit celle de sa source** : `adopt.source_version` si elle est donnée, sinon celle que porte
  `adopt.s3_wal_path` (`…/wal/17`, le chemin de Spilo), sinon `graal.datawarehouse.managed.zalando.default-version` (18). Deux
  majeures qui se contredisent sont refusées en 400 : un standby de 18 sur une archive de 17 ne démarrerait jamais. Le défaut ne
  vaut donc que pour une archive sans majeure lisible.
- **Montée d'un cluster promu** : `POST /datawarehouses/{id}/upgrade` patche `spec.postgresql.version` et `spec.dockerImage` ;
  l'opérateur fait le `pg_upgrade`. Voir l'addendum de l'[ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) et le runbook
  [`montee-majeure-postgresql.md`](../runbooks/montee-majeure-postgresql.md).
