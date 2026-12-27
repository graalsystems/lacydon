---
title: Installation
description: Prérequis, les deux namespaces, ce que votre équipe plateforme fournit, et les variables d'environnement qui décident si l'installation fonctionne.
---

**graal Data Platform** s'installe **chez vous**, par un chart Helm, dans deux namespaces d'un
cluster Kubernetes que vous administrez. Cette page dit ce qu'il faut avoir avant de commencer, ce
que la plateforme attend de votre équipe, et quels objets l'installation crée — ou ne crée pas —
dans votre cluster.

## Ce qu'il faut

| Élément                                     | Précisions                                                                                                                                                                                                                                                         |
| ------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **Kubernetes**                              | Une distribution qui fournit un contrôleur d'entrée, la gestion des certificats, la synchronisation des secrets et un opérateur PostgreSQL (voir plus bas). Deux namespaces, fournis par votre équipe plateforme. Les pods respectent le profil **PSA restricted** |
| **PostgreSQL**                              | Une base applicative dédiée. Le déploiement de référence utilise un opérateur qui génère lui-même les mots de passe des rôles                                                                                                                                      |
| **Keycloak 26**                             | Un realm par tenant, plus un realm d'administration. Fédération de votre annuaire possible                                                                                                                                                                         |
| **Un stockage objet S3**                    | MinIO, Ceph RGW ou équivalent : buckets de données et tables Apache Iceberg                                                                                                                                                                                        |
| **Un relais SMTP**                          | Invitations, notifications, réinitialisation de mot de passe. Sans lui, ces fonctions se taisent — la plateforme démarre quand même                                                                                                                                |
| **Un contrôleur d'entrée et un certificat** | Un seul nom d'hôte suffit pour la console et l'API, qui le partagent                                                                                                                                                                                               |
| **Un registre d'images**                    | Celui que vous contrôlez : images de la plateforme et images de runtime (Python, Spark, Jupyter, VS Code)                                                                                                                                                          |

Le moteur SQL (Trino) et la façade de suivi d'expériences (compatible avec le client MLflow, dont
elle implémente un sous-ensemble) sont déployés par la plateforme, pas à fournir.

Une contrainte à connaître sur le registre : le dépôt des **images de runtime** publiques doit être
accessible en **tirage anonyme** : le namespace d'exécution ne porte aucun secret de tirage à demeure.
Une image de runtime privée (les variantes GPU, sous licences NVIDIA) se tire avec un identifiant en lecture seule
que la plateforme remet **au run**, dans un secret créé à son lancement et supprimé avec lui
(`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`). Les images de la plateforme, elles, peuvent venir d'un dépôt
privé. Chaque image de runtime
est une valeur du chart : changer de registre, c'est changer ces valeurs, sans toucher au code.

## Les deux namespaces

L'installation occupe **deux** namespaces, et la séparation est structurante :

| Namespace             | Ce qui y vit                                            | Pourquoi                                                                                                                                                              |
| --------------------- | ------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| namespace applicatif  | console, API, moteur low-code, services de plateforme   | c'est la zone de confiance de la plateforme                                                                                                                           |
| namespace d'exécution | les jobs et les espaces de travail **des utilisateurs** | un espace de travail exécute du code d'utilisateur : **aucun secret de la plateforme** n'y est monté ; seuls les secrets éphémères d'un run y vivent, le temps du run |

Dans le déploiement de référence ils s'appellent `graal` et `graal-run`. C'est cette séparation qui
permet de dire qu'un utilisateur qui exécute du code arbitraire ne lit pas les identifiants de la
plateforme : ils ne sont pas dans son namespace.

Les images de runtime publiques sont tirées **anonymement** depuis un dépôt public de votre registre,
sans secret de tirage, pour la même raison. Corollaire : **rien de confidentiel, et jamais l'image d'un
client, dans ce dépôt-là.**

## Ce que l'installation ne crée pas

