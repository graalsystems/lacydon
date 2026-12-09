# ADR 0046 — L'orchestration vit en base : workflows, reprises, rattrapage, backfills et déclencheurs

**Date** : 2026-10-10 · **Statut** : proposée · **Portée** : `backend/app` (`scheduler/planning`, `domain`,
`storage/job/jdbc`), contrat `merged.yaml` (additions), changelogs `job-updates-1.17` à `1.19` (1.11 à 1.13 avant l'intégration du 2026-10-14)

## Contexte

Depuis l'ADR 0018 (R2.3), graal-api exécute lui-même les workflows et planifie les crons, sans Argo ni
CronJob. Mais au 2026-10-06 (registre des écarts, F3.7 à F3.12) :

1. l'**exécution d'un workflow vivait dans la mémoire** de la réplique qui avait accepté le run
   (`InProcessWorkflowSchedulerAdapter`) : un redémarrage ou un rollout le laissait `running` pour
   toujours (dette 23 de `backend/CLAUDE.md`, « reste local et assumé ») ;
2. aucune **reprise par étape** : un échec arrêtait le workflow ;
3. le cron d'un **workflow** était écrit et lu par personne, et une échéance manquée était perdue ;
4. ni **backfill**, ni **déclencheur sur événement** ;
5. l'échec d'un workflow **n'alertait pas** (un `Mono.zip` de `Mono<Void>` annulait l'effet), un webhook
   partait **sans corps**, un courriel exigeait un SMTP par locataire que personne n'avait.

## Décision

1. **L'état d'exécution d'un workflow est en base** : une ligne par tentative d'étape
   (`s_system.workflow_run_step`, clé `(workflow_run_id, task_name, attempt)`). Un moteur
   (`WorkflowEngine`) tourne sur la **réplique leader** (la même élection PostgreSQL que le suivi des
   runs) et, à chaque tic, relit les runs `running`, relit le statut des runs de job en cours, reprend,
   lance les étapes prêtes, termine. Accepter un run (`POST /workflows/{id}/runs`) ne fait plus que
   l'écrire `running` et réveiller le moteur.
2. **Une seule exécution** ne dépend pas du leader seul : réserver une tentative est un
   `insert … on conflict do nothing` (seule l'appelante qui l'écrit lance le run de job), terminer un
   run est un `update … where status = 'running'` (seule l'appelante qui le termine émet l'événement de
   fin, donc les alertes). Une tentative réservée sans run noté après 2 min est perdue — **au plus une
   fois**, jamais doublée — et compte comme un échec.
3. **Reprise** : par étape, `retries` (0 à 10) et `retry_delay_seconds` (défaut 10 s) ; chaque tentative
   est un nouveau run du job, qui reçoit `GRAAL_ATTEMPT`. Par job, `max_retries` reste le `backoffLimit`
   du Job Kubernetes (tentatives de pod dans le même run).
4. **Planification** : jobs ET workflows par cron (`s_system.job_schedule`, colonne `kind`) ; rattrapage
   selon `catch_up` — `none`, `last` (défaut : une occurrence pour une coupure, pas 600), `all` (plafonné,
   fenêtre de 24 h) ; chaque run reçoit sa **date logique** (`GRAAL_LOGICAL_DATE`). **Backfill** : rejouer
   les occurrences d'un intervalle passé, `max_parallel` à la fois, par le chemin d'un run manuel
   (quotas compris), annulable ; une date ne se rejoue qu'une fois à la fois (index unique partiel).
5. **Déclencheurs** (`s_system.run_trigger`, `run_trigger_event`) : fin d'un run d'une source
   (`run_completed`), arrivée d'un objet sous un préfixe d'un bucket du locataire (`object_created`,
   capteur interrogé par le leader toutes les 30 s ; les objets présents à la création ne déclenchent
   rien), appel signé d'un webhook (`webhook`, HMAC-SHA256 de `horodatage.corps`, ± 5 min,
   `X-Graal-Delivery` dédoublonne, refus uniforme 401). **Un événement, un run** : la mémoire des
   événements est écrite avant le lancement. Chaîne de déclencheurs bornée à 10 maillons ; une source
   ne déclenche pas sa propre cible. Droits : lancer la cible, et LIRE la source.
6. **Alertes** : l'événement de fin d'un workflow notifie ses `on_failure`/`on_success` ; webhook et
   Event Hub reçoivent l'alerte en JSON ; un courriel part par le SMTP du locataire s'il en a un, sinon
   par celui de la plateforme (`spring.mail`).

## Conséquences

- Un workflow survit à un redémarrage et à un rollout ; deux répliques ne lancent pas deux fois une étape
  (preuves : `WorkflowEngineTest`, `WorkflowEngineOnPostgresTest`).
- Latence : une étape démarre au tic suivant la fin de la précédente (5 s par défaut,
  `graal.system.workflow-runner.poll`), plus le délai du watcher.
- Le webhook est une route publique de plus (`GraalSecurityConfig.PUBLIC_MATCHER`) : sa défense est la
  signature, le corps borné à 64 Kio et l'horodatage ; le secret est scellé par le coffre (ADR 0015) et
  rendu une seule fois.
- Le capteur de préfixe liste au plus 1 000 objets par tour et par déclencheur : un préfixe plus
  peuplé doit être plus étroit.

## Ce qui ferait changer d'avis

- Des notifications du RGW (bucket notifications) disponibles et ouvertes au locataire : le capteur par
  interrogation céderait la place.
- Des workflows à centaines d'étapes ou à fort débit : un moteur dédié (Temporal, Airflow) redeviendrait
  discutable, au prix d'une dépendance d'exploitation que l'ADR 0018 voulait éviter.
