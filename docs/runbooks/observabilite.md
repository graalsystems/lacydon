# Runbook — alertes de graal

**Date** : 2026-10-19 · **Statut** : fiches de diagnostic, **non rejouées sur un incident réel** ·
**Source des règles** : [`deploy/graal/observability/rules.yaml`](../../deploy/graal/observability/rules.yaml)

Une section par alerte : ce qu'elle veut dire, quoi regarder, quoi faire. Le `runbook_url` de
chaque règle vise l'ancre de sa section ; `deploy/check-rules.py` refuse une règle dont l'ancre
n'existe pas ici. **Ajouter une alerte = ajouter sa section**, sous le même titre que son nom.

| Alerte | Gravité | Groupe | Série(s) |
|---|---|---|---|
| [GraalApiHighErrorRate](#graalapihigherrorrate) | warning | `graal-api` | `http_server_requests_seconds_count` |
| [GraalApiSlowP95](#graalapislowp95) | warning | `graal-api` | `http_server_requests_seconds_bucket` (*) |
| [GraalR2dbcPoolPending](#graalr2dbcpoolpending) | warning | `graal-api` | `r2dbc_pool_pending_connections` |
| [GraalAuditActionsLost](#graalauditactionslost) | **critical** | `graal-api` | `graal_audit_actions_total` |
| [GraalNoLeader](#graalnoleader) | **critical** | `graal-runs` | `graal_cluster_leader` (*) |
| [GraalRunWatcherNoWatch](#graalrunwatchernowatch) | warning | `graal-runs` | `graal_run_watcher_watches` (*) |
| [GraalRunsFailureRateHigh](#graalrunsfailureratehigh) | warning | `graal-runs` | `graal_runs_finished_total` (*) |
| [GraalKubernetesApi5xx](#graalkubernetesapi5xx) | warning | `graal-runs` | `graal_k8s_api_requests_total` (*) |
| [GraalUsageSamplingFailing](#graalusagesamplingfailing) | warning | `graal-runs` | `graal_metrics_sampl*` |
| [GraalNotificationDeliveryFailing](#graalnotificationdeliveryfailing) | warning | `graal-runs` | `graal_notifications_deliveries_total` (*) |

(*) Série **annoncée**, pas encore émise au 2026-10-19 (catalogue de métriques en cours). Tant
qu'elle n'existe pas, l'expression est vide et l'alerte **muette** : aucune fausse alerte, mais
aucune protection non plus. `deploy/check-rules.py` tient la liste (existantes / annoncées).

`critical` = quelqu'un agit **maintenant**, hors heures comprises ; `warning` = **cette semaine**
(règle de qualité des alertes de l'exploitant). Une alerte qui sonne en permanence est un
défaut : corriger la cause, ou poser un **silence avec expiration** qui cite le ticket.

## Où sont les signaux

| Signal | Installation de référence | Local |
|---|---|---|
| Métriques, tableaux de bord | Grafana de la plateforme, dossier **graal** : « graal — plateforme », « graal — runs » | `docker compose -f dev/compose.yaml --profile observability up -d lgtm` (INSTALL.md « Observabilité ») |
| Journaux | Loki : `{namespace="graal", container="api"}` (stdout, collecté par Alloy) | `docker logs` / la console du processus |
| État des pods | `kubectl --context <dev\|prod> -n graal get pods -o wide` | — |
| Événements | `kubectl --context <ctx> -n graal get events --sort-by=.lastTimestamp \| tail -30` | — |

Les alertes de graal ne sont **évaluées chez l'exploitant que lorsque leurs groupes sont copiés**
dans la configuration de l'exploitant (un seul VMRule par périmètre vmalert). Le chart les rend
lui-même seulement hors de la plateforme de l'exploitant (`monitoring.rules.enabled: true`).

## GraalApiHighErrorRate

**Ce que ça veut dire.** Plus de 5 % des réponses de graal-api sont des 5xx pendant 10 min, avec
au moins 3 requêtes/min. Les **501** sont exclus : `feature_disabled` est la réponse voulue d'une
fonction coupée (contrat REST), pas une panne.

**Quoi regarder.**
1. Tableau « graal — plateforme », panneau **Erreurs 5xx par route** : une route ou toutes ?
   Une seule route = un défaut applicatif ; toutes = une dépendance (base, Keycloak, S3).
2. Statut : `500` = exception non traitée ; `503` = `DATABASE_BUSY` (verrou ou pool, voir
   [GraalR2dbcPoolPending](#graalr2dbcpoolpending)) ; `504` = `DATABASE_TIMEOUT`.
3. Loki : `{namespace="graal", container="api"} |= "ERROR"` sur la fenêtre de l'alerte — le
   `traceId` de la ligne relie l'erreur à la requête.
4. Un déploiement récent ? `kubectl --context <ctx> -n graal rollout history deploy/graal-api`.

**Quoi faire.** Un déploiement fautif : revenir à l'image précédente **par git** (valeurs du
digest) puis sync ArgoCD — en prod, c'est Vincent qui synchronise. Une dépendance : traiter la
dépendance (PostgreSQL, Keycloak, RGW), l'alerte retombe seule.

## GraalApiSlowP95

**Ce que ça veut dire.** Le p95 de graal-api dépasse 2 s pendant 15 min, **hors** routes longues
par construction : `…/logs` (long-polling `X-Cursor`), `/push` (WebSocket), `/agent-activity/stream`
(SSE). Exige l'histogramme `http_server_requests_seconds_bucket` (percentiles-histogram de Boot) :
sans lui, l'alerte est muette.

**Quoi regarder.**
1. « graal — plateforme », **p95 par route (top 10)** : une route lente ou un ralentissement
   général ? Sans histogramme, le panneau **Latence moyenne par route** reste disponible.
2. Lenteur générale : **Pool R2DBC** (attente de connexion), **CPU du processus**, **Pauses GC**,
   et le throttling CPU du pod dans le tableau Kubernetes de la plateforme.
3. Une route : la requête SQL ou l'appel externe qu'elle fait (Keycloak, API Kubernetes, S3) —
   les traces OpenTelemetry si un collecteur est configuré (`api.otel.endpoint`).

**Quoi faire.** Une nouvelle route longue par nature (flux, long-polling) : l'ajouter à
l'exclusion de la règle **et** des panneaux, dans la même PR. Sinon, traiter la cause trouvée ;
la limite CPU du conteneur (`api.resources`) se relève dans le quota du namespace
(`deploy/check-quota.py`).

## GraalR2dbcPoolPending

**Ce que ça veut dire.** Sur une réplique, des requêtes **attendent** une connexion PostgreSQL
depuis 5 min. Au-delà de `spring.r2dbc.pool.max-acquire-time`, elles rendent 503
`DATABASE_BUSY`.

**Quoi regarder.**
1. « graal — plateforme », **Pool R2DBC** : acquises = plafond ? Les connexions sont tenues par
   des requêtes lentes, ou par un verrou.
2. Côté base (pod `graal-postgres-cluster-0`) : `select pid, state, wait_event_type, now()-query_start, left(query,80) from pg_stat_activity where datname='graal' order by 4 desc;`
   — une migration, un `VACUUM FULL`, une transaction restée ouverte ?
3. `statement_timeout` (30 s) et `lock_timeout` (5 s) bornent une requête : une attente durable
   veut dire **beaucoup** de requêtes, pas une seule.

**Quoi faire.** Terminer la session bloquante si elle est identifiée (`pg_terminate_backend`)
après avoir noté sa requête ; sinon augmenter le pool (`spring.r2dbc.pool.max-size`) seulement si
PostgreSQL a la marge (`max_connections`, toutes répliques comprises).

## GraalAuditActionsLost

**Ce que ça veut dire.** Au moins une action n'a **pas** été écrite au journal d'audit en 15 min
(`graal_audit_actions_total{outcome="lost"}`). L'action a eu lieu ; sa trace manque. C'est une
exigence de traçabilité, d'où `critical`.

**Quoi regarder.**
1. Loki : `{namespace="graal", container="api"} |~ "(?i)audit"` autour de l'heure — l'exception
   d'écriture dit pourquoi (base indisponible, contrainte, file pleine).
2. « graal — plateforme », **Journal d'audit** : pertes isolées ou continues ? Corrélées à une
   indisponibilité de la base (**Pool R2DBC**) ?

**Quoi faire.** Rétablir la cause (le plus souvent la base). Puis **consigner la fenêtre de
perte** (début, fin, nombre de lignes perdues lu sur le compteur) dans le ticket d'incident : le
journal d'audit ne sait pas la reconstituer.

## GraalNoLeader

**Ce que ça veut dire.** Pour un verrou de coordination (`graal_cluster_leader{name}`), **aucune**
réplique de graal-api n'est leader depuis 5 min. L'élection repose sur un verrou consultatif de
session PostgreSQL (`PostgresLeaderElection`) : sans leader, plus rien ne suit les runs, ne
déclenche les workflows planifiés ni ne relève l'usage.

**Quoi regarder.**
1. Les répliques tournent-elles ? `kubectl --context <ctx> -n graal get pods -l app=graal-api`.
2. Loki : `{namespace="graal", container="api"} |~ "(?i)leader"` — perte de la connexion JDBC
   dédiée, `pg_try_advisory_lock` en échec.
3. La base répond-elle ? (pod `graal-postgres-cluster-0`, `patronictl list`).

**Quoi faire.** Base indisponible : la rétablir, l'élection reprend seule au tour suivant (5 s).
Base saine mais aucun leader : redémarrer **une** réplique (`kubectl rollout restart` en dev ;
en prod, par Vincent) et relever l'erreur dans les journaux avant.

## GraalRunWatcherNoWatch

**Ce que ça veut dire.** Un leader est élu, mais il n'a **aucun** watch ouvert sur les
infrastructures Kubernetes depuis 10 min : les runs lancés ne changent plus d'état (restent
« en cours »), sans erreur visible.

**Quoi regarder.**
1. Une infrastructure Kubernetes est-elle déclarée ? Sur une installation neuve sans
   infrastructure, 0 watch est **normal** : poser un silence avec expiration.
2. « graal — plateforme », **Appels à l'API Kubernetes** : 401/403 (droit de `graal-api` sur
   `graal-run`, `deploy/install/graal-run-rbac.yaml`) ou 5xx ([GraalKubernetesApi5xx](#graalkubernetesapi5xx)).
3. Loki : `{namespace="graal", container="api"} |~ "(?i)watch"` sur le pod leader.

**Quoi faire.** Droits manquants : réappliquer le RBAC de `graal-run` (geste d'administrateur,
INSTALL.md §3). Sinon, redémarrer la réplique leader : le suivant relit les infrastructures au
passage de relais.

## GraalRunsFailureRateHigh

**Ce que ça veut dire.** Plus de 50 % des runs terminés sur la dernière heure ont échoué, sur
plus de 10 runs/h. Un échec isolé est l'affaire de l'utilisateur ; un échec **massif** est
presque toujours la plateforme (image, quota, stockage, droits).

**Quoi regarder.**
1. « graal — runs », **Échecs par type** : un type (spark, python…) ou tous ?
2. Un type : son image de runtime (`api.runtimeImages`) vient-elle de changer ? Les pods de
   `graal-run` : `kubectl --context <ctx> -n graal-run get pods --field-selector=status.phase=Failed`.
3. Tous : quota de `graal-run` (`kubectl -n graal-run describe resourcequota`), stockage S3,
   événements `FailedCreate` / `ImagePullBackOff`.

**Quoi faire.** Revenir sur l'image de runtime fautive (par git) ; relever un quota par la PR
la plateforme hôte ; prévenir les utilisateurs concernés si leurs runs doivent être relancés.

## GraalKubernetesApi5xx

**Ce que ça veut dire.** Plus de 5 % des appels de graal-api à l'API Kubernetes rendent 5xx
pendant 10 min. Lancement des runs, watches et relevé d'usage en dépendent.

**Quoi regarder.**
1. « graal — plateforme », **Appels à l'API Kubernetes** : quel verbe ?
2. L'API Kubernetes elle-même (tableaux de la plateforme, dossier Platform) : un incident du
   plan de contrôle touche tous les locataires — ce n'est alors pas à graal d'agir.
3. `metrics.k8s.io` (verbe `get` sur les métriques de pods) : un metrics-server absent rend 503.

**Quoi faire.** Incident plateforme : suivre l'incident plateforme, rien à faire côté graal.
metrics-server seul : voir [GraalUsageSamplingFailing](#graalusagesamplingfailing).

## GraalUsageSamplingFailing

**Ce que ça veut dire.** Le relevé d'usage CPU/mémoire des pods de `graal-run`
(`metrics.k8s.io`, toutes les 30 s par défaut) échoue **sans aucun succès** depuis 15 min.
L'onglet Usage et la facturation à l'usage n'ont plus de données pour cette période.

**Quoi regarder.**
1. `kubectl --context <ctx> top pods -n graal-run` : metrics-server répond-il ?
2. Loki : `{namespace="graal", container="api"} |~ "(?i)sampl"` — 403 (droit `get` sur
   `pods.metrics.k8s.io` dans `graal-run`) ou 503 (metrics-server).

**Quoi faire.** Rétablir metrics-server (plateforme) ou le droit manquant (RBAC de `graal-run`).
La période sans relevé ne se rattrape pas : la consigner si elle touche une facturation.
Pour couper volontairement le relevé : `api.metrics.sampling.enabled: "false"`.

## GraalNotificationDeliveryFailing

**Ce que ça veut dire.** Des notifications d'un canal (`channel` : courriel, webhook…) échouent
en continu depuis 15 min. Les utilisateurs ne sont plus prévenus de la fin de leurs runs.

**Quoi regarder.**
1. « graal — runs », **Envois par canal et issue** : un canal ou tous ?
2. Courriel : le relais SMTP (SendGrid chez l'exploitant) — Loki
   `{namespace="graal", container="api"} |~ "(?i)mail|smtp"` ; l'egress vers le relais est une
   règle `fqdnEgress` de la plateforme hôte.
3. Webhook : l'URL du destinataire répond-elle ? Un webhook mort d'un seul locataire n'est pas
   une panne de la plateforme.

**Quoi faire.** Relais SMTP : vérifier la clé (Infisical) et l'egress. Webhook d'un locataire :
prévenir le locataire, et poser un silence avec expiration sur ce canal si l'échec est le sien.
