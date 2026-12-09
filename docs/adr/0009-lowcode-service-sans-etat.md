# ADR 0009 — Le moteur low-code est un service sans état

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `lowcode/`, et une
conséquence à trancher côté `backend/`

## Contexte

Le moteur low-code a été importé du legacy tel quel au J1. Il portait, en plus
de sa fonction (un DAG en entrée, du code Pandas/PySpark/Dask/Flink/Beam/Java
en sortie), trois choses qui n'en font pas partie :

1. **des sessions Zeppelin** (`src/etl/session/**`) — la « preview live », que le
   périmètre v1 range explicitement en **supprimer** ;
2. **une galerie de templates** (`src/etl/marketplace/**`) synchronisée depuis
   GitHub, avec `OWNER="graalsystems"`, `REPO="catalog"` et un **SHA d'arbre
   figé en dur** jamais rafraîchi ; le périmètre v1 la range en **masquer** ;
3. **un schéma Postgres `s_lowcode` piloté par Liquibase**, qui n'existait que
   pour stocker les sessions et les templates.

Ce troisième point avait un coût disproportionné. Liquibase est du Java :
`pyliquibase` imposait `apt-get install -y openjdk-11-jdk` **dans l'image
Python**. Un JDK complet, une deuxième chaîne de migration à maintenir, et une
image qui ne pouvait plus être petite — pour deux tables.

Il avait aussi un coût de sécurité : la ConfigMap du legacy
(`low-code-configmap.yaml`) livrait au moteur `DATABASE_URL`, `CLIENT_SECRET` et
`GITHUB_TOKEN`. Or ce service **exécute des visiteurs sur un DAG fourni par
l'utilisateur**. Moins il détient, mieux la plateforme se porte.

## Décision

**`lowcode/` est un service interne, sans état et sans secret.** Il ne parle ni
à une base, ni à Keycloak, ni au stockage objet de la plateforme : il reçoit un
DAG, il rend du texte.

Concrètement :

- `src/etl/session/**`, `src/etl/marketplace/**`, `src/etl/database/**`,
  `src/etl/db/**`, `liquibase.properties`, `init.sql` et `postgres.Dockerfile`
  sont supprimés ;
- le SDK `github.com/graalsystems/sdk`, `pyliquibase`, `oauthlib`,
  `requests-oauthlib` et le JDK de l'image disparaissent avec eux ;
- la configuration se réduit à `HOST`, `PORT`, `WORKERS`, `LOG_CONFIG` et
  `LOWCODE_ROOT_PATH`. Aucune n'est confidentielle — c'est ce qui permet au
  chart `deploy/graal` de ne monter **aucun `secretRef`** sur ce pod.

**Ce qui est gardé, et qu'il ne faut pas confondre** : `sqlalchemy`,
`psycopg2-binary`, `pyarrow`, `pandas` et `adlfs` restent des dépendances de
runtime. Elles servent à `POST /tasks/{task_id}/metadata`, qui lit un
**échantillon de la source de l'utilisateur** pour en déduire les colonnes. Ce
n'est pas un stockage applicatif.

**Les visiteurs DAG → code sont tous gardés**, y compris ceux qui servaient à la
preview. `Dag.get_notebook_code()` — qui rend le code ligne à ligne plutôt qu'en
archive — est conservé : c'est la forme dont l'éditeur de la console aura besoin,
son ancien appelant Zeppelin n'y change rien.

## Conséquences

- L'image passe de « Python + JDK 11 + poetry » à un `python:3.13-slim` épinglé
  par digest, en `USER 10001`, rootfs en lecture seule, sans JDK. Le forçage
  `runAsUser` que `deploy/graal/templates/lowcode.yaml` applique « en attendant »
  peut être retiré (il reste inoffensif).
- **La galerie de templates devra être réimplémentée ailleurs.** Sa place est
  `graal-api`, qui a déjà Postgres, Liquibase, l'authentification et le
  multi-tenant — pas un second sous-système de persistance dans un service
  Python interne. En v1 elle est masquée : les opérations correspondantes du
  contrat répondent **501 `feature_disabled`**, conformément à la règle 2 de
  `CLAUDE.md`. Rien du contrat public ne change du fait de cette suppression,
  puisque `lowcode` n'est jamais exposé directement.
- Les templates du legacy ne sont **pas migrés** : ils vivaient dans un arbre
  GitHub figé sur un SHA de 2023, dans un dépôt `graalsystems/catalog` dont
  l'accès n'est pas garanti. À reconstruire depuis les DAG d'exemple si la
  galerie revient.
- Revenir en arrière se fait par `git revert` : le code supprimé reste dans
  l'historique de la branche `lowcode/modernisation`.
- Les tests e2e des sessions partent avec le reste, ainsi que le conteneur
  `apache/zeppelin:0.10.0` de `docker-compose.test.yaml`.
