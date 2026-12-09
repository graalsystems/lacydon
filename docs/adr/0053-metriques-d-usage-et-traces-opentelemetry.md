# ADR 0053 — Usage CPU et mémoire relevé par graal-api sur `metrics.k8s.io` ; métriques Prometheus scrapées par la plateforme ; traces OpenTelemetry exportées seulement vers un collecteur configuré

**Date** : 2026-10-10 · **Statut** : acceptée (lot L03 du programme « graal complet ») · **Portée** :
`backend/app` (`ResourceUsageSampler`, `R2dbcMetricRepositoryAdapterImpl`, `MetricManager`,
`UsageMetricsHandler`, `TelemetryEnvironmentPostProcessor`, `RunTelemetry`), `backend/protocol`
(deux opérations), `deploy/graal` (VMPodScrape, variables), `dev/k3d` et `deploy/install` (Role),
`web/apps/console` (onglet Usage, métriques de run), `web/apps/mcp` (`get_usage_metrics`) · **Fonctions** :
F9.7, F9.8, métriques d'usage des runs et des espaces · **Amendée par** : l'[ADR 0086](0086-observabilite-journal-de-run-en-direct-et-archive.md)
(2026-10-19, proposée) — §2 : `/actuator/prometheus` quitte le port de l'API pour le port de gestion 8081 ;
§3 : la propagation W3C sans collecteur n'était pas effective (propagateur neutre de Boot), elle est
posée explicitement et limitée aux services internes.

> Numéro : 0053, pour ne pas croiser les fiches des lots parallèles (0044 est prise par le lot L04) ;
> la séquence se recompacte au besoin à la fusion (`docs/check-adr.sh`).

## Contexte

Les six opérations `metrics` du contrat (run, job, projet, locataire) répondaient 501 : leur seul
adaptateur lisait VictoriaMetrics, retiré au S0. La console traçait six séries (CPU, mémoire, disque,
réseau) et affichait « fonction indisponible ». `/actuator/prometheus` était servi mais rien ne le
scrapait (0 ServiceMonitor/VMPodScrape). Aucune trace n'était produite.

## Décision

### 1. Usage CPU et mémoire : relevé par graal-api, gardé en base

- **Source** : l'API `metrics.k8s.io/v1beta1` (`PodMetrics`) du cluster d'exécution — metrics-server,
  embarqué par k3s et standard sur les clusters de la plateforme. Prometheus n'est PAS une dépendance :
  une installation portable n'en a pas forcément, et les séries de cAdvisor exigeraient de joindre les
  labels de pods dans PromQL.
- **Relevé** : `ResourceUsageSampler`, toutes les 30 s, sur la **réplique leader** du suivi des runs
  (même verrou PostgreSQL que `RunEventWatcher`), pour les infrastructures Kubernetes du locataire
  plateforme. Un pod est rattaché par les labels que graal-api pose déjà (`tenant_id`, `run_id`,
  `job_id`, `project_id`, `workspace_id`, `endpoint_id`) ; les pods d'un espace rattaché portent
  désormais `project_id`. Une ligne par pod et par pas dans `s_system.resource_usage` (clé primaire
  sur l'instant arrondi : rejouer un pas n'écrit rien), purgée après 7 jours.
- **Lecture** : somme des pods à chaque relevé, puis moyenne par pas (`date_bin`), au plus 500 points ;
  `cpu` en cœurs, `memory` en Mio. Les séries disque et réseau du legacy ne sont plus servies : **400**
  qui le dit, jamais une courbe vide. Fenêtre ≤ 31 jours.
- **Droits** : ceux de la route de l'objet — run et job lus par `JobManager`, projet `/project/read`,
  espace `/workspace/read` (ou le projet), endpoint `/endpoint/read` (ou le projet), locataire
  `/tenant/admin` (comme les usages de facturation). Au passage, `GET /jobs/{id}/runs/{run}/metrics`
  sur un job absent rendait 200 sans corps : 404 désormais.
- **Contrat (additif)** : `getMetricsForWorkspace` (`GET /workspaces/{workspaceId}/metrics`) et
  `getMetricsForEndpoint` (`GET /projects/{projectId}/endpoints/{endpointId}/metrics`), même forme que
  les autres (`metric`, `from`, `to`, `Metric[]`).
- **Role** : `get, list` sur `pods` du groupe `metrics.k8s.io`, ajouté au miroir k3d et au manifeste
  d'installation portable. **Sans lui** (dev et prod tant que le Role de l'infra n'a pas la règle), le
  relevé reçoit 403, le dit une fois par infrastructure au niveau WARN, et les séries restent vides.

### 2. Métriques Prometheus de graal-api (F9.7)

