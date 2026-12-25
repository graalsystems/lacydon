---
title: Souveraineté et architecture
description: 'Ce que « souverain » veut dire techniquement chez graal : deux namespaces, zéro CRD, aucune ressource distante, des formats ouverts, un code open source.'
---

« Souverain » est un mot très utilisé. Chez graal il a **une seule définition**, reprise à
l'identique partout :

1. la plateforme et les données tournent dans l'infrastructure choisie par le client ;
2. aucun service tiers n'est nécessaire au fonctionnement : ni SaaS tiers, ni télémétrie, ni polices ou
   captcha externes ;
3. l'éditeur, qui intègre et supporte aussi la plateforme, est de droit français (GRAAL.SYSTEMS
   SAS) ;
4. le code des pipelines est exportable et les formats sont ouverts (Parquet, S3, SQL, API MLflow) ;
5. le code des deux plateformes est open source, sous licence Apache 2.0.

Le reste de cette page dit comment chacun de ces points se vérifie dans l'architecture, plutôt que de
le répéter autrement.

## Deux namespaces, et rien au-dessus

L'installation de **graal Data Platform** occupe **deux namespaces** d'un cluster que vous
administrez :

| Namespace             | Ce qui y vit                                            |
| --------------------- | ------------------------------------------------------- |
| namespace applicatif  | console, API, moteur low-code, services de plateforme   |
| namespace d'exécution | les jobs et les espaces de travail **des utilisateurs** |

La séparation n'est pas cosmétique : un espace de travail exécute du **code d'utilisateur**. Aucun
secret de la plateforme n'est matérialisé dans ce namespace-là ; seuls les secrets éphémères d'un run
y vivent, le temps du run. Les images de runtime publiques y sont tirées **anonymement**, sans secret
de tirage. Un utilisateur qui lance un notebook ne peut pas lire
les identifiants de la plateforme, parce qu'ils ne sont pas dans son namespace.

Au-dessus de ces deux namespaces, l'installation **ne demande rien** :

- **aucune CRD** — la Data Platform n'ajoute aucun type d'objet à votre cluster ;
- **aucun objet cluster-scoped** : ni `ClusterRole`, ni `ClusterRoleBinding`, ni `StorageClass`, ni
  `ClusterIssuer` ;
- **aucun `Secret`, `Role`, `RoleBinding`, `NetworkPolicy`, `ResourceQuota` ni `LimitRange`** : vos
  garde-fous restent écrits par vous, et une politique que le locataire s'accorde lui-même n'est pas
  une politique ;
- **aucun namespace** : c'est votre équipe plateforme qui les crée, avec leur quota et leur politique
  réseau.

Autrement dit, **la Data Platform n'a pas besoin d'un compte d'administration du cluster** — ni pour
s'installer, ni pour fonctionner. Et cette affirmation ne demande pas de nous croire : le rendu du
chart se relit avant d'être appliqué, et il ne contient aucun des objets ci-dessus.

Tous les pods, y compris ceux des utilisateurs, respectent le profil **PSA restricted** :
`runAsNonRoot`, toutes les capacités Linux retirées, profil seccomp `RuntimeDefault`.

## Aucune ressource distante

Ni pendant l'installation, ni à l'exécution, ni dans l'interface :

- **aucune police depuis un CDN** : les polices sont auto-hébergées, et la
  `Content-Security-Policy` de la console ne laisse le navigateur charger de police que depuis la
  console elle-même ;
- **aucun script tiers** : pas d'analytics, pas de pixel, pas de captcha externe ;
- **aucune télémétrie** : la plateforme n'appelle pas son éditeur. Il n'y a pas de « désactiver la
  télémétrie » à cocher, parce qu'il n'y a rien à désactiver ;
- **les images viennent du registre que vous désignez** (`global.imageRegistry`) : le chart publié
  avec une version pointe par défaut vers le registre public du projet, `ghcr.io/graalsystems` ;
  recopiez ses images pour ne tirer que de votre registre.

Conséquence : une instance coupée d'Internet continue de fonctionner. Pour un environnement isolé
dès l'installation, voir la page [Déploiement](/deployment).

## Vos données restent chez vous

