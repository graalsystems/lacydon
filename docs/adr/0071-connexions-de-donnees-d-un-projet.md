# ADR 0071 — Les connexions de données appartiennent à un projet ; graal-api les teste et les inspecte, les runs n'ouvrent que ce qu'elles déclarent

**Date** : 2026-10-10 · **Statut** : proposée (lot L07) · **Portée** : `backend/app`
(`/projects/{projectId}/connections`, `DataConnectionManager`, sondes `system.sql` et
`system.connection`, `LowCodeSecrets`), console, MCP

## Contexte

Le site annonce des connecteurs (bases, fichiers et S3, SFTP, API REST, HDFS) et la détection du
schéma avec aperçu « à la création d'une connexion » (F1.8). graal n'avait pas d'objet « connexion » :
un DAG low-code recopiait hôte, base et `${secret:<id>}` à la main, et rien ne permettait de vérifier
une source avant d'écrire un pipeline.

## Décision

1. **Une ressource `DataConnection` par projet** (`s_system.data_connection`), types `postgresql`,
   `mysql`, `mariadb`, `sqlserver`, `oracle`, `s3` (un bucket graal), `sftp`, `http`, `hdfs`. Droits :
   lire = `/project/read`, écrire, **tester et inspecter** = `/project/edit` (tester ouvre le secret et
   lit des données). Aucun nouveau rôle.
2. **Aucune valeur de secret dans une connexion** : `secret_id` désigne un secret de la plateforme qui
   doit se lire par l'appelant (`/secret/read`) et porter `graal.systems/project` = le projet et
   `lowcode-host` = `hôte:port` de la connexion — la même liaison que les secrets low-code (57b6b1a7) :
   le mot de passe ne part jamais vers une autre destination que celle de son auteur.
3. **Test et inspection depuis graal-api**, en lecture seule, bornés (délais, 100 lignes, 32 Mio de
   fichier, 64 Kio par cellule), par la politique de destination (ADR 0070). SFTP : la clé d'hôte est
   **épinglée avant toute authentification** ; sans empreinte, le test rend celle observée sans envoyer
   le secret. API REST : aucune redirection suivie. WebHDFS : la redirection vers le datanode est suivie
   à la main, son hôte contrôlé. Aperçu des fichiers : csv, tsv, json, jsonl, parquet (sans système de
   fichiers Hadoop), sas7bdat (parso).
4. **Les runs n'ouvrent que ce que le projet déclare** : les destinations à secret sont ouvertes par le
   secret (existant) ; les destinations **sans secret** d'un DAG (namenode HDFS en WebHDFS et RPC, API
   publique) ne s'ouvrent dans la NetworkPolicy du run que si une connexion du projet les déclare —
   sinon 400 `LOWCODE_SECRET` qui nomme la destination.