`/actuator/prometheus` (déjà public, sans donnée de locataire) est déclaré à la plateforme par un
**VMPodScrape** du chart (`api.metrics.podScrape.enabled`, défaut `true` : le paved road porte
l'opérateur VictoriaMetrics ; `false` dans `values-vanilla.example.yaml` et sur k3d). Compteurs
métier ajoutés : `graal_metrics_samples_total`, `graal_metrics_sampling_failures_total` (en plus de
`graal_audit_actions_total` et des métriques HTTP, JVM et R2DBC de Micrometer). Prérequis hors chart :
la NetworkPolicy du namespace `graal` doit admettre `victoriametrics` (extraIngress de la plateforme hôte).

### 3. Traces OpenTelemetry (F9.8)

- `spring-boot-starter-opentelemetry` (Micrometer Tracing, pont OTel, OTLP/HTTP ; Apache-2.0).
  `spring.reactor.context-propagation: auto` pour que le span suive les opérateurs Reactor.
- **L'export n'est armé que si un collecteur est configuré** (`graal.otel.exporter.endpoint` ←
  `GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT`) : `TelemetryEnvironmentPostProcessor` pose alors l'adresse
  (`/v1/traces` ajouté), sinon `management.tracing.export.enabled=false`. Raison : Boot crée
  l'exportateur dès que la propriété d'adresse EXISTE, une valeur vide comprise. Les traces existent
  toujours (identifiants, propagation W3C) ; les journaux ne partent jamais en OTLP (sortie standard).
- **Vers les runs** : le conteneur principal d'un run reçoit `OTEL_SERVICE_NAME=graal-run-<type>`,
  `OTEL_RESOURCE_ATTRIBUTES` (locataire, projet, job, run — identifiants), `TRACEPARENT` du span qui a
  lancé le run, et soit `OTEL_EXPORTER_OTLP_ENDPOINT` (`graal.otel.runs.endpoint`, le collecteur tel
  qu'un pod de `graal-run` le joint), soit `OTEL_{TRACES,METRICS,LOGS}_EXPORTER=none`. Une variable
  posée par l'utilisateur dans `options.env` gagne.

## Conséquences

- Les séries sont exactes au pas près (30 s) mais ne remontent pas avant le déploiement : pas
  d'historique antérieur.
- Une ligne par pod et par pas : 1 000 pods actifs ≈ 2,9 M lignes par jour, purgées à 7 jours. Au-delà,
  un agrégat par minute se calcule sans changer le contrat.
- **Actions infra** (non faites ici) : la règle `metrics.k8s.io` dans
  `platform/graal-runtime/templates/runtime-rbac.yaml` ; l'extraIngress `victoriametrics` pour `graal` ;
  un collecteur OTLP et l'egress de `graal-run` vers lui si l'on veut les traces des runs.

## Ce qui ferait changer d'avis

- Un client qui a déjà Prometheus et veut les séries disque/réseau : un second adaptateur PromQL du
  même port, choisi par configuration.
- Une volumétrie de pods qui rend la table coûteuse : agrégat par minute, ou stockage dans le TSDB de
  la plateforme.

## Mise à jour du 2026-10-19 — cumul horaire, 90 jours (chantier P2, `obs/retention-usage`)

Constat : la purge à 7 jours de `s_system.resource_usage` perdait tout l'historique (l'onglet métriques
d'un run de plus de 7 jours était vide) et la table, au grain du pod et du pas, ne tient pas à l'échelle
pour une durée plus longue.

- **Cumul** : `s_system.resource_usage_hourly` (changelog `job-updates-1.20-resource-usage-hourly`), une
  ligne par (locataire, périmètre, heure), le périmètre étant chacun de ceux que lit le contrat — run,
  espace, endpoint, job, projet, locataire. Cumuler aussi les agrégats est ce qui garde la lecture
  exacte : la valeur d'un projet est la moyenne, sur SES relevés, de la somme de ses pods, qu'un compte
  de relevés par run ne permet pas de retrouver.
- **Grandeurs** : `samples` (relevés où le périmètre a un pod) ; `*_sum` et `*_max` pour le CPU et la
  mémoire. CPU : la somme est la grandeur additive (millicœurs × pas = cœur-secondes consommées) et
  donne la moyenne (`sum / samples`) que la lecture servait déjà ; le pic dit l'étranglement. Mémoire :
  un niveau, pas un flux — sa somme dans le temps n'a de sens que divisée (moyenne) ; le pic est ce qui
  déclenche un OOM. La lecture sert la moyenne, comme avant ; les pics sont gardés pour un usage futur.
- **Tâche** : `ResourceUsageRetention`, réplique leader seule, toutes les 10 min : cumule chaque heure
  close (upsert, rejouable sans double compte, au plus 24 par passage), purge les relevés fins avant
  `min(heure(maintenant - 7 j), fin du cumul)` puis le cumul au-delà de 90 jours, par lots de 10 000
  lignes (20 au plus par table et par passage). Remplace la purge du relevé. Réglages :
  `graal.usage.retention.{fine,hourly,interval,batch-size}` (`fine` reprend `GRAAL_METRICS_RETENTION`).
- **Lecture** : coupure `least(heure(maintenant - 7 j), fin du cumul)` ; avant, le cumul, après, les
  relevés fins, fondus par pas en moyenne pondérée par `samples`. Contrat additif : `Metric.resolution`
  = `hour` sur un point du cumul, absent sinon (une série toute fine s'écrit octet pour octet).
- **Hors périmètre** : `s_billing.usage` (l'usage facturable d'`EventManager`, une ligne par run et type
  d'instance) n'a jamais été purgé à 7 jours et n'est pas touché ; le calcul des factures non plus.