C'est volontaire et c'est vérifié au rendu du chart : l'installation **ne crée ni ne demande** le
droit de créer :

- **aucun namespace** — un namespace est une frontière réseau et un plafond de ressources : il ne
  s'auto-déclare pas ;
- **aucun `Secret`** ;
- **aucun objet cluster-scoped** : pas de `ClusterRole`, pas de `ClusterRoleBinding`, pas de
  `StorageClass`, pas de `ClusterIssuer` ;
- **aucune CRD installée par la Data Platform** — le déploiement de référence **consomme** en revanche les
  ressources personnalisées de quatre familles fournies par votre plateforme : entrée, certificats,
  secrets et base de données ;
- **aucun `Role`, `RoleBinding`, `NetworkPolicy`, `ResourceQuota` ni `LimitRange`** : vos
  garde-fous restent les vôtres, et un locataire qui écrit son propre RBAC n'a pas de plafond
  visible.

Ce que votre équipe plateforme fournit donc **une fois**, avant l'installation : les deux
namespaces avec leur quota et leur politique réseau, un `ServiceAccount` d'exécution dans le
namespace d'exécution, et une `Role` **namespacée** (le chart générique `graal-runtime` la décrit)
qui autorise l'API à y créer, pour chaque run, ses jobs et pods, ses services, ses configmaps, ses
secrets éphémères et sa `NetworkPolicy`, puis à les supprimer avec lui. L'API ne crée ni
`ServiceAccount` ni `RoleBinding`.

### Un namespace pour les bases et les moteurs SQL dédiés

Une base managée, ou le moteur SQL dédié à une organisation, tourne des mois à côté de ses données. Il ne
tourne jamais dans le namespace d'exécution, où les utilisateurs exécutent leur code : l'API l'y refuse. Donnez à
chaque organisation qui en a besoin son propre namespace, préparé avec le même chart et deux options de plus (et
`platformNamespace` quand l'API ne vit pas dans `graal`) :

```bash
helm upgrade --install graal-runtime-acme deploy/graal-runtime --namespace acme \
  --set runNamespace=acme \
  --set managedDatabases=true \
  --set managedSqlEngines=true
```

- `managedDatabases` ajoute les StatefulSets et leurs volumes ;
- `managedSqlEngines` ajoute `patch` sur les Secrets : sans lui, un moteur dédié qui a été arrêté **ne redémarre
  pas**, parce que ses identifiants sont renouvelés à chaque démarrage.

Ces charges passent le niveau de sécurité des pods `restricted` : vous pouvez l'imposer au namespace. Les images des
bases viennent de votre registre (`api.managedDatabaseImages.postgresql`, `.mysql`, `.mariadb` dans les valeurs de la
plateforme) ; il n'y a pas de valeur par défaut, et un moteur sans image répond 501.

Ensuite, en administrateur de la plateforme, déclarez une infrastructure qui vise ce namespace et qui est **privée** à
l'organisation (`POST /infrastructures?private_tenant_id=<organisation>`). Sans ce paramètre, elle est partagée par
toutes les organisations, et l'API refuse d'y poser une base ou un moteur dédié.

Terminez par `POST /infrastructures/{id}/check`. Il demande au cluster, droit par droit, ce que l'API peut faire dans ce
namespace. Les droits marqués `required: false` sont ceux dont un namespace de runs se passe : ici, `patch secrets` et
les `statefulsets` doivent être accordés aussi.

Un moteur dédié branché sur le lac lit les fichiers de ses tables à l'adresse du stockage objet
(`polaris.storage.endpoint` dans les valeurs de la plateforme, par défaut `api.s3.endpointInternal`), et ses règles réseau
n'ouvrent que cette adresse. L'API résout de nouveau ce nom chaque minute : un stockage qui se déplace est suivi sans
redémarrage. Deux cas demandent un geste :

- **un stockage dans le cluster** : selon le plugin réseau, une règle par adresse vise les pods ou l'adresse du Service. Si
  les requêtes du moteur finissent en `DATAWAREHOUSE_QUERY_TIMEOUT`, mettez le stockage derrière un Service sans adresse
  propre (`clusterIP: None`), dont le nom rend les adresses des pods, ou ajoutez une NetworkPolicy à vous qui laisse le
  namespace du moteur les joindre : les règles s'additionnent ;
- **un stockage dont le nom rend d'autres adresses à chaque réponse**, comme le point d'accès public d'un grand cloud :
  ouvrez ses plages avec une NetworkPolicy à vous.

Un moteur prend ses règles d'accès et ses adresses (l'API, le stockage) de la plateforme **quand il démarre**. Après une mise
à jour de la plateforme, ou quand l'un de ces noms change, redémarrez chaque moteur dédié : depuis la page de l'entrepôt dans
la console, ou avec `POST /datawarehouses/{id}/rotate`. Un moteur créé avant que la plateforme serve le lac est à recréer pour
le lire.

