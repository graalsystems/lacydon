# ADR 0086 — Observabilité : journal de run en direct par relevé côté serveur, archive dans le S3 du locataire, actuator sur un port de gestion, journaux ECS dont la référence est le traceId, et aucune brique de supervision imposée

**Date** : 2026-10-19 · **Statut** : proposée (chantier « observabilité » ; **aucune des PR qui la
mettent en œuvre n'est fusionnée** à cette date) · **Portée** : `backend/app` (`RunLogReader`,
`RunLogStream`, `RunLogArchiver`, `RunEventWatcher`, `JobManager`, `app/telemetry`, actuator),
`backend/protocol` (trois opérations additives ou champs facultatifs), `deploy/graal` (port de gestion,
scrapes, règles et tableaux de bord facultatifs, format des journaux), `dev/` (profil compose
`observability`), `web/apps/console` (journal en direct, référence d'erreur), `web/apps/mcp`
(`get_run_logs`, télémétrie des appels d'outils), `lowcode/` (journaux JSON) · **Amende** :
l'[ADR 0053](0053-metriques-d-usage-et-traces-opentelemetry.md) §2 (`/actuator/prometheus` n'est plus
servi sur le port de l'API) et §3 (propagation W3C effective sans collecteur, limitée aux appels
internes) · **Laisse intacte** : l'[ADR 0081](0081-catalogue-mcp-113-outils.md) (aucun outil MCP
ajouté) · **Fonctions** : F9.7, F9.8, F9.13, F3.10, F3.13, F4.1 du
registre des écarts

## Contexte

Relevé le 2026-10-19 sur `main` @ `14165b9d`, et dans les corps des PR du chantier :

- **Journal d'un run** : la console relisait le journal **entier** toutes les 5 s, et sans fin pour un
  run réussi (`isTerminal` comparait `complete` au `succeeded` des mocks). Sur un pod étiqueté
  `pod_type`, seul `<clé>-driver` était lu : Spark distribué, Flink et les conteneurs YARN rendaient un
  journal **vide sans le dire** ; les init containers n'étaient jamais lus ; `tailingLines(10000)`
  perdait le milieu ; le curseur, un horodatage commun comparé en `isAfter` strict, perdait les lignes
  de même horodatage. Python bufferisait stdout sur un pipe : le journal arrivait par à-coups.
- **Le journal disparaissait avec les pods** : `ttlSecondsAfterFinished: 3600` (`job.yaml.ftl`),
  suppression immédiate à l'annulation (`cleanForRun`) et des membres Spark/Flink à la fin.