| Ce qui est produit           | Où ça vit                                                |
| ---------------------------- | -------------------------------------------------------- |
| Données, fichiers, buckets   | Votre stockage objet S3                                  |
| Tables                       | Apache Iceberg, sur votre stockage objet                 |
| Catalogue des tables         | Votre base PostgreSQL, un schéma par locataire           |
| Métadonnées, projets, droits | Votre base PostgreSQL                                    |
| Identités, sessions          | Votre Keycloak (un realm par tenant, annuaire fédérable) |
| Journaux d'exécution         | Votre cluster                                            |
| Secrets de projet            | **Chiffrés au repos** dans votre base                    |

Il n'y a pas de plan de contrôle chez l'éditeur, donc pas de copie de vos métadonnées ailleurs.

Les **secrets d'un projet** (vos identifiants vers vos propres systèmes) sont **chiffrés au repos**
(AES-256-GCM), avec une clé dérivée par HKDF-SHA256 d'un sel que **vous** générez et que vous seul
détenez — une clé distincte par locataire. Ce sel se génère à l'installation, se sauvegarde comme une
clé de chiffrement de base de données et se change par rotation : la procédure est sur la page [Installation](/docs/data-platform/installation).

### Les agents IA et le modèle de langage que vous choisissez

La plateforme et les données restent chez vous. **Dès que vous branchez un agent sur un modèle de
langage hébergé par un tiers**, ce que les outils MCP renvoient à cet agent passe par le modèle que
**vous** avez choisi. La frontière est donc « rien ne sort sans que vous ayez choisi où ça va ».

Ce que la Data Platform vous donne pour tenir cette frontière : un agent n'a que les droits de son
compte, aucun outil de suppression n'est activé par défaut, et les outils de lecture sont bornés par
le RBAC par projet. Si votre politique interdit toute sortie, adossez l'agent à un modèle que vous
hébergez — et la plateforme fonctionne aussi sans aucun agent.

## Réversibilité

La question utile n'est pas « pouvez-vous exporter ? » mais « que reste-t-il si vous partez ? ».

- **Le code des pipelines est du code** : un pipeline dessiné dans l'éditeur low-code s'exporte en
  Pandas ou PySpark et tourne ailleurs, sans la Data Platform.
- **Les formats sont ouverts** : Parquet, Iceberg et S3 pour les données, SQL pour l'interrogation.
- **Le suivi d'expériences est compatible avec le client MLflow** : les expériences se relisent avec
  un outillage standard.
- **Les identités sont dans votre Keycloak**, pas dans un annuaire propriétaire.
- **Le code de la plateforme est ouvert** : il est sous licence Apache 2.0, voir la section
  suivante.

Les écrans, l'ordonnancement et la gouvernance par projet sont le produit lui-même : ils ne se
transportent pas vers une autre plateforme, mais leur code est ouvert.

## Un code ouvert

Le code des deux plateformes est **open source, sous licence Apache 2.0** : vous pouvez le lire,
l'auditer, l'exécuter, le modifier et le redistribuer, en conservant les mentions de licence. Une
revue de sécurité ou d'achat peut donc porter sur le code lui-même, et pas seulement sur une
documentation. Le texte de la licence est publié par l'Apache Software Foundation :
[Apache License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0).

## Hébergeurs qualifiés

SecNumCloud et HDS qualifient des **offres d'hébergement** et des **hébergeurs**, pas un logiciel
installé chez vous. La Data Platform est **déployable chez un hébergeur qualifié SecNumCloud ou
certifié HDS**, ou dans votre propre datacenter : c'est l'offre d'hébergement retenue qui porte la
qualification.

Le contexte réglementaire — SREN, Data Act, DORA, NIS2 — est traité sur la page publique
[Souveraineté](/sovereignty), **avec ses sources et leurs dates de consultation**.

## Pour aller plus loin

- [Les deux produits](/docs/products) — la Data Platform et l'Agentic Platform, open source
- [Installation](/docs/data-platform/installation) — prérequis et variables qui comptent
- [Architecture](/docs/data-platform/architecture) — composants, images, réseau
- [Sécurité et gouvernance](/docs/data-platform/security)
- [Agents IA (MCP)](/docs/data-platform/mcp) — ce qu'un agent peut faire, et sous quels droits
