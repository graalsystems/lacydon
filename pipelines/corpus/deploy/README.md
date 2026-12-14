# Déployer le pipeline corpus

Ce répertoire contient des gabarits à instancier : cinq jobs et deux workflows. Rien n'y est
applicable tel quel ; tous les identifiants et secrets sont des marqueurs `<...>`.

## Jobs (`jobs/*.json`)

Type `dlt`, un job par étape (`extract`, `clean`, `load`, `acl-refresh`, `verify`), module
`graal_corpus.<étape>`, `project_dir` `pipelines/corpus`, `python_path` `pipelines/corpus/src` (les deux
se lisent depuis la racine du dépôt, pas l'un depuis l'autre). À remplacer :

- `repository` : URL, révision et identifiants du dépôt cloné par l'init-container ;
- `connections` : l'`id` d'une connexion `http` du projet vers l'hôte du dépôt git (`base_url`
  `https://<hôte>`) : c'est elle qui ouvre la sortie réseau du clone ; pour `extract` avec SharePoint, aussi une connexion
  `http` sans authentification vers `https://<tenant>.sharepoint.com`, où Graph redirige les téléchargements (à retirer sans
  SharePoint) ;
- `docker_image` : l'image `runtime-images/corpus`, par son empreinte ou l'étiquette de la CI ;
- les `connection_id` des liaisons.

Liaisons (préfixes à respecter, ou à changer par `CORPUS_PREFIX_*`) :

| Étape | Liaisons |
|---|---|
| extract | `CONFLUENCE` et/ou `GRAPH` (type `http`, rôle `source`), `STORE` (type `s3`, rôle `destination`) |
| clean | `STORE` |
| load, verify | `STORE`, `ECPHORIA` (magasin Ecphoria) |
| acl-refresh | `CONFLUENCE` et/ou `GRAPH`, `STORE`, `ECPHORIA` |

Supprimez les liaisons des sources que vous n'utilisez pas.

La liaison `ECPHORIA` désigne la connexion de type `ecphoria` que la plateforme crée dans le projet pour
un magasin géré de moteur `ecphoria` (ADR 0109 étendue ; l'`id` de cette connexion remplace
`<ID_CONNEXION_DU_MAGASIN_ECPHORIA>`). Elle fournit `ECPHORIA_BASE_URL`, `ECPHORIA_API_KEY`,
`ECPHORIA_TENANT` (`default`) et, seulement si l'adresse du magasin est en https, `ECPHORIA_SSLROOTCERT`
(le magasin sert du http clair aujourd'hui : la variable est alors absente). Le **rôle** de la liaison
est le mode d'accès :

| Étape | Rôle | Clé remise | Droit exigé de l'identité du job |
|---|---|---|---|
| load, acl-refresh, verify | `destination` | clé d'écriture (`write-api-key`) | `/datastore/edit` sur le magasin |

`verify` exige la clé d'écriture : les comptes de `GET /documents/stats` (`documents`, `restricted`) ne sont entiers
que pour les clés d'écriture, de service et d'administration, une clé de lecture seule ne voit que les documents non
restreints. Avec le rôle `source`, `verify` s'arrête en erreur de configuration (code 2) plutôt que de déclarer un écart
qui n'existe pas.

La clé d'administration n'est jamais liable à un job. La clé arrive par le Secret du run, jamais en
clair dans le Job. La NetworkPolicy du magasin admet déjà les pods des runs du locataire. Le magasin
doit être du même projet que le job (une connexion d'un autre projet est refusée), déployé, et son
image épinglée par l'exploitant (sans image, sa création répond 501). Cette liaison a tourné sur un cluster
le 2026-12-13 ; les gabarits eux-mêmes sont validés contre le contrat, pas encore lancés tels quels.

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
