# Runbook — sauvegarde et restauration de PostgreSQL (graal)

**Portée** : le cluster Zalando `graal-postgres-cluster` (bases `graal`, `keycloak`, `mlflow`),
chart `deploy/postgres`. **Rédigé le 2026-10-02**, preuve rejouée le même jour
(`dev/k3d/pitr/preuve-restauration.sh`, §5). Revue d'origine : `docs/revue/2026-09-28.md`
§2.4.5 et R3.4.

## 0. Les chiffres, et ce qu'ils valent

| Mesure | Valeur | D'où elle vient | Ce qu'elle ne dit pas |
|---|---|---|---|
| **RPO** (données validées perdues si le volume disparaît) | **≤ 5 min** (300 s) ; mesuré **36,2 s** et **261,5 s** (pire cas : écriture juste après un changement de segment) | `archive_timeout: 300s` (`deploy/postgres/values.yaml`) — PostgreSQL force le changement de segment 300 s après le **précédent**, pas après l'écriture. Mesure : commit d'une ligne → son WAL dans le bucket, sans `pg_switch_wal()`. Run précédent : 38,7 s et 242,7 s | Sous charge, un segment de 16 MiB se remplit avant 5 min : le RPO baisse. Il ne couvre PAS une perte du RGW lui-même (Ceph mono-nœud, sauvegardes co-localisées : la configuration de l'exploitant §5) |
| **RTO** (de « on restaure » à « le clone accepte les écritures ») | **32,0 s** mesurés sur k3d (run précédent : 37,3 s) | chrono : `kubectl apply` du clone → maître du clone hors recovery, contenu vérifié | Base de quelques Mo. Le RTO croît avec la taille du base backup **et** le volume de WAL à rejouer depuis lui (jusqu'à 24 h de WAL avec un base backup quotidien). Ne comprend ni la PR, ni la revue, ni la sync manuelle de prod, ni la bascule des applications (§4) |
| **Fenêtre de reprise** (jusqu'où on peut remonter) | prod **7 jours**, dev **3 jours** | `backup.retain` × `backup.schedule` quotidien (02:00 UTC) | Spilo garde au moins `retain` base backups **et** tout ce qui a moins de `retain` jours (`/scripts/postgres_backup.sh`) : la fenêtre réelle est ≥ annoncée, jamais moindre |

⚠️ **Ces chiffres supposent l'identité WAL-G PROPRE à graal** (`walgSecretName`, posé par
graal#22 le 2026-10-02 : bucket et Secret `graal-postgres-cluster-walg-{dev,prod}`). Sans elle, la
base archive dans le bucket PARTAGÉ avec une clé visible en clair dans le spec du pod,
et **la restauration décrite ici est impossible** : le `pod-config` partagé ne fournit aucune
variable `CLONE_AWS_*`, et le chart refuse de rendre un clone sans identifiants (message explicite).

## 1. L'identité WAL-G propre à graal — et la vérifier après chaque sync

Depuis graal#22 (2026-10-02), `values-{dev,prod}.yaml` posent `walgSecretName:
graal-postgres-cluster-walg-<env>`. Bucket, utilisateur RGW (quota 100G) et Secret ont été créés
**hors git** par le rôle Ansible la configuration de l'exploitant ; le chart
les consomme en `spec.env` / `secretKeyRef` et ne les possède pas. L'environnement est dans le nom
parce que le cluster porte le même nom des deux côtés et que Spilo écrit au même chemin
`spilo/graal-postgres-cluster/wal/17` : un bucket commun serait écrasé, pas partagé.

Ce même Secret sert au clone (§3) : il ouvre le bucket de graal, et seulement lui.

### 1.a Vérifier — après la sync de dev (auto) et après CHAQUE sync de prod (Vincent)

Dans cet ordre, `<env>` = `dev` puis `prod` :

```bash
# 1. le pod lit le Secret, et AUCUNE clé S3 n'est plus en clair dans son spec
kubectl --context <env> -n graal get pod graal-postgres-cluster-0 -o json | python3 -c '
import json,sys; p=json.load(sys.stdin)
for e in p["spec"]["containers"][0]["env"]:
    if e["name"] in ("WAL_S3_BUCKET","AWS_ACCESS_KEY_ID","AWS_SECRET_ACCESS_KEY","BACKUP_SCHEDULE","BACKUP_NUM_TO_RETAIN"):
        print(e["name"], "secretKeyRef" if "valueFrom" in e else ("EN CLAIR !!" if "KEY" in e["name"] else e["value"]))'
#    attendu : trois secretKeyRef, BACKUP_SCHEDULE 00 02 * * *, BACKUP_NUM_TO_RETAIN 3 (dev) / 7 (prod)
# 2. WAL-G vise le bucket de graal
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  cat /run/etc/wal-e.d/env/WALG_S3_PREFIX
#    → s3://graal-postgres-cluster-walg-<env>/spilo/graal-postgres-cluster/wal/17
# 3. FORCER un base backup juste après la première bascule : le nouveau bucket est vide,
#    donc AUCUNE restauration n'est possible avant ce geste
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'PGHOST=/var/run/postgresql PGUSER=postgres envdir /run/etc/wal-e.d/env \
   /scripts/postgres_backup.sh /home/postgres/pgdata/pgroot/data'
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'envdir /run/etc/wal-e.d/env wal-g backup-list'
# 4. l'archivage tient : failed_count reste à 0, archived_count monte
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  psql -U postgres -tAc "select archived_count, failed_count, last_archived_wal, last_archived_time from pg_stat_archiver"
```

Sans `PGHOST`, wal-g vise le pooler ; sans `PGUSER`, un rôle `root` qui n'existe pas
(la configuration de l'exploitant) — c'est aussi ce qui a fait échouer le premier run de la
preuve (`Recovery state unknown`).

Si `failed_count` monte : le Secret est faux ou le bucket inatteignable. **Revenir à
`walgSecretName: ""`** (le pod repasse sur le `pod-config` partagé et archive de nouveau) le
temps de chercher — un archivage arrêté remplit `pg_wal`, puis le PVC, puis arrête PostgreSQL.

Un `UpdateFailed … cannot execute ALTER ROLE in a read-only transaction` juste après le
redémarrage est **transitoire** :
`kubectl --context <env> -n graal annotate postgresql graal-postgres-cluster resync="$(date +%s)" --overwrite`.

### 1.b Hors de ce dépôt

- **La clé partagée a été exposée** : la faire tourner côté plateforme une fois
  **tous** les clusters basculés — retirer graal ne la rend pas secrète.
- Ajouter graal à la configuration de l'exploitant (restauration quotidienne du dernier base
  backup + heartbeat) : sans lui, une sauvegarde qui cesse ne se voit qu'au jour de la restauration.
- Le Secret WAL-G n'est **pas** dans Infisical : il vit seulement dans le namespace, créé à la
  main depuis la sortie du rôle Ansible. Sa rotation est un nouveau passage du rôle puis un
  `kubectl apply` du manifeste produit — pas un changement de coffre.

## 2. Choisir l'instant de restauration T

T est en **UTC, RFC 3339 avec décalage** : `2026-10-02T09:41:00+00:00`. Sans décalage,
l'opérateur refuse le CR.

Bornes — T doit être **après la fin du plus ancien base backup** et **avant le dernier WAL
archivé** :

```bash
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'envdir /run/etc/wal-e.d/env wal-g backup-list --detail'          # colonne finish_time
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  psql -U postgres -tAc "select last_archived_time from pg_stat_archiver"
```

Un T postérieur au dernier WAL archivé fait **échouer** la restauration
(`recovery ended before configured recovery target was reached`) — c'est voulu par PostgreSQL
17, pas un défaut. Si la source est encore vivante, forcer l'archivage avant de choisir T :
`psql -U postgres -c "select pg_switch_wal()"`.

Pour une erreur logique (migration ratée, `DELETE` de trop), T = quelques secondes **avant**
l'erreur : la retrouver dans les journaux de graal-api ou de PostgreSQL
(`log_min_duration_statement`, journaux Loki du pod).

## 3. Restaurer dans un CLONE (git + ArgoCD — jamais `kubectl apply` en prod)

Le clone est un **autre** cluster (`graal-postgres-restore`) rendu par une **autre** release du
même chart. L'opérateur n'applique `clone:` qu'à la création : réécrire le CR vivant ne
restaure rien. La source n'est **pas touchée**.

### 3.a La PR

1. `deploy/postgres/values-restauration.yaml` : renseigner `clone.timestamp: "<T>"`.
2. Créer l'Application `postgres-restore` dans le dépôt de déploiement de l'exploitant (dev ou prod) :

   ```yaml
   app:
     name: postgres-restore
     repoURL: "https://github.com/graalsystems/lacydon.git"
     path: "deploy/postgres"
     targetRevision: main
     helm:
       valueFiles:
         - values-<env>.yaml
         - values-restauration.yaml
       releaseName: graal-postgres-restore
   ```
3. `deploy/check-charts.sh` vert (il rend déjà `values-restauration.yaml`).
4. **Prod seulement — le quota.** Le namespace prod est à **8,00 CPU de limites sur 8**
   (`deploy/check-quota.py`, 2026-10-02) : le clone (500m) serait refusé à l'admission,
   Application `Synced`, pod absent. Dans la même PR, passer `instances: 1` dans
   `deploy/postgres/values-prod.yaml` (libère 1,5 CPU) — la réplique sur `local-path` isole la
   charge, elle n'apporte pas de haute disponibilité (la configuration de l'exploitant §7). La remettre
   à 2 dans la PR de retrait (3.d). Mesuré le 2026-10-02 avec `deploy/check-quota.py` sur le rendu
   des trois charts prod + la release de restauration : **8,50 / 8 CPU et 16,09 / 16 Gi** sans ce
   geste (refusé), **7,00 / 8 CPU et 13,1 / 16 Gi** avec.

### 3.b La sync, et le chrono

Dev : automatique (≤ 3 min pour que l'ApplicationSet voie le fichier). Prod : **Vincent** synchronise
`graal-postgres-restore-prod` dans ArgoCD, après `graal-postgres-prod` si le quota a été touché.
Le clone ne demande **aucun** nouveau Secret : il lit le bucket de la source avec `walgSecretName`
(variables `CLONE_*` posées par le chart) et archive ses propres WAL dans ce même bucket, sous
`spilo/graal-postgres-restore/`.

```bash
kubectl --context <env> -n graal get postgresql graal-postgres-restore -w     # → Running
kubectl --context <env> -n graal logs graal-postgres-restore-0 -c postgres -f \
  | grep -E 'clone_with_wale|recovery stopping|selected new timeline|ERROR'
```

### 3.c Vérifier AVANT de s'en servir

```bash
P="kubectl --context <env> -n graal exec graal-postgres-restore-0 -c postgres -- psql -U postgres"
$P -tAc "select pg_is_in_recovery()"                      # f : recovery terminée, maître
$P -d graal -tAc "select count(*) from s_system.databasechangelog"   # Liquibase a des lignes
$P -d keycloak -tAc "select count(*) from realm"          # les realms sont là
# et LA donnée qui motive la restauration : présente si elle date d'avant T, absente sinon
```

Le journal doit porter `recovery stopping before commit of transaction …, time <juste après T>`.

### 3.d Ensuite — deux issues

- **Extraire** (erreur logique, la source est saine) : `pg_dump` des tables concernées depuis le
  clone, réimport dans la source, puis retrait du clone.
- **Promouvoir** (la source est perdue) : faire pointer les applications sur le clone —
  `wiring.postgresCluster: graal-postgres-restore` dans `deploy/graal/values-<env>.yaml` **et**
  `keycloak.postgresCluster` dans `deploy/keycloak/values-<env>.yaml` (les Secrets d'identifiants
  sont ceux que l'opérateur a générés pour le clone : `<user>.graal-postgres-restore.credentials…`).
  Le clone archive déjà dans le même bucket, sous `spilo/graal-postgres-restore/` : ses
  sauvegardes repartent d'elles-mêmes (forcer un base backup, §1.a point 3).

**Retrait** : retirer le fichier du dépôt de déploiement de l'exploitant ne retire **pas** l'Application
(`applicationsSync: create-update`), et le CR porte `Prune=false`. Supprimer le CR
`graal-postgres-restore` depuis l'interface ArgoCD (prod : **Vincent**), puis le PVC
`pgdata-graal-postgres-restore-0`.

## 4. Ce qui n'est PAS couvert

| # | Trou | Conséquence |
|---|---|---|
| 1 | **Ceph mono-nœud** : les sauvegardes vivent sur le même châssis que le RGW | une perte du nœud de stockage emporte base ET sauvegardes. Seul un `pg_dump -Fc` hors cluster survit (la configuration de l'exploitant §5) |
| 2 | **graal n'est pas dans `pg-backup-sentinel`** | aucune alerte si l'archivage cesse ; à ajouter après §1 (geste infra) |
| 3 | Le RGW Ceph n'est pas exercé par la preuve k3d (MinIO à la place), ni le Secret réel | même nom, mêmes trois clés que le Secret du rôle Ansible ; §1.a est la vérification qui couvre ce maillon en vrai |
| 4 | La preuve tourne sans PSA restricted ni Kyverno `spilo-restricted` | sans rapport avec la sauvegarde ; la mutation est prouvée par ailleurs (`dev/k3d/platform/up.sh`) |
| 5 | L'endpoint `http://<rgw>:7480` du clone est celui du `pod-config` **dev** (et de la configuration de l'exploitant) | celui de **prod** n'a pas été relu (opérateur prod hors GitOps) ; à vérifier au premier passage en prod : `kubectl --context prod -n postgres-operator get cm pod-config -o jsonpath='{.data.AWS_ENDPOINT}'` |

## 5. La preuve, et comment la rejouer

```bash
dev/k3d/pitr/preuve-restauration.sh          # ~8 min 30 s (505 s mesurés), détruit son cluster à la fin
KEEP=1 dev/k3d/pitr/preuve-restauration.sh   # le garde pour enquêter
```

Cluster k3d **`graal-pitr`**, distinct de `k3d-graal` (que d'autres sessions utilisent),
kubeconfig isolé, rien d'écrit dans `~/.kube/config`. Mêmes images que dev (opérateur Zalando
**v1.14.0**, `spilo-17:4.0-p3`), `pod-config` aux **14 clés de dev** (relevées le 2026-10-02,
endpoint et identifiants remplacés par un MinIO local), CR `postgresql` = **rendu du chart**.

Run du 2026-10-02 :

```
[09:21:27] cluster k3d-graal-pitr (kubeconfig isolé : <PITR_WORK>/kubeconfig)
[09:23:07] images importées
[09:23:14] MinIO : buckets postgresql-staging (partagé) et graal-postgres-cluster-walg-dev (graal), un utilisateur chacun
[09:23:30] opérateur Zalando v1.14.0 (chart 1.15.1)
[09:23:30] CR graal-postgres-cluster appliqué (rendu du chart, values-dev.yaml)
[09:23:57] cluster graal-postgres-cluster : Running, maître prêt
  spec du pod : WAL_S3_BUCKET x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
  spec du pod : AWS_ACCESS_KEY_ID x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
  spec du pod : AWS_SECRET_ACCESS_KEY x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
[09:23:58] WALG_S3_PREFIX=s3://graal-postgres-cluster-walg-dev/spilo/graal-postgres-cluster/wal/17  BACKUP_NUM_TO_RETAIN=3  BACKUP_SCHEDULE='00 02 * * *'  archive_timeout=5min
[09:23:59] ligne A écrite ; base backup forcé (le script du cron de Spilo, rétention comprise)
    2026-10-02 09:23:59.746 - /scripts/postgres_backup.sh - producing a new backup
    INFO: 2026/10/02 09:24:03.270006 Wrote backup with name base_000000010000000000000002 to storage default
    2026-10-02 09:24:03.461 - /scripts/postgres_backup.sh - No backups older than 3 days found, not deleting any
[09:24:03] base backups vus par la boucle de rétention de Spilo : 1 (0 = le bug de parsing de spilo-16)
[09:24:09] ligne B écrite ; T=2026-10-02T09:24:06+00:00 ; ligne C écrite après T (WAL 000000010000000000000003)
    source : 1|A-avant-basebackup|2026-10-02 09:23:59.410717+00
    source : 2|B-apres-basebackup-avant-T|2026-10-02 09:24:04.209222+00
    source : 3|C-apres-T|2026-10-02 09:24:08.842535+00
[09:24:09] attente de l'archivage NATUREL du WAL de C (borné par archive_timeout=5min)…
[09:24:47] pg_stat_archiver : archived=6 failed=0 last=000000010000000000000004.00000028.backup — RPO MESURÉ (base calme) : 36.2 s
[09:24:48] bucket partagé : 0 objet(s) ; bucket graal : 12 objet(s) de base backup, 6 WAL
[09:24:49] identité partagée → bucket graal : REFUSÉ ; identité graal → bucket partagé : REFUSÉ
      clone:
        cluster: "graal-postgres-cluster"
        timestamp: "2026-10-02T09:24:06+00:00"
      # `spec.env` SURCHARGE le `pod-config` global de l'opérateur, et c'est la seule
[09:24:49] CR graal-postgres-restore appliqué (clone de graal-postgres-cluster à 2026-10-02T09:24:06+00:00) — chrono lancé
[09:25:21] clone graal-postgres-restore prêt — RTO MESURÉ (apply → maître accepte les écritures) : 32.0 s
    clone  : 1|A-avant-basebackup|2026-10-02 09:23:59.410717+00
    clone  : 2|B-apres-basebackup-avant-T|2026-10-02 09:24:04.209222+00
    log clone : 2026-10-02 09:25:11.536 UTC,"starting point-in-time recovery to 2026-10-02 09:24:06+00"
    log clone : 2026-10-02 09:25:13.051 UTC,"recovery stopping before commit of transaction 947
    log clone : 2026-10-02 09:25:14.322 UTC,"selected new timeline ID: 2"
    log clone : 2026-10-02 09:25:14.564 UTC,"archive recovery complete"
[09:25:22] PREUVE : A (base backup) présente, B (WAL seuls) présente, C (après T) ABSENTE
[09:25:22] ligne D écrite (WAL 000000010000000000000005), juste après l'archivage de 000000010000000000000004.00000028.backup — attente…
[09:29:48] RPO MESURÉ, pire cas : 261.5 s (borne : archive_timeout=5min depuis le changement de segment précédent)
RESULTAT rpo_s=36.2 rpo_pire_s=261.5 rto_s=32.0 T=2026-10-02T09:24:06+00:00 backups=12 wal=6
[09:29:48] destruction du cluster k3d-graal-pitr
DUREE_TOTALE_S=505 rc=0
```
