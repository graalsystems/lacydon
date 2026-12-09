# ADR 0109 — Un job LIE les connexions de son projet : rôle, préfixe, variables du run

**Date** : 2026-11-05 · **Statut** : proposée (retour de Vincent du 2026-11-05 : « les connexions sont déclarées mais
ne servent à rien ») · **Complète** : [ADR 0071](0071-connexions-de-donnees-d-un-projet.md) (connexions d'un projet),
[ADR 0108](0108-connexion-de-chaque-ressource-geree.md) (connexion de chaque ressource gérée),
[ADR 0025](0025-un-secret-par-run-possede-par-son-job.md) (un Secret par run) · **Ne touche pas** : `options.connections`
(sortie réseau seule, lot L1), la connexion `connection_id` d'un job Sqoop, les secrets du job (`secrets`).

## Contexte

Une connexion de projet (ADR 0071) sait se tester et s'inspecter depuis graal-api, et `options.connections` ouvre sa
destination dans la NetworkPolicy du run. Mais **aucun run n'en lit les identifiants** : hors Sqoop (`connection_id`) et
le low-code (`${secret:<id>}`), un job qui veut joindre sa base ou son API doit recopier hôte, utilisateur et mot de
passe dans ses propres secrets. C'est ce que font les jobs client360 (jetons Entra et Google Analytics, DSN de la base
`analytics`) : la connexion et le secret du job disent deux fois la même chose, et seul le second sert.

Vincent a tranché : **une liaison avec un rôle (source ou destination) et un préfixe de variables**.

## Décision

1. **Contrat (additif).** Options communes d'un job : `connection_bindings: [{connection_id, role, prefix}]`,
   au plus **16**. `role` ∈ {`source`, `destination`}. `prefix` : `^[A-Z][A-Z0-9_]{0,47}$`, unique dans le job,
   ni un préfixe réservé de la plateforme (`GRAAL`, `LOWCODE`, `OTEL`, `AWS`, `KRB5`, `HADOOP`, `SPARK`, `JDK`, `JAVA`,
   `PYTHON`, `LIQUIBASE`, `POD`, `NODE`, `VIDEO` et leurs sous-préfixes `X_…`), ni le prolongement d'un autre préfixe
   du job (`A` et `A_BASE` produiraient tous deux `A_BASE_URL`). Schéma `ConnectionBinding`, champ `NON_EMPTY`.
   **Une liaison implique `connections`** : la connexion liée ouvre la sortie réseau du run comme une connexion citée
   (union des deux listes, 16 au plus).

2. **Écriture du job** (`JobManager.checkConnectionBindings`, création et PATCH, avant le contrôle des connexions
   citées) : forme ci-dessus, puis chaque connexion lue par le port des connexions **sous le droit de l'appelant**
   (`/project/read`, la règle de lecture des connexions) dans le **projet du job** — une connexion d'un autre projet ou
   d'un autre locataire n'y existe pas —, d'un type pris en charge, avec ses champs (hôte d'une base, `base_url`,
   `bucket_id`), et dont aucun nom de variable n'est déjà posé par `options.env`. Tout refus : **400 `JOB_INVALID`** qui
   nomme la liaison (`connection_bindings[i]: …`). Rien n'est ouvert à l'écriture.