Conséquence pratique : **la Data Platform ne peut pas s'installer avec un compte cluster-admin par accident**,
et un audit de vos habilitations n'a pas à faire confiance à notre documentation — le rendu du chart
se relit.

## Les variables qui comptent

Le chart en expose beaucoup ; six familles décident si l'installation fonctionne.

### `GRAAL_SECRETS_SALT_KEY` — obligatoire, à sauvegarder, rotative

C'est la clé racine du coffre des locataires : les secrets d'un projet (vos identifiants vers vos
systèmes) sont **chiffrés au repos** en base, en **AES-256-GCM**, avec une clé dérivée de ce sel par
**HKDF-SHA256** — une clé distincte par locataire, de sorte qu'une valeur copiée d'un locataire à un
autre ne s'ouvre pas.

- **Obligatoire** : absente, trop courte ou vide, l'API **refuse de démarrer** en nommant la
  variable. C'est le seul réglage dont l'absence arrête le démarrage, et c'est délibéré — un repli
  silencieux sur une clé par défaut serait pire qu'un refus.
- **Rotative** : chaque secret est chiffré par une clé de données, elle-même scellée par la racine
  (chiffrement par enveloppe, format `enc:v2`). Pour changer de racine, la nouvelle va dans
  `GRAAL_SECRETS_SALT_KEY`, l'ancienne dans `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, et l'on retire
  l'ancienne quand `GET /secrets-rotation` rend `complete: true`. Si vous avez retiré une ancienne
  racine après une rotation faite avec la version 0.2.2 ou antérieure, qui laissait plusieurs sortes
  de secrets sous elle, remettez-la dans `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, redémarrez, attendez
  `complete: true`, puis retirez-la de nouveau. `failed` compte les valeurs qu'une passe n'a pas pu reprendre,
  nommées dans le journal de l'API : celles que quelqu'un d'autre a modifiées pendant que la passe les écrivait sont
  reprises quand vous renvoyez `POST /secrets-rotation`, les valeurs illisibles demandent la racine qui les a scellées.
  Si `complete` reste à `false` alors que `failed` vaut 0 et que `endpoints_on_previous_key` est vide, une réplique pas
  encore redémarrée a écrit une valeur sous l'ancienne racine : envoyez aussi un `POST`. Un `POST` envoyé pendant qu'une
  passe tourne encore répond 409 `SECRETS_ROTATION_RUNNING` : renvoyez-le un instant plus tard.
- **À partir de trois répliques**, une réplique redémarrée peut sceller des valeurs avec la nouvelle racine pendant
  qu'une autre, pas encore redémarrée, répond toujours : celle-ci ne sait pas les ouvrir, et ces requêtes échouent
  jusqu'à son redémarrage. Pour l'éviter, redémarrez une fois de plus avant : la racine inchangée, la nouvelle dans
  `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`. Chaque réplique ouvre alors les deux, et vous pouvez échanger les deux racines.
- **Les points de service de modèles** tirent deux clés d'accès de la racine. Tant que l'ancienne racine est
  listée, ceux déjà déployés continuent de répondre et leurs pods peuvent redémarrer. Après le redémarrage de
  l'API, et à chaque `POST /secrets-rotation`, la plateforme réécrit leurs Deployments avec la nouvelle racine :
  leurs pods sont remplacés, le cluster doit donc avoir la place pour les nouveaux.
  `endpoints_on_previous_key`, dans `GET /secrets-rotation`, nomme les points de service (identifiants de
  l'organisation et du point de service) qui ont encore besoin de l'ancienne racine, et `complete` reste à
  `false` tant que la liste n'est pas vide, points de service arrêtés compris. Un point de service qui y reste a
  des pods pas encore remplacés, ou un cluster que l'API n'atteint pas (le journal de l'API le dit) : corrigez
  puis renvoyez `POST /secrets-rotation`, ou supprimez le point de service et recréez-le. Retirer l'ancienne
  racine alors qu'il est listé l'empêche de répondre. Un point de service écrit sous une racine qui n'est pas listée
  n'est pas signalé et ne répond pas : remettez cette racine dans `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, redémarrez,
  attendez `complete: true`, puis retirez-la de nouveau.