- **Métriques** : `/actuator/prometheus` était `permitAll` **sur le port de l'API** ; avec
  `console.enabled: false`, `/` est routé vers graal-api, donc les métriques étaient publiques. Deux
  compteurs métier seulement (`graal_audit_actions_total`, `graal_metrics_samples_*`), un seul scrape
  (l'API), aucune règle d'alerte, aucun tableau de bord.
- **Journaux de graal-api** : texte brut sans contexte (ni locataire ni route) ; un 500 rendait un corps
  générique sans référence ; l'en-tête `X-Request-ID` **de l'appelant** était repris tel quel par
  l'audit. Le serveur MCP renvoyait `String(error)` au client sur un 500 et ne journalisait aucun appel
  d'outil.
- **Traces** : sans collecteur configuré, Boot 4.1 pose un `TextMapPropagator` neutre : **aucun
  `traceparent` ne sortait de graal-api**, contrairement à ce qu'affirmait l'ADR 0053 §3 (mesuré sur
  le vrai contexte, branche `obs/traces`).
- **Contrainte d'installation** : graal s'installe sans cluster-admin, sur k3d, kind, k3s, OpenShift ou
  hors ligne (F9.2, F9.4, F9.5). Aucune brique de supervision (Loki, Prometheus, Grafana, collecteur)
  ne peut donc devenir une dépendance.

## Décision

### 1. Journal de run en direct : SSE, relevé côté serveur (PR #151, #152)

- **Lecture** (`RunLogReader`, #151) : **tous** les pods du run, **tous** les conteneurs, init compris ;
  source `<pod>` pour le conteneur principal, `<pod>/<conteneur>` sinon. Un conteneur bloqué
  (`ImagePullBackOff`…), un pod non planifié ou un journal illisible le disent par une ligne `[graal]`
  (warn), une seule fois. Lecture bornée à 4 Mio par conteneur **depuis** le curseur ; une source déjà
  lue est relue par sa fin (`tailLines(2000)` + `sinceTime`). Niveau deviné (error / warn / info).
- **Curseur v2** : opaque, **par source** (horodatage + rang). L'ancien curseur reste lu ; un curseur
  illisible rend **400 `INVALID_LOG_CURSOR`** au lieu d'un 500.
- **Flux** (`streamLogs`, `GET /jobs/{jobId}/runs/{runId}/logs/stream`, additif, #152) : événements
  `log` (un lot, `id` = curseur), `status`, `end` (run terminé et journal lu jusqu'au bout) ;
  commentaires `keep-alive` toutes les 20 s ; `X-Accel-Buffering: no`.
- **Relevé côté serveur** (`RunLogStream`) : le serveur relit **avec le curseur** et ne pousse que le
  neuf — toutes les **1 s** quand le journal avance, **3 s** au calme. Une erreur de lecture garde le
  curseur et réessaie ; un run supprimé rend `end`.
- **Pourquoi pas `follow=true` de Kubernetes** : le client fabric8 est **partagé** et plafonné à
  **32 requêtes en vol** par apiserver ; une connexion longue par conteneur suivi bloquerait le
  lancement des runs. Le relevé n'ouvre aucune connexion longue, n'a rien à gérer quand des pods
  apparaissent ou redémarrent, et ne garde **aucun état côté serveur** : le client reprend exactement
  là où il en était par **`Last-Event-ID`**, sur n'importe quelle réplique.
- **Plafonds**, contrôlés **avant le premier octet**, par réplique : **5** flux par utilisateur, **50**
  par locataire, **200** au total → **429 `LOG_STREAM_LIMIT`** + `Retry-After`. Durée de vie
  **30 min**, puis fermeture sans `end` : le client se reconnecte.
- **Console** (#153) : lignes ajoutées seulement, reprise par `Last-Event-ID` ; flux refusé
  (400/403/404/501), saturé (429) ou instable (3 échecs) → relecture par curseur toutes les 5 s, puis
  une dernière au passage terminal ; 100 000 lignes au plus à l'écran, et l'écran le dit ; filtre par
  source. Correctifs immédiats (#146) : `isTerminal` par `asRunStatus` ; `PYTHONUNBUFFERED=1` dans le
  conteneur principal (une valeur posée par l'utilisateur gagne).

### 2. Archive du journal dans le S3 du locataire (branche `obs/logs-archive`, PR à venir)

- `RunLogArchiver` lit le journal jusqu'au bout (500 000 lignes au plus) et l'écrit en **NDJSON gzip**
  (`at`, `source`, `level`, `message`) dans le bucket **`projects`** du locataire, clé
  **`<projectId>/runs/<runId>/logs.ndjson.gz`**, avec les identifiants S3 que graal-api détient déjà.
- **Quand** : par `RunEventWatcher` à la fin du Job, **après** l'événement terminal et **avant** la
  suppression des compagnons Flink et des membres Spark (90 s au plus) ; par `JobManager` à
  l'**annulation**, avant `cleanForRun` (**10 s** au plus, puis le ménage passe). **Au mieux** :
  stockage absent ou injoignable, journal illisible → journalisé, jamais propagé ; le ménage passe quoi
  qu'il arrive. L'archive est **effacée avec le run**.
- **Lecture** : `GET …/logs` d'un run terminé lit **l'archive d'abord** (mêmes règles de curseur,
  10 000 lignes par page), sinon Kubernetes.
- **Téléchargement** : `downloadLogs`, `GET …/logs/download` (additif), `text/plain` en pièce jointe —
  le journal **entier**, construit par le serveur.
- **Aucune dépendance nouvelle** : ni Loki ni collecteur. Un adaptateur Loki reste possible plus tard
  derrière le port existant `RemoteLoggingManagerAdapter` (aujourd'hui `LocalRemoteLoggingManagerAdapter`),
  choisi par configuration, sans changer le contrat.

### 3. MCP : `get_run_logs` suit un run, sans nouvel outil (PR #154, #138, #141)

- `get_run_logs` reçoit **`wait_seconds`** (0–50) : l'outil lit le flux SSE (`Last-Event-ID` =
  `cursor`) jusqu'à `end`, l'échéance, ou 2 s de calme après les premières lignes ; il rend `ended`,
  le `status` final et `waited_ms`. Flux indisponible (429, 501, ancien serveur) → une lecture simple
  (`streamed: false`). `cursor` borné à 4096 caractères (le curseur v2 dépasse 64). **Nombre d'outils
  inchangé : l'ADR 0081 reste exacte.**
- Un 500 du transport HTTP rend un corps fixe avec une `ref` de 8 hex ; le détail ne part que sur
  stderr (#138).
- Une ligne JSON par appel d'outil sur stderr (`tool`, `readOnly`, `durationMs`, `outcome`, `tenant`,
  `traceId` — **jamais** les arguments ni le résultat), `graal_mcp_tool_calls_total` et
  `graal_mcp_tool_duration_seconds` sur un listener séparé (`GRAAL_MCP_METRICS_PORT`, 9464 dans le
  chart, absent du Service), `traceparent` W3C par appel d'outil, échantillonné à 10 % par défaut (#141).

### 4. L'actuator sur un port de gestion (PR #158)

`management.server.port` ← `GRAAL_MANAGEMENT_PORT` : **8081** dans l'image et le chart, vide (même port
que l'API) dans la boucle locale. Sondes et VMPodScrape visent le port `management` ; VirtualServer et
Ingress restent sur `http` : **rien de gestion n'est routé dehors**. Sur le port de l'API,
`/actuator/{prometheus,health,info}` rend 401. Readiness = `readinessState` + `r2dbc` ; la liveness ne
regarde aucune dépendance. `/actuator/info` porte la version et le commit abrégé (jamais le message).
Ceci **amende l'ADR 0053 §2**, qui servait `/actuator/prometheus` « déjà public » sur le port de l'API.

### 5. Journaux structurés ; une seule référence par requête, le traceId (PR #155, #142)

- `GRAAL_LOG_FORMAT` = `plain` (défaut de l'application) | `ecs` | `logstash` | `gelf` ; **`ecs` par
  défaut du chart**. MDC `tenant_id`, `principal_type`, `principal_id` (identifiant, **jamais** nom ni
  courriel), `project_id`, `route` (gabarit du contrat).
- En-tête de réponse **`X-Request-Id` = traceId**, posé aussi sur les 401/403 ; même valeur dans le
  journal d'accès Netty, dans `request_id` de l'audit, et dans le champ additif facultatif
  `Error.traceId` (500, 503, 504). L'en-tête `X-Request-ID` d'un appelant **n'est plus repris**.
- Le moteur low-code écrit en JSON (`LOG_FORMAT=json` dans le chart) avec le `trace_id` lu dans
  `traceparent`.
- La console affiche « Référence : xxxxxxxx » sur un 5xx (hors 501) et une frontière d'erreur à la
  racine ; **aucune télémétrie externe** (pas de Sentry).

### 6. Catalogue de métriques à faible cardinalité (branche `obs/metriques`, sans PR à cette date)

Un seul catalogue (`GraalMeter`) fixe nom, type et **clés** de tags ; un appelant ne peut pas en
ajouter. **Aucune clé ne nomme un locataire, un projet, un job, un run ou un utilisateur.** Séries :
`graal.runs.launched|finished|duration|queue`, `graal.k8s.api.requests{verb,code_class}`,
`graal.cluster.leader`, `graal.run.watcher.*`, `graal.workflow.*`, `graal.notifications.deliveries`,
`graal.llm.requests|tokens`, `graal.agent.decisions`. Le rendu attendu vit dans
`deploy/graal/observability/metrics.txt`, comparé par test à `/actuator/prometheus`. Latence HTTP par
**8 seuils SLO fixes**, pas d'histogramme de percentiles.

### 7. Règles d'alerte et tableaux de bord : facultatifs, dans le chart (PR #143)

- Scrapes low-code et MCP (`VMPodScrape`, vrais par défaut comme l'API, faux en portable et sur k3d).
- 10 règles (groupes `graal-api`, `graal-runs`) dans `deploy/graal/observability/rules.yaml`, chacune
  avec son `runbook_url` (`docs/runbooks/observabilite.md`) ; rendues en `VMRule` ou `PrometheusRule`
  **seulement** si `monitoring.rules.enabled` (faux par défaut, **et faux vérifié** en dev et prod, où
  les groupes se copient dans l'infrastructure de l'exploitant). `PodMonitor` derrière `monitoring.podMonitor.enabled`.
- Deux tableaux de bord (« graal — plateforme », « graal — runs ») en ConfigMap `grafana_dashboard`,
  derrière `dashboards.enabled` (vrai en dev et prod seulement).

### 8. Profil compose `observability` : outil de dev, jamais livré (PR #145)

Service `lgtm` (`grafana/otel-lgtm:0.35.0`, épinglé par empreinte) sous `profiles: [observability]` :
absent d'un `docker compose up` ordinaire ; il monte **les mêmes** tableaux de bord que le chart ;
équivalent k3d (`dev/k3d/observability/up.sh`). L'image est sous Apache-2.0 mais **embarque Grafana,
Loki et Tempo sous AGPL-3.0** : c'est un outil **facultatif du poste**, accepté dans `dev/` seulement,
**jamais livré** (ni dans `deploy/`, ni dans une image graal, ni dans le paquet hors ligne).

### 9. Propagation de traces limitée aux appels internes (branche `obs/traces`, sans PR à cette date)

W3C posé explicitement quand l'export est coupé (correctif du §3 de l'ADR 0053). `traceparent` n'est
propagé **que** vers les services internes : moteur low-code, MLflow, noyaux d'espaces, serveurs
d'endpoints — **jamais** vers Stripe, Teams, un fournisseur LLM, un registre d'images, Keycloak ou une
adresse publique. Spans métier (`graal.trace.run.launch`, `…run.event`, `…k8s.run.submit`,
`…workflow.tick`, `…notification.send`, `…llm.request`) : identifiants de forte cardinalité sur le span
seulement. `OTEL_*` dans **tous** les gabarits de pod de run (et plus le seul `job.yaml.ftl`).
Échantillonnage par défaut **10 %**, parent-based.

## Alternatives écartées

| Option | Pourquoi non |
|---|---|
| **Loki obligatoire** (journal des runs lu dans Loki, archive comprise) | Une dépendance de plus pour une installation portable, hors ligne ou OpenShift, qui n'en a pas forcément ; le stockage objet du locataire existe déjà pour chaque locataire. Loki reste possible derrière `RemoteLoggingManagerAdapter` |
| **`follow=true` Kubernetes, une connexion par conteneur** | Plafond de 32 requêtes en vol du client fabric8 partagé : quelques flux suivis bloquent le lancement des runs. Pods qui apparaissent ou redémarrent à gérer ; état côté serveur, donc pas de reprise exacte sur une autre réplique |
| **Sondage complet** (statu quo : chaque navigateur relit tout le journal toutes les 5 s) | Coût proportionnel à la taille du journal et au nombre d'onglets ; c'est lui qui relisait sans fin les runs réussis |

## Conséquences

- **Trois évolutions additives du contrat** : `streamLogs`, `downloadLogs`, `Error.traceId` ; un code
  d'erreur nouveau (`INVALID_LOG_CURSOR`, 400) là où un curseur illisible rendait 500, et `LOG_STREAM_LIMIT`
  (429).
- **`kubectl logs` de graal-api et du moteur low-code devient du JSON** dès la sync du chart
  (`api.logging.format: plain` pour revenir au texte).
- **Actions infra** (dans l'infrastructure de l'exploitant, PR séparées, **action de Vincent**) : ouvrir l'`extraIngress`
  `victoriametrics` de `graal` vers **8081**, **8000** et **9464** (dev et prod), en ajoutant 8081 avant
  la sync puis en retirant 8080 ; copier les groupes `graal-api` et `graal-runs` dans le VMRule unique de
  `platform/monitoring` (deux VMRule dans un même périmètre font boucler l'opérateur).
- Un run d'un locataire **sans stockage S3 de projets** n'a pas d'archive : son journal disparaît avec
  ses pods, comme avant.
- `RunEventWatcher` bloque jusqu'à 90 s sur l'archive d'un run qui finit, avant le ménage.

## Ce qui n'est PAS vérifié (2026-10-19)

- **Aucun run réel sur k3d ni sur dev** pour aucune de ces PR : latence d'une ligne par seconde, tenue
  du flux SSE à travers l'ingress de dev, Spark distribué / Flink / image inexistante, archive écrite
  puis relue, absence de la ligne ERROR egress, journaux ECS dans Loki de dev.
- Le scrape des ports 8081, 8000 et 9464 sous la NetworkPolicy du locataire.
- Les séries annoncées par les règles et les tableaux de bord (`graal_runs_*`, `graal_k8s_*`…) tant que
  `obs/metriques` n'est pas fusionnée : ces alertes restent **muettes** (pas d'`absent()`).
- Les traces réelles de graal-api dans un collecteur ; la trace d'un run continuée par le code de
  l'utilisateur.
- `obs/metriques`, `obs/traces` et `obs/logs-archive` n'ont pas de PR ouverte à cette date.

## Ce qui ferait changer d'avis

- Un client qui exploite déjà Loki et veut y lire les journaux des runs : un adaptateur Loki du port
  `RemoteLoggingManagerAdapter`, choisi par configuration.
- Un débit de journaux tel que le relevé à 1 s coûte plus à l'apiserver qu'une connexion suivie : un
  suivi `follow=true` sur un **client dédié** (hors du client partagé), plafonné.
- Une volumétrie qui rend l'archive NDJSON gzip d'un seul fichier par run coûteuse à relire par page : un
  découpage par source ou par tranche.