3. **Les noms : une règle.** `<prefix><sep><SUFFIXE>`, `sep` = `__` si le préfixe contient déjà `__`, `_` sinon.
   - `SOURCE_PG` → `SOURCE_PG_HOST`, `SOURCE_PG_PASSWORD`… ;
   - `DESTINATION__POSTGRES` → `DESTINATION__POSTGRES__HOST`…, et **`DESTINATION__POSTGRES__CREDENTIALS`, le DSN que
     dlt lit** pour sa destination `postgres`. Le DSN est toujours posé deux fois, `_URL` et `_CREDENTIALS` (même
     valeur) : pas de cas particulier « si dlt ».

   | Famille | En clair dans le Job | Au Secret du run (`secretKeyRef`) | Fichier monté |
   |---|---|---|---|
   | Base (`postgresql`, `mysql`, `mariadb`, `sqlserver`, `oracle`) | `TYPE`, `ROLE`, `HOST`, `PORT`, `DATABASE`, `SCHEMA`, `USER`, `SSLMODE` (vocabulaire libpq : `disable`, `require`, `verify-full`), `JDBC_URL` (sans mot de passe) | `PASSWORD`, `URL` et `CREDENTIALS` = DSN `<schéma>://user:pass@hôte:port/base[?sslmode=…&sslrootcert=…]` (encodé RFC 3986 ; paramètres TLS pour PostgreSQL, et pour MySQL/MariaDB quand un certificat est épinglé, voir 5 ; schémas `postgresql`, `mysql`, `mariadb`, `mssql`, `oracle`) | — |
   | Base GÉRÉE (`data_warehouse_id`, ADR 0108) | idem, **hôte et port de l'ENTREPÔT** relus au lancement, `SSLMODE=verify-full` | idem, DSN épinglé (`sslrootcert` ; `ssl_ca` + `ssl_check_hostname` pour MySQL/MariaDB) | `SSLROOTCERT` = chemin du certificat de l'entrepôt, `/etc/graal-connections/<NOM>.pem` |
   | `http` | `TYPE`, `ROLE`, `BASE_URL`, `URL` (= `BASE_URL`, ajouté le 2026-11-06 : client360 lit `BOOND_API_URL`, `WEBFLOW_API_URL`, `PENNYLANE_<COMPTE>_API_URL` ; un préfixe `BOOND_API` les fournit), `USER` (basique), `AUTH_HEADER_NAME` | `TOKEN` (porteur, en-tête nommé), `PASSWORD` (basique), `AUTH_HEADER` (l'en-tête prêt à envoyer : `Bearer …`, `Basic …`, ou la valeur brute) | — |
   | `s3` (`bucket_id`) | `TYPE`, `ROLE`, `ENDPOINT_URL`, `BUCKET`, `REGION`, `PATH`, `URL` (`s3://bucket/chemin`) | `ACCESS_KEY_ID`, `SECRET_ACCESS_KEY` (les clés du BUCKET) | — |

   Les variables d'une liaison sont posées **après** `options.env` (et l'écriture refuse un nom posé des deux côtés).
   Conséquence de l'ajout de `URL` à `http` (2026-11-06) : un job qui posait déjà `<P>_URL` dans `options.env` à côté
   d'une liaison `http` de préfixe `<P>` est désormais refusé (400 `JOB_INVALID`, au PATCH comme au lancement) — retirer
   la variable de `env`, la liaison la fournit. Aucune collision entre liaisons : `<P>_URL` d'un préfixe `P` ne rejoint
   le nom d'une autre liaison que si l'un des préfixes prolonge l'autre, ce que la forme refuse déjà.

4. **Lancement** (`scheduler.k8s.ConnectionBindings`, qui **généralise `SqoopConnections`** à tous les types de job) :
   résolu **avant** tout le reste du lancement (identité, cible, objets Kubernetes) : un refus ne laisse rien derrière.
   - **Qui décide : l'IDENTITÉ du job, jamais le lanceur**, par `LowCodeSecrets.boundSecret` : l'identité porte
     `/secret/read` sur le secret de la connexion, et le secret porte les labels immuables `graal.systems/project` = le
     projet du job et `lowcode-host` = la destination de la connexion. **Sans exception** (revue du 2026-11-05) : la
     connexion de la **plateforme** d'un entrepôt géré (`managed: true`, secret compagnon créé par graal, ADR 0108) suit
     la même règle — `/secret/read` de l'identité sur ce secret, et ses labels. Lire l'entrepôt ne suffit PAS à
     recevoir le mot de passe de `graal_ro`.
   - **Toute connexion qui désigne un entrepôt** (`data_warehouse_id`, gérée ou non, avec ou sans `secret_id`) exige
     EN PLUS `/datawarehouse/read` de l'identité sur cet entrepôt, contrôlé AVANT de relire l'entrepôt, d'ouvrir son
     hôte à l'egress et de monter son certificat. Un entrepôt lisible mais non géré par graal reste refusé.
   - Un bucket : ses clés, aux règles de `LowCodeS3Credentials` (label du projet sur le bucket, `/bucket/read`, et
     **`/bucket/edit` pour une destination**). Un job sans identité ne reçoit aucun secret. Refus : **400
     `RUN_CONNECTION_INVALID`** qui nomme la liaison, le droit manquant et les labels attendus — jamais la valeur.
   - **Toute valeur secrète passe par le Secret du run** (`<clé>-run-credentials`, ADR 0025 : `ownerReference` vers
     son Job), sous la clé `binding.<NOM>` : le point, qu'aucun nom de variable ne contient, sépare ces clés de celles
     de la plateforme par construction. Le conteneur principal les lit par `secretKeyRef` ; le certificat d'un entrepôt
     géré est monté en lecture seule (volume `secret`, `items` = les seules clés `binding.*` de fichiers, 0444). Aucun
     init-container ne les voit.
   - **Jamais vers un cluster du locataire** : une liaison qui porte une valeur secrète ou un fichier vers une
     infrastructure non fiable ou un device rend **400 `INFRASTRUCTURE_NOT_TRUSTED`** (comme la keytab, le mot de passe
     Sqoop ou les clés du lac) ; un run sur device est refusé dès la résolution (`RUN_CONNECTION_INVALID`), un device en
     mode agent par `DEVICE_IDENTITY_UNSUPPORTED`.
   - **Périmètre** : le conteneur principal de `job.yaml.ftl` (tous les types de job ordinaires). Un job **continu** ou
     une construction d'image refuse ses liaisons au lancement (400 `RUN_CONNECTION_INVALID`), plutôt que de partir sans
     elles ; les pods secondaires (workers Spark distribués, TaskManagers Flink) ne les reçoivent pas.

