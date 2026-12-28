---
title: Rôles et permissions
description: Comment les droits sont construits, à qui on les donne, comment on les retire, et comment donner ses droits à un agent ou à un script.
---

Le modèle tient en trois objets : une **permission** est un droit élémentaire, un **rôle** en
regroupe plusieurs, une **affectation** lie un rôle à un porteur sur une ressource.

## Les permissions

Une permission s'écrit `<ressource>/<action>` :

```
project/create   project/read
bucket/read      bucket/edit
run/create       run/cancel
catalog/read
experiment/create  experiment/read  experiment/edit
```

Elles sont **élémentaires et non négociables** : c'est ce que l'API vérifie, appel par appel. Un
rôle qui ne contient pas `run/create` ne lance pas de run, quel que soit son nom.

`run/cancel` annule le run d'un job ou d'un workflow et n'y change rien d'autre.

Lancer un run demande aussi `infrastructure/read` sur l'infrastructure où il part. Le suivre, lire son
journal et l'annuler ne le demandent pas : un rôle sur le projet suffit. Il en va de même pour un espace de
travail, un point de service, un flux, un entrepôt et un magasin géré : le créer, le démarrer ou changer sa
taille demande son infrastructure ; voir son état, lire son journal, l'arrêter et le supprimer, non.

## Les rôles

Un rôle est un ensemble nommé de permissions. Ceux d'une installation type :

| Rôle                   | Ce qu'il permet, en une phrase                                                                 |
| ---------------------- | ---------------------------------------------------------------------------------------------- |
| `Tenant Administrator` | Administrer le locataire : utilisateurs, groupes, rôles, affectations, fournisseurs d'identité |
| `Project Owner`        | Tout sur **son** projet : jobs, runs, buckets, secrets, membres du projet                      |
| `Project Reader`       | Lire **son** projet sans rien y changer — le rôle qu'on donne par défaut                       |
| `Bucket Reader`        | Lire les fichiers d'un bucket, sans droit sur le reste du projet                               |

Le catalogue exact dépend de votre installation : `GET /roles` fait foi, pas ce tableau.

Un rôle donné sur un projet vaut aussi pour ce que le projet contient. `GET /permissions`, interrogé
sur soi-même pour un job ou un workflow, liste ce que vos rôles de projet permettent d'y faire, de
sorte que les écrans le proposent. Le partage d'un seul job ou d'un seul workflow n'en fait pas
partie : ce droit se cherche sur l'objet lui-même ou sur l'organisation.

Les listes paginées des jobs, des workflows, des espaces de travail, des endpoints, des expériences, des
entrepôts, des flux, des appareils, des enrôlements et des ponts contiennent ce que vous pouvez lire, du
plus récent au plus ancien, et leur total ne compte que ces lignes : avec un rôle sur un seul job, ce job
est sur la première page.