- À générer avant la première installation, par exemple
  `openssl rand -hex 16` (au moins 32 caractères), puis à sauvegarder comme vous sauvegardez une
  clé de chiffrement de base de données. **La perdre équivaut à perdre les secrets des projets.**

#### Donner la racine depuis ailleurs

Par défaut, le chart lit la racine dans le Secret applicatif. `api.saltKeyFrom: external` change cela :

- le chart ne donne à `graal-api` ni `GRAAL_SECRETS_SALT_KEY` ni `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` ;
- il ne les exige plus dans le Secret ;
- autre chose DOIT fournir la propriété `graal.secrets.salt-key` au démarrage de `graal-api`, par exemple un module
  complémentaire. Sans elle, `graal-api` refuse de démarrer.

`api.extraEnv` passe des réglages, `api.extraVolumes` et `api.extraVolumeMounts` passent des fichiers et des dossiers.

Ce que cela ne fait pas :

- Cela ne fournit pas la racine. Le chart cesse seulement de la monter.
- Cela ne déplace pas votre racine. Sur une installation existante, donnez la même valeur : une autre n'ouvre aucun des
  secrets déjà enregistrés.
- Cela ne retire pas la racine de la mémoire de `graal-api`.

### Stockage objet

| Variable                                                                         | Rôle                                                                                                                                                                           |
| -------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `GRAAL_S3_ENDPOINT_INTERNAL`                                                     | **Requis pour créer un locataire** : l'adresse par laquelle l'API et les pods joignent le stockage. Absente, la création d'un locataire échoue en `TENANT_CONFIGURATION_ERROR` |
| `GRAAL_S3_ENDPOINT`                                                              | L'URL **publique** du stockage, celle qui est donnée aux utilisateurs. À défaut, l'adresse interne est réutilisée                                                              |
| `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL` | Les défauts posés sur chaque locataire                                                                                                                                         |

Les deux adresses sont distinctes parce qu'elles le sont presque toujours en vrai : un pod joint le
stockage par un nom de service interne, un utilisateur par un nom public.

### `GRAAL_API_INTERNAL_URL`

L'origine par laquelle un pod du namespace d'exécution **rejoint l'API**. Le chart la pose à
l'adresse du Service de l'API (`api.internalUrl` pour la changer). Hors chart, elle est vide, et son
absence ne se voit pas à l'écran : **les runs échouent, sans message explicite côté interface**. À
vérifier par un premier run réel plutôt que par la lecture des sondes de santé.

### Keycloak