5. **Base gérée : l'épingle dans les runs.** Le « Non couvert » de l'ADR 0108 (« les runs chiffrent sans épingler ») est
   fermé pour les runs qui LIENT la connexion : `SSLMODE=verify-full`, `SSLROOTCERT` (fichier), DSN et URL JDBC
   (`sslrootcert` pour pgjdbc, `serverSslCert` pour le pilote MariaDB) visent le certificat de l'entrepôt. Une base
   gérée d'avant TLS (sans certificat) garde le `ssl_mode` de la connexion. Sqoop (`connection_id`) et le low-code ne
   changent pas.
   - **DSN MySQL/MariaDB épinglé** (revue du 2026-11-05 : sans paramètre, `_URL` et `_CREDENTIALS` partaient sans
     TLS) : `mysql://…/base?ssl_ca=/etc/graal-connections/<P>_SSLROOTCERT.pem&ssl_check_hostname=true` (idem
     `mariadb://`). C'est la forme du dialecte **MySQLdb de SQLAlchemy**, partagée par `mysql+pymysql://`,
     `mariadb+pymysql://` et `mysql://` (mysqlclient) : les clés `ssl_*` de l'URL deviennent le dictionnaire `ssl` du
     pilote ; avec `ca`, PyMySQL exige le certificat (`CERT_REQUIRED`) et vérifie le nom. **mysql-connector-python
     ne l'accepte pas** (`ssl_check_hostname` lui est inconnue, il refuse l'argument) : avec lui, lire `_HOST`,
     `_PORT`, `_USER`, `_PASSWORD` et passer `ssl_ca=<_SSLROOTCERT>`, `ssl_verify_identity=True`. Lu dans les sources
     des pilotes, **non exécuté** contre une vraie base.

## Alternatives écartées

- **Noms fixes par type** (`PGHOST`, `PGPASSWORD`…) : un job qui lit deux bases (source et destination) ne peut pas.
- **Préfixe dérivé du nom de la connexion** : un renommage dans la console casserait le code du job ; le préfixe est un
  contrat du JOB, choisi par son auteur.
- **Ouvrir le secret sous les droits du LANCEUR** : un administrateur qui lance le job d'un auteur livrerait au pod un
  secret que l'auteur ne lit pas (même raisonnement que la revue du 2026-09-30 sur les clés S3 du low-code).
- **Monter tout le Secret du run en fichiers** (`envFrom`/volume entier) : livrerait au code de l'utilisateur
  l'identité du job et les identifiants des init-containers. Chaque clé est citée une par une.
- **Un DSN en clair quand la connexion n'a pas de mot de passe** : deux règles au lieu d'une ; le DSN va toujours au
  Secret du run.
- **Calculer côté graal-api un jeton OAuth ou JWT et le remettre au run** : un jeton expire pendant un run long et
  ferait de graal-api un émetteur de jetons tiers ; écarté, voir « Ce qui reste ».

## Sécurité