5. Le DAG **ne référence pas** la connexion : la console en recopie les champs (le moteur reste sans
   état, ADR 0009, et une définition figée au lancement ne dépend pas d'un objet modifiable).

## Conséquences

- Contrat : 4 chemins, 7 opérations, 4 schémas (additif). Écran « Connexions », outils MCP.
- Le test depuis graal-api exige un egress de graal-api vers la source : sur dev et prod, l'egress du
  namespace `graal` est une décision de plateforme (dette 47) — à ouvrir au cas par cas par PR infra.

## Ce qui ferait changer d'avis

Une source joignable depuis `graal-run` et pas depuis `graal` : l'inspection passerait par un run
éphémère (comme l'aperçu par étape, ADR 0072), au prix de la latence d'un pod.

## Addendum 2026-11-04 : le test d'une connexion `http` passe par un run éphémère

**Constat** (mesuré le 2026-11-04 sur dev et prod) : le bouton « Tester » d'une connexion `http` rend « API
unreachable » pour toute destination publique. La baseline du locataire n'ouvre au pod `graal-api` qu'une liste FQDN
fixe (Microsoft Entra, Stripe, Azure, SendGrid, RGW) et il n'y a pas de proxy sortant ; les runs, eux, sortent par une
CiliumNetworkPolicy FQDN par run (policy Kyverno `graal-run-cilium-egress` en Enforce). C'est le cas prévu par « Ce qui
ferait changer d'avis ».

**Décision** (validée) : avec `graal.connections.test-in-run.enabled` (`GRAAL_CONNECTIONS_TEST_IN_RUN_ENABLED`, chart
`api.connectionTestInRun.enabled`, vrai sur dev et prod, faux par défaut), `POST
/projects/{projectId}/connections/{connectionId}/test` d'une connexion `http` :

1. passe d'abord, dans graal-api, la même garde de destination que la sonde directe (`ConnectionProbeAdapter#checkDestination`,
   `graal.connections.allowed-cidrs`), puis ouvre le secret aux mêmes règles (§2) ;
2. lance un run par le chemin ordinaire (`ConnectionTestRunManager` → `JobManager.createRunForJob` : `/infrastructure/read`,
   `/run/create`, quotas des runs) d'un job `system` par projet (`graal-connection-test`, hors des listes, créé une fois
   par `createJob`), sur le modèle du run d'aperçu (ADR 0072). Au lancement, le job est REMPLACÉ en mémoire par sa forme
   canonique (`ConnectionTestRuns.canonicalJob`) : rien du job stocké n'entre dans le run (ni image, ni code, ni variable,
   ni secret, ni identité, ni notification) ; la seule connexion citée (`options.connections`) est la connexion testée.
   Le marqueur de ce lancement passe par le contexte Reactor : un `POST /jobs/{id}/runs` sur ce job rend 400 `JOB_INVALID` ;
3. le run ouvre la seule destination de la connexion (CNP FQDN exact + DNS, ou règle de namespace, ou adresse épinglée,
   `RunConnections`) ; le secret va au Secret du run (`GRAAL_PROBE_SECRET`, `secretKeyRef`, `ownerReference` vers le Job,
   règle 9 de `backend/CLAUDE.md`), jamais vers une infrastructure non fiable ;
4. le `run.sh` est celui de la plateforme (`connection-probe.run.sh.ftl`) : il écrit `graal_probe_http.py` (bibliothèque
   standard de l'image python de runtime, AUCUNE image nouvelle) qui fait UN `GET` sans redirection (10 s pour se
   connecter, 30 s au total), sans lire le corps, et imprime une ligne `GRAAL_PROBE {ok,status,server,latency_ms,error}` ;
5. `RunArtifacts` relit la ligne, `EventManager` la range NETTOYÉE (`ConnectionTestRuns.sanitize`) dans les métadonnées
   du run, à l'écriture du statut terminal (clés figées contre le `PATCH` du run) ; graal-api relit le run en base
   (toutes les secondes) au plus `graal.connections.test-in-run.timeout` (PT45S), puis rend le `ConnectionTestResult`
   synchrone du contrat (inchangé) à message FIXE recalculé du statut (`HTTP 200`, `HTTP 401: authentication refused`…).
   Délai dépassé : `ok=false`, message fixe ; le run se termine seul (échéance de 120 s).

Infrastructure du run : `graal.connections.test-in-run.infrastructure-id`, sinon la première infrastructure fiable et
Kubernetes du locataire (globales d'abord) qui admet le type d'instance (`…instance-type`, `Standard_General_G0_v1` : 1 vCPU) ;
aucune : 501 `feature_disabled` `connection-test/infrastructure`.

**Conséquences** : graal-api garde zéro sortie Internet générique ; un test coûte un pod (démarrage compris dans les
45 s) et apparaît dans la consommation du projet ; l'inspection (`…/inspect`) d'une connexion `http` reste un appel
depuis graal-api (hors de ce lot) ; une connexion `http` que `RunConnections` n'ouvre pas (autre que `https` sur 443,
IP littérale, joker) est refusée en 400 `RUN_CONNECTION_INVALID` au lieu d'être testée ; sans Cilium, 501
`run-egress/fqdn`. Le premier test d'un projet crée le job `system` du test : il compte au quota de jobs, s'inscrit à
l'activité et à l'index de recherche (comme le job de construction d'un runtime, ADR 0097). Les runs du test restent
attachés à ce job (aucune purge propre). Les types d'authentification portés sont ceux du contrat : `none`, `bearer`,
`basic`, `header`.