Un rôle donné sur un seul job ou un seul workflow, avec le droit de le modifier, suffit pour
l'enregistrer. Deux cas demandent plus : ajouter à un job un secret ou une connexion de données du projet
prend `project/read`, et les étapes d'un workflow doivent être de celles que vous pouvez lancer vous-même
(`run/create` sur chaque job qu'elles démarrent, par exemple).

### Les rôles personnalisés

Un administrateur du locataire peut ajouter des rôles à ceux qui sont livrés, depuis l'écran
**Rôles** ou avec `POST /roles` et une liste `permissions` ; `PUT /roles/<id>/permissions`
remplace la liste, et les droits des titulaires changent aussitôt. `GET /permissions/catalog`
donne ce qu'un rôle peut porter. Trois règles :

- un auteur ne donne que des permissions qu'il détient lui-même sur le locataire ;
- les jokers, l'administration du locataire, l'appartenance aux groupes et les fournisseurs
  d'identité, et ce qui est réservé à l'administrateur de la plateforme ne sont pas proposés ;
- les rôles livrés sont en lecture seule.

Un rôle porté par un groupe s'applique à chacun de ses membres.

## Les porteurs : trois sortes, un seul modèle

| Porteur                    | Ce que c'est                                                                                           | Quand s'en servir                                                                                   |
| -------------------------- | ------------------------------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------- |
| **Utilisateur**            | Une personne                                                                                           | Cas courant                                                                                         |
| **Groupe**                 | Un ensemble de personnes, souvent fédéré depuis votre annuaire                                         | Une équipe data de 3 à 15 personnes : c'est le seul moyen praticable de ne pas les nommer une à une |
| **Identité / application** | Un porteur non humain : l'identité sous laquelle tournent les jobs, le compte de service d'un agent IA | Tout ce qui n'est pas quelqu'un                                                                     |

**Le point qui compte** : un agent IA n'est pas une catégorie à part. Il porte les droits qu'on lui
a donnés, soumis aux mêmes vérifications, et il se révoque comme un utilisateur.

## Donner un droit

```bash
curl -s -X POST "$GRAAL_API/assignments" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.assignment+json' \
  -d '{"role_id":"<rôle>","principal_type":"group","principal_id":"<porteur>",
       "resource_type":"project","resource_id":"<ressource>"}'
```

Les cinq champs sont obligatoires (sinon `400 MISSING_PARAMETER`, qui nomme le champ manquant) :

| Champ           | Valeurs                                                                                          |
| --------------- | ------------------------------------------------------------------------------------------------ |
| `principal_type` | `user` (une personne), `group` (un groupe), `client` (une identité d'exécution ou une application) |
| `resource_type` | `tenant`, `project`, `job`, `workflow`, `bucket`, `secret`, `infrastructure`, `workspace`, `datawarehouse`… |
| `role_id`       | l'identifiant d'un rôle de `GET /roles`                                                          |

Exemple courant : l'identité d'exécution d'un projet lit les tables du catalogue par leur nom avec le
rôle `Catalog Reader` (ou `Catalog Contributor` pour en écrire) sur le **locataire**
(`"resource_type":"tenant"`), et un secret avec `Secret Reader` sur ce secret.

:::caution[Une affectation se pose avec un compte de personne]
L'API refuse qu'une application (un jeton machine, celui d'un script, de Terraform ou d'un agent)
pose une affectation. C'est une personne, qui a le droit d'octroyer sur la ressource, qui le fait.
:::

Dans la console, c'est l'écran **Rôles et affectations**, et la révocation est un bouton sur la
ligne de l'affectation.

Une personne dont le droit de partager est `/<type>/grant`, porté par un rôle personnalisé, ne donne
et ne retire que des rôles dont elle détient toutes les permissions sur cette ressource (sinon
`403 SHARE_BEYOND_OWN_RIGHTS`, qui nomme ce qui manque). Ce qu'elle donne ne finit pas plus tard que
ce dont elle le tire, droit de partager compris (`403 SHARE_BEYOND_OWN_END`, avec la date limite).
Un joker sur le type, comme en portent les propriétaires et administrateurs intégrés, partage comme
avant.

## Qui peut agir sous une identité

Désigner une identité sur un job, un flux, un workflow, un entrepôt de données ou un pont YARN demande `Identity User`
sur cette identité, et en plus `Tenant Administrator` quand l'identité détient ce rôle. Qui peut ensuite modifier une
charge portant une identité agit sous elle : ne donnez le rôle `Tenant Administrator` à aucune identité de service.

## Le retirer

**On révoque une affectation, jamais un rôle.** Supprimer un rôle pour retirer un droit à une
personne le retire à tout le monde ; c'est la faute classique.

```bash
curl -s -X DELETE "$GRAAL_API/assignments/<id>" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

## Un droit qui s'arrête seul

Une affectation peut porter une date de fin : `expires_at` sur `POST /assignments`, ou le champ
**Jusqu'au** de la console. À partir de cet instant, elle n'accorde plus rien. Elle reste listée,
marquée expirée, pour qui la gère, puis elle est supprimée 90 jours après, par défaut. Attribuer de
nouveau le même rôle remplace la date, et une attribution sans `expires_at` la rend permanente.
L'organisation garde au moins un administrateur sans date de fin. Ce qui a été délivré avant la date
(jetons, identifiants d'exécution, sessions ouvertes) vit jusqu'à sa propre échéance.

## Donner ses droits à un agent ou à un script

1. Créez une **application** (`POST /applications`) — elle porte des identifiants machine.
2. Affectez-lui les rôles dont elle a besoin, **sur les projets concernés uniquement**.
3. Utilisez ses identifiants, jamais les vôtres.

Un script qui tourne avec le jeton d'une personne cesse de fonctionner le jour où cette personne
part, et lui attribue au passage tous les droits de cette personne. C'est vrai partout ; ici, il y
a un objet fait pour ça.

C'est aussi ainsi que les agents de graal Agentic Platform opèrent graal Data Platform : sous un compte
de service limité à un projet (voir [Les deux produits](/docs/products)).

## Ce que trace l'audit

Chaque affectation posée ou révoquée, comme chaque action faite avec les droits qu'elle donne, est
attribuée à son acteur, humain ou agent, dans le journal d'audit (voir
[sécurité et gouvernance](/docs/data-platform/security)).

## Pour aller plus loin

- [Sécuriser un projet](/docs/data-platform/guides/secure-project) — groupes, identité minimale, secrets, révocation et audit, pas à pas
- [Sécurité et gouvernance](/docs/data-platform/security)
- [Agents IA (MCP)](/docs/data-platform/mcp) — les droits d'un agent, et ses garde-fous
- [Concepts et vocabulaire](/docs/data-platform/concepts)