- Aucune valeur secrète dans le Job rendu, ni dans une ConfigMap, ni dans un journal (`toString` des résolutions sans
  valeurs, messages d'erreur sans valeur) : `TemplateComplianceTest#boundConnectionsCarryNoSecretInTheJob`.
- La décision ne dépend que de l'identité du job et de labels immuables : ni le lanceur, ni le corps du job ne peuvent
  envoyer un mot de passe vers une autre destination que celle de sa connexion.
- Les préfixes réservés et l'interdiction d'imbrication empêchent une liaison de remplacer une variable de la
  plateforme (`GRAAL_*`, `AWS_*` du low-code, `KRB5*`) ou une autre liaison.
- `backend/CLAUDE.md`, règle 9 : nouvelle exception écrite et bornée.
- **Ce que la borne n'est PAS** (revue du 2026-11-05) :
  - **Une liaison `source` d'un bucket reçoit les clés RW du bucket.** `role` ne décide que du droit exigé
    (`/bucket/read`, plus `/bucket/edit` pour `destination`) ; les clés remises sont les mêmes, celles du bucket, qui
    écrivent. Il n'existe aujourd'hui aucune clé en lecture seule par bucket : un code de job lié en `source` peut
    écrire dans le bucket.
  - **Pour du code arbitraire, le label `lowcode-host` ne borne plus l'usage du secret.** Dans le low-code, graal
    écrit le code qui ouvre la connexion : le label garantit que le mot de passe ne part que vers sa destination. Un
    job lié exécute le code de son auteur, qui reçoit la valeur en variable et peut l'envoyer où son egress le permet.
    La frontière réelle est donc **« identité qui porte `/secret/read` + label projet »** : **qui peut éditer un job
    portant l'identité X obtient les secrets du projet que X lit** (il lie la connexion, lance, et lit la variable).
    Accorder `/identity/use` sur X, ou `/job/edit` sur un job qui la porte, c'est accorder ces secrets. Le label
    `lowcode-host` reste exigé (il empêche de remettre un secret avec une connexion d'une AUTRE destination), mais ne
    protège pas contre l'auteur du job.
  - À la modification, les connexions (liées, puis citées dans `connections`) ne sont lues qu'APRÈS le contrôle du
    droit d'éditer le job (`updateJob` : dans `doIfAnyPermissions`) ; avant, un lecteur du projet recevait 400
    `RUN_CONNECTION_INVALID` « … is not a data connection of project » pour un PATCH qu'il n'avait pas le droit de
    faire (`ConnectionBindingsContextTest#bindingsAreReadAfterTheEditRight`).

## Ce qui reste

- ~~OAuth `client_credentials` (Entra) et JWT RS256 (compte de service Google Analytics) : non implémentés.~~ **Décidé
  et fait par l'[ADR 0112](0112-jeton-oauth-d-une-connexion-http-obtenu-par-le-run.md)** (2026-11-05) : le jeton est obtenu
  par un init-container de la plateforme, le conteneur principal ne voit ni le secret client ni la clé ; la proposition
  ci-dessus (« le run échange lui-même », clé montée dans le conteneur principal) est écartée.
- Types non liables : `sftp`, `hdfs`, `hive-metastore`, `trino`, `kafka`, `pulsar` (400 à l'écriture ; ils restent
  citables dans `connections`).
- Sortie réseau d'une connexion `s3` vers un endpoint hors plateforme : comme pour le low-code, non ouverte par la
  liaison.
- Jobs continus, pods secondaires des types distribués, construction d'image : sans liaison (refus nommé).
- Console : l'écran d'édition du job (choisir une connexion, un rôle, un préfixe ; afficher les variables) — chantier
  suivant. Client front régénéré à partir du contrat (`web/packages/api`, généré, non suivi par git).
- Non vérifié : un run réel sur k3d (Secret du run, `secretKeyRef`, montage du certificat, connexion `verify-full` à
  une base gérée), dev, prod, le job dlt d'client360 lui-même.

## Tests

- `ConnectionBindingsTest` (résolveur, vrai `LowCodeSecrets` et vrai `LowCodeS3Credentials`, RBAC et coffre doublés) :
  toutes les familles, convention dlt, base gérée (hôte de l'entrepôt, certificat ; `/datawarehouse/read` seul →
  refus, `/secret/read` exigé en plus ; MySQL géré épinglé), toute connexion à `data_warehouse_id` sans
  `/datawarehouse/read` → refus avant toute lecture de l'entrepôt, refus (identité sans droit, sans identité, secret
  lié ailleurs, autre projet, device, destination S3 sans `/bucket/edit`).
- `TemplateComplianceTest#boundConnectionsCarryNoSecretInTheJob` : aucune valeur secrète dans le Job rendu ;
  `secretKeyRef` vers le seul Secret du run ; montage en lecture seule des seules clés de fichiers.
- `ConnectionBindingsContextTest` (vrai contexte) : écriture refusée pour une connexion d'un autre projet et d'un autre
  locataire, préfixe invalide ou réservé ; liaison relue telle quelle ; identité sans droit → refus au lancement ;
  PATCH d'un lecteur du projet → 403 avant toute lecture des connexions.