| Variable                                                                                                                         | Rôle                                                                                             |
| -------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| `GRAAL_KEYCLOAK_URL`                                                                                                             | L'origine **publique** de Keycloak. L'émetteur attendu des jetons est `<origine>/realms/<realm>` |
| `GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL`                                                                                          | La même, vue depuis un pod                                                                       |
| `GRAAL_KEYCLOAK_JWKS_ENDPOINT`                                                                                                   | Où **télécharger** les clés publiques. Ne change pas l'émetteur accepté                          |
| `GRAAL_KEYCLOAK_ISSUERS`                                                                                                         | La liste des origines acceptées comme émetteur                                                   |
| `GRAAL_KEYCLOAK_ADMIN_REALM`, `GRAAL_KEYCLOAK_ADMIN_CLIENT_ID`, `GRAAL_KEYCLOAK_ADMIN_USERNAME`, `GRAAL_KEYCLOAK_ADMIN_PASSWORD` | Le compte qui **provisionne** les realms des locataires                                          |
| `GRAAL_KEYCLOAK_UI_CLIENT_ID`, `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`                                                                 | Le client public de la console et ses URI de redirection autorisées                              |
| `GRAAL_KEYCLOAK_AGENT_CLIENT_ID`                                                                                                 | L'« Application graal » d'un locataire : l'identité des [agents MCP](/docs/data-platform/mcp)    |

Le point qui coûte le plus de temps : **l'origine publique fige l'émetteur (`iss`) des jetons**. Un
jeton pris depuis l'extérieur est rejeté à l'intérieur — et inversement — si les deux vues ne
désignent pas le même nom d'hôte. C'est pour cela que l'origine publique et l'origine interne sont
deux réglages séparés, et que seule la première décide de ce qui est accepté.

### Base de données

L'hôte, le port et la base ne sont pas trois réglages indépendants mais **une seule URL**. Le mot de
passe, dans le déploiement de référence, vient de l'opérateur PostgreSQL et jamais d'un coffre : deux
sources de vérité pour le même secret, dont une ignorée en silence, c'est une rotation qui casse
l'application sans que rien ne la relie à sa cause.

Attention au mode TLS : certaines distributions PostgreSQL managées **refusent toute connexion en
clair**. Là où la base est gérée, exiger TLS explicitement.

### Courrier

`GRAAL_SMTP_HOST`, `GRAAL_SMTP_PORT`, `GRAAL_SMTP_USERNAME`, `GRAAL_SMTP_PASSWORD`,
`GRAAL_SMTP_AUTH`, `GRAAL_SMTP_STARTTLS`.

Le courrier est **optionnel** : tant qu'il n'est pas configuré, la plateforme fonctionne et
l'indicateur de santé du courrier reste éteint plutôt que de déclarer la plateforme malade. Une
fonction non configurée ne doit pas rendre l'ensemble rouge.

## Vérifier que l'installation tient

Dans cet ordre, parce que chaque étape suppose la précédente :

1. **L'API démarre.** Si elle refuse, elle **nomme** la variable qui manque — lire le journal du pod
   avant de chercher ailleurs.
2. **Un locataire se crée.** C'est ce qui met à l'épreuve le stockage objet et le provisionnement
   Keycloak.
3. **Un utilisateur se connecte** à la console par Keycloak. C'est ce qui met à l'épreuve l'origine
   publique et les URI de redirection.
4. **Un job s'exécute vraiment**, et son journal revient. C'est le seul contrôle qui met à l'épreuve
   le namespace d'exécution, le `ServiceAccount` fourni, le tirage d'images et
   `GRAAL_API_INTERNAL_URL`. **Une plateforme dont les sondes sont vertes peut très bien ne jamais
   exécuter un run** : ne pas s'arrêter avant cette étape.

## Pour aller plus loin

- [Souveraineté et architecture](/docs/data-platform/sovereignty) — ce qui reste chez vous, et pourquoi
- [Sécurité et gouvernance](/docs/data-platform/security)
- [Architecture](/docs/data-platform/architecture) — composants et réseau
- [Agents IA (MCP)](/docs/data-platform/mcp)
