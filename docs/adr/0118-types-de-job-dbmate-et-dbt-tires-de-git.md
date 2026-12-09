# ADR 0118 — Types de job `dbmate` et `dbt` tirés de git : plus aucune image client pour les jobs de client360

**Date** : 2026-11-14 · **Statut** : acceptée · **S'appuie sur** : [ADR 0110](0110-type-de-job-dlt-tire-de-git.md)
(le patron : dépôt git cloné par l'init-container `git-clone`, image de la plateforme),
[ADR 0109](0109-les-jobs-lient-leurs-connexions.md) (connexions liées : la base visée),
[ADR 0025](0025-un-secret-par-run-possede-par-son-job.md) (Secret du run),
[ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md) (scellement) · **Ne touche pas** : le dépôt
client360, `dev/smoke/client360/`, le datawarehouse.

## Contexte

Après `dlt` (ADR 0110), il reste deux jobs de client360 qui tournent dans une image du client : les migrations SQL
(`dbmate --migrations-dir database/migrations --no-dump-schema up`, puis `python database/scripts/apply_role_passwords.py`
qui lit `DATABASE_URL` ou `POSTGRES_*` et les secrets `BI_*_PASSWORD`) et les transformations `dbt`. Le type `dbt`
existait, mais il suppose que le projet est dans l'image du client (`project_dir` absolu). Objectif : ces deux jobs
tirent leur code d'un dépôt git et tournent dans une image de la plateforme.

## Décision

1. **Type `dbmate`** (`DbmateOptions`, contrat `DbmateOptions` additif). Champs : `repository` (`GitLibrary`, mêmes règles
   que `dlt` : https, mot de passe scellé dans le job, `GitRepositories`), `migrations_dir` (relatif au dépôt, défaut
   `db/migrations`), `command` dans une **liste fermée** `up` (défaut), `migrate` (synonyme), `status`, `rollback` —
   jamais `drop` ni `create` : un job ne détruit ni ne crée de base —, `no_dump_schema` (vrai par défaut), `after`
   (un `.py` du dépôt lancé après des migrations réussies, refusé avec `status` et `rollback`), `python_path`.
2. **La base visée** : la liaison `destination` de `connection_bindings` (ADR 0109) — sa variable `<préfixe>_URL` devient
   `DATABASE_URL`, lue par dbmate dans l'environnement, jamais en argument — ou, sans liaison, une variable ou un secret
   `DATABASE_URL` du job. Ni l'un ni l'autre : 400 à l'écriture. Une liaison qui n'est pas PostgreSQL : le run s'arrête (code 2).
3. **Exécution** (`dbmate.run.sh.ftl`, modèle `DbmateRunModel`) : clone par l'init-container `git-clone` (image dlt, seule
   porteuse du mot de passe git), puis dbmate, puis le script `after`. **Code de sortie = celui de dbmate ; s'il est nul,
   celui du script `after`.** La sortie de dbmate est gardée et une ligne `GRAAL_RUN_RESULTS` (outil, commande, statut,
   migrations appliquées ou annulées) est émise. Toute valeur variable passe par `shq` (aucune interprétation shell).
4. **Image `runtime-images/dbmate`** : dbmate 2.37.0 épinglé (2.27.0 refusée par le scan de la CI, 2026-11-14), sha256 vérifié par architecture, python 3.12 + psycopg 3
   (`requirements.lock`), uid 10001, tini, rootfs en lecture seule, `smoke.sh`. Valeur de chart
   `graal.runtime.images.dbmate` (`GRAAL_RUNTIME_IMAGE_DBMATE`) **vide jusqu'à la première construction par la CI** :
   un job dbmate répond alors **501 `feature_disabled` `runtime-image/dbmate`** (jamais 404). La CI est déclarée comme
   celle de dlt (les déclencheurs de la CI, déclencheur `graal-runtime-dbmate-trigger`).
5. **`dbt` tiré de git** : `repository` (`GitLibrary`) devient facultatif dans `DbtOptions` ; avec lui, `project_dir` et
   `profile` sont **relatifs au clone** (règles `DbtGit` : ni `/` en tête, ni segment `..`) et l'image dbt de la plateforme
   (sans git) reçoit le clone de l'init-container `git-clone`. **Sans `repository`, rien ne change** (chemin absolu dans
   l'image du client).
6. **Console et MCP** : descripteur `dbmate` dans le registre des types de job (fr/en), non « prouvé » (pas de badge
   levé) ; l'outil MCP de création accepte `type: dbmate` avec les mêmes contrôles que le serveur, et refuse tout
   mot de passe git transporté par un agent (règle de sas de dlt).

## Conséquences

- client360 n'a plus d'image client pour ses jobs dlt, dbmate et dbt, sous réserve de la construction de l'image dbmate
  par la CI puis de la pose de son digest (action de l'exploitant, hors de ce lot).
- Contrat : additif uniquement (`DbmateOptions`, `DbtOptions.repository`) ; client web régénéré à l'identique
  (`web/packages/api/contract/merged.yaml` = `backend/protocol/.../merged.yaml`).
- Le type `dbmate` ne peut pas détruire de base : l'écart avec un `dbmate drop` manuel est voulu.
- Surface de sécurité : le script `after` est du code du dépôt exécuté avec les secrets du job ; il tourne dans le même
  pod restreint (PSA restricted, non-root, rootfs en lecture seule) et la sortie réseau reste limitée aux connexions du job.

## Preuves

- Tests : `DbmateProgramsTest`, `GoldenTemplatesTest` (goldens `dbmate`, `dbmate-git`, `dbt-git`),
  `TemplateComplianceTest` (PSA restricted), `ShellInjectionTemplatesTest`, `JsonTypeNamesTest`, `ContractStabilityTest`
  (457 schémas), `OpenApiContractCoverageTest` ; web : `job-types.test.ts`, typecheck et lint, tests MCP.
- `./deploy/check-charts.sh graal` : helm lint et kubeconform verts.

## Non vérifié

- Aucun run réel sur cluster (k3d ni dev) : l'image dbmate n'est pas encore publiée par la CI.
- Le comportement de `apply_role_passwords.py` n'est pas rejoué ici : il dépend du dépôt client360.
- `dbt` tiré de git : couvert par golden et conformité, pas par un run réel.

## Revue sécurité (2026-11-14)

- **Épingler `revision` en prod** sur un commit complet (40 caractères) : un code tiré d'une branche s'exécute avec les
  secrets du job ; une branche mobile laisse quiconque peut y pousser l'exécuter.
- `rollback` n'est **pas exposé aux agents MCP** (enum de l'outil) : console et API seulement ; le backend l'accepte.
- Un DSN avec mot de passe va dans un **secret** `DATABASE_URL`, jamais dans `options.env` (refusé en 400).
- Le clonage n'admet que https, sans redirection ; l'aide GIT_ASKPASS vit en mémoire dans l'init-container seul.
