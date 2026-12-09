# ADR 0110 — Type de job `dlt` : un pipeline dlt tiré d'un dépôt git, dans l'image de la plateforme

**Date** : 2026-11-05 · **Statut** : proposée (demande de Vincent du 2026-11-05 : « les jobs d'client360 sont du
docker custom ; je veux qu'ils utilisent dlt directement et s'appuient sur un repo git : un job dlt générique, pas
besoin d'une image custom ») · **S'appuie sur** : [ADR 0109](0109-les-jobs-lient-leurs-connexions.md) (connexions
liées), [ADR 0072](0072-artefacts-de-run-lignage-qualite-apercu.md) et le lot L4 de
l'[ADR 0083](0083-exploiter-un-pipeline-client-dans-graal-run.md) (lignes `GRAAL_*` du journal),
[ADR 0025](0025-un-secret-par-run-possede-par-son-job.md) (Secret du run), [ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)
(scellement) · **Ne touche pas** : le dépôt client360, les workflows, les métriques de run (lot F, branchées depuis : §7).

## Contexte

Les jobs d'client360 (Entra, Google Analytics…) sont des jobs `docker` : une image par client, construite et poussée
à chaque changement, qui embarque dlt, le code et ses dépendances. graal ne voit qu'un conteneur : ni lignes chargées,
ni tables, ni lignage. Or le code d'un pipeline dlt est du Python ordinaire dans un dépôt git, et dlt sait se décrire
(traces de `pipeline.run()`). L'image `runtime-images/dlt` de la plateforme existe (b5d6f41b : python 3.12, dlt
1.29.1, git, uid 10001, `DLT_DATA_DIR=/tmp/graal-dlt`, télémétrie coupée).

## Décision

1. **Contrat (additif).** `DltOptions` au discriminant `Options` (`type: dlt`) : `repository` (`GitLibrary` : URL
   https, révision, utilisateur, mot de passe), `project_dir`, `python_path`, `module` OU `file`, `parameters` (≤ 100),
   `pipeline_name` ; et, comme tout job, `connections` et `connection_bindings` (ADR 0109). Dans `merged.yaml`,
   `system-v100.yaml` et la copie de `web/packages/api`.

2. **Règles d'écriture** (`DltPrograms.check`, 400 `INVALID_DEFINITION` qui nomme le champ) : dépôt obligatoire,
   règles du dépôt d'un projet SAS **sorties dans `GitRepositories`** (https sans identifiant dans l'URL, révision
   sans `-` en tête, aucun caractère de contrôle) ; `repository.path` refusé (`project_dir` en tient lieu) ;
   `project_dir`, `python_path`, `file` relatifs, `[A-Za-z0-9._/-]`, sans segment `..` ; exactement un de `module`
   (nom pointé) et `file` (`.py`) ; paramètres non nuls, sans NUL, 4 Kio chacun ; `pipeline_name`
   `[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}`. Pas de GPU. Le mot de passe git est **scellé dans le job** comme celui d'un
   projet SAS (`SasGitPasswords`, généralisé : un GET ne rend que `enc:v1:…`).

3. **Le dépôt est cloné par la plateforme, pas par le code du client.** Init-container `git-clone` (`job.yaml.ftl`),
   image dlt **de la plateforme** même si le job pose `docker_image`, rootfs en lecture seule : `git init`, `fetch
   --depth 1` de la révision, `checkout --detach`, dans l'`emptyDir` `/workspace/repo` ; commit noté dans
   `/workspace/.graal-git-commit`. Il est le **seul** porteur de `GRAAL_GIT_PASSWORD` (`secretKeyRef` vers le Secret
   du run, ajouté par `putGitPassword` à `RUN_SECRET_ALWAYS`), passé à git par un `GIT_ASKPASS` écrit dans `/tmp` et
   effacé en sortie — jamais dans une URL, un argument, `.git/config` ni le journal. Le conteneur principal ne voit
   ni le mot de passe ni une URL qui en porte un (`TemplateComplianceTest#dltGitPasswordStaysInTheGitCloneInitContainer`).
   Règle 9 de `backend/CLAUDE.md` : nouvelle exception écrite.

4. **Sortie réseau vers l'hôte git : le mécanisme existant.** La NetworkPolicy du run n'ouvre que les destinations
   des connexions citées (`options.connections`) ou liées. **Ce que l'utilisateur déclare** : une connexion `http` du
   projet dont `base_url` est l'hôte du dépôt (`https://git.exemple.fr`), citée dans `connections` ; idem pour chaque
   API lue par le pipeline (ou liée en `source`, ADR 0109). Un clone refusé le dit dans le journal de `git-clone`.

