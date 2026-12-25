---
title: Sécurité et gouvernance
description: Droits par projet, agents IA sous compte de service, secrets chiffrés par locataire, audit, divulgation responsable.
---

Cette page décrit la sécurité et la gouvernance de **graal Data Platform**.

## Droits par projet (RBAC)

Un projet est l'unité de droits, de quotas et de coûts. Les droits se donnent à des utilisateurs,
à des groupes fédérés depuis votre annuaire et à des comptes de service, par des affectations
(voir [rôles et permissions](/docs/data-platform/roles-and-permissions)). Les rôles et les affectations sont
vérifiés par des tests dédiés côté plateforme (`RbacIT`).

## Agents IA (MCP)

Le serveur MCP expose des outils de lecture (lister les projets, les jobs, le catalogue, les
coûts…) et des outils d'écriture (déposer du code, créer, lancer et planifier un job). **Aucun
outil de suppression n'est activé par défaut.** Chaque agent agit sous un **compte de service**
aux droits limités, et chaque écriture est notifiée en direct dans la console (fil « Agents »).

Le LLM qui pilote les agents reste votre choix : les résultats des outils transitent par lui,
c'est un paramètre à régler selon la sensibilité de vos données. MCP est un protocole ouvert, confié
par Anthropic à l'Agentic AI Foundation, un fonds de la Linux Foundation, le 09/12/2025
([blog du Model Context Protocol](https://blog.modelcontextprotocol.io/posts/2025-12-09-mcp-joins-agentic-ai-foundation/),
consulté le 19/10/2026).

## Secrets d'un tenant

Les secrets d'un tenant (identifiants de ses buckets, secret du client d'une Application graal)
sont **chiffrés en base**, en AES-256-GCM, avec une **clé dérivée par tenant** : HKDF-SHA256
(RFC 5869) appliqué à une clé racine d'installation, avec l'identifiant du tenant en contexte. La
valeur stockée porte le préfixe `enc:v2:` (une clé de données par secret, scellée par la racine) ; le clair n'existe qu'en mémoire, le temps d'un appel, et
n'est rendu qu'à un appelant qui a le droit de lecture sur le secret.

La clé racine est une variable d'environnement de la plateforme, fournie par votre gestionnaire de
secrets. Elle se sauvegarde comme une clé de chiffrement de base de données, et elle **se change**
sans perdre les secrets : l'ancienne racine reste lisible le temps que la plateforme rescelle les clés
de données (voir [installation](/docs/data-platform/installation)).

## Audit

Le journal d'audit relie chaque action à son acteur, **humain ou agent** : qui, quoi, sur quelle
ressource, quand. S'y ajoutent l'historique des connexions (Keycloak) et celui des runs. Un job
créé par un agent porte en plus ses propres étiquettes d'origine (voir
[agents IA](/docs/data-platform/mcp)). La page [Gouvernance](/platform/governance) du site présente l'ensemble.

## Hébergeurs qualifiés

SecNumCloud et HDS qualifient des offres cloud et des hébergeurs, pas un logiciel. La Data Platform
est **déployable** chez un hébergeur qualifié SecNumCloud ou certifié HDS, ou dans votre propre
datacenter. Le chiffrement des disques, la protection contre les dénis de service et la détection
des menaces relèvent de votre infrastructure et de votre hébergeur.

## Signalement d'une vulnérabilité

Politique de divulgation responsable : voir
[`/.well-known/security.txt`](/.well-known/security.txt) (RFC 9116).
