---
title: API REST
description: Un contrat REST stable sous /api/v1, une fonction désactivée qui répond 501 et jamais 404, la façade MLflow, les jetons d'API et d'agent.
---

Tout ce que fait la console de graal Data Platform passe par la même API que celle qui vous est
ouverte. Il n'y a pas d'API privilégiée réservée à l'interface.

## Un contrat, et sa règle d'or

L'API vit sous **`/api/v1`**. Le contrat est décrit en OpenAPI et il est **stable** : les
évolutions sont additives.

**Une fonction désactivée répond `501 feature_disabled`, jamais `404`.** Ce n'est pas un détail
de mise en œuvre, c'est ce qui rend une intégration durable :

- votre code d'intégration distingue « pas disponible sur cette installation » de « vous vous êtes
  trompé d'URL » ;
- il ne casse pas le jour où la fonction est activée.

Le corps d'une réponse 501 nomme la fonction désactivée et indique de ne pas réessayer.

## S'authentifier

Deux en-têtes, sur chaque requête :

```
Authorization: Bearer <jeton>
X-Tenant: <votre-locataire>
```

**C'est `X-Tenant` qui choisit le domaine d'authentification**, pas l'URL. Le jeton vient de
l'émetteur OpenID Connect de votre installation :

```bash
curl -s -X POST "https://identity.example.com/realms/$TENANT/protocol/openid-connect/token" \
  -d grant_type=client_credentials \
  -d "client_id=$APP_ID" -d "client_secret=$APP_SECRET"
```

Pour un script ou une intégration, utilisez les identifiants d'une **application**, pas les vôtres
(voir [rôles et permissions](/docs/data-platform/roles-and-permissions)).

## Le type de média, à la lettre

Chaque ressource a le sien : `application/vnd.graal.systems.v1.<type>+json`, où `<type>` est le
nom **exact** de la ressource dans le contrat.

```
project · job · jobrun · workflow · workflowrun · identity · assignment · blobmetadata · instance-type
```

:::caution[C'est le piège n° 1 de l'API]
`instance-type` et non `instancetype`. `blobmetadata` et non `blob-metadata`. Un run de job est un `jobrun` et un run de workflow un `workflowrun`, jamais un `run`. Une erreur ici ne
rend pas un message parlant — elle rend un refus de type de média, et l'on cherche ailleurs.
:::

## Modifier : JSON Patch, jamais de remplacement complet

Les modifications se font en **JSON Patch (RFC 6902)**, avec le type de média
`application/json-patch+json;charset=UTF-8` :

```bash
curl -s -X PATCH "$GRAAL_API/jobs/$JOB" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Accept: application/vnd.graal.systems.v1.job+json' \
  -H 'Content-Type: application/json-patch+json;charset=UTF-8' \
  -d '[{"op":"replace","path":"/schedule","value":{"type":"cron","cron_expression":"0 6 * * *"}}]'
```

Un `PUT` complet écraserait les champs qu'un autre a changés entre votre lecture et votre écriture.
C'est pourquoi il n'y en a pas sur une ressource désignée par son identifiant. Seule exception,
l'**application par nom**, idempotente : `PUT /projects/{id}/apply/jobs/{name}`, `…/apply/workflows/{name}`
et `…/apply/connections/{name}` créent la ressource si le projet n'en a pas de ce nom, la remplacent
sinon — c'est ce qu'emploie une définition tenue dans un dépôt git.

## Pagination

Les listes sont paginées par `page` et `size`, et la réponse porte le total :

```bash
curl -s "$GRAAL_API/projects?page=0&size=50" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

**Les logs font exception** : ils sont paginés **par curseur**, parce qu'on les suit pendant qu'ils
s'écrivent. La réponse porte un en-tête `X-Cursor` à renvoyer à l'appel suivant pour obtenir la
suite — et seulement la suite.

## La forme d'une erreur

```json
{ "code": "JOB_NOT_FOUND", "message": "…", "errors": [] }
```

`code` est stable et se teste ; `message` est pour l'humain et peut changer. `errors` porte le
détail champ par champ d'une erreur de validation.

Quelques codes qu'on rencontre tôt :

| Code                         | Ce qu'il veut dire                                                                         |
| ---------------------------- | ------------------------------------------------------------------------------------------ |
| `feature_disabled` (501)     | Fonction désactivée sur cette installation. **Ne pas réessayer**                           |
| `TENANT_CONFIGURATION_ERROR` | Le locataire n'a pas la configuration nécessaire (souvent : l'adresse interne du stockage) |
| `MISSING_OWNER`              | La ressource créée a besoin d'un propriétaire explicite                                    |
| `JOB_NOT_FOUND`              | L'identifiant n'existe pas **dans ce locataire**                                           |

:::caution[Lire le code, pas seulement le statut]
Une erreur d'autorisation peut revenir en `400`. Un `400` dont le message parle d'autorisation est
un problème de droits, pas de charge utile : c'est `code` qui tranche.
:::

## Les grandes familles de ressources

- **Identité** — locataires, utilisateurs, groupes, rôles, affectations, fournisseurs d'identité,
  applications (jetons), audit.
- **Workloads** — projets, jobs, runs, logs, workflows, secrets, librairies, runtimes, types
  d'instance, quotas, graphes de l'éditeur.
- **Données** — buckets, catalogue (couches, bases, tables, champs), entrepôts.
- **ML** — expériences, modèles.
- **Exploitation** — usage et coûts, notifications, tickets, recherche.

## La façade MLflow

Une façade compatible avec le client MLflow pour le suivi d'expériences est servie sous
`/mlflow`, **sur le même hôte** que la console et l'API. Elle implémente le sous-ensemble de l'API
REST 2.0 de MLflow consacré au suivi d'expériences et au registre : voir la page
[machine learning](/docs/data-platform/ml).

## Jetons d'API et jetons d'agent

Un jeton porte les droits d'un compte de service, soumis au même contrôle d'accès par projet qu'un
utilisateur, et se révoque de la même façon. C'est le support technique du
[serveur MCP](/docs/data-platform/mcp) : chaque agent agit sous un compte de service aux droits limités.

## Le contrat OpenAPI

Le contrat complet est un fichier **OpenAPI** : c'est de lui que se génèrent les clients, celui de
la console compris. Dans la console, le menu « Copier en tant que… » rend l'appel équivalent en
`curl` ou en appel d'outil MCP.

Chaque installation sert elle-même la **documentation interactive** de ce contrat (Swagger UI),
sous `/api/v1/docs`, sur le même hôte que la console. Elle s'ouvre depuis la console : menu de
l'utilisateur → « Documentation de l'API », ou la palette ⌘K. Ses scripts et ses styles viennent de
l'installation, jamais d'un CDN, et « Try it out » agit avec vos propres droits, dans votre
organisation. Sans compte, la page n'affiche le contrat que si l'exploitant a choisi de le publier.

## La documentation de votre version

Chaque installation sert aussi les pages de cette documentation telles qu'elles étaient pour **sa propre version**,
dans un seul fichier JSON, à l'adresse `/documentation.json`, sur l'hôte de la console, en anglais et sans compte. Il est
fait pour les programmes : donnez-le à un assistant, et il répond pour ce que vous exécutez, pas pour la dernière version.

## Pour aller plus loin

- [Vue d'ensemble des capacités](/docs/data-platform/scope)
- [Agents IA (MCP)](/docs/data-platform/mcp)
- [Sécurité et gouvernance](/docs/data-platform/security)