5. **Le run** (`dlt.run.sh.ftl`, conteneur principal, image dlt de la plateforme ou `docker_image`) : secrets du job
   en variables, `cd <dépôt>/<project_dir>`, `PYTHONPATH=<dossier de la plateforme>:<dépôt>/<python_path>`, rootfs en
   lecture seule, `DLT_DATA_DIR=/tmp/graal-dlt`, `RUNTIME__DLTHUB_TELEMETRY=false`, puis `python -m <module>` ou
   `python <fichier>` avec les paramètres (options, job, run), chacun passé par `shq`. **Le code de sortie est celui du
   programme du client.** `NORMALIZE__WORKERS` reste au défaut de dlt : au-delà, dlt lance un pool « spawn » qui
   réimporte le module principal du client.

6. **Capter chaque `pipeline.run()` sans toucher au code** : un `sitecustomize.py` de la plateforme, en tête du
   `PYTHONPATH`, accroche un module au crochet de suivi de dlt (`dlt.pipeline.trace.TRACKING_MODULES`, après l'import
   de `dlt.pipeline` qui le réassigne) et écrit une ligne JSON par fin d'étape (`extract`, `normalize`, `load`, `run`)
   dans `/tmp/graal-dlt/graal/traces.jsonl` : tables et lignes, paquets de chargement, tâches en échec, schéma,
   destination (schéma, hôte, port, base ou fichier — **jamais** l'utilisateur ni le mot de passe). Vérifié dans
   l'image `graal-rt-test/dlt:1.29.1`, rootfs en lecture seule (`DltRunTest`).

7. **En fin de run, quel que soit le code de sortie**, deux scripts stdlib lancés par `python3 -I` (ni le
   `PYTHONPATH` du client, ni le sitecustomize), jamais bloquants :
   - `GRAAL_RUN_RESULTS` : `type: dlt`, statut (`success`, `failure`, `warning` si une tâche de chargement a échoué,
     `no_pipeline`), lignes chargées par table (hors `_dlt_*`), paquets, tâches en échec (≤ 50), destinations, commit ;
   - `GRAAL_RUN_REPORT` : `producer: dlt`, une invocation par `pipeline.run()`, **une étape par table et par phase**
     (`extract`, `normalize`, `load`), `depends_on` vers la phase précédente, issue normalisée ;
   - `GRAAL_OPENLINEAGE` : START et COMPLETE|FAIL du run graal, un événement terminal par `pipeline.run()` ; sorties =
     tables chargées, **nommées comme les sources de dbt** (openlineage-dbt 1.55) pour que dlt et dbt se rejoignent :
     `postgres://<hôte>:<port>` et `<base>.<dataset>.<table>` ; DuckDB `duckdb://<fichier>`, `<nom>.<dataset>.<table>` ;
     système de fichiers `s3://<bucket>`, `<chemin>/<dataset>/<table>` ; entrées = connexions liées en `source`
     (ADR 0109), sans jamais lire une valeur secrète. Validé contre le schéma OpenLineage 2-0-2 et ses facettes
     (`DltLineageTest`).
   - `GRAAL_RUN_METRICS` (ADR 0111, ajouté le 2026-11-06) : `dlt.rows_loaded` (total, SANS dimension — la série d'un
     job somme les dimensions d'une unité additive, d'où un nom à part pour les tables), `dlt.table.rows_loaded`
     (dimension `table`, et `pipeline` s'il y en a plusieurs ; les plus grosses d'abord, le reste sommé sous
     `table=(autres)` pour tenir dans 200 points et 64 Kio), `dlt.tables`, `dlt.load_packages`, `dlt.failed_jobs`,
     `dlt.pipeline_runs`, `dlt.phase_seconds` (dimension `phase` : extract, normalize, load, sommées sur les
     `pipeline.run()`). Aucun point quand aucun `pipeline.run()` n'a eu lieu (un zéro fausserait la courbe) ;
   - **un échec a toujours son rapport** (2026-11-06) : un programme sorti en erreur sans qu'une étape de dlt ne le dise
     — exception de la source au démarrage, `sys.exit(n)`, ou échec après des pipelines réussis — gagne une étape
     `program` en échec (nom = `python -m <module>` ou `python <fichier>`, sans les paramètres), dont le message est la
     DERNIÈRE ligne de l'exception (« Type: première ligne du message »), relevée par un crochet `sys.excepthook` du
     sitecustomize (chaîné : la trace Python reste au journal) dans `$GRAAL_DLT_EXCEPTION`, puis caviardée (valeurs des
     secrets du job, des jetons montés et des variables au nom de secret, `user:pass@` d'une URL, paramètres de requête
     et en-têtes `Bearer`/`Basic`) et tronquée à 300 caractères. Les autres messages du rapport et des résultats passent
     par le même caviardage. Le même message va dans `GRAAL_RUN_RESULTS.error`.
   `pipeline_name` restreint les trois lignes aux pipelines de ce nom.

8. **Image** : `graal.runtime.images.dlt` (`GRAAL_RUNTIME_IMAGE_DLT`, chart `api.runtimeImages.dlt`, **vide** tant que
   l'image n'est pas publiée dans Harbor) ; sans image, le lancement répond **501 `runtime-image/dlt`** (ADR 0016).
   Mode local (`LocalRuntimeMode`, un pod) : facturation et quota d'un run local, sur `instance_type`.

9. **Console et MCP** : type `dlt` dans `features/jobs/job-types.ts` (dépôt comme `sas`, répertoire, chemin Python,
   module ou fichier, nom de pipeline, connexions réseau ; liaisons lues en JSON à l'édition), icône `simple-icons:dlthub`,
   **non prouvé** (badge « bientôt », hors `PROVEN_JOB_TYPES`) ; `create_job` du serveur MCP accepte `type: dlt`
   (objet `dlt`, aucun mot de passe git par MCP, comme sas).

## Conséquences

- Un pipeline client360 devient un job `dlt` : son dépôt, `project_dir` (là où vit `.dlt/`), `module`, une connexion
  `http` vers l'hôte git et les API, ses identifiants par les secrets du job ou les liaisons de l'ADR 0109
  (`DESTINATION__POSTGRES__CREDENTIALS…`). Plus d'image à construire par client. La migration du dépôt client360
  n'est **pas** faite ici.
- graal voit enfin ce qu'un pipeline charge : résultats, rapport et lignage, joints aux tables dbt de la même base.
- Le code du client tourne avec les paquets de l'image dlt de la plateforme. Une dépendance absente de l'image se pose
  par `docker_image` (une image du client dérivée de l'image dlt) — le clone reste fait par l'image de la plateforme.

## Ce qui ferait changer d'avis

- dlt retire ou change son crochet de suivi (`TRACKING_MODULES`) : le sitecustomize n'écrit plus rien, les trois
  lignes disent `no_pipeline` sans casser le run ; il faudrait alors lire `pipeline.last_trace` dans le répertoire
  d'état (`DLT_DATA_DIR`) après le programme.
- Des dépôts clients qui exigent des dépendances hors de l'image dlt dans la majorité des cas : une étape
  d'installation (`requirements.txt` vers un `venv` sous `/tmp`, sortie vers un miroir PyPI déclaré) deviendrait
  la règle plutôt que `docker_image`.

## Ce qui reste

- ~~Image dlt dans Harbor, premier run réel sur k3d, puis dev, avant `PROVEN_JOB_TYPES`~~ : fait. Run `complete` sur k3d par le
  binaire natif (`backend/tools/native/dlt-natif.sh`, 12/12) puis sur dev le 2026-11-09 (`ef417a78`, `dev/smoke/balayage_cve_dev.py
  --types dlt`) ; `dlt` est dans `PROVEN_JOB_TYPES`. Dépôt PRIVÉ prouvé sur dev le 2026-11-10 : run `505ea1a1` `complete` en 20 s,
  42 lignes (`dlt.rows_loaded`), dépôt GitHub privé lu avec un jeton à grain fin *Contents : Read-only* passé en
  mot de passe git (`GRAAL_DLT_DEPOT`… du balayage) ; le jeton ne paraît dans aucun journal de `graal-api` ni de
  `graal-lowcode`. **Prouvé en PROD le 2026-11-10** (`dev/smoke/balayage-prod.sh`, sous `platform-admin` : `graal-seed`
  n'existe pas dans le realm admin de prod) : run `4e8ed0d1` `complete` en 20 s, 122 lignes dans 4 tables, 12 étapes ;
  sortie vers github.com ouverte en prod comme sur dev. Console de prod (`app.graal.systems`, assistant « New job ») :
  tuile « dlt pipeline » sans badge « soon », plus aucun type « soon », 0 erreur console.
- ~~`GRAAL_RUN_METRICS` à la fusion du lot F~~ : émis depuis le 2026-11-06 (§7). Dépendances Python déclarées par le dépôt (`requirements.txt`) : non
  installées (rootfs en lecture seule, pas de sortie vers PyPI) — à trancher.
