# Déployer le pipeline corpus

Ce répertoire contient des gabarits à instancier : cinq jobs et deux workflows. Rien n'y est
applicable tel quel ; tous les identifiants et secrets sont des marqueurs `<...>`.

## Jobs (`jobs/*.json`)

Type `dlt`, un job par étape (`extract`, `clean`, `load`, `acl-refresh`, `verify`), module
`graal_corpus.<étape>`, `project_dir` `pipelines/corpus`, `python_path` `src`. À remplacer :

- `repository` : URL, révision et identifiants du dépôt cloné par l'init-container ;
- `docker_image` : l'image `runtime-images/corpus`, par son empreinte ou l'étiquette de la CI
  (l'image n'a pas été construite ni testée, voir son README) ;
- les `connection_id` des liaisons.

Liaisons (préfixes à respecter, ou à changer par `CORPUS_PREFIX_*`) :

| Étape | Liaisons |
|---|---|
| extract | `CONFLUENCE` et/ou `GRAPH` (type `http`, rôle `source`), `STORE` (type `s3`, rôle `destination`) |
| clean | `STORE` |
| load, verify | `STORE`, `ECPHORIA` (magasin Ecphoria) |
| acl-refresh | `CONFLUENCE` et/ou `GRAPH`, `STORE`, `ECPHORIA` |

Supprimez les liaisons des sources que vous n'utilisez pas. La liaison `ECPHORIA` doit fournir
`ECPHORIA_BASE_URL`, `ECPHORIA_API_KEY` (clé rédacteur), `ECPHORIA_TENANT` et, si besoin,
`ECPHORIA_SSLROOTCERT` ; elle suppose que la plateforme sache lier un job à un magasin de type
`ecphoria` (capacité livrée à part). Sans elle, une liaison `http` portant `ECPHORIA_BASE_URL` et
`ECPHORIA_API_KEY` convient.

Le jeton OAuth d'une liaison n'est pas renouvelé pendant un run : `extract` s'arrête de lui-même
(`CORPUS_MAX_RUNTIME_MINUTES`, ou l'expiration du jeton) et reprend au run suivant. Le délai du job
(`timeout_seconds`) doit rester supérieur à cette durée.

## Workflows (`workflows/*.json`)

- `corpus-sync` : chaque nuit, extract, clean, load de chaque conteneur (`for_each` sur l'entrée
  `containers`, quatre en parallèle), puis `verify`. Les étapes suivantes tournent même si une
  précédente a échoué (`trigger_rule: all_done`), car chaque étape est reprenable.
- `corpus-acl-refresh` : toutes les heures, relit les permissions et corrige les ACL.

Une planification cron exige `infrastructure_id` : remplacez `<ID_INFRASTRUCTURE>`. Remplacez aussi les
`ref` `<ID_JOB_...>` par les identifiants des jobs créés.

L'entrée `containers` est une liste de `<source>/<conteneur>` (`confluence/ENG`,
`sharepoint/<siteId>/<driveId>`). On l'obtient avec :

```sh
python -m graal_corpus.containers target=confluence
python -m graal_corpus.containers target=sharepoint site=<siteId>
```

Les deux workflows se chevauchent parfois : le verrou de conteneur fait attendre ou sauter l'un des deux
(code 75), sans corrompre le manifeste.

Les gabarits sont validés contre `backend/protocol/src/main/resources/merged.yaml` par
`tests/test_deploy_payloads.py`.
